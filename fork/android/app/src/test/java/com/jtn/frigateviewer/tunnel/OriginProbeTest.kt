package com.jtn.frigateviewer.tunnel

import com.jtn.frigateviewer.data.certificateFingerprint
import com.jtn.frigateviewer.data.frigateJson
import com.jtn.frigateviewer.nextRequest
import java.net.InetAddress
import java.net.Socket
import javax.net.SocketFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OriginProbeTest {
    private val way = ProbeWay("test network", false, { arrayOf(InetAddress.getLoopbackAddress()) })

    @Test
    fun platformSocketFailureReturnsARedactedExternalVpnResult() = runBlocking {
        val sockets = ProbeSockets { throw SecurityException("private.example") }
        val vpn = ProbeWay("external VPN", true, way.lookup, sockets)
        val result = probe("http://private.example/", vpn)
        assertEquals(
            Probe(
                Reach.NOT_DIRECT,
                "not reached external VPN to http port 80 at a hostname ending .example (route probe failed (SecurityException))",
                otherVpn = true,
            ),
            result,
        )
    }

    @Test
    fun probeCancellationAndErrorsPropagate() {
        val url = "http://private.example/"
        val cancelled = ProbeWay("test", false, { throw CancellationException("route changed") })
        val broken = ProbeWay("test", false, { throw AssertionError("invariant") })
        assertThrows(CancellationException::class.java) { runBlocking { probe(url, cancelled) } }
        assertThrows(AssertionError::class.java) { runBlocking { probe(url, broken) } }
    }

    @Test
    fun cancellingAnInFlightProbeClosesItsSocket() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.Stall).build())
            server.start()
            Socket().use { socket ->
                val route = ProbeWay("test", false, way.lookup, ProbeSockets { socket })
                val job = launch(start = CoroutineStart.UNDISPATCHED) {
                    // Leave the network deadlines well outside the request-arrival wait.
                    probe(server.url("/").toString(), route, budgetMs = 60_000)
                }
                try {
                    assertEquals("/api/version", server.nextRequest().url.encodedPath)
                    assertFalse("The socket was already closed before cancellation", socket.isClosed)
                } finally {
                    job.cancelAndJoin()
                }
                assertTrue("Cancelling the probe must close its in-flight socket", socket.isClosed)
            }
        }
    }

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
            val first = server.nextRequest()
            assertEquals("/frigate/api/version", first.url.encodedPath)
            assertNull(first.url.query)
            assertNull(first.headers["Authorization"])
            assertNull(first.headers["Cookie"])
            server.enqueue(MockResponse.Builder().code(401).build())
            assertEquals(OriginAnswer.SIGN_IN, probe(base.toString(), way, fingerprint = pin).answer)
            assertNotEquals(first.connectionIndex, server.nextRequest().connectionIndex)
            val wrong = certificateFingerprint(HeldCertificate.Builder().build().certificate)
            assertEquals(Reach.NOT_DIRECT, probe(base.toString(), way, fingerprint = wrong).reach)
            assertEquals(Reach.NOT_DIRECT, probe(base.toString(), way, fingerprint = "").reach)
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun onlyAnAuthenticatedServerErrorCountsAsAnUnhealthyOrigin() = runBlocking {
        MockWebServer().use { server ->
            val cert = HeldCertificate.Builder().commonName("private.lan").build()
            server.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory())
            server.start()
            val pin = certificateFingerprint(cert.certificate)
            val url = server.url("/").toString()
            for (code in listOf(403, 404, 502)) {
                server.enqueue(MockResponse.Builder().code(code).build())
                val result = probe(url, way, fingerprint = pin)
                assertEquals(if (code == 502) Reach.ORIGIN_ERROR else Reach.NOT_DIRECT, result.reach)
            }
            assertEquals(Reach.NOT_DIRECT, probe(url, way).reach)
            assertEquals(3, server.requestCount)
        }
    }

    @Test
    fun plainHttpRecognizesServerUnauthenticatedVersionContractReply() = runBlocking {
        val fixture = requireNotNull(javaClass.getResource("/contract/version_unauthenticated.json")) {
            "/contract/version_unauthenticated.json"
        }
        val reply = frigateJson.parseToJsonElement(fixture.readText()).jsonObject
        val status = reply.getValue("status").jsonPrimitive.int
        val contentType = reply.getValue("content_type").jsonPrimitive.content
        val body = reply.getValue("body").jsonPrimitive.content

        MockWebServer().use { server ->
            server.start()
            server.enqueue(
                MockResponse.Builder()
                    .code(status)
                    .addHeader("Content-Type", contentType)
                    .body(body)
                    .build(),
            )
            val result = probe(server.url("/").toString(), way)
            assertEquals(Reach.DIRECT, result.reach)
            assertEquals(OriginAnswer.SIGN_IN, result.answer)
            assertEquals("/api/version", server.nextRequest().url.encodedPath)
        }
    }

    @Test
    fun plainHttpProxyErrorsAndLoginChallengesDoNotSelectHome() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val url = server.url("/").toString()
            for (code in listOf(401, 403, 404, 502)) {
                server.enqueue(MockResponse.Builder().code(code).body("<html>Proxy error</html>").build())
                assertEquals(Reach.NOT_DIRECT, probe(url, way).reach)
            }
            for (key in listOf("detail", "message")) {
                for (body in listOf("""{"$key":"Authentication required"}""", """{ "$key" : "Authentication required" }""")) {
                    server.enqueue(MockResponse.Builder().code(401).body(body).build())
                    assertEquals(body, OriginAnswer.SIGN_IN, probe(url, way).answer)
                }
            }
            server.enqueue(MockResponse.Builder().code(401).body("""{"detail":"Authentication required" """).build())
            assertEquals(Reach.NOT_DIRECT, probe(url, way).reach)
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
    private class ProbeSockets(private val openSocket: () -> Socket) : SocketFactory() {
        override fun createSocket() = openSocket()
        override fun createSocket(host: String, port: Int) = createSocket()
        override fun createSocket(host: InetAddress, port: Int) = createSocket()
        override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int) = createSocket()
        override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int) = createSocket()
    }
}
