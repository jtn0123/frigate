package com.jtn.frigateviewer.ui

import android.graphics.BitmapFactory
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerConfig
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.StartupGrid
import com.jtn.frigateviewer.data.pictureOwner
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelStatus
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.SocketEffect
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * Cold-start timeout tests using real stalled connections ([SocketEffect.Stall]) through the full
 * [AppViewModel], verifying timing, quiet single-timeout behavior, route-check stability through
 * recovery, and slow-profile resilience.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalCoroutinesApi::class)
class ColdStartOutageTimeoutTest {
    @get:Rule(order = 0)
    val temp = TemporaryFolder()

    @get:Rule(order = 1)
    val server = MockWebServerRule()

    @get:Rule(order = 2)
    val compose = createComposeRule()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val main = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var activeVm: AppViewModel? = null
    private val activeSocket = AtomicReference<WebSocket?>(null)

    private val singleCamera = """{"cameras":{"front":{"friendly_name":"Front"}},"go2rtc":{"streams":{}}}"""

    @After
    fun tearDown() {
        activeSocket.getAndSet(null)?.close(1000, "done")
        activeVm?.session?.let { session ->
            session.client.dispatcher.cancelAll()
            session.api.quickClient.dispatcher.cancelAll()
            session.api.feedClient.dispatcher.cancelAll()
            session.client.connectionPool.evictAll()
        }
        activeVm?.viewModelScope?.cancel()
        main.cancel()
        scope.cancel()
    }

    private fun json(body: String, code: Int = 200) = MockResponse.Builder().code(code).body(body).build()

    private fun stall() = MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()

    private fun drivewayResponse() = MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()

    private fun openSocket(): WebSocketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            activeSocket.set(webSocket)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
        }
    }

    private fun prepareCachedStart(name: String, externalVpn: Boolean = true): Triple<AppViewModel, RemoteAccess, FakeRoute> {
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, name), scope)
        store.startup.frames.directory = temp.newFolder()
        val url = server.server.url("/").toString()
        runBlocking {
            val owner = store.save(ServerSettings(baseUrl = url, noLoginConfirmed = setOf(FrigateApi.normalizeBaseUrl(url))))
            store.tunnelPreferences.setExternalVpn(externalVpn)
            val front = Camera("front", "Front", 0, true, emptyMap(), 16, 9)
            store.startup.save(owner, StartupGrid(owner.pictureOwner, System.currentTimeMillis() - 60_000L, listOf(front)))
            val bitmap = BitmapFactory.decodeByteArray(ScreenshotTest.driveway, 0, ScreenshotTest.driveway.size)
            requireNotNull(store.startup.frames.pictures(owner)).save(
                "front",
                bitmap,
                System.currentTimeMillis() - 60_000L,
                offline = false,
            )
        }
        val route = FakeRoute(Reach.DIRECT, otherVpn = false)
        val remote = RemoteAccess(main, store, FakeBackend(), route, "com.jtn.frigateviewer", handshakeMs = 100).also { it.start() }
        remote.foreground()
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { model ->
            activeVm = model
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        return Triple(vm, remote, route)
    }

    private fun stalledServerDispatcher(
        stalled: AtomicBoolean,
        unblockAuxiliary: CountDownLatch,
        configCalls: AtomicInteger,
        profileCalls: AtomicInteger,
    ) = object : mockwebserver3.Dispatcher() {
        private fun delayedClose(body: String): MockResponse {
            if (stalled.get()) unblockAuxiliary.await(15, TimeUnit.SECONDS)
            return if (stalled.get()) MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build() else json(body)
        }

        override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
            "/api/fork/app/config" -> {
                val call = configCalls.incrementAndGet()
                when {
                    !stalled.get() -> json(singleCamera)
                    call <= 2 -> stall()
                    else -> delayedClose(singleCamera)
                }
            }
            "/api/profile" -> {
                val call = profileCalls.incrementAndGet()
                when {
                    !stalled.get() -> json("""{"username":"admin","role":"admin"}""")
                    call <= 2 -> stall()
                    else -> delayedClose("""{"username":"admin","role":"admin"}""")
                }
            }
            "/api/review" -> delayedClose("[]")
            "/api/front/latest.jpg" -> {
                if (stalled.get()) unblockAuxiliary.await(15, TimeUnit.SECONDS)
                if (stalled.get()) MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build() else drivewayResponse()
            }
            "/api/version" -> delayedClose("0.18.3")
            "/ws" -> {
                if (stalled.get()) unblockAuxiliary.await(15, TimeUnit.SECONDS)
                if (stalled.get()) {
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                } else {
                    MockResponse.Builder().webSocketUpgrade(openSocket()).build()
                }
            }
            else -> json("{}")
        }
    }

    private fun timedStallDispatcher(
        stalled: AtomicBoolean,
        unblockAuxiliary: CountDownLatch,
        configCalls: AtomicInteger,
        profileCalls: AtomicInteger,
        firstConfigStartedMs: AtomicLong,
        secondConfigStartedMs: AtomicLong,
    ): mockwebserver3.Dispatcher {
        val base = stalledServerDispatcher(stalled, unblockAuxiliary, configCalls, profileCalls)
        return object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                if (request.url.encodedPath == "/api/fork/app/config") {
                    val nowMs = System.nanoTime() / 1_000_000L
                    if (!firstConfigStartedMs.compareAndSet(0L, nowMs)) secondConfigStartedMs.compareAndSet(0L, nowMs)
                }
                return base.dispatch(request)
            }
        }
    }

    @Test
    fun coldStartStalledConnectionConfirmsWithinTwentySecondsWithSingleRouteCheckAndRecovers() {
        val stalled = AtomicBoolean(true)
        val unblockAuxiliary = CountDownLatch(1)
        val configCalls = AtomicInteger()
        val profileCalls = AtomicInteger()
        val firstConfigStartedMs = AtomicLong(0L)
        val secondConfigStartedMs = AtomicLong(0L)
        server.server.dispatcher = timedStallDispatcher(
            stalled,
            unblockAuxiliary,
            configCalls,
            profileCalls,
            firstConfigStartedMs,
            secondConfigStartedMs,
        )
        val (vm, remote, route) = prepareCachedStart("cold-stall-outage.preferences_pb")
        compose.setContent { FrigateTheme { App(vm) } }

        try {
            // Route starts healthy (Home), saved picture appears immediately, no spinner or "Checking activity…".
            compose.awaitMain { remote.status == TunnelStatus.Home && vm.snapshots["front"].frame != null && configCalls.get() >= 1 }
            val checksAtStart = route.checkedWithTunnel.size
            route.reach = Reach.NOT_DIRECT
            assertFalse("Cold start with saved grid must not spin pull-to-refresh", vm.cameraStatus.refreshing)
            compose.onNodeWithText("Checking activity…").assertDoesNotExist()
            compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
            compose.onNode(hasContentDescription("Front", substring = true)).assertIsDisplayed()

            // First real 8 s timeout stays quiet, schedules the second attempt immediately, and triggers no route check yet.
            compose.awaitMain(timeoutMs = 20_000L, what = "first real 8 s timeout") {
                vm.cameraStatus.consecutiveTimeouts == 1 && configCalls.get() >= 2
            }
            val retryGapMs = secondConfigStartedMs.get() - firstConfigStartedMs.get()
            assertTrue("Confirming retry must start right after 8 s timeout (was ${retryGapMs}ms)", retryGapMs in 7_500L..11_000L)
            compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
            assertEquals("First timeout must not run an extra route check", checksAtStart, route.checkedWithTunnel.size)
            assertTrue("Profile read should run in parallel during cached cold start", profileCalls.get() >= 1)

            // Confirming retry times out (~16 s total) -> single notice + exactly one automatic route check.
            compose.awaitMain(timeoutMs = 20_000L, what = "second real 8 s timeout confirms outage") {
                vm.cameraStatus.consecutiveTimeouts >= 2 &&
                    remote.status == TunnelStatus.ExternalUnavailable &&
                    compose.onAllNodesWithText("Can't reach Frigate", substring = true).fetchSemanticsNodes().size == 1
            }
            val confirmedMs = System.nanoTime() / 1_000_000L - firstConfigStartedMs.get()
            assertTrue("Two 8 s quick timeouts should confirm inside 20 s (was ${confirmedMs}ms)", confirmedMs < 20_000L)
            assertEquals("Outage must run exactly one automatic route check", checksAtStart + 1, route.checkedWithTunnel.size)

            // Staying down across further clock ticks must not run a second route check.
            compose.mainClock.advanceTimeBy(15_000L)
            compose.waitForIdle()
            assertEquals("Route checks must stay at one while outage continues", checksAtStart + 1, route.checkedWithTunnel.size)

            stalled.set(false)
            unblockAuxiliary.countDown()
            route.reach = Reach.DIRECT
            assertColdStartRecovers(vm, remote, route, checksAtStart)
        } finally {
            stalled.set(false)
            unblockAuxiliary.countDown()
            vm.viewModelScope.cancel()
        }
    }

    private fun assertColdStartRecovers(vm: AppViewModel, remote: RemoteAccess, route: FakeRoute, checksAtStart: Int) {
        repeat(6) {
            if (vm.cameraStatus.cachedAt == null && remote.status == TunnelStatus.Home) return@repeat
            compose.mainClock.advanceTimeBy(5_000L)
            compose.waitForIdle()
        }
        compose.awaitMain(timeoutMs = 10_000L, what = "cold-start outage recovery") {
            vm.cameraStatus.cachedAt == null && vm.startup.confirmed != null && remote.status == TunnelStatus.Home
        }
        val checksAfterRecovery = route.checkedWithTunnel.size
        assertTrue("At most one outage check plus one feed-recovery check", checksAfterRecovery <= checksAtStart + 2)
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.mainClock.advanceTimeBy(10_000L)
        compose.waitForIdle()
        assertEquals("Zero extra route checks after recovery", checksAfterRecovery, route.checkedWithTunnel.size)
    }

    @Test
    fun slowButWorkingColdStartStaysQuietOnScreenWithZeroExtraRouteChecks() {
        val configCalls = AtomicInteger()
        val profileCalls = AtomicInteger()
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (configCalls.incrementAndGet() == 1) stall() else json(singleCamera)
                "/api/profile" -> if (profileCalls.incrementAndGet() == 1) stall() else json("""{"username":"admin","role":"admin"}""")
                "/api/review" -> json("[]")
                "/api/front/latest.jpg" -> drivewayResponse()
                "/api/version" -> json("0.18.3")
                "/ws" -> MockResponse.Builder().webSocketUpgrade(openSocket()).build()
                else -> json("{}")
            }
        }
        val (vm, remote, route) = prepareCachedStart("cold-slow-working.preferences_pb")
        compose.setContent { FrigateTheme { App(vm) } }

        compose.awaitMain { remote.status == TunnelStatus.Home && vm.snapshots["front"].frame != null && configCalls.get() >= 1 }
        val checksAtStart = route.checkedWithTunnel.size

        // First attempt stalls and times out at 10 s, then confirming retry immediately succeeds: no notice ever drawn.
        compose.awaitMain(timeoutMs = 20_000L, what = "slow-but-working cold start recovers on confirming retry") {
            configCalls.get() >= 2 && vm.startup.confirmed != null && vm.cameraStatus.cachedAt == null
        }
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Check your VPN connection.", substring = true).assertDoesNotExist()
        assertEquals("Slow-but-working cold start must run zero extra route checks", checksAtStart, route.checkedWithTunnel.size)
    }

    @Test
    fun slowProfileAfterWorkingConfigRetriesWithFullReadTimeoutAndStaysQuiet() {
        val profileCalls = AtomicInteger()
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(singleCamera)
                "/api/profile" -> if (profileCalls.incrementAndGet() == 1) {
                    stall()
                } else {
                    json("""{"username":"admin","role":"admin"}""")
                }
                "/api/review" -> json("[]")
                "/api/front/latest.jpg" -> drivewayResponse()
                "/api/version" -> json("0.18.3")
                "/ws" -> MockResponse.Builder().webSocketUpgrade(openSocket()).build()
                else -> json("{}")
            }
        }
        val (vm, remote, route) = prepareCachedStart("cold-slow-profile.preferences_pb")
        compose.setContent { FrigateTheme { App(vm) } }

        compose.awaitMain { remote.status == TunnelStatus.Home && profileCalls.get() >= 1 }
        val checksAtStart = route.checkedWithTunnel.size

        // First quickProfile (10 s) times out while config already answered 200; automatic 30 s fallback succeeds cleanly.
        compose.awaitMain(timeoutMs = 20_000L, what = "slow profile fallback completes") {
            profileCalls.get() >= 2 && vm.startup.confirmed != null && vm.cameraStatus.cachedAt == null
        }
        assertEquals(0, vm.cameraStatus.consecutiveTimeouts)
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        assertEquals("Slow profile with working config must run zero extra route checks", checksAtStart, route.checkedWithTunnel.size)
    }

    @Test
    fun coldStartImmediateConfirmingRetryOnlyFiresWhenConfigTimedOut() = runTest {
        val store = testSettingsStore(File(temp.root, "cold-retry-unit.preferences_pb"), this)
        val settings = ServerSettings(baseUrl = "http://192.168.1.20:5000/")
        val front = Camera("front", "Front", 0, true, emptyMap(), 16, 9)
        val retries = AtomicInteger()
        val startup = CameraStartup(store.startup, Snapshots()) { retries.incrementAndGet() }
        startup.begin(settings, StartupGrid(settings.pictureOwner, 1_000L, listOf(front)), this)

        // Config + profile both timed out -> immediate 0 ms confirming retry.
        startup.readStarted(silent = true)
        startup.update(settings, Remote.Failed(Failure.Timeout), Remote.Failed(Failure.Timeout), foreground = true)
        assertEquals(1, startup.status.consecutiveTimeouts)
        assertNotNull(startup.status.cachedAt)
        runCurrent()
        assertEquals(1, retries.get())

        // Second timeout backs off normally instead of spinning.
        startup.readStarted(silent = true)
        startup.update(settings, Remote.Failed(Failure.Timeout), Remote.Failed(Failure.Timeout), foreground = true)
        assertEquals(2, startup.status.consecutiveTimeouts)
        runCurrent()
        assertEquals(1, retries.get())
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(2, retries.get())

        // Negative case: when config is Ready and only profile timed out, immediate 0 ms retry does NOT fire (waits 5 s backoff).
        val profileOnlyRetries = AtomicInteger()
        val profileOnlyStartup = CameraStartup(store.startup, Snapshots()) { profileOnlyRetries.incrementAndGet() }
        profileOnlyStartup.begin(settings, StartupGrid(settings.pictureOwner, 1_000L, listOf(front)), this)
        profileOnlyStartup.readStarted(silent = true)
        profileOnlyStartup.update(
            settings,
            Remote.Ready(ServerConfig(listOf(front), emptySet())),
            Remote.Failed(Failure.Timeout),
            foreground = true,
        )
        assertEquals(1, profileOnlyStartup.status.consecutiveTimeouts)
        runCurrent()
        assertEquals("Profile-only timeout with working config must not trigger immediate 0 ms retry", 0, profileOnlyRetries.get())
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(1, profileOnlyRetries.get())
    }
}
