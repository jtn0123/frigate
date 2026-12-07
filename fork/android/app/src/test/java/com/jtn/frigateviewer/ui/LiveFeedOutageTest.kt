@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.HttpException
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.TunnelSettings
import com.jtn.frigateviewer.data.buildHttpClient
import com.jtn.frigateviewer.data.eventFeed
import com.jtn.frigateviewer.data.failureOf
import com.jtn.frigateviewer.tunnel.DirectRoute
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Probe
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelStatus
import com.jtn.frigateviewer.tunnel.tunnelFile
import com.jtn.frigateviewer.waitUntil
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.SocketEffect
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Unit tests for derived client timeouts, WebSocket outage signaling, and one-shot route outage checks. */
class LiveFeedOutageTest {
    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    @Test
    fun derivedClientsKeepBaseTimeoutsForMediaAndAllowSlowReplyJustUnderShortTimeout() = runTest {
        val base = buildHttpClient(null, pin = null)
        assertEquals(30_000, base.pingIntervalMillis)
        assertEquals(30_000, base.readTimeoutMillis)
        assertEquals(8_000, base.connectTimeoutMillis)

        val slowButUnder = OkHttpClient.Builder().readTimeout(400, TimeUnit.MILLISECONDS).build()
        try {
            serverRule.server.enqueue(
                MockResponse.Builder()
                    .headersDelay(150, TimeUnit.MILLISECONDS)
                    .body("""{"cameras":{"front":{"friendly_name":"Front"}}}""")
                    .build(),
            )
            serverRule.server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.Stall).build())
            val api = FrigateApi(slowButUnder, serverRule.server.url("/").toString())

            // Slow reply just under the short timeout succeeds without error.
            val config = api.config()
            assertEquals(listOf("front"), config.cameras.map { it.name })

            // Stalled confirming request times out at the short timeout.
            val failure = runCatching { api.config() }.exceptionOrNull()
            assertTrue("Expected SocketTimeoutException, got $failure", failure is SocketTimeoutException)
        } finally {
            slowButUnder.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun eventFeedPreservesHttpUpgradeStatusCodes() = runTest {
        serverRule.server.enqueue(MockResponse.Builder().code(200).body("{}").build())
        serverRule.server.enqueue(MockResponse.Builder().code(503).body("{}").build())
        val client = OkHttpClient()
        try {
            val http200 = runCatching { eventFeed(client, serverRule.server.url("/ws").toString()).first() }.exceptionOrNull()
            assertTrue("Expected HttpException, got $http200", http200 is HttpException)
            assertEquals(200, (http200 as HttpException).code)
            assertFalse(failureOf(http200).isUnreachable)

            val http503 = runCatching { eventFeed(client, serverRule.server.url("/ws").toString()).first() }.exceptionOrNull()
            assertTrue("Expected HttpException, got $http503", http503 is HttpException)
            assertEquals(503, (http503 as HttpException).code)
            assertTrue(failureOf(http503).isUnreachable)
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun liveFeedSignalsOnceOnTwoUnreachableDropsConsumesOnceAndResetsOnReconnect() = runTest {
        val attempts = AtomicInteger()
        serverRule.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (attempts.incrementAndGet()) {
                1, 2, 3 -> MockResponse.Builder().code(503).build()
                else -> MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        // Stay open once recovered.
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, null)
                    }
                }).build()
            }
        }
        val client = OkHttpClient.Builder().readTimeout(1, TimeUnit.SECONDS).build()
        try {
            val api = FrigateApi(client, serverRule.server.url("/").toString())
            val feed = LiveFeed({ api }, onReview = {}, onCommands = {}, onReconnect = {})
            val job = backgroundScope.launch { feed.follow() }
            runCurrent()

            // Wait for the first 503 to complete and park inside the 2 s retry delay (not yet timed out).
            waitUntil("first 503 attempt", between = { runCurrent() }) { attempts.get() >= 1 }
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(1, attempts.get())
            assertEquals(0, feed.outageSignal)
            assertFalse(feed.outageConfirmed)

            // Second consecutive 503 signals once and consumeOutageSignal() returns true only once.
            waitUntil("second 503 attempt", between = {
                advanceTimeBy(500)
                runCurrent()
            }) { attempts.get() >= 2 && feed.outageSignal == 1 }
            assertEquals(1, feed.outageSignal)
            assertTrue(feed.outageConfirmed)
            assertTrue(feed.consumeOutageSignal())
            assertFalse(feed.consumeOutageSignal())

            // Third consecutive 503 during the same outage does not increment again.
            waitUntil("third 503 attempt", between = {
                advanceTimeBy(500)
                runCurrent()
            }) { attempts.get() >= 3 }
            runCurrent()
            assertEquals(1, feed.outageSignal)

            // Reconnect succeeds and clears outageConfirmed.
            waitUntil("feed reconnects", between = {
                advanceTimeBy(500)
                runCurrent()
            }) { feed.connected }
            assertFalse(feed.outageConfirmed)
            job.cancel()
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun liveFeedSignalsImmediatelyWhenSilentServerFailsPingTimeout() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val releaseServer = CountDownLatch(1)
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val client = OkHttpClient.Builder().pingInterval(150, TimeUnit.MILLISECONDS).build()
        val acceptor = scope.launch {
            runCatching {
                server.accept().use { socket ->
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                    var key = ""
                    var line = reader.readLine()
                    while (!line.isNullOrEmpty()) {
                        if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) {
                            key = line.substringAfter(':').trim()
                        }
                        line = reader.readLine()
                    }
                    val accept = Base64.getEncoder().encodeToString(
                        MessageDigest.getInstance("SHA-1").digest((key + WS_GUID).toByteArray()),
                    )
                    val response = "HTTP/1.1 101 Switching Protocols\r\n" +
                        "Upgrade: websocket\r\n" +
                        "Connection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $accept\r\n\r\n"
                    socket.getOutputStream().write(response.toByteArray())
                    socket.getOutputStream().flush()
                    // Hold open without answering pings until the test releases it.
                    releaseServer.await(5, TimeUnit.SECONDS)
                }
            }
        }
        try {
            val api = FrigateApi(client, "http://127.0.0.1:${server.localPort}/")
            val feed = LiveFeed({ api }, onReview = {}, onCommands = {}, onReconnect = {})
            val follow = scope.launch { feed.follow() }
            waitUntil("silent socket to open") { feed.connected }
            waitUntil("ping timeout to confirm outage immediately") { !feed.connected && feed.outageSignal == 1 }
            assertTrue(feed.outageConfirmed)
            follow.cancel()
        } finally {
            releaseServer.countDown()
            acceptor.cancel()
            scope.cancel()
            server.close()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun remoteAccessOutageGuardHandlesOneShotRecoveryInFlightRaceWireGuardAndBackground() {
        val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val store = testSettingsStore(File(temp.root, "guard.preferences_pb"), ioScope)
            runBlocking {
                store.save(ServerSettings(baseUrl = "https://frigate.example/"))
                store.tunnelPreferences.setExternalVpn(true)
            }
            val inner = FakeRoute(Reach.DIRECT)
            var gate: CompletableDeferred<Unit>? = null
            val route = object : DirectRoute by inner {
                override suspend fun check(baseUrl: String, ownTunnelUp: Boolean, fingerprint: String?): Probe {
                    gate?.await()
                    return inner.check(baseUrl, ownTunnelUp, fingerprint)
                }
            }
            val remote = RemoteAccess(ioScope, store, FakeBackend(), route, "test.viewer")
            remote.foreground()
            waitUntil("initial Home route") { remote.status == TunnelStatus.Home }
            val initialChecks = inner.checkedWithTunnel.size

            // Manual Retry racing an in-flight automatic outage check joins it instead of running a second check.
            val firstGate = CompletableDeferred<Unit>()
            gate = firstGate
            inner.reach = Reach.NOT_DIRECT
            val autoJob = requireNotNull(remote.outage.reportUnreachable())
            val retryJob = remote.check(reusePending = true)
            assertSame("Manual Retry should join the active automatic check", autoJob, retryJob)
            // A second report while a check is already in flight does nothing.
            assertNull(remote.outage.reportUnreachable())
            firstGate.complete(Unit)
            runBlocking { autoJob.join() }
            assertEquals(TunnelStatus.ExternalUnavailable, remote.status)
            assertEquals(initialChecks + 1, inner.checkedWithTunnel.size)

            // Recovery check guard runs at most once even if the probe still returns NOT_DIRECT.
            gate = null
            val failedRecovery = requireNotNull(remote.outage.reportReachable())
            runBlocking { failedRecovery.join() }
            assertEquals(TunnelStatus.ExternalUnavailable, remote.status)
            assertEquals(initialChecks + 2, inner.checkedWithTunnel.size)
            assertNull("Second recovery check while still ExternalUnavailable must be suppressed", remote.outage.reportReachable())

            // Failure in the background never runs a route check.
            remote.background()
            assertNull(remote.outage.reportUnreachable())
            assertEquals(initialChecks + 2, inner.checkedWithTunnel.size)
        } finally {
            ioScope.cancel()
        }
    }

    @Test
    fun wireGuardConnectedTunnelTransitionsToFrigateUnreachableOnOutageReport() {
        val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val store = testSettingsStore(File(temp.root, "wg-outage.preferences_pb"), ioScope)
            runBlocking {
                store.save(ServerSettings(baseUrl = "https://frigate.example/"))
                store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = true))
            }
            val route = FakeRoute(Reach.NOT_DIRECT)
            val remote = RemoteAccess(ioScope, store, FakeBackend(), route, "test.viewer", handshakeMs = 100)
            remote.foreground()
            waitUntil("WireGuard tunnel Connected") { remote.status == TunnelStatus.Connected }
            val checksBefore = route.checkedWithTunnel.size

            // Frigate stops answering inside the running WireGuard tunnel.
            route.tunnelProblem = Probe(Reach.NOT_DIRECT, "timed out")
            val check = requireNotNull(remote.outage.reportUnreachable())
            runBlocking { check.join() }
            assertEquals(TunnelStatus.FrigateUnreachable, remote.status)
            assertEquals(checksBefore + 1, route.checkedWithTunnel.size)
            assertNull(remote.outage.reportUnreachable())
        } finally {
            ioScope.cancel()
        }
    }

    private companion object {
        const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    }
}
