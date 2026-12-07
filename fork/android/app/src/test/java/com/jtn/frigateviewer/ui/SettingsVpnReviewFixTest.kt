package com.jtn.frigateviewer.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.buildHttpClient
import com.jtn.frigateviewer.tunnel.DirectRoute
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Probe
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelStatus
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * AN67 review follow-up regressions: Settings slow recovery polling while LiveFeed is backed off,
 * clearing outage guards on every live success (including after 503), single route check on
 * WiFiman return, typed-address recheck skip and steady sign-in error, mid-connect LiveFeed wake
 * keeping the normal short pause, and Review header order on failed older-page loads.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class SettingsVpnReviewFixTest {
    @get:Rule(order = 0)
    val temp = TemporaryFolder()

    @get:Rule(order = 1)
    val server = MockWebServerRule()

    @get:Rule(order = 2)
    val compose = createComposeRule()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val singleCamera = """{"cameras":{"front":{"friendly_name":"Front"}},"go2rtc":{"streams":{}}}"""

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun settingsSlowRecoveryPollClearsOutageWithinTwentySecondsWhileFeedIsInLongBackoff() {
        val offline = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val configCalls = AtomicInteger()
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> {
                    configCalls.incrementAndGet()
                    if (offline.get()) {
                        MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                    } else {
                        json(singleCamera)
                    }
                }
                "/api/review" -> if (offline.get()) {
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                } else {
                    json("[]")
                }
                "/api/version" -> json("0.18.3")
                "/ws" -> {
                    wsAttempts.incrementAndGet()
                    if (offline.get()) {
                        MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                    } else {
                        MockResponse.Builder().webSocketUpgrade(openSocket(socket)).build()
                    }
                }
                else -> json("{}")
            }
        }
        val (vm, remote, route) = appWithRemote("settings-slow-poll.preferences_pb", externalVpn = true)
        compose.awaitMain { vm.startup.confirmed != null && remote.status == TunnelStatus.Home && vm.feed.connected }
        val checksBeforeOutage = route.checkedWithTunnel.size

        // Outage starts on Review so RemoteAccess enters ExternalUnavailable with no CameraStartup retry running,
        // and LiveFeed backs off into a 32 s sleep.
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        offline.set(true)
        route.reach = Reach.NOT_DIRECT
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        compose.awaitMain { remote.status == TunnelStatus.ExternalUnavailable }
        val after8s = wsAttempts.get()
        compose.mainClock.advanceTimeBy(8_500)
        compose.awaitMain { wsAttempts.get() > after8s }
        val after16s = wsAttempts.get()
        compose.mainClock.advanceTimeBy(16_500)
        compose.awaitMain { wsAttempts.get() > after16s }
        assertEquals(checksBeforeOutage + 1, route.checkedWithTunnel.size)

        // Open Settings while LiveFeed is sleeping for 32 s and server recovers immediately.
        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        compose.awaitText("Frigate is unreachable. Check your VPN connection.")
        val callsBeforeRecover = configCalls.get()
        offline.set(false)

        // Advance only 16 s (well under LiveFeed's 32 s sleep): Settings' slow recovery poll clears the outage with zero route checks.
        compose.mainClock.advanceTimeBy(16_000)
        compose.awaitMain(what = "Settings slow poll recovers within ~15-20s") {
            remote.status == TunnelStatus.Home && vm.cameraStatus.cachedAt == null
        }
        compose.awaitText("The server answers directly, so the tunnel is off.")
        assertEquals("No extra route check during Settings slow recovery poll", checksBeforeOutage + 1, route.checkedWithTunnel.size)
        assertTrue(
            "Expected bounded silent camera reads, got ${configCalls.get() - callsBeforeRecover}",
            configCalls.get() - callsBeforeRecover in 1..3,
        )
    }

    @Test
    fun outageGuardClearsAfter503RecoveryOnSettingsSoNextOutageOnCamerasGetsRouteCheck() {
        val mode = AtomicReference("ok")
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> when (mode.get()) {
                    "503" -> json("{}", 503)
                    "offline" -> MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                    else -> json(singleCamera)
                }
                "/api/review" -> when (mode.get()) {
                    "503" -> json("{}", 503)
                    "offline" -> MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                    else -> json("[]")
                }
                "/api/version" -> json("0.18.3")
                "/ws" -> {
                    wsAttempts.incrementAndGet()
                    when (mode.get()) {
                        "503" -> json("{}", 503)
                        "offline" -> MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                        else -> MockResponse.Builder().webSocketUpgrade(openSocket(socket)).build()
                    }
                }
                else -> json("{}")
            }
        }
        val (vm, remote, route) = appWithRemote("guard-after-503.preferences_pb", externalVpn = true)
        compose.awaitMain { vm.startup.confirmed != null && remote.status == TunnelStatus.Home && vm.feed.connected }
        val checksBefore = route.checkedWithTunnel.size

        // Outage A: 503 on Cameras triggers one route check that returns ORIGIN_ERROR, leaving status Home with outageChecked armed.
        mode.set("503")
        route.reach = Reach.ORIGIN_ERROR
        compose.runOnIdle { vm.refreshCameras() }
        compose.awaitMain { route.checkedWithTunnel.size == checksBefore + 1 && vm.cameraStatus.cachedAt != null }
        assertEquals(TunnelStatus.Home, remote.status)

        // Move to Settings and recover there: live success must disarm outageChecked with zero extra route checks.
        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        compose.awaitText("Can't reach Frigate")
        mode.set("ok")
        route.reach = Reach.DIRECT
        compose.mainClock.advanceTimeBy(16_000)
        compose.awaitMain { vm.cameraStatus.cachedAt == null }
        compose.awaitText("The server answers directly, so the tunnel is off.")
        assertEquals(checksBefore + 1, route.checkedWithTunnel.size)

        // Outage B starts on Settings (no route check while on Settings), then user opens Cameras -> gets its one automatic route check.
        mode.set("offline")
        route.reach = Reach.NOT_DIRECT
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        compose.awaitText("Frigate is unreachable. Check your VPN connection.")
        assertEquals(checksBefore + 1, route.checkedWithTunnel.size)

        compose.runOnIdle { vm.nav.tab = Tab.CAMERAS }
        compose.awaitMain { remote.status == TunnelStatus.ExternalUnavailable }
        assertEquals("Outage B on Cameras must still get one automatic route check", checksBefore + 2, route.checkedWithTunnel.size)
    }

    @Test
    fun returningFromWiFimanWhileStillUnreachableRunsExactlyOneRouteCheck() {
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) =
                MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
        }
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, "wifiman-one-check.preferences_pb"), scope)
        val url = server.server.url("/").toString()
        runBlocking {
            store.save(
                ServerSettings(
                    baseUrl = url,
                    signedOut = true,
                    noLoginConfirmed = setOf(FrigateApi.normalizeBaseUrl(url)),
                ),
            )
            store.tunnelPreferences.setExternalVpn(true)
        }
        val route = FakeRoute(Reach.NOT_DIRECT)
        val remote = RemoteAccess(scope, store, FakeBackend(), route, "test.viewer")
        remote.foreground()
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = registry
        }
        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                FrigateTheme { App(vm) }
            }
        }
        compose.awaitMain { vm.loaded && remote.status == TunnelStatus.ExternalUnavailable }

        // Initial failed Connect displays error + Open WiFiman.
        compose.onNodeWithText("Connect").performScrollTo().performClick()
        compose.awaitMain { vm.loginError != null && !vm.loggingIn }
        val checksBeforeWiFiman = route.checkedWithTunnel.size

        // Open WiFiman and return while still unreachable: RouteActions checks once and replay skips the second check.
        compose.onNodeWithText("Open WiFiman").performScrollTo().performClick()
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.RESUMED }
        compose.awaitMain { route.checkedWithTunnel.size == checksBeforeWiFiman + 1 && !vm.loggingIn }
        compose.waitForIdle()
        assertEquals(
            "Returning from WiFiman while still unreachable must run only one route check",
            checksBeforeWiFiman + 1,
            route.checkedWithTunnel.size,
        )
    }

    @Test
    fun connectKeepsErrorSteadyDuringRecheckAndSkipsProbeWhenTypedAddressChanged() {
        val offline = AtomicBoolean(true)
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when {
                offline.get() -> MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                request.url.encodedPath == "/api/fork/app/config" -> json(singleCamera)
                request.url.encodedPath == "/api/review" -> json("[]")
                request.url.encodedPath == "/api/version" -> json("0.18.3")
                else -> json("{}")
            }
        }
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, "signin-steady.preferences_pb"), scope)
        val savedUrl = "https://old.frigate.invalid/"
        val liveUrl = server.server.url("/").toString()
        runBlocking {
            store.save(
                ServerSettings(
                    baseUrl = savedUrl,
                    signedOut = true,
                    noLoginConfirmed = setOf(
                        FrigateApi.normalizeBaseUrl(savedUrl),
                        FrigateApi.normalizeBaseUrl(liveUrl),
                    ),
                ),
            )
            store.tunnelPreferences.setExternalVpn(true)
        }
        val gated = gatedRoute()
        val remote = RemoteAccess(scope, store, FakeBackend(), gated.route, "test.viewer")
        remote.foreground()
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        compose.setContent { FrigateTheme { App(vm) } }
        compose.awaitMain { vm.loaded && remote.status == TunnelStatus.ExternalUnavailable }

        // First Connect fails and shows the red error.
        compose.onNodeWithText("Connect").performScrollTo().performClick()
        compose.awaitMain { vm.loginError != null && !vm.loggingIn }
        val firstError = requireNotNull(vm.loginError).english()

        // Tapping Connect again with the same address holds on the route probe: the red error stays visible while checking.
        val gate = CompletableDeferred<Unit>()
        val entered = CountDownLatch(1)
        gated.gate.set(gate)
        gated.entered.set(entered)
        try {
            compose.onNodeWithText("Connect").performScrollTo().performClick()
            assertTrue("Expected route recheck to start for unchanged address", entered.await(5, TimeUnit.SECONDS))
            compose.waitForIdle()
            assertTrue(vm.loggingIn)
            assertNotNull("Red error must remain steady while rechecking", vm.loginError)
            compose.onNodeWithText(firstError).assertIsDisplayed()
        } finally {
            gated.gate.set(null)
            gated.entered.set(null)
            gate.complete(Unit)
        }
        compose.awaitMain { !vm.loggingIn }

        // Typing a different address skips probing the stale saved address and signs in directly.
        offline.set(false)
        val checksBeforeChangedAddress = gated.inner.checkedWithTunnel.size
        compose.onNodeWithText("Server address").performScrollTo().performTextReplacement(liveUrl.trimEnd('/'))
        compose.onNodeWithText("Connect").performScrollTo().performClick()
        compose.awaitMain { vm.session != null }
        assertEquals(
            "Connect must not probe the old saved address when the typed address changed",
            checksBeforeChangedAddress,
            gated.inner.checkedWithTunnel.size,
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun midConnectLiveFeedWakeKeepsShortPauseInsteadOfZeroDelayOrStaleBackoff() = runTest {
        val attempts = AtomicInteger()
        val finishedAttempts = AtomicInteger()
        val holdAttempt = AtomicReference<CountDownLatch?>(null)
        val attemptEntered = AtomicReference<CountDownLatch?>(null)
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                attempts.incrementAndGet()
                attemptEntered.get()?.countDown()
                holdAttempt.get()?.await(5, TimeUnit.SECONDS)
                return json("{}", 503)
            }
        }
        val client = OkHttpClient.Builder().build()
        val api = FrigateApi(client, server.server.url("/").toString())
        val feed = LiveFeed({ api }, onReview = {}, onCommands = { if (it == null) finishedAttempts.incrementAndGet() }, onReconnect = {})
        val job = launch { feed.follow() }
        try {
            // Let attempts 1 and 2 finish failing (pauses 2s -> 4s), then hold attempt 3 mid-connect (next backoff would be 8s).
            runCurrent()
            waitUntilCount(finishedAttempts, 1) { runCurrent() }
            advanceTimeBy(2_100)
            runCurrent()
            waitUntilCount(finishedAttempts, 2) { runCurrent() }
            assertTrue(feed.outageConfirmed)
            val latch = CountDownLatch(1)
            val entered = CountDownLatch(1)
            holdAttempt.set(latch)
            attemptEntered.set(entered)
            advanceTimeBy(4_100)
            runCurrent()
            assertTrue("Attempt 3 should be in flight", entered.await(5, TimeUnit.SECONDS))

            // Wake lands mid-connect, then attempt 3 fails: must not spin at 0 ms, and must retry after the 2 s short pause (not 8 s).
            feed.onServerReachable()
            assertFalse(feed.outageConfirmed)
            holdAttempt.set(null)
            latch.countDown()
            waitUntilCount(finishedAttempts, 3) { runCurrent() }
            assertEquals("Mid-connect wake must not spin at 0 ms", 3, attempts.get())
            advanceTimeBy(1_500)
            runCurrent()
            assertEquals("Mid-connect wake must keep the short pause before retrying", 3, attempts.get())

            advanceTimeBy(1_000)
            runCurrent()
            waitUntilCount(attempts, 4) { runCurrent() }
        } finally {
            holdAttempt.get()?.countDown()
            job.cancel()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun reviewHeaderOrderForFailedOlderPageAndUncappedOtherCameraAlerts() {
        val history = BusyReviewDay(System.currentTimeMillis() / 1000)
        val fail500 = AtomicBoolean(false)
        val vm = compose.showApp(server.server, temp.root, scope) { req ->
            if (req.url.encodedPath == "/api/review") {
                if (fail500.get()) json("{}", 500) else history.page(req)
            } else {
                null
            }
        }
        compose.runOnIdle {
            vm.nav.tab = Tab.REVIEW
            vm.cameraFilter = "driveway"
        }
        compose.awaitMain { vm.reviewStore.listFetches.pageLimitReached && !vm.refreshingReviews }
        val list = compose.onNode(hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
        list.performScrollToIndex(1)

        // Capped day + failed Show older (no top banner): header stays plain without guessing an incomplete other-camera count,
        // and the failed-page row carries the error and single Retry.
        fail500.set(true)
        compose.onNodeWithText("Show older").performClick()
        compose.awaitMain { vm.reviewStore.listFetches.olderFailure != null && !vm.refreshingReviews }
        compose.onNodeWithText("Last 24 hours").assertIsDisplayed()
        compose.onNodeWithText("alerts on other cameras", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Couldn't load older items").assertIsDisplayed()
        compose.onAllNodesWithText("Retry").assertCountEquals(1)

        // When unreviewed items exist on the selected camera with a failed older page, header keeps the count alongside the footer row.
        compose.runOnIdle { vm.cameraFilter = null }
        compose.waitForIdle()
        assertTrue(vm.reviewCounts.unreviewed > 0)
        compose.onNodeWithText("Last 24 hours · ${vm.reviewCounts.unreviewed} to review").assertIsDisplayed()
        list.performScrollToIndex(vm.filteredReviews.size)
        compose.onNodeWithText("Couldn't load older items").assertIsDisplayed()
        compose.onAllNodesWithText("Retry").assertCountEquals(1)

        // Direct check: on an uncapped day with other-camera alerts and an outage notice, other-camera alerts win over the notice.
        fail500.set(false)
        compose.runOnIdle {
            vm.cameraFilter = "driveway"
        }
        val uncappedStore = ReviewStore(scope, onSessionLost = {})
        val nowEpoch = System.currentTimeMillis() / 1000.0
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/review" -> json(
                    """[{"id":"a1","camera":"street","start_time":${nowEpoch - 30},"end_time":null,"has_been_reviewed":false,
                        "severity":"alert","data":{"objects":["person"],"zones":[],"audio":[]},
                        "thumb_path":"/media/frigate/clips/review/a1.webp"}]""",
                )
                else -> json("{}")
            }
        }
        val api = FrigateApi(buildHttpClient(null, null), server.server.url("/").toString())
        runBlocking { uncappedStore.refresh(api)?.join() }
        uncappedStore.cameraFilter = "lot"
        assertEquals(
            "1 alert on other cameras",
            uncappedStore.headerDetail(trackReviews = true, notice = uiText(R.string.status_cant_reach))?.english(),
        )
    }

    private data class GatedRoute(
        val inner: FakeRoute,
        val gate: AtomicReference<CompletableDeferred<Unit>?>,
        val entered: AtomicReference<CountDownLatch?>,
        val route: DirectRoute,
    )

    private fun gatedRoute(): GatedRoute {
        val inner = FakeRoute(Reach.NOT_DIRECT)
        val gate = AtomicReference<CompletableDeferred<Unit>?>(null)
        val entered = AtomicReference<CountDownLatch?>(null)
        val route = object : DirectRoute by inner {
            override suspend fun check(baseUrl: String, ownTunnelUp: Boolean, fingerprint: String?): Probe {
                entered.get()?.countDown()
                gate.get()?.await()
                return inner.check(baseUrl, ownTunnelUp, fingerprint)
            }
        }
        return GatedRoute(inner, gate, entered, route)
    }

    private fun waitUntilCount(counter: AtomicInteger, expected: Int, pump: () -> Unit) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (counter.get() < expected && System.nanoTime() < deadline) {
            pump()
            Thread.sleep(10)
        }
        pump()
        assertTrue("Expected at least $expected, got ${counter.get()}", counter.get() >= expected)
    }

    private fun openSocket(socketRef: AtomicReference<WebSocket?>) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            socketRef.set(webSocket)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
        }
    }

    private fun confirmFeedOutage(
        vm: AppViewModel,
        socket: AtomicReference<WebSocket?>,
        wsAttempts: AtomicInteger,
        expectedSignal: Int,
    ) {
        val beforeDrop = wsAttempts.get()
        socket.get()?.close(1001, "paused")
        compose.awaitMain { !vm.feed.connected }
        compose.mainClock.advanceTimeBy(2_500)
        compose.awaitMain { wsAttempts.get() >= beforeDrop + 1 }
        compose.mainClock.advanceTimeBy(4_500)
        compose.awaitMain { vm.feed.outageSignal >= expectedSignal }
    }

    private fun appWithRemote(
        fileName: String,
        externalVpn: Boolean,
        initialReach: Reach = Reach.DIRECT,
    ): Triple<AppViewModel, RemoteAccess, FakeRoute> {
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, fileName), scope)
        runBlocking {
            store.save(ServerSettings(baseUrl = server.server.url("/").toString()))
            if (externalVpn) store.tunnelPreferences.setExternalVpn(true)
        }
        val route = FakeRoute(initialReach)
        val remote = RemoteAccess(scope, store, FakeBackend(), route, "test.viewer")
        remote.foreground()
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        compose.setContent { FrigateTheme { App(vm) } }
        return Triple(vm, remote, route)
    }
}
