package com.jtn.frigateviewer.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.AuthException
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.InsecureLoginException
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.SignIn
import com.jtn.frigateviewer.data.SignInResult
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.RouteDecision
import com.jtn.frigateviewer.tunnel.TunnelStatus
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal class ViewerLogin(
    private val scope: CoroutineScope,
    private val signIn: SignIn,
    private val settings: () -> ServerSettings,
    private val route: () -> RouteDecision,
    private val remoteAccess: RemoteAccess? = null,
    private val connected: suspend (SignInResult.SignedIn, RouteDecision) -> Unit,
) {
    var loginError by mutableStateOf<UiText?>(null)
    var loggingIn by mutableStateOf(false)
        private set
    private var skipNextRouteCheck = false

    fun clearLoginError() {
        loginError = null
    }

    /** Replays sign-in right after a caller-driven route check (such as returning from WiFiman). */
    fun retryAfterRouteCheck(url: String, user: String, password: String, selfSignedCert: Boolean) {
        if (loggingIn) return
        skipNextRouteCheck = true
        login(url, user, password, selfSignedCert)
    }

    var pendingCertificate by mutableStateOf<PendingCertificate?>(null)
        private set

    var pendingHttpLogin by mutableStateOf<PendingHttpLogin?>(null)
        private set

    /**
     * Signs in. For a self-signed server the certificate is checked first: an
     * unknown or changed one is shown as [pendingCertificate], and nothing is
     * sent until the user trusts it with [trustCertificate]. Plain HTTP to a
     * private or shared address waits as [pendingHttpLogin] for [allowHttpLogin].
     */
    fun login(
        url: String,
        user: String,
        password: String,
        selfSignedCert: Boolean,
        trustedFingerprint: String? = null,
        consentKey: String? = null,
    ) {
        if (loggingIn) return
        val recheck = !skipNextRouteCheck
        skipNextRouteCheck = false
        loggingIn = true
        scope.launch {
            var externalRecheck: Job? = null
            try {
                externalRecheck = startRouteRecheck(recheck, url)
                val loginRoute = route()
                val result = signIn.signIn(settings(), url, user, password, selfSignedCert, trustedFingerprint, consentKey)
                val resolvedRoute = if (result is SignInResult.SignedIn) settleExternalRoute(externalRecheck, loginRoute) else loginRoute
                handleSignInResult(result, resolvedRoute, url, user, password)
            } catch (_: AuthException) {
                loginError = uiText(if (user.isBlank()) R.string.login_needs_user else R.string.login_wrong_password)
            } catch (e: InsecureLoginException) {
                loginError = uiText(R.string.login_insecure_http, e.host)
            } catch (e: IOException) {
                externalRecheck?.join()
                loginError = describeLoginError(e)
            } catch (e: IllegalArgumentException) {
                // An address that cannot be parsed, or a reply that is not Frigate's.
                loginError = describeLoginError(e)
            } finally {
                loggingIn = false
            }
        }
    }

    private suspend fun startRouteRecheck(recheck: Boolean, url: String): Job? {
        val remote = remoteAccess?.takeIf { recheck && sameServerAddress(url, settings().baseUrl) && it.unreachable }
            ?: return null
        // External VPN mode does not manage routing, so run its route probe alongside sign-in
        // instead of adding the probe wait before the login request.
        if (remote.externalVpn && !remote.manualStart) return remote.check(reusePending = true)
        remote.check(reusePending = true).join()
        return null
    }

    private suspend fun settleExternalRoute(externalRecheck: Job?, loginRoute: RouteDecision): RouteDecision {
        externalRecheck?.join()
        val cleared = if (remoteAccess?.externalVpn == true && remoteAccess.status == TunnelStatus.ExternalUnavailable) {
            remoteAccess.outage.observeReachable()
        } else {
            null
        }
        cleared?.join()
        return if (externalRecheck != null || cleared != null) route() else loginRoute
    }

    private suspend fun handleSignInResult(
        result: SignInResult,
        loginRoute: RouteDecision,
        url: String,
        user: String,
        password: String,
    ) {
        loginError = null
        when (result) {
            is SignInResult.NeedsTrust ->
                pendingCertificate = PendingCertificate(result.fingerprint, result.changed, url, user, password)
            is SignInResult.NeedsHttpConsent ->
                pendingHttpLogin = PendingHttpLogin(result.host, url, user, password, result.networkKey, result.kind)
            is SignInResult.SignedIn -> connected(result, loginRoute)
        }
    }

    /** Trusts the pending certificate and finishes signing in with it. */
    fun trustCertificate() {
        val pending = pendingCertificate ?: return
        pendingCertificate = null
        login(pending.url, pending.user, pending.password, selfSignedCert = true, trustedFingerprint = pending.fingerprint)
    }

    fun rejectCertificate() {
        pendingCertificate = null
    }

    /** Sends the pending password over plain HTTP, as the user agreed. */
    fun allowHttpLogin() {
        val pending = pendingHttpLogin ?: return
        pendingHttpLogin = null
        login(
            pending.url,
            pending.user,
            pending.password,
            selfSignedCert = false,
            consentKey = pending.networkKey,
        )
    }

    fun rejectHttpLogin() {
        pendingHttpLogin = null
    }
}

private fun sameServerAddress(typed: String, saved: String): Boolean {
    if (saved.isBlank() || typed.isBlank()) return false
    val typedNorm = FrigateApi.normalizeBaseUrl(typed)
    val savedNorm = FrigateApi.normalizeBaseUrl(saved)
    val typedHttp = typedNorm.toHttpUrlOrNull()
    val savedHttp = savedNorm.toHttpUrlOrNull()
    return if (typedHttp != null && savedHttp != null) typedHttp == savedHttp else typedNorm == savedNorm
}
