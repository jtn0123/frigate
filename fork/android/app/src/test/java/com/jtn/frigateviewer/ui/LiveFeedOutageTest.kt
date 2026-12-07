@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.AuthToken
import com.jtn.frigateviewer.data.CertificatePin
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.HttpException
import com.jtn.frigateviewer.data.Profile
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.TunnelSettings
import com.jtn.frigateviewer.data.buildHttpClient
import com.jtn.frigateviewer.data.eventFeed
import com.jtn.frigateviewer.data.failureOf
import com.jtn.frigateviewer.data.reviewDay
import com.jtn.frigateviewer.data.reviewPage
import com.jtn.frigateviewer.data.snapshot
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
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
    fun derivedClientsConfigureExpectedTimeoutsAndShareBaseResources() {
        val base = buildHttpClient(
            AuthToken("https://nvr.lan:5000/", "frigate_token", "jwt-token"),
            CertificatePin("00:11:22"),
        )
        assertEquals(30_000, base.pingIntervalMillis)
        assertEquals(30_000, base.readTimeoutMillis)
        assertEquals(8_000, base.connectTimeoutMillis)

        val api = FrigateApi(base, "https://nvr.lan:5000/")
        assertEquals(5_000, api.feedClient.pingIntervalMillis)
        assertEquals(10_000, api.feedClient.readTimeoutMillis)
        assertEquals(8_000, api.feedClient.connectTimeoutMillis)
        assertSame(base.connectionPool, api.feedClient.connectionPool)
        assertSame(base.dispatcher, api.feedClient.dispatcher)
        assertSame(base.cookieJar, api.feedClient.cookieJar)
        assertSame(base.certificatePinner, api.feedClient.certificatePinner)

        assertEquals(10_000, api.quickClient.readTimeoutMillis)
        assertEquals(30_000, api.quickClient.pingIntervalMillis)
        assertEquals(8_000, api.quickClient.connectTimeoutMillis)
        assertSame(base.connectionPool, api.quickClient.connectionPool)
        assertSame(base.dispatcher, api.quickClient.dispatcher)
        assertSame(base.cookieJar, api.quickClient.cookieJar)
        assertSame(base.certificatePinner, api.quickClient.certificatePinner)
    }

    @Test
    fun onlyCamerasConfirmingReadsAndFeedUpgradeUseShortReadTimeout() = runTest {
        val timeouts = CopyOnWriteArrayList<Pair<String, Int>>()
        val client = buildHttpClient(null, pin = null).newBuilder()
            .addInterceptor { chain ->
                timeouts += chain.request().url.encodedPath to chain.readTimeoutMillis()
                chain.proceed(chain.request())
            }
            .build()
        serverRule.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> MockResponse.Builder().body("""{"cameras":{"front":{"friendly_name":"Front"}}}""").build()
                "/api/review" -> MockResponse.Builder().body("[]").build()
                "/api/front/latest.jpg" -> MockResponse.Builder().body(Buffer().write(byteArrayOf(0x01, 0x02))).build()
                "/api/version" -> MockResponse.Builder().body("0.18.3").build()
                "/ws" -> MockResponse.Builder().code(503).build()
                else -> MockResponse.Builder().body("{}").build()
            }
        }
        val api = FrigateApi(client, serverRule.server.url("/").toString())

        // Cameras confirming reads and the event feed upgrade use the 10 s read timeout.
        api.config(quickRead = true)
        api.reviewPage(limit = 50, after = 1L, quickRead = true)
        api.snapshot("front", 180, includePlaceholder = false, quickRead = true)
        runCatching { api.feed().first() }

        // Sign-in/widget config, background alerts, clock recheck, default snapshot, reviewDay, and version stay on 30 s.
        api.config()
        api.reviewPage(limit = 50, after = 1L)
        api.reviewPage(limit = 1)
        api.snapshot("front", 180)
        api.reviewDay(limit = 1000, window = null, rollingAfter = { 0L }) {}
        api.version()

        assertEquals(
            listOf(
                "/api/fork/app/config" to 10_000,
                "/api/review" to 10_000,
                "/api/front/latest.jpg" to 10_000,
                "/ws" to 10_000,
                "/api/fork/app/config" to 30_000,
                "/api/review" to 30_000,
                "/api/review" to 30_000,
                "/api/front/latest.jpg" to 30_000,
                "/api/review" to 30_000,
                "/api/version" to 30_000,
            ),
            timeouts.toList(),
        )
    }

    @Test
    fun realReadPathSingleTimeoutRetriesOnVirtualClockAndRecordsConfirmedSignal() = runTest {
        val failTimeout = AtomicBoolean(false)
        val configCalls = AtomicInteger()
        val client = timeoutClient(failTimeout) { if (it == "/api/fork/app/config") configCalls.incrementAndGet() }
        val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        try {
            val api = FrigateApi(client, serverRule.server.url("/").toString())
            val store = testSettingsStore(File(temp.root, "real-timeout.preferences_pb"), ioScope)
            val settings = ServerSettings(baseUrl = serverRule.server.url("/").toString())
            var confirmedSignal = 0
            lateinit var startup: CameraStartup
            suspend fun runCameraRead() {
                startup.readStarted(silent = true)
                val cfg = loadRemote({}) { api.config(quickRead = true) }
                startup.update(settings, cfg, Remote.Ready(Profile(null, null, null)), foreground = true)
            }
            startup = CameraStartup(store.startup, Snapshots()) { backgroundScope.launch { runCameraRead() } }
            startup.status.outageSignal = { confirmedSignal }
            startup.begin(settings, null, backgroundScope)
            runCameraRead()
            assertEquals(1, configCalls.get())

            // First real SocketTimeoutException records 1 unconfirmed timeout and schedules a 5 s virtual retry.
            failTimeout.set(true)
            runCameraRead()
            assertEquals(Failure.Timeout, startup.status.lastFailure)
            assertEquals(1, startup.status.consecutiveTimeouts)
            assertEquals(0, startup.status.timeoutOutageSignal)

            // Advancing virtual clock 5 s triggers the real retry path -> second consecutive timeout confirms.
            advanceTimeBy(5_000)
            runCurrent()
            waitUntil("second real timeout retry", between = { runCurrent() }) { configCalls.get() >= 3 }
            waitUntil("second timeout status recorded", between = { runCurrent() }) { startup.status.consecutiveTimeouts == 2 }
            assertEquals(0, startup.status.timeoutOutageSignal)

            // Recovery clears counters; a fresh timeout after outageSignal=1 records timeoutOutageSignal=1.
            failTimeout.set(false)
            runCameraRead()
            assertEquals(0, startup.status.consecutiveTimeouts)
            confirmedSignal = 1
            failTimeout.set(true)
            runCameraRead()
            assertEquals(1, startup.status.consecutiveTimeouts)
            assertEquals(1, startup.status.timeoutOutageSignal)
        } finally {
            ioScope.cancel()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun realReviewCatchUpTimeoutRecordsUnconfirmedThenConfirmedSignal() = runTest {
        val failTimeout = AtomicBoolean(false)
        val client = timeoutClient(failTimeout) {}
        try {
            val api = FrigateApi(client, serverRule.server.url("/").toString())
            var elapsedMs = 0L
            var confirmedSignal = 0
            val reviews = ReviewStore(backgroundScope, elapsed = { elapsedMs }, onSessionLost = {})
            reviews.fetches.status.outageSignal = { confirmedSignal }
            reviews.refresh(api)?.join()

            failTimeout.set(true)
            elapsedMs += 31_000L
            reviews.refreshRecent(api)?.join()
            assertEquals(Failure.Timeout, reviews.fetches.status.lastFailure)
            assertEquals(1, reviews.fetches.status.consecutiveTimeouts)
            assertEquals(0, reviews.fetches.status.timeoutOutageSignal)

            confirmedSignal = 1
            elapsedMs += 31_000L
            reviews.refreshRecent(api)?.join()
            assertEquals(2, reviews.fetches.status.consecutiveTimeouts)
            assertEquals(1, reviews.fetches.status.timeoutOutageSignal)
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    private fun timeoutClient(failTimeout: AtomicBoolean, onRequest: (String) -> Unit): OkHttpClient {
        val nowSec = System.currentTimeMillis() / 1000
        val review = """[{"id":"r1","camera":"front","start_time":$nowSec,"end_time":null,
            "has_been_reviewed":false,"severity":"alert","data":{"objects":["person"],"zones":[],"audio":[]},
            "thumb_path":"/media/frigate/clips/review/r1.webp"}]"""
        serverRule.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> MockResponse.Builder().body("""{"cameras":{"front":{"friendly_name":"Front"}}}""").build()
                "/api/review" -> MockResponse.Builder().body(review).build()
                else -> MockResponse.Builder().body("{}").build()
            }
        }
        return OkHttpClient.Builder()
            .addInterceptor { chain ->
                onRequest(chain.request().url.encodedPath)
                if (failTimeout.get()) throw SocketTimeoutException("simulated read timeout")
                chain.proceed(chain.request())
            }
            .build()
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
    fun liveFeedSignalsOnceOnTwoUnreachableDropsAndConsumesOnce() = runTest {
        val attempts = AtomicInteger()
        val commandClears = AtomicInteger()
        serverRule.server.dispatcher = failThenUpgradeDispatcher(attempts, failCount = 3)
        val client = OkHttpClient.Builder().readTimeout(1, TimeUnit.SECONDS).build()
        try {
            val api = FrigateApi(client, serverRule.server.url("/").toString())
            val feed = LiveFeed({ api }, onReview = {}, onCommands = { if (it == null) commandClears.incrementAndGet() }, onReconnect = {})
            val job = backgroundScope.launch { feed.follow() }
            runCurrent()

            // Wait until the client itself has handled the first 503 failure (onCommands(null) in finally).
            waitUntil("client handles first 503", between = { runCurrent() }) { commandClears.get() >= 1 }
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(1, attempts.get())
            assertEquals(1, commandClears.get())
            assertEquals(0, feed.outageSignal)
            assertFalse(feed.outageConfirmed)

            // Second consecutive 503 signals once and consumeOutageSignal() returns true only once.
            waitUntil("second 503 attempt", between = {
                advanceTimeBy(500)
                runCurrent()
            }) { commandClears.get() >= 2 && feed.outageSignal == 1 }
            assertEquals(1, feed.outageSignal)
            assertTrue(feed.outageConfirmed)
            assertTrue(feed.consumeOutageSignal())
            assertFalse(feed.consumeOutageSignal())

            // Third consecutive 503 during the same outage does not increment again.
            waitUntil("third 503 attempt", between = {
                advanceTimeBy(500)
                runCurrent()
            }) { commandClears.get() >= 3 }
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
    fun liveFeedPreservesConfirmationOnReturnAndResetsOnNewSession() = runTest {
        val attempts = AtomicInteger()
        serverRule.server.dispatcher = failThenUpgradeDispatcher(attempts, failCount = 3)
        val client = OkHttpClient.Builder().readTimeout(1, TimeUnit.SECONDS).build()
        try {
            var currentApi = FrigateApi(client, serverRule.server.url("/").toString())
            val feed = LiveFeed({ currentApi }, onReview = {}, onCommands = {}, onReconnect = {})
            val initial = backgroundScope.launch { feed.follow() }
            waitUntil("outage confirmed", between = {
                advanceTimeBy(500)
                runCurrent()
            }) { feed.outageConfirmed }
            initial.cancel()

            // Returning from background on the same session preserves outageConfirmed so the notice does not blink off.
            val resumed = backgroundScope.launch { feed.follow(returning = true) }
            runCurrent()
            assertTrue("Returning early in an outage must keep outageConfirmed", feed.outageConfirmed)
            assertTrue(feed.matchesConfirmedOutage(feed.outageSignal))

            // Connecting clears outageConfirmed; switching to a new session API also resets it.
            waitUntil("feed reconnects", between = {
                advanceTimeBy(500)
                runCurrent()
            }) { feed.connected }
            assertFalse(feed.outageConfirmed)
            resumed.cancel()

            attempts.set(0)
            val second = backgroundScope.launch { feed.follow() }
            waitUntil("second outage confirmed", between = {
                advanceTimeBy(500)
                runCurrent()
            }) { feed.outageConfirmed }
            second.cancel()
            currentApi = FrigateApi(client, serverRule.server.url("/").toString())
            val newSession = backgroundScope.launch { feed.follow() }
            runCurrent()
            assertFalse("New session must clear previous outageConfirmed", feed.outageConfirmed)
            newSession.cancel()
        } finally {
            client.dispatcher.executorService.shutdown()
        }
    }

    private fun failThenUpgradeDispatcher(attempts: AtomicInteger, failCount: Int) = object : mockwebserver3.Dispatcher() {
        override fun dispatch(request: mockwebserver3.RecordedRequest) = if (attempts.incrementAndGet() <= failCount) {
            MockResponse.Builder().code(503).build()
        } else {
            MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    // Stay open once recovered.
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(code, null)
                }
            }).build()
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
            var check: kotlinx.coroutines.Job? = null
            waitUntil("WireGuard route round finishes before outage report") {
                check = remote.outage.reportUnreachable()
                check != null
            }
            runBlocking { requireNotNull(check).join() }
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
