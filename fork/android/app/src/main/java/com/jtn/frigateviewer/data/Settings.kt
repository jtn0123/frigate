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
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

enum class SignOutReason { NONE, EXPIRED, SERVER_ENDED, UNREADABLE, CERTIFICATE_CHANGED, CERTIFICATE_UNTRUSTED }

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
) {
    val isConfigured: Boolean get() = baseUrl.isNotBlank()

    /**
     * A session can start from these settings without signing in: a server is
     * saved and not signed out of, with a token, or with no login at all (port 5000).
     */
    val canResume: Boolean get() = storage == StorageState.READY && isConfigured && !signedOut && (token.isNotEmpty() || username.isEmpty())

    fun sameSession(other: ServerSettings): Boolean =
        !other.signedOut && baseUrl == other.baseUrl && username == other.username && generation == other.generation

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

private val Context.dataStore by preferencesDataStore(name = "server", corruptionHandler = settingsCorruptionHandler())

/** Saved settings; the token is encrypted with [cipher], and read on [io], which tests replace to run on virtual time. */
class SettingsStore(
    private val dataStore: DataStore<Preferences>,
    private val cipher: TokenCipher,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val recoveryCipher: TokenCipher = TokenCipher.recoveredSession,
) {
    private object Keys {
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
        val theme = stringPreferencesKey("theme")
        val appLock = booleanPreferencesKey("app_lock")
        val tunnelConfig = stringPreferencesKey("tunnel_config")
        val tunnelName = stringPreferencesKey("tunnel_name")
        val tunnelEnabled = booleanPreferencesKey("tunnel_enabled")
        val signedOut = booleanPreferencesKey("signed_out")
    }

    /** The stored preferences; a file that cannot be read is taken as empty, as on first launch. */
    private val preferences: Flow<Preferences> = dataStore.data.catch { if (it is IOException) emit(emptyPreferences()) else throw it }

    val settings: Flow<ServerSettings> = dataStore.data.map(::read)
        .catch { if (it is IOException) emit(ServerSettings(storage = StorageState.TEMPORARY)) else throw it }
        .flowOn(io)

    private fun sessionCipher(p: Preferences) = if (p[Keys.recoveredKey] == true) recoveryCipher else cipher

    /** Switch only the JWT to a replacement key. The tunnel still uses its original alias. */
    suspend fun replaceSessionKey() {
        dataStore.edit { p ->
            p.remove(Keys.token)
            p[Keys.signedOut] = true
            p[Keys.recoveredKey] = true
            p[reasonKey] = SignOutReason.UNREADABLE.name
        }
        kotlinx.coroutines.withContext(io) { recoveryCipher.regenerate() }
    }

    suspend fun save(settings: ServerSettings): ServerSettings {
        val saved = dataStore.edit { p ->
            write(p, settings)
            p[Keys.generation] = (p[Keys.generation] ?: 0) + 1
            p.remove(reasonKey)
        }
        return settings.copy(generation = checkNotNull(saved[Keys.generation]), reason = SignOutReason.NONE, storage = StorageState.READY)
    }

    /**
     * Applies [change] to the settings as stored, in one transaction, so what
     * it leaves alone keeps its stored value: a preference saved by the app
     * does not put back a token the widget renewed meanwhile.
     */
    suspend fun update(change: (ServerSettings) -> ServerSettings): StorageState = try {
        dataStore.edit { p ->
            val stored = read(p)
            if (stored.storage != StorageState.READY) throw StorageFailure(stored.storage)
            val next = change(stored)
            if (next == stored) return@edit
            // Encrypting gives new bytes each time, so an unchanged token is not written again.
            write(p, next, token = next.token != stored.token)
        }
        StorageState.READY
    } catch (failure: StorageFailure) {
        failure.state
    } catch (_: IOException) {
        StorageState.TEMPORARY
    }

    private fun read(p: Preferences): ServerSettings {
        val metadata = ServerSettings(
            baseUrl = p[Keys.baseUrl].orEmpty(),
            username = p[Keys.username].orEmpty(),
            generation = p[Keys.generation] ?: 0,
            reason = SignOutReason.entries.firstOrNull { it.name == p[reasonKey] } ?: SignOutReason.NONE,
            tokenCookie = p[Keys.tokenCookie] ?: ServerSettings.DEFAULT_TOKEN_COOKIE,
            selfSignedCert = p[Keys.selfSigned] ?: false,
            certificatePin = p[Keys.certificatePin].orEmpty(),
            gridColumns = p[Keys.gridColumns] ?: 1,
            markReviewedOnOpen = p[Keys.markReviewed] ?: true,
            trackReviews = p[Keys.trackReviews] ?: true,
            theme = p[Keys.theme].orEmpty(),
            appLock = p[Keys.appLock] ?: false,
            signedOut = p[Keys.signedOut] ?: false,
        )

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
        p[Keys.gridColumns] = settings.gridColumns
        p[Keys.markReviewed] = settings.markReviewedOnOpen
        p[Keys.trackReviews] = settings.trackReviews
        p[Keys.theme] = settings.theme
        p[Keys.appLock] = settings.appLock
        p[Keys.signedOut] = settings.signedOut
    }

    /** The imported WireGuard tunnel, kept apart from the server's settings and through signing out; null when there is none. */
    val tunnel: Flow<TunnelSettings?> = preferences.map { p ->
        // Unreadable (the key is gone) means it has to be imported again.
        p[Keys.tunnelConfig]?.let(cipher::decrypt)?.takeIf { it.isNotEmpty() }?.let { config ->
            TunnelSettings(config, p[Keys.tunnelName].orEmpty(), p[Keys.tunnelEnabled] ?: true)
        }
    }.flowOn(io)

    /** Saves [tunnel] with its configuration, private key included, encrypted; null forgets it. */
    suspend fun saveTunnel(tunnel: TunnelSettings?): StorageState = try {
        dataStore.edit { p ->
            if (tunnel == null) {
                p.remove(Keys.tunnelConfig)
                p.remove(Keys.tunnelName)
                p.remove(Keys.tunnelEnabled)
            } else {
                p[Keys.tunnelConfig] = cipher.encrypt(tunnel.config)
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
        dataStore.edit { p ->
            val stored = p[Keys.token]
            if (stored != null && !sessionCipher(p).isEncrypted(stored)) p[Keys.token] = sessionCipher(p).encrypt(stored)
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
    ): Boolean {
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
            cleared = true
            p[reasonKey] = reason.name
            p.remove(Keys.token)
            p[Keys.signedOut] = true
        }
        return cleared
    }

    companion object {
        /** The app's settings file, with the token encrypted by a key in the Android Keystore. */
        fun create(
            context: Context,
        ) = SettingsStore(context.dataStore, TokenCipher.androidKeystore())
    }
}
