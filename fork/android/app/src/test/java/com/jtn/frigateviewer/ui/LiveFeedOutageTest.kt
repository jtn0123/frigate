@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.CONNECT_TIMEOUT_SECONDS
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.HttpException
import com.jtn.frigateviewer.data.PING_INTERVAL_SECONDS
import com.jtn.frigateviewer.data.READ_TIMEOUT_SECONDS
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.eventFeed
import com.jtn.frigateviewer.data.failureOf
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelStatus
import com.jtn.frigateviewer.waitUntil
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Unit tests for fast outage bounds, WebSocket upgrade classification, and one-shot route outage checks. */
class LiveFeedOutageTest {
    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    @Test
    fun worstCaseSilentOutageBoundStaysWithinTwentySeconds() {
        // Silent dead WebSocket fails in at most 2 * PING_INTERVAL_SECONDS, then confirmation times out in READ_TIMEOUT_SECONDS.
        assertTrue(
            "Expected 2*ping + read <= 20s, was ${2 * PING_INTERVAL_SECONDS + READ_TIMEOUT_SECONDS}s",
            2 * PING_INTERVAL_SECONDS + READ_TIMEOUT_SECONDS <= 20L,
        )
        assertTrue("Connect timeout should stay bounded", CONNECT_TIMEOUT_SECONDS <= 10L)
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
    fun liveFeedSignalsOnceOnTwoUnreachableDropsAndResetsOnReconnect() = runTest {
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

            // First 503 does not signal yet.
            waitUntil("first 503 attempt", between = { runCurrent() }) { attempts.get() >= 1 }
            assertEquals(0, feed.outageSignal)

            // Second consecutive 503 signals once.
            waitUntil("second 503 attempt", between = {
                advanceTimeBy(500)
                runCurrent()
            }) { attempts.get() >= 2 && feed.outageSignal == 1 }
            assertEquals(1, feed.outageSignal)

            // Third consecutive 503 during the same outage does not increment again.
            waitUntil("third 503 attempt", between = {
                advanceTimeBy(500)
                runCurrent()
            }) { attempts.get() >= 3 }
            runCurrent()
            assertEquals(1, feed.outageSignal)

            // Reconnect succeeds.
            waitUntil("feed reconnects", between = {
                advanceTimeBy(500)
                runCurrent()
            }) { feed.connected }
            job.cancel()
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun liveFeedSignalsImmediatelyWhenSilentServerFailsPingTimeout() {
        // Accepts a WebSocket upgrade and then stays silent (ignoring pings), simulating a paused server.
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val client = OkHttpClient.Builder().pingInterval(150, TimeUnit.MILLISECONDS).build()
        val acceptor = scope.launch {
            runCatching {
                val socket = server.accept()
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
                // Hold open without answering pings so OkHttp fails with SocketTimeoutException.
                Thread.sleep(5_000)
                socket.close()
            }
        }
        try {
            val api = FrigateApi(client, "http://127.0.0.1:${server.localPort}/")
            val feed = LiveFeed({ api }, onReview = {}, onCommands = {}, onReconnect = {})
            val follow = scope.launch { feed.follow() }
            waitUntil("silent socket to open") { feed.connected }
            waitUntil("ping timeout to confirm outage immediately") { !feed.connected && feed.outageSignal == 1 }
            assertEquals(1, feed.outageSignal)
            follow.cancel()
        } finally {
            acceptor.cancel()
            scope.cancel()
            server.close()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun remoteAccessOutageGuardRunsOncePerOutageAndRecoversOnReachable() {
        val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val store = testSettingsStore(File(temp.root, "guard.preferences_pb"), ioScope)
            runBlocking {
                store.save(ServerSettings(baseUrl = "https://frigate.example/"))
                store.tunnelPreferences.setExternalVpn(true)
            }
            val route = FakeRoute(Reach.DIRECT)
            val remote = RemoteAccess(ioScope, store, FakeBackend(), route, "test.viewer")
            remote.foreground()
            waitUntil("initial Home route") { remote.status == TunnelStatus.Home }
            val initialChecks = route.checkedWithTunnel.size

            // Even if the probe still returns DIRECT, reportUnreachable runs at most once until clear().
            val first = remote.outage.reportUnreachable()
            assertNotNull(first)
            runBlocking { first!!.join() }
            assertEquals(initialChecks + 1, route.checkedWithTunnel.size)
            assertNull(remote.outage.reportUnreachable())
            assertEquals(initialChecks + 1, route.checkedWithTunnel.size)

            // Clearing re-arms for a new outage; when route is NOT_DIRECT, status transitions to ExternalUnavailable.
            remote.outage.clear()
            route.reach = Reach.NOT_DIRECT
            val second = remote.outage.reportUnreachable()
            assertNotNull(second)
            runBlocking { second!!.join() }
            assertEquals(TunnelStatus.ExternalUnavailable, remote.status)
            assertEquals(initialChecks + 2, route.checkedWithTunnel.size)

            // Automatic recovery rechecks once and restores Home.
            route.reach = Reach.DIRECT
            val recovery = remote.outage.reportReachable()
            assertNotNull(recovery)
            runBlocking { recovery!!.join() }
            assertEquals(TunnelStatus.Home, remote.status)
            assertEquals(initialChecks + 3, route.checkedWithTunnel.size)
            assertNull(remote.outage.reportReachable())
        } finally {
            ioScope.cancel()
        }
    }

    private companion object {
        const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    }
}
