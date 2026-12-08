package com.jtn.frigateviewer.ui

import android.graphics.BitmapFactory
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Profile
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerConfig
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.StartupGrid
import com.jtn.frigateviewer.data.TunnelSettings
import com.jtn.frigateviewer.data.buildHttpClient
import com.jtn.frigateviewer.data.pictureOwner
import com.jtn.frigateviewer.data.profile
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.ObservedOutage
import com.jtn.frigateviewer.tunnel.OriginAnswer
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelLog
import com.jtn.frigateviewer.tunnel.TunnelStatus
import com.jtn.frigateviewer.tunnel.tunnelFile
import com.jtn.frigateviewer.tunnel.tunnelReport
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
import kotlinx.serialization.json.JsonPrimitive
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
 * End-to-end checks for AN70: plain Connection log wording (keeping route detail in reports),
 * plain external-VPN Settings wording, Review-only failures staying off Cameras/Settings with
 * zero route checks, and fast cold-start outage confirmation with preloaded pictures.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionWordingAndOutageTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val main = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private val singleCamera = """{"cameras":{"front":{"friendly_name":"Front"}},"go2rtc":{"streams":{}}}"""

    @After
    fun tearDown() {
        main.cancel()
        scope.cancel()
    }

    private fun json(body: String, code: Int = 200) = MockResponse.Builder().code(code).body(body).build()

    private fun drivewayResponse() = MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()

    private fun activitySocket(holder: AtomicReference<WebSocket?> = AtomicReference()): WebSocketListener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            holder.set(webSocket)
            val payload = """{"front":{"motion":true,"objects":[{"label":"person"},{"label":"car"}]}}"""
            webSocket.send("""{"topic":"camera_activity","payload":${JsonPrimitive(payload)}}""")
        }
    }

    @Test
    fun connectionLogUsesPlainWordingOnScreenAndKeepsRouteDetailsInReport() {
        val store = testSettingsStore(File(temp.root, "log-wording.preferences_pb"), scope)
        val url = "http://192.168.1.20:5000/"
        runBlocking {
            store.save(ServerSettings(baseUrl = url))
            store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = true))
        }
        val route = FakeRoute(Reach.NOT_DIRECT).apply { packet = { OriginAnswer.SIGN_IN } }
        val remote = RemoteAccess(main, store, FakeBackend(), route, "com.jtn.frigateviewer", handshakeMs = 100).also { it.start() }
        remote.foreground()
        compose.setContent { TunnelLogScreen(remote, url, onBack = {}) }
        compose.awaitMain { remote.status == TunnelStatus.Connected && remote.log.entries.any { it.text == "Frigate answered" } }
        compose.runOnIdle {
            remote.observations.picture(remote.routeGeneration)
            remote.outage.reportObserved(ObservedOutage.UNCONFIRMED, remote.networkGeneration)
        }
        compose.waitForIdle()

        val onScreenLines = remote.log.entries.map { it.text }
        assertTrue("Expected plain Frigate answered line: $onScreenLines", "Frigate answered" in onScreenLines)
        assertTrue("Expected plain Camera picture loaded line: $onScreenLines", "Camera picture loaded" in onScreenLines)
        assertFalse("Must not log 'Server requires a login': $onScreenLines", onScreenLines.any { "login" in it.lowercase() })
        assertFalse(
            "Must not show 'route N' jargon on screen: $onScreenLines",
            onScreenLines.any { Regex("""route \d+""").containsMatchIn(it) },
        )

        // On-screen Connection log hides "Server requires a login" and "route N", while showing the outage status.
        compose.onNodeWithText("Server requires a login", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Can't reach Frigate").assertIsDisplayed()
        compose.onNodeWithText("Away from home, connected through the tunnel.").assertDoesNotExist()

        // The copied/shared report keeps debugging details (route generation, login-protected, observed outage).
        val report = tunnelReport(remote, url, about = emptyList(), libraryLines = emptyList())
        assertTrue("Report should keep route detail: $report", "route " in report)
        assertTrue("Report should note login-protected probe: $report", "login-protected" in report)
        assertTrue("Report should include observed outage: $report", "Observed outage: UNCONFIRMED" in report)
    }

    @Test
    fun connectionLogHeaderMatchesExternalVpnOutageAndHidesTunnelDown() {
        val store = testSettingsStore(File(temp.root, "log-external.preferences_pb"), scope)
        val url = "http://192.168.1.20:5000/"
        runBlocking {
            store.save(ServerSettings(baseUrl = url))
            store.tunnelPreferences.setExternalVpn(true)
        }
        val route = FakeRoute(Reach.DIRECT, otherVpn = false)
        val remote = RemoteAccess(main, store, FakeBackend(), route, "com.jtn.frigateviewer", handshakeMs = 100).also { it.start() }
        remote.foreground()
        compose.setContent { TunnelLogScreen(remote, url, onBack = {}) }
        compose.awaitText("Frigate is reachable.")
        compose.runOnIdle { remote.observations.picture(remote.routeGeneration) }
        compose.awaitText("Camera picture loaded")
        compose.onNodeWithText("Tunnel down").assertDoesNotExist()
        compose.onNodeWithText("tunnel is off", substring = true).assertDoesNotExist()

        // During an observed transport outage, the top header agrees with Settings and hides stale observations.
        compose.runOnIdle { remote.outage.reportObserved(ObservedOutage.UNREACHABLE, remote.networkGeneration) }
        compose.awaitText("Frigate is unreachable. Check your VPN connection.")
        compose.onNodeWithText("Frigate is reachable.").assertDoesNotExist()
        compose.onNodeWithText("Tunnel down").assertDoesNotExist()
        assertEquals(
            "Frigate is unreachable. Check your VPN connection.",
            remote.displayStatus.english(),
        )

        // When the outage clears, the header returns to the plain reachable line.
        compose.runOnIdle { remote.outage.reportObserved(ObservedOutage.NONE) }
        compose.awaitText("Frigate is reachable.")
    }

    @Test
    fun externalVpnAndWireGuardStatusesUsePlainWordingForEveryState() {
        val store = testSettingsStore(File(temp.root, "status-wording.preferences_pb"), scope)
        val url = "http://192.168.1.20:5000/"
        runBlocking {
            store.save(ServerSettings(baseUrl = url))
            store.tunnelPreferences.setExternalVpn(true)
        }
        val route = FakeRoute(Reach.DIRECT, otherVpn = false)
        val remote = RemoteAccess(main, store, FakeBackend(), route, "com.jtn.frigateviewer", handshakeMs = 100).also { it.start() }
        remote.foreground()
        compose.awaitMain { remote.status == TunnelStatus.Home }
        assertEquals("Frigate is reachable.", remote.displayStatus.english())
        assertFalse("tunnel" in remote.displayStatus.english().lowercase())

        // External VPN active -> plain VPN reachable line.
        route.otherVpn = true
        compose.runOnIdle { remote.check() }
        compose.awaitMain { remote.status == TunnelStatus.OtherVpn }
        assertEquals("Frigate is reachable through your VPN.", remote.displayStatus.english())
        assertFalse("tunnel" in remote.displayStatus.english().lowercase())

        // Observed server error vs transport outage while "Use another VPN app" is on.
        compose.runOnIdle { remote.outage.reportObserved(ObservedOutage.UNCONFIRMED, remote.networkGeneration) }
        assertEquals("Can't reach Frigate", remote.displayStatus.english())
        compose.runOnIdle { remote.outage.reportObserved(ObservedOutage.UNREACHABLE, remote.networkGeneration) }
        assertEquals("Frigate is unreachable. Check your VPN connection.", remote.displayStatus.english())
        compose.runOnIdle { remote.outage.reportObserved(ObservedOutage.NONE) }

        // Backgrounded -> plain inactive line without mentioning a WireGuard tunnel.
        compose.runOnIdle { remote.background() }
        compose.awaitMain { remote.status == TunnelStatus.Inactive }
        assertEquals("Connection checks resume when the app opens.", remote.displayStatus.english())

        // Switch off "Use another VPN app" and import WireGuard: WireGuard statuses explain the tunnel clearly.
        runBlocking {
            store.tunnelPreferences.setExternalVpn(false)
            store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = true))
        }
        route.otherVpn = false
        compose.runOnIdle { remote.foreground() }
        compose.awaitMain { !remote.externalVpn && remote.status == TunnelStatus.Home }
        assertEquals("The server answers directly, so the tunnel is off.", remote.displayStatus.english())

        // Built-in WireGuard user in an observed outage gets "Can't reach Frigate", not external VPN advice.
        compose.runOnIdle { remote.outage.reportObserved(ObservedOutage.UNREACHABLE, remote.networkGeneration) }
        assertEquals("Can't reach Frigate", remote.displayStatus.english())
    }

    @Test
    fun reviewOnly503KeepsCamerasAndSettingsCleanWithZeroRouteChecks() {
        val reviewDown = AtomicBoolean(false)
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(singleCamera)
                "/api/review" -> if (reviewDown.get()) json("{}", 503) else json("[]")
                "/api/front/latest.jpg" -> drivewayResponse()
                "/api/version" -> json("0.18.3")
                "/ws" -> MockResponse.Builder().webSocketUpgrade(activitySocket()).build()
                else -> json("{}")
            }
        }
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, "review-only-clean.preferences_pb"), scope)
        val url = server.server.url("/").toString()
        runBlocking {
            store.save(ServerSettings(baseUrl = url, noLoginConfirmed = setOf(FrigateApi.normalizeBaseUrl(url))))
            store.tunnelPreferences.setExternalVpn(true)
        }
        val route = FakeRoute(Reach.DIRECT, otherVpn = false)
        val remote = RemoteAccess(main, store, FakeBackend(), route, "com.jtn.frigateviewer", handshakeMs = 100).also { it.start() }
        remote.foreground()
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        compose.setContent { FrigateTheme { App(vm) } }
        compose.awaitMain {
            vm.startup.confirmed != null &&
                vm.reviews is Remote.Ready &&
                vm.feed.connected &&
                vm.feed.activity["front"]?.motion == true &&
                remote.status == TunnelStatus.Home
        }
        val checksBefore = route.checkedWithTunnel.size

        // Only /api/review fails with 503 while cameras, pictures, and live feed stay healthy.
        reviewDown.set(true)
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitMain { vm.reviewStore.cachedAt != null && !vm.refreshingReviews }

        // Cameras stays clean with live badges and zero extra route checks.
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onNodeWithText("PERSON +1", useUnmergedTree = true).assertIsDisplayed()
        assertEquals("Review-only 503 must not trigger route checks", checksBefore, route.checkedWithTunnel.size)

        // Settings stays healthy (never "Can't reach Frigate").
        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        compose.awaitText("Frigate is reachable.")
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        assertEquals(checksBefore, route.checkedWithTunnel.size)

        // Review shows Review's own wording, not "Can't reach Frigate".
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitText("Couldn't update", substring = true)
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()

        // Camera detail also uses Review's own wording, not "Can't reach Frigate".
        compose.runOnIdle { vm.nav.openCamera("front") }
        compose.awaitText("Couldn't update", substring = true)
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()

        // When /api/review recovers, Retry clears the Review notice cleanly.
        reviewDown.set(false)
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain { vm.reviewStore.activityNotice == null && !vm.refreshingReviews }
        assertEquals(checksBefore, route.checkedWithTunnel.size)
    }

    @Test
    fun coldStartWithSavedGridPreloadsPicturesAvoidsSpinnerAndConfirmsQuickly() {
        val holdFirst = CountDownLatch(1)
        val firstConfigStarted = CountDownLatch(1)
        val configCalls = AtomicInteger()
        val profileCalls = AtomicInteger()
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> {
                    val call = configCalls.incrementAndGet()
                    if (call == 1) {
                        firstConfigStarted.countDown()
                        check(holdFirst.await(10, TimeUnit.SECONDS))
                    }
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                }
                "/api/profile" -> {
                    profileCalls.incrementAndGet()
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                }
                "/api/review" -> MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                "/api/front/latest.jpg" -> MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                "/ws" -> MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                else -> json("{}")
            }
        }
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, "cold-start-outage.preferences_pb"), scope)
        store.startup.frames.directory = temp.newFolder()
        val url = server.server.url("/").toString()
        runBlocking {
            val owner = store.save(ServerSettings(baseUrl = url, noLoginConfirmed = setOf(FrigateApi.normalizeBaseUrl(url))))
            store.tunnelPreferences.setExternalVpn(true)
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
        val route = FakeRoute(Reach.NOT_DIRECT, otherVpn = false)
        val remote = RemoteAccess(main, store, FakeBackend(), route, "com.jtn.frigateviewer", handshakeMs = 100).also { it.start() }
        remote.foreground()
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        compose.setContent { FrigateTheme { App(vm) } }

        try {
            // Saved picture is preloaded immediately while waiting on the network, with no pull-to-refresh spinner or "Checking activity…".
            assertTrue("Cold-start config read should begin", firstConfigStarted.await(5, TimeUnit.SECONDS))
            compose.awaitMain { vm.snapshots["front"].frame != null }
            assertFalse("Cold start with saved grid must not spin pull-to-refresh", vm.cameraStatus.refreshing)
            compose.onNodeWithText("Checking activity…").assertDoesNotExist()
            compose.onNode(hasContentDescription("Front", substring = true)).assertIsDisplayed()
        } finally {
            holdFirst.countDown()
        }

        // Once the outage confirms, Cameras shows one "Can't reach Frigate" notice and runs at most one automatic route check.
        compose.awaitText("Can't reach Frigate", substring = true)
        compose.onAllNodesWithText("Can't reach Frigate", substring = true).let { nodes ->
            assertEquals(1, nodes.fetchSemanticsNodes().size)
        }
        assertTrue("Profile read should run in parallel during cached cold start", profileCalls.get() >= 1)
        assertTrue(
            "Cold-start outage must run at most one route check, got ${route.checkedWithTunnel.size}",
            route.checkedWithTunnel.size <= 1,
        )
    }

    @Test
    fun coldStartConfirmingTimeoutRetryRunsImmediatelyAndQuickProfileUsesShortTimeout() = runTest {
        // 1. Verify quickProfile uses the 10 s quick timeout while default profile stays at 30 s.
        val timeouts = CopyOnWriteArrayList<Pair<String, Int>>()
        val client = buildHttpClient(null, pin = null).newBuilder()
            .addInterceptor { chain ->
                timeouts += chain.request().url.encodedPath to chain.readTimeoutMillis()
                chain.proceed(chain.request())
            }
            .build()
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) =
                json("""{"username":"admin","role":"admin"}""")
        }
        val api = FrigateApi(client, server.server.url("/").toString())
        api.profile(quickRead = true)
        api.profile(quickRead = false)
        assertEquals(listOf("/api/profile" to 10_000, "/api/profile" to 30_000), timeouts.toList())

        // 2. Verify cold start with a saved grid schedules its confirming retry immediately (0 ms delay) after the first timeout,
        // so two 10 s timeouts confirm in ~20 s instead of ~25-32 s, while staying quiet after the first timeout.
        val store = testSettingsStore(File(temp.root, "cold-retry.preferences_pb"), this)
        val settings = ServerSettings(baseUrl = "http://192.168.1.20:5000/")
        val front = Camera("front", "Front", 0, true, emptyMap(), 16, 9)
        val retries = AtomicInteger()
        val startup = CameraStartup(store.startup, Snapshots()) { retries.incrementAndGet() }
        startup.begin(settings, StartupGrid(settings.pictureOwner, 1_000L, listOf(front)), this)
        startup.readStarted(silent = true)
        startup.update(settings, Remote.Failed(Failure.Timeout), Remote.Failed(Failure.Timeout), foreground = true)
        assertEquals(1, startup.status.consecutiveTimeouts)
        assertNotNull(startup.status.cachedAt)
        runCurrent()
        assertEquals("First cold-start timeout should trigger immediate confirming retry", 1, retries.get())

        // Subsequent retries after confirmation back off normally instead of spinning.
        startup.readStarted(silent = true)
        startup.update(settings, Remote.Failed(Failure.Timeout), Remote.Failed(Failure.Timeout), foreground = true)
        assertEquals(2, startup.status.consecutiveTimeouts)
        runCurrent()
        assertEquals("Second timeout must wait for normal backoff", 1, retries.get())
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(2, retries.get())

        // Verify TunnelLog keeps display text clean while preserving reportDetail.
        val log = TunnelLog(repeatMs = 0)
        log.add("Direct check: not reached", reportDetail = "2500 ms, route 3")
        assertEquals("Direct check: not reached", log.entries.single().text)
        assertEquals("Direct check: not reached (2500 ms, route 3)", log.entries.single().reportText)
    }

    @Test
    fun slowButWorkingColdStartRecoversQuietlyWithoutShowingOutageNotice() = runTest {
        val store = testSettingsStore(File(temp.root, "slow-ok.preferences_pb"), this)
        val settings = ServerSettings(baseUrl = "http://192.168.1.20:5000/")
        val front = Camera("front", "Front", 0, true, emptyMap(), 16, 9)
        val retries = AtomicInteger()
        val startup = CameraStartup(store.startup, Snapshots()) { retries.incrementAndGet() }
        startup.begin(settings, StartupGrid(settings.pictureOwner, 1_000L, listOf(front)), this)
        val feed = LiveFeed(api = { null }, onReview = {}, onCommands = {}, onReconnect = {})

        // First read times out: still unconfirmed, so no outage notice is shown yet.
        startup.readStarted(silent = true)
        startup.update(settings, Remote.Failed(Failure.Timeout), Remote.Failed(Failure.Timeout), foreground = true)
        assertEquals(1, startup.status.consecutiveTimeouts)
        assertTrue(startup.status.isUnconfirmedTimeout(feed))

        // Confirming retry succeeds: cachedAt clears cleanly and cameras are confirmed.
        startup.readStarted(silent = true)
        startup.update(
            settings,
            Remote.Ready(ServerConfig(listOf(front), emptySet())),
            Remote.Ready(Profile("admin", "admin", null)),
            foreground = true,
        )
        assertEquals(null, startup.status.cachedAt)
        assertEquals(listOf(front), startup.confirmed)
        assertEquals(0, startup.status.consecutiveTimeouts)
    }
}
