package com.jtn.frigateviewer.data

import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.ProtocolException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.junit4.MockWebServerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Request failures become typed [Failure]s. */
class ResultTest {
    @get:Rule val serverRule = MockWebServerRule()
    private val server: MockWebServer get() = serverRule.server

    private fun api() = FrigateApi(buildHttpClient(null, pin = null), server.url("/").toString())

    @Test
    fun eachKindOfFailureIsToldApart() {
        assertEquals(Failure.SessionExpired, failureOf(AuthException("401")))
        assertEquals(Failure.ServerNotFound, failureOf(UnknownHostException("nvr")))
        assertEquals(Failure.Offline, failureOf(ConnectException("refused")))
        assertEquals(Failure.Timeout, failureOf(SocketTimeoutException("slow")))
        assertEquals(Failure.Forbidden, failureOf(HttpException(403, FrigateApi.NOT_ALLOWED)))
        assertEquals(Failure.Http(500, "/api/review"), failureOf(HttpException(500, "HTTP 500", "/api/review")))
        assertEquals(Failure.InvalidAddress, failureOf(InvalidAddressException()))
        assertEquals(Failure.Other, failureOf(IOException("odd")))
        assertEquals(Failure.Other, failureOf(IOException()))
    }

    @Test
    fun aReplyTheAppCannotReadIsABadResponseNotABadAddress() {
        assertEquals(Failure.BadResponse, failureOf(SerializationException("unexpected token")))
        assertEquals(Failure.BadResponse, failureOf(IllegalArgumentException("not JSON")))
    }

    @Test
    fun certificateProblemsAreFoundBehindTheHandshakeFailure() {
        val changed = SSLHandshakeException("handshake").apply { initCause(CertificateChangedException("AA", "BB")) }
        val untrusted = IOException("connect").apply {
            addSuppressed(SSLHandshakeException("h").apply { initCause(CertificateUntrustedException("CC")) })
        }
        assertEquals(Failure.CertificateChanged, failureOf(changed))
        assertEquals(Failure.CertificateUntrusted, failureOf(untrusted))
    }

    @Test
    fun onlyTrustFailuresAreCertificateErrors() {
        for (cause in listOf(CertificateException(), CertPathValidatorException(), SSLPeerUnverifiedException("hostname"))) {
            assertEquals(Failure.CertificateRejected, failureOf(cause))
            assertEquals(Failure.CertificateRejected, failureOf(SSLHandshakeException("handshake").apply { initCause(cause) }))
        }
        for (cause in listOf(EOFException(), SocketException("reset"), ConnectException("refused"), null)) {
            val closed = SSLHandshakeException("Connection closed by peer").apply { initCause(cause) }
            assertEquals(Failure.Offline, failureOf(closed))
            assertEquals(Failure.Offline, failureOf(IOException("connect", closed)))
        }
    }

    @Test
    fun onlyAnExpiredSessionOrACertificateToCheckEndTheSession() {
        assertTrue(Failure.SessionExpired.endsSession)
        assertTrue(Failure.CertificateChanged.endsSession)
        assertTrue(Failure.CertificateUntrusted.endsSession)
        listOf(Failure.Offline, Failure.Forbidden, Failure.BadResponse, Failure.CertificateRejected, Failure.Http(500, null))
            .forEach { assertTrue("$it", !it.endsSession) }
    }

    @Test
    fun aFailedRequestIsTyped() = runBlocking {
        server.enqueue(MockResponse.Builder().code(403).build())
        server.enqueue(MockResponse.Builder().body("<html>").build())
        assertEquals(Remote.Failed(Failure.Forbidden), remote { api().version() })
        assertEquals(Remote.Failed(Failure.BadResponse), remote { api().config() })
    }

    @Test
    fun aDroppedConnectionIsOfflineEvenWhenTheNetworkLibraryWrapsIt() {
        val tlsReset = SSLException("Read error: Connection reset by peer")
        for (cause in listOf(SocketException("reset"), EOFException(), ProtocolException(), tlsReset)) {
            assertEquals(Failure.Offline, failureOf(cause))
            assertEquals(Failure.Offline, failureOf(IOException("connection failed", cause)))
        }
    }
}
