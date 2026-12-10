package com.jtn.frigateviewer.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.AuthResource
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.ProtectedRequests
import com.jtn.frigateviewer.data.RenewalWriter
import com.jtn.frigateviewer.data.ServerConfig
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.SettingsStore
import com.jtn.frigateviewer.data.SignIn
import com.jtn.frigateviewer.data.SignOutReason
import com.jtn.frigateviewer.data.StartupGrid
import com.jtn.frigateviewer.data.StorageState
import com.jtn.frigateviewer.data.cleartextAccess
import com.jtn.frigateviewer.data.updateSession
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.RouteDecision
import com.jtn.frigateviewer.tunnel.TunnelLog
import com.jtn.frigateviewer.tunnel.TunnelStatus
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * A self-signed certificate waiting for the user to trust it before the
 * password is sent. Not a data class, so the password never appears in
 * `toString()` and so in a log or crash report.
 */
class PendingCertificate(
    val fingerprint: String,
    /** A different certificate was trusted for this server before. */
    val changed: Boolean,
    internal val url: String,
    internal val user: String,
    internal val password: String,
) {
    override fun toString() = "PendingCertificate(fingerprint=$fingerprint, changed=$changed, url=$url)"
}

/**
 * A sign-in over plain HTTP to a private or shared address, waiting for the user to agree before the password is sent.
 * Not a data class, so the password never appears in `toString()`.
 */
class PendingHttpLogin(
    val host: String,
    internal val url: String,
    internal val user: String,
    internal val password: String,
    internal val networkKey: String,
    internal val kind: com.jtn.frigateviewer.data.NetworkKind,
) {
    override fun toString() = "PendingHttpLogin(host=$host, url=$url)"
}

internal const val AUTH_HISTORY_ENTRIES = 40

internal class LoginConfig(private val config: ServerConfig, private val route: RouteDecision) {
    fun onRoute(current: RouteDecision) = config.takeIf { current == route && current.status is TunnelStatus.ServerRoute }
}

/** Details of a newly started session passed to [SessionCallbacks.onSessionStarted]. */
internal class StartedSession(
    val session: Session,
    val settings: ServerSettings,
    val verified: LoginConfig?,
    val cached: StartupGrid?,
    val scope: CoroutineScope,
    val foreground: Boolean,
)

/** Hooks a [SessionController] uses to coordinate session lifecycle transitions with the viewer. */
internal interface SessionCallbacks {
    fun onSessionClientChanged()
    fun onAppLockChanged(settings: ServerSettings, scope: CoroutineScope)
    fun onSessionStarted(started: StartedSession)
    suspend fun onSessionEnded()
    fun onNewVisit()
    fun onForegroundEnter(wasActive: Boolean)
    fun onForegroundExit()
    fun onForegroundChanged(active: Boolean, hasSession: Boolean, scope: CoroutineScope)
    fun onRetryVerified()
    fun onVerificationValid()
}

/**
 * Owns the session lifecycle: restore, foreground and backoff retry, login and trust prompts,
 * sign-out persistence, verification, session startup, and auth callbacks.
 */
internal class SessionController(
    private val scope: CoroutineScope,
    private val store: SettingsStore,
    signIn: SignIn = SignIn(store.routes),
    private val remoteAccess: RemoteAccess? = null,
    trustedRoute: (Session, String) -> Boolean = Session::trustedRoute,
    isMainThread: () -> Boolean = ::isAndroidMainThread,
    /** Sign-in checks for Settings; the app's own also goes to logcat in debug builds. */
    val authHistory: TunnelLog = TunnelLog(capacity = AUTH_HISTORY_ENTRIES),
    internal val isLocked: () -> Boolean = { false },
    private val callbacks: SessionCallbacks,
) {
    /** False until settings load, so the login screen does not flash on start. */
    var loaded by mutableStateOf(false)
        private set

    private val viewerSettings = ViewerSettings(scope, callbacks::onSessionClientChanged)
    private var currentSession by viewerSettings::session
    val session get() = currentSession
    val savedSettings get() = viewerSettings.saved

    /**
     * The signed-in session's work. It is cancelled when the session ends, so
     * a request still running from it cannot sign out or change the next one.
     */
    private var sessionJob = SupervisorJob(scope.coroutineContext.job)

    /** Runs work in the current session's [sessionJob], read again at each launch. */
    val sessionScope = sessionCoroutineScope(scope) { sessionJob }

    private var renewal: RenewalWriter? = null
    private var protectedRequests: ProtectedRequests? = null
    private var retriedPlayback = false
    private var storageFailures by mutableStateOf(0)
    private var foreground = false
    private var wasForeground = false

    val isForeground get() = foreground
    val canReplaceKey get() = storageFailures >= STORAGE_RECOVERY_ATTEMPTS
    val unsavedSession get() = session != null && savedSettings.generation == UNSAVED_GENERATION

    var refusedResource by mutableStateOf<AuthResource?>(null)
    var settingsSaveFailed by mutableStateOf(false)

    val checks = SessionVerifier(
        sessionScope,
        remoteAccess,
        { session },
        trustedRoute,
        authHistory::add,
        ::verificationFinished,
        { renewal?.retry() },
        isMainThread,
    )
    var authState: AuthState
        get() = checks.authState
        private set(value) {
            checks.authState = value
        }

    private val retries: RetryBackoff = RetryBackoff(scope, { foreground }) {
        if (signOut.clearOutstanding) signOut.clearExplicitly()
        if (signOut.hasPendingEnd || authState == AuthState.RECONNECT) retryAuth("BACKOFF")
    }

    val signOut: SessionSignOut = SessionSignOut(
        scope,
        store,
        object : SessionSignOut.Host {
            override fun route() = checks.route()
            override fun session() = this@SessionController.session
            override fun cancelSession() = sessionJob.cancel()
            override fun setAuthState(state: AuthState) {
                authState = state
            }
            override fun authEvent(code: String) = authHistory.add(code)
            override fun scheduleRetry() = retries.schedule()
            override suspend fun showLogin(reason: SignOutReason) {
                authHistory.add("SIGNED_OUT_${reason.name}")
                authState = AuthState.READY
                form.loginError = reason.message
                viewerSettings.disconnected = savedSettings.copy(token = "", signedOut = true, reason = reason)
                currentSession = null
                callbacks.onSessionEnded()
            }
            override fun reloadAfterRenewal() {
                // A widget renewed between the profile reply and the DataStore transaction.
                currentSession = null
                loaded = false
                authState = AuthState.STORAGE_RETRY
                retryAuth()
            }
        },
    )

    val form: ViewerLogin = ViewerLogin(scope, signIn, { savedSettings }, checks::route, remoteAccess) { result, route ->
        startSession(signOut.saveLogin(result.settings, savedSettings), LoginConfig(result.config, route))
    }
    val loginError get() = form.loginError
    val loggingIn get() = form.loggingIn
    val pendingCertificate get() = form.pendingCertificate
    val pendingHttpLogin get() = form.pendingHttpLogin

    val networkConsent = NetworkConsent(sessionScope, { session }, checks::route, store.routes)

    private val reader = SavedSessionReader(scope, store) { settings ->
        if (!loaded) {
            restoreStored(settings)
        } else {
            val current = session
            if (current == null) {
                viewerSettings.disconnected = settings
            } else if (settings.canResume && current.settings.sameSession(settings)) {
                if (!current.canReuseClient(settings)) {
                    startSession(settings)
                    return@SavedSessionReader
                }
                if (settings.token.isNotEmpty() && renewal?.observed(settings.token) == true) current.adoptToken(settings.token)
                val trustChanged = settings.trustedNetworks != current.settings.trustedNetworks
                viewerSettings.apply(current, settings) { callbacks.onAppLockChanged(settings, sessionScope) }
                if (trustChanged) {
                    networkConsent.refresh()
                    retryAuth()
                }
            }
        }
    }

    init {
        authHistory.add("COLD_START")
    }

    fun start() = reader.start()

    private suspend fun restoreStored(settings: ServerSettings) {
        viewerSettings.disconnected = settings
        authHistory.add("READ_${settings.storage.name}")
        if (!settings.canResume) store.startup.sweepUnavailable(store.settings)
        if (settings.storage != StorageState.READY) {
            storageFailures = if (settings.storage == StorageState.UNREADABLE) storageFailures + 1 else 0
            authState = AuthState.STORAGE_RETRY
            return
        }
        authState = AuthState.READY
        form.loginError = settings.reason.message
        if (settings.canResume) startSession(settings, cached = store.startup.restore(settings))
        loaded = true
    }

    fun foreground(active: Boolean) {
        val wasActive = foreground
        foreground = active
        if (active) {
            authHistory.add(if (wasForeground) "WARM_START" else "FIRST_FOREGROUND")
            wasForeground = true
            protectedRequests?.reset()
            callbacks.onNewVisit()
            retriedPlayback = false
            callbacks.onForegroundEnter(wasActive)
            renewal?.retry(onForeground = !wasActive)
            if (signOut.clearOutstanding) signOut.clearExplicitly()
            if (signOut.hasPendingEnd || authState == AuthState.STORAGE_RETRY || authState == AuthState.RECONNECT) retryAuth("FOREGROUND")
        } else {
            retries.cancel()
            callbacks.onForegroundExit()
        }
        callbacks.onForegroundChanged(active, session != null, sessionScope)
        checks.scheduleKeepAlive(foreground)
    }

    fun replaceSavedSession() {
        if (authState != AuthState.STORAGE_RETRY || !canReplaceKey) return
        authState = AuthState.VERIFYING
        reader.replaceKey { reason ->
            if (reason == null) {
                authHistory.add("KEY_RESET_FAILED")
                authState = AuthState.STORAGE_RETRY
            } else {
                loaded = true
                authState = AuthState.READY
                form.loginError = reason.message
            }
        }
    }

    fun retryAuth(trigger: String = "RETRY") {
        if (signOut.retryPendingEnd()) return
        if (authState == AuthState.STORAGE_RETRY) {
            authState = AuthState.VERIFYING
            reader.start()
        } else {
            retriedPlayback = false
            protectedRequests?.reset()
            callbacks.onNewVisit()
            if (trigger == "RETRY" && checks.route().status !is TunnelStatus.ServerRoute) remoteAccess?.check(reusePending = true)
            session?.let { current ->
                val verification = checks.start(current, AuthResource.API, trigger)
                sessionScope.launch {
                    if (verification.await()) callbacks.onRetryVerified()
                }
            }
        }
    }

    /** Verify the current credential before acting on a background refusal. */
    fun openExpiredAlert(generation: Long) {
        val current = session ?: return
        if (!isLocked() && current.settings.generation == generation && current.settings.alertLoginRequired) {
            retryAuth("ALERT")
        }
    }

    fun updateSettings(onFailure: () -> Unit = {}, change: (ServerSettings) -> ServerSettings) {
        val current = session ?: return
        if (unsavedSession) {
            val next = change(current.settings)
            viewerSettings.apply(current, next) { callbacks.onAppLockChanged(next, sessionScope) }
            networkConsent.refresh()
        } else {
            sessionScope.launch {
                if (store.updateSession(current.settings, change) != StorageState.READY) {
                    settingsSaveFailed = true
                    onFailure()
                }
            }
        }
    }

    /** The server stopped accepting this session; sign in again, showing [reason] if there is one. */
    fun sessionLost(reason: UiText?) {
        when (reason) {
            Failure.CertificateChanged.text -> signOut.endSession(SignOutReason.CERTIFICATE_CHANGED)
            Failure.CertificateUntrusted.text -> signOut.endSession(SignOutReason.CERTIFICATE_UNTRUSTED)
            else -> session?.let { checks.start(it, AuthResource.API) }
        }
    }

    fun sessionRefused(refused: Session) {
        if (session?.client !== refused.client || !sessionJob.isActive) return
        if (retriedPlayback && authState == AuthState.READY) {
            refusedResource = AuthResource.PLAYBACK
            return
        }
        retriedPlayback = true
        checks.start(refused, AuthResource.PLAYBACK, "4401")
    }

    private fun startSession(settings: ServerSettings, verified: LoginConfig? = null, cached: StartupGrid? = null) {
        sessionJob.cancel()
        sessionJob = SupervisorJob(scope.coroutineContext.job)
        // Bound to this session's job: a token renewed for an ended session is not saved over the next one's.
        val ownScope = CoroutineScope(scope.coroutineContext + sessionJob)
        val writer = RenewalWriter(ownScope, store, settings) { authHistory.add("RENEWAL_${it.name}") }
        renewal = writer
        networkConsent.reset()
        val access = settings.cleartextAccess(store.routes) { ownScope.launch { networkConsent.refresh() } }
        val original = Session(settings, access) { token -> ownScope.launch { if (session?.token == token) writer.renewed(token) } }
        authState = AuthState.READY
        retries.reset()
        refusedResource = null
        retriedPlayback = false
        callbacks.onNewVisit()
        val requests = checks.requests(original, ownScope, writer) { refusedResource = it }
        protectedRequests = requests
        val started = original.withInterceptor(requests)
        currentSession = started
        networkConsent.refresh()
        checks.newSession(foreground)
        authHistory.add("SIGNED_IN")
        callbacks.onSessionStarted(StartedSession(started, settings, verified, cached, ownScope, foreground))
    }

    private fun verificationFinished(result: ProbeResult, path: RouteDecision?, token: String) {
        when (result) {
            ProbeResult.VALID -> {
                authState = AuthState.READY
                retries.reset()
                renewal?.retry()
                callbacks.onVerificationValid()
            }
            ProbeResult.CERT_CHANGED -> signOut.endSession(SignOutReason.CERTIFICATE_CHANGED)
            ProbeResult.CERT_UNTRUSTED -> signOut.endSession(SignOutReason.CERTIFICATE_UNTRUSTED)
            ProbeResult.UNTRUSTED_REFUSAL -> authState = AuthState.REFUSED
            ProbeResult.REFUSED -> {
                remoteAccess?.observations?.sessionRefused()
                signOut.endSession(expiryReason(token), path, token)
            }
            else -> {
                authState = AuthState.RECONNECT
                retries.schedule()
            }
        }
        if (!signOut.hasPendingEnd) authHistory.add("TRANSITION_${authState.name}")
    }
}

private class ViewerSettings(private val scope: CoroutineScope, private val onSessionChange: () -> Unit) {
    private var current by mutableStateOf<Session?>(null)
    var session: Session?
        get() = current
        set(value) {
            val previous = current
            if (value != null) active = value.settings
            current = value
            if (previous?.client !== value?.client) onSessionChange()
            // Evict idle connections in the shared pool on sign-out so dead sockets do not linger.
            if (previous != null && value == null) scope.launch(Dispatchers.IO) { previous.client.connectionPool.evictAll() }
        }
    var disconnected by mutableStateOf(ServerSettings())
    private var active by mutableStateOf(ServerSettings())
    val saved get() = if (current != null) active else disconnected

    fun apply(session: Session, next: ServerSettings, lockChanged: () -> Unit) {
        if (session.settings == next) return
        val changed = session.settings.appLock != next.appLock
        session.applySettings(next)
        if (current === session) active = next
        if (changed) lockChanged()
    }
}

private class RetryBackoff(
    private val scope: CoroutineScope,
    private val isForeground: () -> Boolean,
    private val onRetry: () -> Unit,
) {
    private var job: Job? = null
    private var delayMs = INITIAL_RETRY_MS

    fun reset() {
        delayMs = INITIAL_RETRY_MS
    }

    fun cancel() {
        job?.cancel()
    }

    fun schedule() {
        job?.cancel()
        if (!isForeground()) return
        val wait = delayMs
        delayMs = (delayMs * 2).coerceAtMost(MAX_RETRY_MS)
        job = scope.launch {
            delay(wait)
            onRetry()
        }
    }
}

private data class PendingEnd(val reason: SignOutReason, val expected: ServerSettings, val route: RouteDecision?)

/** Coordinates persisted sign-out and conditional session clear against concurrent saves and retries. */
internal class SessionSignOut(
    private val scope: CoroutineScope,
    private val store: SettingsStore,
    private val host: Host,
) {
    interface Host {
        fun route(): RouteDecision
        fun session(): Session?
        fun cancelSession()
        fun setAuthState(state: AuthState)
        fun authEvent(code: String)
        fun scheduleRetry()
        suspend fun showLogin(reason: SignOutReason)
        fun reloadAfterRenewal()
    }

    private var endWrite: Job? = null
    var clearOutstanding = false
        private set
    private var pendingEnd: PendingEnd? = null
    val hasPendingEnd: Boolean get() = pendingEnd != null

    suspend fun saveLogin(settings: ServerSettings, savedSettings: ServerSettings): ServerSettings {
        // No delayed unconditional clear may join the DataStore queue behind this new login.
        val stillNeedsClear = clearOutstanding
        clearOutstanding = false
        endWrite?.cancelAndJoin()
        return try {
            store.save(settings)
        } catch (_: IOException) {
            host.authEvent("SAVE_FAILED")
            clearOutstanding = stillNeedsClear
            if (clearOutstanding) host.scheduleRetry()
            settings.copy(
                generation = UNSAVED_GENERATION,
                gridColumns = settings.columnsForLogin(savedSettings),
                reason = SignOutReason.NONE,
                storage = StorageState.READY,
            )
        }
    }

    fun leaveReconnectingSession() {
        endWrite?.cancel()
        pendingEnd = null
        host.cancelSession()
        clearOutstanding = true
        host.setAuthState(AuthState.VERIFYING)
        clearExplicitly(leave = true)
    }

    fun clearExplicitly(leave: Boolean = false) {
        if (!leave && endWrite?.isActive == true) return
        endWrite = scope.launch {
            try {
                store.clearSession()
                clearOutstanding = false
            } catch (_: IOException) {
                host.authEvent("CLEAR_RETRY")
                host.scheduleRetry()
            }
            if (leave) host.showLogin(SignOutReason.NONE)
        }
    }

    fun logout() {
        host.session()?.let { current ->
            val logoutSession = current.isolated()
            scope.launch {
                try {
                    logoutSession.api.logout()
                } catch (_: IOException) {
                    // Unreachable: the token still expires on its own.
                }
            }
        }
        leaveReconnectingSession()
    }

    fun endSession(
        reason: SignOutReason = SignOutReason.NONE,
        checkedRoute: RouteDecision? = null,
        checkedToken: String? = null,
    ) {
        if (pendingEnd != null) return
        val current = host.session() ?: return
        finishEnd(PendingEnd(reason, current.settings.copy(token = checkedToken ?: current.token), checkedRoute))
    }

    fun retryPendingEnd(): Boolean {
        val ending = pendingEnd ?: return false
        finishEnd(ending)
        return true
    }

    private fun finishEnd(ending: PendingEnd) {
        if (pendingEnd === ending && endWrite?.isActive == true) return
        val (reason, expected, checkedRoute) = ending
        pendingEnd = ending
        host.setAuthState(AuthState.VERIFYING)
        host.cancelSession()
        endWrite = scope.launch {
            val cleared = try {
                expected.generation == UNSAVED_GENERATION || store.clearSession(reason, expected) {
                    val sameRouteAndToken = checkedRoute == null ||
                        (host.route() == checkedRoute && host.session()?.token == expected.token)
                    pendingEnd === ending && sameRouteAndToken
                }
            } catch (_: IOException) {
                host.setAuthState(AuthState.RECONNECT)
                host.scheduleRetry()
                host.authEvent("CLEAR_RETRY")
                return@launch
            }
            pendingEnd = null
            if (!cleared) {
                host.reloadAfterRenewal()
                return@launch
            }
            host.showLogin(reason)
        }
    }
}

internal fun SessionController.trustNetwork(key: String) = networkConsent.confirm(key) {
    if (!isLocked()) updateSettings(onFailure = { networkConsent.failed(key) }) { it.copy(trustedNetworks = it.trustedNetworks + key) }
}

private const val STORAGE_RECOVERY_ATTEMPTS = 3
private const val INITIAL_RETRY_MS = 1000L
private const val MAX_RETRY_MS = 30_000L
private const val UNSAVED_GENERATION = -1L

private val SignOutReason.message: UiText?
    get() = when (this) {
        SignOutReason.SERVER_ENDED -> uiText(R.string.auth_server_ended)
        SignOutReason.EXPIRED -> uiText(R.string.failure_session_expired)
        SignOutReason.TUNNEL_REIMPORT -> uiText(R.string.auth_tunnel_reimport)
        SignOutReason.UNREADABLE -> uiText(R.string.auth_unreadable)
        SignOutReason.CERTIFICATE_CHANGED -> Failure.CertificateChanged.text
        SignOutReason.CERTIFICATE_UNTRUSTED -> Failure.CertificateUntrusted.text
        SignOutReason.NONE -> null
    }
