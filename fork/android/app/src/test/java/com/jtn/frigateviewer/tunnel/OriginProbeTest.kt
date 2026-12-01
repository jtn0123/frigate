package com.jtn.frigateviewer.tunnel

import com.jtn.frigateviewer.data.certificateFingerprint
import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OriginProbeTest {
    private val way = ProbeWay("test network", false, { arrayOf(InetAddress.getLoopbackAddress()) })

    @Test
    fun aFreshPinnedRequestSendsNoCredentialsAndNeverAdoptsAnotherCertificate() = runBlocking {
        MockWebServer().use { server ->
            val cert = HeldCertificate.Builder().commonName("private.lan").build()
            server.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory())
            server.start()
            val base = server.url("/frigate/").newBuilder().username("name").password("secret").query("token=private").build()
            val pin = certificateFingerprint(cert.certificate)
            server.enqueue(MockResponse.Builder().body("0.17.0-a09c34").build())
            assertEquals(OriginAnswer.VERSION, probe(base.toString(), way, fingerprint = pin).answer)
            val first = server.takeRequest()
            assertEquals("/frigate/api/version", first.url.encodedPath)
            assertNull(first.url.query)
            assertNull(first.headers["Authorization"])
            assertNull(first.headers["Cookie"])
            server.enqueue(MockResponse.Builder().code(401).build())
            assertEquals(OriginAnswer.SIGN_IN, probe(base.toString(), way, fingerprint = pin).answer)
            assertNotEquals(first.connectionIndex, server.takeRequest().connectionIndex)
            val wrong = certificateFingerprint(HeldCertificate.Builder().build().certificate)
            assertEquals(Reach.ORIGIN_ERROR, probe(base.toString(), way, fingerprint = wrong).reach)
            assertEquals(Reach.ORIGIN_ERROR, probe(base.toString(), way, fingerprint = "").reach)
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun badGatewayIsAnOriginResponse() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().code(502).build())
            val result = probe(server.url("/").toString(), way)
            assertEquals(Reach.ORIGIN_ERROR, result.reach)
            org.junit.Assert.assertTrue(result.detail.contains("502"))
        }
    }

    @Test
    fun queuedMediaCallsCannotDelayTheProbe() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val base = server.url("/").newBuilder().host("cameras.example").build()
            val media = com.jtn.frigateviewer.data.baseHttpClient
            val occupied = java.util.concurrent.CountDownLatch(media.dispatcher.maxRequestsPerHost)
            val release = java.util.concurrent.CountDownLatch(1)
            val client = media.newBuilder().addInterceptor {
                occupied.countDown()
                release.await(10, java.util.concurrent.TimeUnit.SECONDS)
                throw java.io.IOException("Media request finished")
            }.build()
            val callback = object : okhttp3.Callback {
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) = response.close()
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) = Unit
            }
            try {
                repeat(media.dispatcher.maxRequestsPerHost) {
                    client.newCall(okhttp3.Request.Builder().url(base).build()).enqueue(callback)
                }
                org.junit.Assert.assertTrue(occupied.await(5, java.util.concurrent.TimeUnit.SECONDS))
                server.enqueue(MockResponse.Builder().body("0.17.0").build())
                assertEquals(OriginAnswer.VERSION, probe(base.toString(), way).answer)
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun captivePagesAndRedirectsCannotValidateFrigate() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().body("<html>Sign in</html>").build())
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/login").build())
            repeat(2) { assertEquals(Reach.NOT_DIRECT, probe(server.url("/").toString(), way).reach) }
            assertEquals(2, server.requestCount)
        }
    }
}
