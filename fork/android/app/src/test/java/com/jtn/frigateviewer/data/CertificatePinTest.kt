package com.jtn.frigateviewer.data

import com.jtn.frigateviewer.nextRequest
import java.io.IOException
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** A self-signed HTTPS server, like Frigate's port 8971, reached through a pinned client. */
class CertificatePinTest {
    @get:Rule val serverRule = MockWebServerRule()
    private val server: MockWebServer get() = serverRule.server

    // Issued for another name, as a self-signed NVR certificate usually is.
    private val serverCert = HeldCertificate.Builder().commonName("frigate.local").addSubjectAlternativeName("frigate.local").build()
    private val serverFingerprint = certificateFingerprint(serverCert.certificate)
    private val otherFingerprint = certificateFingerprint(HeldCertificate.Builder().build().certificate)

    @Before
    fun useTls() {
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(serverCert).build().sslSocketFactory())
    }

    private fun api(pin: CertificatePin?) = FrigateApi(buildHttpClient(null, pin), server.url("/").toString())

    @Test
    fun acceptsThePinnedCertificate() = runTest {
        server.enqueue(MockResponse.Builder().body("0.17.0").build())
        assertEquals("0.17.0", api(CertificatePin(serverFingerprint)).version())
    }

    @Test
    fun aClosedTlsConnectionIsOfflineEvenWhenThePinIsCorrect() = runTest {
        server.enqueue(MockResponse.Builder().onRequestStart(SocketEffect.CloseSocket()).build())
        val pin = CertificatePin(serverFingerprint)
        val client = buildHttpClient(null, pin).newBuilder().retryOnConnectionFailure(false).build()
        val api = FrigateApi(client, server.url("/").toString())
        assertEquals(Remote.Failed(Failure.Offline), remote { api.version() })
        assertEquals("The peer closed before presenting a certificate", null, pin.seen)
    }

    @Test
    fun aNewSessionTrustingTheSameCertificateReusesTheConnection() = runTest {
        server.enqueue(MockResponse.Builder().body("0.17.0").build())
        server.enqueue(MockResponse.Builder().body("0.17.0").build())

        api(CertificatePin(serverFingerprint)).version()
        // As a widget update does after the app signed in: another client, the same certificate.
        api(CertificatePin(serverFingerprint.lowercase())).version()

        val requests = List(server.requestCount) { server.nextRequest() }
        assertEquals("No second handshake", listOf(0, 0), requests.map { it.connectionIndex })
    }

    @Test
    fun aDifferentPinNeverReusesATrustedConnection() = runTest {
        server.enqueue(MockResponse.Builder().body("0.17.0").build())
        api(CertificatePin(serverFingerprint)).version()

        try {
            api(CertificatePin(otherFingerprint)).version()
            fail("A connection trusted under another pin was reused")
        } catch (e: IOException) {
            assertNotNull("Expected a certificate change, got $e", e.certificateChange())
        }
        assertEquals(1, server.requestCount)
    }

    @Test
    fun everyClientSharesOnePoolAndDispatcher() {
        val plain = buildHttpClient(null, pin = null)
        val pinned = buildHttpClient(AuthToken(server.url("/").toString(), "frigate_token", "jwt"), CertificatePin(serverFingerprint))
        assertSame(plain.connectionPool, pinned.connectionPool)
        assertSame(plain.dispatcher, pinned.dispatcher)
        assertSame(baseHttpClient.connectionPool, plain.connectionPool)
    }

    @Test
    fun rejectsADifferentCertificate() = runTest {
        try {
            api(CertificatePin(otherFingerprint)).version()
            fail("A certificate that does not match the pin was accepted")
        } catch (e: IOException) {
            assertEquals(Failure.CertificateChanged, failureOf(e))
            val change = e.certificateChange()
            assertNotNull("Expected a certificate change, got $e", change)
            assertEquals(otherFingerprint, change!!.expected)
            assertEquals(serverFingerprint, change.actual)
        }
    }

    @Test
    fun rejectsTheServerWithoutAPin() = runTest {
        try {
            api(pin = null).version()
            fail("A self-signed certificate was trusted without a pin")
        } catch (e: IOException) {
            assertEquals(Failure.CertificateRejected, failureOf(e))
            assertEquals(null, e.certificateChange())
        }
    }

    @Test
    fun trustsNothingWithoutASavedPin() = runTest {
        server.enqueue(MockResponse.Builder().body("0.17.0").build())
        val pin = CertificatePin("")
        try {
            api(pin).version()
            fail("A self-signed certificate was trusted on first use")
        } catch (e: IOException) {
            assertEquals(Failure.CertificateUntrusted, failureOf(e))
            val untrusted = e.untrustedCertificate()
            assertNotNull("Expected an untrusted certificate, got $e", untrusted)
            assertEquals(serverFingerprint, untrusted!!.actual)
            assertEquals(null, e.certificateChange())
        }
        assertEquals("", pin.fingerprint)
        assertEquals(serverFingerprint, pin.seen)
        assertEquals("Nothing was sent", 0, server.requestCount)
    }

    @Test
    fun readsTheCertificateWithoutSendingAnything() = runTest {
        assertEquals(serverFingerprint, FrigateApi.serverCertificate(server.url("/").toString()))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun fingerprintLooksLikeABrowsers() {
        assertTrue(Regex("([0-9A-F]{2}:){31}[0-9A-F]{2}").matches(serverFingerprint))
    }
}
