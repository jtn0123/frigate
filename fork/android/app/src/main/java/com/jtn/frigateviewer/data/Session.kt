package com.jtn.frigateviewer.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.OkHttpClient

/** A connected server: its settings and the client built from them. */
class Session private constructor(
    private val settingsState: MutableStateFlow<ServerSettings>,
    private val auth: AuthToken,
    val client: OkHttpClient,
    internal val cleartext: CleartextAccess?,
    val api: FrigateApi = FrigateApi(client, settingsState.value.baseUrl),
) {
    val settingsFlow: StateFlow<ServerSettings> = settingsState.asStateFlow()
    val settings: ServerSettings get() = settingsState.value

    private constructor(
        settings: ServerSettings,
        auth: AuthToken,
        access: CleartextAccess?,
        connectionPool: ConnectionPool? = null,
    ) : this(
        MutableStateFlow(settings),
        auth,
        // With no saved pin a self-signed server is not trusted; signing in again shows its certificate.
        buildSessionClient(auth, if (settings.selfSignedCert) CertificatePin(settings.certificatePin) else null, access, connectionPool),
        access,
    )

    /** [onTokenRenewed] receives each token Frigate issues in place of an expiring one. */
    constructor(
        settings: ServerSettings,
        onTokenRenewed: (String) -> Unit = {},
    ) : this(
        settings,
        AuthToken(settings.baseUrl, settings.tokenCookie, settings.token, onTokenRenewed),
        settings.cleartextAccess(CleartextRoutes.unavailable),
    )

    internal constructor(
        settings: ServerSettings,
        access: CleartextAccess?,
        connectionPool: ConnectionPool? = null,
        renewed: (String) -> Unit = {},
    ) : this(settings, AuthToken(settings.baseUrl, settings.tokenCookie, settings.token, renewed), access, connectionPool)

    internal fun isolated(token: String = this.token) = Session(settings.copy(token = token), access = cleartext)

    fun withInterceptor(interceptor: Interceptor) =
        Session(settingsState, auth, client.newBuilder().addInterceptor(interceptor).build(), cleartext)

    fun acceptRenewal(original: String, replacement: String) = auth.renewIfCurrent(original, replacement)

    internal fun canReuseClient(next: ServerSettings): Boolean =
        settings.tokenCookie == next.tokenCookie && settings.selfSignedCert == next.selfSignedCert &&
            (!next.selfSignedCert || settings.certificatePin == next.certificatePin) &&
            (cleartext != null) == (!api.base.isHttps && next.token.isNotEmpty())

    internal fun applySettings(next: ServerSettings) {
        require(settings.sameSession(next))
        cleartext?.trusted = next.trustedNetworks
        settingsState.value = next
    }

    /** The token currently sent, which renewals replace. */
    val token: String get() = auth.current

    /** Sends [token] from now on: one the widget renewed and saved while this session ran. */
    fun adoptToken(token: String) = auth.adopt(token)

    companion object {
        /**
         * A session that hands each renewed token to [update] for saving, so
         * the next launch does not start with an expired one. Renewals arrive
         * on OkHttp's threads.
         */
        fun saving(
            settings: ServerSettings,
            routes: CleartextRoutes = CleartextRoutes.unavailable,
            update: (change: (ServerSettings) -> ServerSettings) -> Unit,
        ) = Session(
            settings,
            access = settings.cleartextAccess(routes),
            renewed = { token -> update { if (settings.sameSession(it)) it.copy(token = token) else it } },
        )
    }
}

/** Main-thread writer for one foreground session. Failed writes keep the newest renewal until another success or resume. */
internal class RenewalWriter(
    private val scope: CoroutineScope,
    private val store: SettingsStore,
    private val settings: ServerSettings,
    private val report: (StorageState) -> Unit,
) {
    private var persisted = settings.token
    private var target: String? = null
    private var write: Job? = null

    @Volatile var pending = false
        private set

    fun renewed(token: String) {
        if (settings.generation < 0) return
        target = token
        pending = true
        retry()
    }

    /** Ignore notifications of our own writes, including the old value while a write is pending. */
    fun observed(token: String): Boolean {
        if (token == persisted || token == target || token == writing) return false
        persisted = token
        target = null
        pending = false
        return true
    }

    private var writing: String? = null
    private var retryTimer: Job? = null
    private var retryRequested = false
    private var delayMs = INITIAL_SAVE_RETRY_MS
    private var lastResult: StorageState? = null

    fun retry(onForeground: Boolean = false) {
        if (!pending || write?.isActive == true) return
        if (onForeground) retryTimer?.cancel()
        if (retryTimer?.isActive == true) {
            retryRequested = true
            return
        }
        write = scope.launch {
            while (pending) {
                val next = checkNotNull(target)
                val before = persisted
                writing = next
                val result = store.update { saved ->
                    if (settings.sameSession(saved) && saved.token == before) saved.copy(token = next) else saved
                }
                if (result == StorageState.READY || result != lastResult) report(result)
                lastResult = result
                writing = null
                if (result != StorageState.READY) {
                    backOff()
                    break
                }
                delayMs = INITIAL_SAVE_RETRY_MS
                if (!pending) return@launch
                persisted = next
                if (target == next) {
                    target = null
                    pending = false
                }
            }
        }
    }

    private fun backOff() {
        retryRequested = false
        val wait = delayMs
        delayMs = (delayMs * 2).coerceAtMost(MAX_SAVE_RETRY_MS)
        retryTimer = scope.launch {
            delay(wait)
            retryTimer = null
            if (retryRequested) retry()
        }
    }
}

private const val INITIAL_SAVE_RETRY_MS = 2_000L
private const val MAX_SAVE_RETRY_MS = 60_000L
