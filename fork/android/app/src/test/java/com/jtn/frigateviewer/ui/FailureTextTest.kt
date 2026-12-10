package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.AppIOException
import com.jtn.frigateviewer.data.AppIssue
import com.jtn.frigateviewer.data.AuthException
import com.jtn.frigateviewer.data.AuthResource
import com.jtn.frigateviewer.data.CertificateUntrustedException
import com.jtn.frigateviewer.data.ExportIssue
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.HttpException
import com.jtn.frigateviewer.data.InvalidAddressException
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.RequestCancelled
import com.jtn.frigateviewer.data.ResourceRefused
import com.jtn.frigateviewer.data.SessionReconnecting
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** What the user is told about each typed failure. */
@RunWith(RobolectricTestRunner::class)
class FailureTextTest {
    @Test
    fun aReplyTheAppCannotReadDoesNotBlameTheAddress() {
        val text = describeLoginError(SerializationException("unexpected token")).english()
        assertNotEquals("Invalid server address", text)
        assertEquals(Failure.BadResponse.text.english(), text)
    }

    @Test
    fun onlyAnAddressThatCannotBeParsedIsInvalid() {
        assertEquals("Invalid server address", describeLoginError(InvalidAddressException()).english())
    }

    @Test
    fun eachFailureHasItsOwnText() {
        assertEquals("Session expired, please sign in again", Failure.SessionExpired.text.english())
        assertEquals("Server not found", Failure.ServerNotFound.text.english())
        assertEquals("Could not connect to the server", Failure.Offline.text.english())
        assertEquals("The server did not answer in time", Failure.Timeout.text.english())
        assertEquals("The data layer's own 403 text reads the same", FrigateApi.NOT_ALLOWED, Failure.Forbidden.text.english())
        assertEquals("The server reported HTTP error 500", Failure.Http(500, "/api/review").text.english())
        assertEquals("The server reported HTTP error 502", Failure.Http(502, null).text.english())
        assertEquals(
            "The server's certificate changed. Sign in again to check the new one before trusting it.",
            Failure.CertificateChanged.text.english(),
        )
        assertEquals(
            "The server's certificate is not trusted yet. Sign in again to check it before trusting it.",
            Failure.CertificateUntrusted.text.english(),
        )
        assertEquals("Could not verify the server's certificate", Failure.CertificateRejected.text.english())
        assertEquals(
            "Certificate not trusted. Turn on \"Self-signed certificate\" for Frigate's default port 8971.",
            describeLoginError(SSLPeerUnverifiedException("hostname")).english(),
        )
        assertEquals("Something went wrong", describeLoginError(java.io.IOException("Unexpected bytes at /api/example")).english())
    }

    @Test
    fun signInAndLocalStorageFailuresKeepTheirSpecificReasons() {
        val reasons = mapOf(
            AppIssue.MISSING_LOGIN_TOKEN to "Sign-in succeeded, but the server did not return a session token",
            AppIssue.MISSING_CERTIFICATE to "The server did not present a certificate",
            AppIssue.MEDIA_CREATE to "Could not create the file on this phone",
            AppIssue.MEDIA_WRITE to "Could not write the file on this phone. Check the available storage",
            AppIssue.MEDIA_PUBLISH to "Could not add the file to the gallery",
        )
        reasons.forEach { (issue, expected) -> assertEquals(expected, describeLoginError(AppIOException(issue)).english()) }
    }

    @Test
    fun exportFailuresKeepTheirKnownReasons() {
        assertEquals("The server did not start the export", Failure.Export(ExportIssue.NOT_STARTED).text.english())
        assertEquals("The server stopped making the clip", Failure.Export(ExportIssue.STOPPED).text.english())
        assertEquals(
            "The export took too long. Check Saved clips in Settings.",
            Failure.Export(ExportIssue.TIMED_OUT).text.english(),
        )
        assertEquals("Check Saved clips in Settings.", Failure.Export(ExportIssue.UNCONFIRMED).text.english())
    }

    @Test
    fun foregroundTransportFailuresUseStringResources() {
        assertEquals(uiText(com.jtn.frigateviewer.R.string.auth_request_cancelled), describeLoginError(RequestCancelled()))
        assertEquals(uiText(com.jtn.frigateviewer.R.string.auth_reconnecting), describeLoginError(SessionReconnecting()))
        for (resource in AuthResource.entries) {
            assertEquals(uiText(resource.message), describeLoginError(ResourceRefused(resource)))
        }
    }

    @Test
    fun aCertificateNeverTrustedSignsOutToShowIt() = runBlocking {
        val sessionLost = mutableListOf<UiText?>()
        val failure = SSLHandshakeException("handshake").apply { initCause(CertificateUntrustedException("AA")) }

        val result = loadRemote({ sessionLost += it }) { throw failure }

        assertEquals(listOf<UiText?>(Failure.CertificateUntrusted.text), sessionLost)
        assertEquals(Remote.Failed(Failure.CertificateUntrusted), result)
    }

    @Test
    fun anExpiredSessionSignsOutWithoutAReason() = runBlocking {
        val sessionLost = mutableListOf<UiText?>()
        loadRemote({ sessionLost += it }) { throw AuthException("401") }
        assertEquals(listOf<UiText?>(null), sessionLost)
    }

    @Test
    fun loginRateLimitShowsServerMessageOrTranslatedFallback() {
        val withMessage = HttpException(429, "HTTP 429 for /api/login", "/api/login", "Rate limit exceeded: 5 per 1 minute")
        assertEquals("Rate limit exceeded: 5 per 1 minute", describeLoginError(withMessage).english())

        val withoutMessage = HttpException(429, "HTTP 429 for /api/login", "/api/login", null)
        assertEquals(uiText(com.jtn.frigateviewer.R.string.login_rate_limited), describeLoginError(withoutMessage))
        assertEquals("Too many attempts. Wait a moment and try again.", describeLoginError(withoutMessage).english())
    }

    @Test
    fun aTimeoutKeepsTheSession() = runBlocking {
        val sessionLost = mutableListOf<UiText?>()
        val result = loadRemote({ sessionLost += it }) { throw java.net.SocketTimeoutException("slow") }
        assertEquals(emptyList<UiText?>(), sessionLost)
        assertEquals("The server did not answer in time", (result as Remote.Failed).text.english())
    }
}
