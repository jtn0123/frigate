package com.jtn.frigateviewer.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.AuthException
import com.jtn.frigateviewer.data.InsecureLoginException
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.SignIn
import com.jtn.frigateviewer.data.SignInResult
import com.jtn.frigateviewer.tunnel.RouteDecision
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal class ViewerLogin(
    private val scope: CoroutineScope,
    private val signIn: SignIn,
    private val settings: () -> ServerSettings,
    private val route: () -> RouteDecision,
    private val connected: suspend (SignInResult.SignedIn, RouteDecision) -> Unit,
) {
    var loginError by mutableStateOf<UiText?>(null)
    var loggingIn by mutableStateOf(false)
        private set

    fun clearLoginError() {
        loginError = null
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
        httpConsent: Boolean = false,
        consentKey: String? = null,
    ) {
        if (loggingIn) return
        loggingIn = true
        loginError = null
        scope.launch {
            try {
                val loginRoute = route()
                val result = signIn.signIn(settings(), url, user, password, selfSignedCert, trustedFingerprint, httpConsent, consentKey)
                when (result) {
                    is SignInResult.NeedsTrust ->
                        pendingCertificate = PendingCertificate(result.fingerprint, result.changed, url, user, password)
                    is SignInResult.NeedsHttpConsent ->
                        pendingHttpLogin =
                            PendingHttpLogin(result.host, url, user, password, result.networkKey)
                    is SignInResult.SignedIn -> connected(result, loginRoute)
                }
            } catch (_: AuthException) {
                loginError = if (user.isBlank()) {
                    uiText(R.string.login_needs_user)
                } else {
                    uiText(R.string.login_wrong_password)
                }
            } catch (e: InsecureLoginException) {
                loginError = uiText(R.string.login_insecure_http, e.host)
            } catch (e: IOException) {
                loginError = describeError(e)
            } catch (e: IllegalArgumentException) {
                // An address that cannot be parsed, or a reply that is not Frigate's.
                loginError = describeError(e)
            } finally {
                loggingIn = false
            }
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
            httpConsent = true,
            consentKey = pending.networkKey.orEmpty(),
        )
    }

    fun rejectHttpLogin() {
        pendingHttpLogin = null
    }
}
