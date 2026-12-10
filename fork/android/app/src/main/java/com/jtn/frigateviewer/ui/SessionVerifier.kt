package com.jtn.frigateviewer.ui

import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jtn.frigateviewer.data.AuthResource
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.Profile
import com.jtn.frigateviewer.data.ProtectedRequests
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.RenewalWriter
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.SignOutReason
import com.jtn.frigateviewer.data.freshProfile
import com.jtn.frigateviewer.data.remote
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.RouteDecision
import com.jtn.frigateviewer.tunnel.TunnelStatus
import java.util.Base64
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

enum class AuthState {
    READY,
    CHECKING,
    VERIFYING,
    RECONNECT,
    REFUSED,
    STORAGE_RETRY,
    ;

    val allowsViewer: Boolean get() = this == READY || this == CHECKING
}

internal enum class ProbeResult {
    VALID,
    REFUSED,
    UNTRUSTED_REFUSAL,
    ANONYMOUS,
    UNREACHED,
    STALE,
    WRONG_ACCOUNT,
    CERT_CHANGED,
    CERT_UNTRUSTED,
}

/** One foreground challenge at a time. Each decision belongs to the same credential and settled route as its profile request. */
internal class SessionVerifier(
    private val scope: CoroutineScope,
    private val access: RemoteAccess?,
    private val session: () -> Session?,
    private val trustedRoute: (Session, String) -> Boolean = Session::trustedRoute,
    private val authEvent: (String) -> Unit,
    private val onFinished: (ProbeResult, RouteDecision?, String) -> Unit,
    private val onRenewalRetry: () -> Unit,
    private val isMainThread: () -> Boolean = ::isAndroidMainThread,
) {
    private val transportState = MutableStateFlow(AuthState.READY)
    private var visibleState by mutableStateOf(AuthState.READY)
    var authState: AuthState
        get() = visibleState

        @Synchronized set(value) {
            transportState.value = value
            visibleState = value
        }
    private val decisions = access?.routeDecision ?: DIRECT_ROUTE

    fun route() = decisions.value

    suspend fun verifyFeedClosure(): Boolean = session()?.let { start(it, AuthResource.FEED, "4401").await() } == true

    @Volatile private var verifier: Deferred<Boolean>? = null
    private var keepAliveJob: Job? = null
    private var keepAliveMs = MAX_KEEP_ALIVE_MS
    private var lastKeepAlive = TimeSource.Monotonic.markNow()

    fun refreshWindow(seconds: Int?, foreground: Boolean) {
        val interval = keepAliveInterval(seconds)
        if (interval != keepAliveMs) {
            keepAliveMs = interval
            scheduleKeepAlive(foreground)
        }
    }

    @Synchronized
    fun newSession(foreground: Boolean) {
        verifier = null
        keepAliveMs = MAX_KEEP_ALIVE_MS
        lastKeepAlive = TimeSource.Monotonic.markNow()
        scheduleKeepAlive(foreground)
    }

    fun scheduleKeepAlive(foreground: Boolean) {
        keepAliveJob?.cancel()
        val current = session() ?: return
        if (!foreground || current.token.isEmpty()) return
        keepAliveJob = scope.launch {
            while (true) {
                delay((keepAliveMs - lastKeepAlive.elapsedNow().inWholeMilliseconds).coerceAtLeast(0))
                lastKeepAlive = TimeSource.Monotonic.markNow()
                if (authState == AuthState.READY && route().status is TunnelStatus.ServerRoute) {
                    val result = probe(current)
                    when (result) {
                        ProbeResult.REFUSED, ProbeResult.UNTRUSTED_REFUSAL -> start(current, AuthResource.API)
                        ProbeResult.CERT_CHANGED, ProbeResult.CERT_UNTRUSTED -> onFinished(result, null, current.token)
                        ProbeResult.WRONG_ACCOUNT, ProbeResult.ANONYMOUS -> authEvent("KEEP_ALIVE_${result.name}")
                        ProbeResult.VALID -> onRenewalRetry()
                        else -> Unit
                    }
                }
            }
        }
    }

    fun requests(original: Session, ownScope: CoroutineScope, writer: RenewalWriter, onRefusal: (AuthResource) -> Unit): ProtectedRequests {
        val owner = ownScope.coroutineContext.job
        return ProtectedRequests(
            permitted = { owner.isActive && transportState.value.allowsViewer },
            verify = { category, cancelled ->
                val state = transportState.value
                owner.isActive && (state.allowsViewer || state == AuthState.VERIFYING) &&
                    start(original, category, ownerScope = ownScope).transportResult(cancelled, isMainThread)
            },
            refused = { category -> ownScope.launch { onRefusal(category) } },
            settledGeneration = { route().takeIf { it.isSettled }?.settledGeneration },
            unreadyGeneration = { route().unconfirmedOrigin },
            successful = { generation ->
                if (generation != null || writer.pending) {
                    ownScope.launch {
                        if (generation != null) access?.authenticated(generation, original.settings)
                        writer.retry()
                    }
                }
            },
        )
    }

    @Synchronized
    fun start(
        current: Session,
        category: AuthResource,
        status: String = "401",
        ownerScope: CoroutineScope = CoroutineScope(scope.coroutineContext),
    ): Deferred<Boolean> {
        if (!ownerScope.coroutineContext.job.isActive) return CompletableDeferred(false)
        verifier?.takeIf { it.isActive }?.let { return it }
        authEvent("${category.name} $status ${route().state}")
        authState = if (authState.allowsViewer) AuthState.CHECKING else AuthState.VERIFYING
        return ownerScope.async(Dispatchers.Default, start = CoroutineStart.LAZY) {
            val challenge = coroutineContext.job
            val gate = ownerScope.launch {
                delay(QUIET_VERIFY_MS)
                showVerification(challenge)
            }
            try {
                var result: ProbeResult
                var attempts = 0
                var settled: RouteDecision?
                var token: String
                do {
                    settled = withTimeoutOrNull(ROUTE_WAIT_MS) { decisions.first { it.isSettled && it.status != TunnelStatus.Inactive } }
                    token = current.token
                    result = if (settled == null) ProbeResult.UNREACHED else probe(current, settled, token)
                    authEvent("PROFILE_${result.name} ${route().state}")
                    attempts++
                } while (result == ProbeResult.STALE && attempts < MAX_PROBE_ATTEMPTS)
                if (!publishResult(challenge, result)) return@async false
                ownerScope.launch {
                    if (verifier !== challenge) return@launch
                    // A late UI delivery cannot apply a refusal from a different route or credential.
                    val stale = result == ProbeResult.REFUSED && (route() != settled || current.token != token)
                    onFinished(if (stale) ProbeResult.STALE else result, settled, token)
                }
                result == ProbeResult.VALID
            } finally {
                gate.cancel()
            }
        }.also {
            verifier = it
            it.start()
        }
    }

    @Synchronized
    private fun showVerification(challenge: Job) {
        if (verifier === challenge && transportState.value == AuthState.CHECKING) authState = AuthState.VERIFYING
    }

    @Synchronized
    private fun publishResult(challenge: Job, result: ProbeResult): Boolean {
        if (challenge !== verifier || !challenge.isActive) return false
        // Transport retries can run before Main delivers the rest of the transition.
        if (result == ProbeResult.VALID) transportState.value = AuthState.READY
        return true
    }

    suspend fun probe(
        current: Session,
        path: RouteDecision = route(),
        token: String = current.token,
    ): ProbeResult {
        val isolated = current.isolated(token)
        val response = remote { isolated.freshProfile() }
        authEvent("PROFILE ${response.httpStatus()} ${path.state}")
        val sameLogin = session()?.settings?.let(current.settings::sameSession) == true
        if (!sameLogin || current.token != token || route() != path) {
            return ProbeResult.STALE
        }
        return when (response) {
            is Remote.Ready -> {
                if (current.settings.username.isEmpty() || response.value.username == current.settings.username) {
                    if (token.isNotEmpty()) path.unconfirmedOrigin?.let { access?.authenticated(it, current.settings) }
                    current.acceptRenewal(token, isolated.token)
                    ProbeResult.VALID
                } else if (response.value.username == "anonymous") {
                    ProbeResult.ANONYMOUS
                } else {
                    ProbeResult.WRONG_ACCOUNT
                }
            }
            is Remote.Failed -> if (path.status is TunnelStatus.ServerRoute) {
                response.failure.probeResult(trustedRoute(current, path.state) || expiryReason(token) == SignOutReason.EXPIRED)
            } else {
                // A failed route can end the wait, but cannot establish a refusal by the configured server.
                ProbeResult.UNREACHED
            }
            Remote.Loading -> ProbeResult.UNREACHED
        }
    }
}

private val DIRECT_ROUTE = MutableStateFlow(RouteDecision(0, TunnelStatus.NotSetUp, false))
private val RouteDecision.state get() = status?.routeName() ?: "SETTLING"

private const val QUIET_VERIFY_MS = 2000L
private const val MAX_PROBE_ATTEMPTS = 2
private const val ROUTE_WAIT_MS = 18_000L
private const val CANCEL_POLL_MS = 250L
private const val MAX_KEEP_ALIVE_MS = 600_000L

internal fun keepAliveInterval(refreshSeconds: Int?): Long =
    refreshSeconds?.takeIf { it > 0 }?.let { minOf(MAX_KEEP_ALIVE_MS, it * 500L) } ?: MAX_KEEP_ALIVE_MS

internal fun Session.trustedRoute(route: String): Boolean =
    api.base.isHttps || api.base.host in setOf("localhost", "127.0.0.1", "::1") ||
        route == "TUNNEL"

// Only consult the credential lifetime after a settled profile refusal.
internal fun expiryReason(token: String): SignOutReason {
    val exp = runCatching {
        val payload = Base64.getUrlDecoder().decode(token.split('.')[1]).decodeToString()
        Json.parseToJsonElement(payload).jsonObject["exp"]?.jsonPrimitive?.longOrNull
    }.getOrNull()
    return if (exp != null && exp <= System.currentTimeMillis() / 1000) SignOutReason.EXPIRED else SignOutReason.SERVER_ENDED
}

private fun Failure.probeResult(trusted: Boolean): ProbeResult = when (this) {
    Failure.SessionExpired -> if (trusted) ProbeResult.REFUSED else ProbeResult.UNTRUSTED_REFUSAL
    Failure.CertificateChanged -> ProbeResult.CERT_CHANGED
    Failure.CertificateUntrusted -> ProbeResult.CERT_UNTRUSTED
    else -> ProbeResult.UNREACHED
}

internal fun isAndroidMainThread(): Boolean = Looper.getMainLooper().isCurrentThread

// Only a refused request waits for the session's shared verification. New calls during
// a prolonged verification fail immediately, leaving transport threads free for the probe.
// A cancelled call stops waiting, so a closed screen does not hold a transport thread.
internal fun Deferred<Boolean>.transportResult(
    cancelled: () -> Boolean,
    isMainThread: () -> Boolean = ::isAndroidMainThread,
): Boolean {
    if (isMainThread()) return false
    return try {
        runBlocking {
            withTimeoutOrNull(ROUTE_WAIT_MS) {
                while (!isCompleted && !cancelled()) withTimeoutOrNull(CANCEL_POLL_MS) { join() }
                isCompleted && await()
            }
        } == true
    } catch (_: CancellationException) {
        false
    }
}

private fun TunnelStatus.routeName() = when (this) {
    TunnelStatus.NotSetUp, TunnelStatus.Off -> "DIRECT"
    TunnelStatus.Home -> "HOME"
    TunnelStatus.OtherVpn -> "OTHER_VPN"
    TunnelStatus.Connected -> "TUNNEL"
    TunnelStatus.Checking, TunnelStatus.Connecting -> "SETTLING"
    TunnelStatus.NoNetwork -> "NO_NETWORK"
    else -> "UNAVAILABLE"
}

private fun Remote<Profile>.httpStatus(): String = when (this) {
    is Remote.Ready -> "200"
    is Remote.Failed -> when (val why = failure) {
        Failure.SessionExpired -> "401"
        Failure.Forbidden -> "403"
        is Failure.Http -> why.code.toString()
        else -> "NO_VALID_RESPONSE"
    }
    Remote.Loading -> "PENDING"
}
