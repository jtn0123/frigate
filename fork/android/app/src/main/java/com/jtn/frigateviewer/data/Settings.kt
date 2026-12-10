package com.jtn.frigateviewer.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.jtn.frigateviewer.alerts.AlertCursor
import com.jtn.frigateviewer.alerts.AlertPreferences
import com.jtn.frigateviewer.alerts.cameraAlerts
import com.jtn.frigateviewer.alerts.writeAlerts
import com.jtn.frigateviewer.tunnel.TunnelPreferences
import com.jtn.frigateviewer.update.UpdatePreferences
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class SignOutReason { NONE, EXPIRED, SERVER_ENDED, UNREADABLE, CERTIFICATE_CHANGED, CERTIFICATE_UNTRUSTED, TUNNEL_REIMPORT }

private val reasonKey = stringPreferencesKey("sign_out_reason")

/** Connection details for one Frigate server. */
data class ServerSettings(
    val baseUrl: String = "",
    val username: String = "",
    /** JWT from `/api/login`, kept current as Frigate renews it. Empty for unauthenticated port 5000. */
    val token: String = "",
    /** The cookie Frigate sends the JWT in, `auth.cookie_name` on the server. */
    val tokenCookie: String = DEFAULT_TOKEN_COOKIE,
    /** The server uses a self-signed certificate (Frigate's port 8971 default), trusted by [certificatePin]. */
    val selfSignedCert: Boolean = false,
    /** SHA-256 fingerprint of the self-signed certificate the user accepted. */
    val certificatePin: String = "",
    /** Camera grid columns on a phone; wider screens add more. */
    val gridColumns: Int = 1,
    /** Mark an event reviewed on the server when it is opened, as the web UI does. */
    val markReviewedOnOpen: Boolean = true,
    /** Show what is still to review: counts, badges and the controls to mark items reviewed. */
    val trackReviews: Boolean = true,
    /** The color theme's id; the app's default when empty or unknown. */
    val theme: String = "",
    /** Ask for a fingerprint, face or the screen lock before showing anything. */
    val appLock: Boolean = false,
    /** The user signed out, so even a server with no login waits to be signed in to again. */
    val signedOut: Boolean = false,
    val generation: Long = 0,
    val reason: SignOutReason = SignOutReason.NONE,
    val storage: StorageState = StorageState.READY,
    val lastAlertCheckMs: Long = 0,
    val alertExpiryNotified: Boolean = false,
    val alertLoginRequired: Boolean = false,
    val trustedNetworks: Set<String> = emptySet(),
    /** Servers the user confirmed connecting to without a login. */
    val noLoginConfirmed: Set<String> = emptySet(),
    val cameraStreams: Map<String, String> = emptyMap(),
    val cameraAlerts: Map<String, AlertCursor> = emptyMap(),
    val reviewSeverity: Severity = Severity.ALERT,
) {
    val isConfigured: Boolean get() = baseUrl.isNotBlank()

    /**
     * A session can start from these settings without signing in: a server is
     * saved and not signed out of, with a token, or with no login at all (port 5000).
     */
    val canResume: Boolean get() = storage == StorageState.READY && isConfigured && !signedOut && (token.isNotEmpty() || username.isEmpty())

    fun sameSession(other: ServerSettings): Boolean =
        !other.signedOut && baseUrl == other.baseUrl && username == other.username && generation == other.generation

    internal fun columnsForLogin(previous: ServerSettings): Int {
        val changed = baseUrl != previous.baseUrl || username != previous.username
        return when {
            !previous.isConfigured -> gridColumns
            changed -> 1
            else -> previous.gridColumns
        }
    }

    companion object {
        const val DEFAULT_TOKEN_COOKIE = "frigate_token"
    }
}

/**
 * A WireGuard configuration imported from a file, and whether to use it when
 * the server cannot be reached directly. Not a data class, so the private key
 * in [config] never appears in `toString()`.
 */
class TunnelSettings(val config: String, val name: String, val enabled: Boolean) {
    fun copy(enabled: Boolean) = TunnelSettings(config, name, enabled)

    override fun toString() = "TunnelSettings(name=$name, enabled=$enabled)"
}

/** A settings file that cannot be parsed starts over empty, signed out, rather than crashing every launch. */
internal fun settingsCorruptionHandler() = ReplaceFileCorruptionHandler { preferencesOf(reasonKey to SignOutReason.UNREADABLE.name) }

// Only a generation lives here. The sign-out decision remains readable independently of the encrypted settings.
private val allowedGeneration = longPreferencesKey("allowed_generation")

// A negative value blocks all sessions. Its bitwise complement retains the last issued generation.
private fun Long?.blocksAll(): Boolean = this != null && this < 0
private val Context.loginMarker by preferencesDataStore(
    name = "session_access",
    corruptionHandler = ReplaceFileCorruptionHandler { preferencesOf(allowedGeneration to 0L.inv()) },
)
private val Context.dataStore by preferencesDataStore(name = "server", corruptionHandler = settingsCorruptionHandler())

/** Saved settings; the token is encrypted with [cipher], and read on [io], which tests replace to run on virtual time. */
class SettingsStore(
    private val dataStore: DataStore<Preferences>,
    private val cipher: TokenCipher,
    private val marker: DataStore<Preferences>,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val recoveryCipher: TokenCipher = TokenCipher.recoveredSession,
    private val spareCipher: TokenCipher = TokenCipher.spareSession,
) {
    internal var routes = CleartextRoutes.unavailable

    private object Keys {
        val spareKey = booleanPreferencesKey("spare_session_key")
        val migratedTunnel = booleanPreferencesKey("migrated_tunnel_key")
        val recoveredKey = booleanPreferencesKey("recovered_session_key")
        val generation = longPreferencesKey("session_generation")
        val baseUrl = stringPreferencesKey("base_url")
        val username = stringPreferencesKey("username")
        val token = stringPreferencesKey("token")
        val tokenCookie = stringPreferencesKey("token_cookie")
        val selfSigned = booleanPreferencesKey("trust_all_certs")
        val certificatePin = stringPreferencesKey("certificate_pin")
        val gridColumns = intPreferencesKey("grid_columns")
        val markReviewed = booleanPreferencesKey("mark_reviewed_on_open")
        val trackReviews = booleanPreferencesKey("track_reviews")
        val reviewSeverity = stringPreferencesKey("review_severity")
        val theme = stringPreferencesKey("theme")
        val appLock = booleanPreferencesKey("app_lock")
        val tunnelConfig = stringPreferencesKey("tunnel_config")
        val tunnelName = stringPreferencesKey("tunnel_name")
        val tunnelEnabled = booleanPreferencesKey("tunnel_enabled")
        val lastAlertCheckMs = longPreferencesKey("last_alert_check_ms")
        val alertExpiryNotified = booleanPreferencesKey("alert_expiry_notified")
        val alertLoginRequired = booleanPreferencesKey("alert_login_required")
        val trustedNetworks = stringSetPreferencesKey("trusted_http_networks")
        val noLoginConfirmed = stringSetPreferencesKey("no_login_confirmed")
        val signedOut = booleanPreferencesKey("signed_out")

        const val STREAM_PREFIX = "camera_stream_"

        fun removeStreams(p: MutablePreferences) {
            p.asMap().keys.filter { it.name.startsWith(STREAM_PREFIX) }.forEach { p.remove(it) }
        }

        private fun streams(p: Preferences) = p.asMap().entries.mapNotNull { (key, value) ->
            if (key.name.startsWith(STREAM_PREFIX) && value is String) key.name.removePrefix(STREAM_PREFIX) to value else null
        }.toMap()

        fun metadata(p: Preferences) = ServerSettings(
            baseUrl = p[baseUrl].orEmpty(),
            username = p[username].orEmpty(),
            generation = p[generation] ?: 0,
            reason = SignOutReason.entries.firstOrNull { it.name == p[reasonKey] } ?: SignOutReason.NONE,
            tokenCookie = p[tokenCookie] ?: ServerSettings.DEFAULT_TOKEN_COOKIE,
            selfSignedCert = p[selfSigned] ?: false,
            certificatePin = p[certificatePin].orEmpty(),
            gridColumns = p[gridColumns] ?: 1,
            markReviewedOnOpen = p[markReviewed] ?: true,
            trackReviews = p[trackReviews] ?: true,
            theme = p[theme].orEmpty(),
            reviewSeverity = Severity.entries.firstOrNull { it.name == p[reviewSeverity] } ?: Severity.ALERT,
            appLock = p[appLock] ?: false,
            signedOut = p[signedOut] ?: false,
            cameraStreams = streams(p),
            cameraAlerts = p.cameraAlerts(),
            lastAlertCheckMs = p[lastAlertCheckMs] ?: 0,
            alertExpiryNotified = p[alertExpiryNotified] ?: false,
            alertLoginRequired = p[alertLoginRequired] ?: false,
            trustedNetworks = p[trustedNetworks].orEmpty(),
            noLoginConfirmed = p[noLoginConfirmed].orEmpty(),
        )

        fun removeTunnel(p: MutablePreferences) {
            p.remove(tunnelConfig)
            p.remove(tunnelName)
            p.remove(tunnelEnabled)
        }
    }

    /** The stored preferences; a file that cannot be read is taken as empty, as on first launch. */
    private val preferences: Flow<Preferences> = dataStore.data.catch { if (it is IOException) emit(emptyPreferences()) else throw it }

    private val lifecycleWrites = Mutex()
    internal val alerts = AlertPreferences(::updateSession)

    private val generationFloor = marker.data.map { it[allowedGeneration] }
    internal val startup = StartupCache(dataStore, lifecycleWrites, io) { read(it, generationFloor.first()) }
    private val readable = dataStore.data.map<Preferences, Preferences?> { it }
        .catch { if (it is IOException) emit(null) else throw it }

    val settings: Flow<ServerSettings> = readable.combine(generationFloor) { p, floor ->
        if (p == null && !floor.blocksAll()) ServerSettings(storage = StorageState.TEMPORARY) else read(p ?: emptyPreferences(), floor)
    }.catch { if (it is IOException) emit(ServerSettings(storage = StorageState.TEMPORARY)) else throw it }.flowOn(io)

    private fun sessionCipher(p: Preferences) = when {
        p[Keys.spareKey] == true -> spareCipher
        p[Keys.recoveredKey] == true -> recoveryCipher
        else -> cipher
    }

    private fun tunnelCipher(p: Preferences) = if (p[Keys.migratedTunnel] == true) sessionCipher(p) else cipher

    private suspend fun blockSavedLogin(): Long = try {
        val blocked = marker.edit { p ->
            val previous = p[allowedGeneration] ?: 0L
            if (previous >= 0L) p[allowedGeneration] = previous.inv()
        }
        checkNotNull(blocked[allowedGeneration]).inv()
    } catch (error: IOException) {
        // If the independent marker failed, still try to retire the credential in its own store.
        dataStore.edit { p ->
            p.remove(gridKey)
            p.remove(Keys.token)
            p[Keys.signedOut] = true
        }
        throw error
    }

    /** Stage both secrets under an inactive alias before committing the switch. A failed edit leaves the active key intact. */
    suspend fun replaceSessionKey(): SignOutReason = lifecycleWrites.withLock {
        val saved = dataStore.edit { p ->
            val previousTunnel = p[Keys.tunnelConfig]
            val config = try {
                previousTunnel?.let(tunnelCipher(p)::readToken)
            } catch (failure: StorageFailure) {
                if (failure.state != StorageState.UNREADABLE) throw failure
                null
            }
            val useSpare = sessionCipher(p) === recoveryCipher
            val replacement = if (useSpare) spareCipher else recoveryCipher
            replacement.regenerate()
            val lostTunnel = previousTunnel != null && config == null
            if (config == null) Keys.removeTunnel(p) else p[Keys.tunnelConfig] = replacement.encrypt(config)
            p[Keys.migratedTunnel] = true
            p[Keys.spareKey] = useSpare
            p[Keys.recoveredKey] = true
            startup.frames.retire()
            p.remove(gridKey)
            p.remove(Keys.token)
            p[Keys.signedOut] = true
            p[reasonKey] = if (lostTunnel) SignOutReason.TUNNEL_REIMPORT.name else SignOutReason.UNREADABLE.name
        }
        // The primary transaction has already retired the login. A failed tunnel read leaves both stores intact.
        blockSavedLogin()
        SignOutReason.valueOf(checkNotNull(saved[reasonKey]))
    }

    suspend fun save(settings: ServerSettings): ServerSettings = lifecycleWrites.withLock {
        // Retire the previous login first. Even a failed replacement or process death cannot expose its pictures.
        startup.frames.retire()
        val retired = blockSavedLogin()
        val saved = dataStore.edit { p ->
            p.remove(gridKey)
            val previous = Keys.metadata(p)
            val fresh = settings.copy(
                cameraStreams = if (previous.baseUrl == settings.baseUrl && previous.username == settings.username) {
                    previous.cameraStreams
                } else {
                    emptyMap()
                },
                cameraAlerts = emptyMap(),
                gridColumns = settings.columnsForLogin(previous),
                lastAlertCheckMs = 0,
                alertExpiryNotified = false,
                alertLoginRequired = false,
            )
            write(p, fresh)
            p[Keys.generation] = maxOf(retired, p[Keys.generation] ?: 0) + 1
            p.remove(reasonKey)
        }
        val generation = checkNotNull(saved[Keys.generation])
        marker.edit { it[allowedGeneration] = generation }
        Keys.metadata(saved).copy(token = settings.token)
    }

    /**
     * Applies [change] to the settings as stored, in one transaction, so what
     * it leaves alone keeps its stored value: a preference saved by the app
     * does not put back a token the widget renewed meanwhile.
     */
    suspend fun update(change: (ServerSettings) -> ServerSettings): StorageState = try {
        lifecycleWrites.withLock {
            dataStore.edit { p ->
                val stored = read(p, generationFloor.first())
                if (stored.storage != StorageState.READY) throw StorageFailure(stored.storage)
                val next = change(stored)
                if (next == stored) return@edit
                if (next.appLock != stored.appLock) startup.restoreAccess(next, p)
                // Encrypting gives new bytes each time, so an unchanged token is not written again.
                write(p, next, token = next.token != stored.token)
            }
        }
        StorageState.READY
    } catch (failure: StorageFailure) {
        failure.state
    } catch (_: IOException) {
        StorageState.TEMPORARY
    }

    private fun read(p: Preferences, floor: Long? = null): ServerSettings {
        val metadata = Keys.metadata(p)
        if (floor.blocksAll() || (floor != null && metadata.generation < floor)) return metadata.copy(signedOut = true)
        return try {
            val token = sessionCipher(p).readToken(p[Keys.token].orEmpty())
            if (token.isEmpty() && metadata.username.isNotEmpty() && !metadata.signedOut) {
                metadata.copy(storage = StorageState.UNREADABLE)
            } else {
                metadata.copy(token = token)
            }
        } catch (failure: StorageFailure) {
            metadata.copy(storage = failure.state)
        }
    }

    private fun write(p: MutablePreferences, settings: ServerSettings, token: Boolean = true) {
        p[Keys.baseUrl] = settings.baseUrl
        p[Keys.username] = settings.username
        if (token) p[Keys.token] = sessionCipher(p).encrypt(settings.token)
        p[Keys.tokenCookie] = settings.tokenCookie
        p[Keys.selfSigned] = settings.selfSignedCert
        p[Keys.certificatePin] = settings.certificatePin
        Keys.removeStreams(p)
        settings.cameraStreams.forEach { (camera, stream) -> p[stringPreferencesKey(Keys.STREAM_PREFIX + camera)] = stream }
        p[Keys.gridColumns] = settings.gridColumns
        p[Keys.markReviewed] = settings.markReviewedOnOpen
        p[Keys.trackReviews] = settings.trackReviews
        p[Keys.reviewSeverity] = settings.reviewSeverity.name
        p[Keys.theme] = settings.theme
        p[Keys.lastAlertCheckMs] = settings.lastAlertCheckMs
        p[Keys.alertExpiryNotified] = !token && settings.alertExpiryNotified
        p[Keys.alertLoginRequired] = !token && settings.alertLoginRequired
        p.writeAlerts(settings.cameraAlerts)
        p[Keys.trustedNetworks] = settings.trustedNetworks
        p[Keys.noLoginConfirmed] = settings.noLoginConfirmed
        p[Keys.appLock] = settings.appLock
        p[Keys.signedOut] = settings.signedOut
    }

    /** The imported WireGuard tunnel, kept apart from the server's settings and through signing out; null when there is none. */
    val tunnel: Flow<TunnelSettings?> = preferences.map { p ->
        // Unreadable (the key is gone) means it has to be imported again.
        p[Keys.tunnelConfig]?.let(tunnelCipher(p)::decrypt)?.takeIf { it.isNotEmpty() }?.let { config ->
            TunnelSettings(config, p[Keys.tunnelName].orEmpty(), p[Keys.tunnelEnabled] ?: true)
        }
    }.flowOn(io)

    internal val tunnelPreferences = TunnelPreferences(dataStore, preferences)
    internal val updates = UpdatePreferences(dataStore, preferences)

    /** Saves [tunnel] with its configuration, private key included, encrypted; null forgets it. */
    suspend fun saveTunnel(tunnel: TunnelSettings?): StorageState = try {
        dataStore.edit { p ->
            if (tunnel == null) {
                Keys.removeTunnel(p)
            } else {
                p[Keys.tunnelConfig] = tunnelCipher(p).encrypt(tunnel.config)
                p[Keys.tunnelName] = tunnel.name
                p[Keys.tunnelEnabled] = tunnel.enabled
            }
        }
        StorageState.READY
    } catch (failure: StorageFailure) {
        failure.state
    } catch (_: IOException) {
        StorageState.TEMPORARY
    }

    /** Encrypts a token saved in plain text by an earlier version of the app. */
    suspend fun encryptLegacyToken(): StorageState = try {
        if (!generationFloor.first().blocksAll()) {
            dataStore.edit { p ->
                val stored = p[Keys.token]
                if (stored != null && !sessionCipher(p).isEncrypted(stored)) p[Keys.token] = sessionCipher(p).encrypt(stored)
            }
        }
        StorageState.READY
    } catch (failure: StorageFailure) {
        failure.state
    } catch (_: IOException) {
        StorageState.TEMPORARY
    }

    /** Forgets the token and marks the server signed out of, so no session resumes until signing in again. */
    suspend fun clearSession(
        reason: SignOutReason = SignOutReason.NONE,
        expected: ServerSettings? = null,
        stillCurrent: () -> Boolean = { true },
    ): Boolean = lifecycleWrites.withLock {
        if (!stillCurrent()) return@withLock false
        if (expected == null) {
            startup.frames.retire()
            blockSavedLogin()
        }
        var cleared = false
        dataStore.edit { p ->
            if (expected != null) {
                val stored = read(p)
                if (!expected.sameSession(stored)) return@edit
                if (reason == SignOutReason.SERVER_ENDED || reason == SignOutReason.EXPIRED) {
                    if (stored.storage != StorageState.READY) throw StorageFailure(stored.storage)
                    if (stored.token != expected.token) return@edit
                }
            }
            if (!stillCurrent()) return@edit
            if (expected != null) {
                startup.frames.retire()
                if (!stillCurrent()) return@edit
            }
            cleared = true
            Keys.removeStreams(p)
            p.writeAlerts(emptyMap())
            p[reasonKey] = reason.name
            p.remove(gridKey)
            p.remove(Keys.token)
            p[Keys.signedOut] = true
        }
        cleared
    }

    companion object {

        /** The app's settings file, with the token encrypted by a key in the Android Keystore. */
        fun create(
            context: Context,
            legacyVpnRunning: () -> Boolean = { false },
        ) = SettingsStore(context.dataStore, TokenCipher.androidKeystore(), context.loginMarker).also {
            it.routes = CleartextRoutes.android(context, legacyVpnRunning)
            it.startup.frames.directory = File(context.noBackupFilesDir, "startup-pictures")
        }
    }
}

internal suspend fun SettingsStore.updateSession(expected: ServerSettings, change: (ServerSettings) -> ServerSettings) =
    update { if (it.canResume && expected.sameSession(it)) change(it) else it }
