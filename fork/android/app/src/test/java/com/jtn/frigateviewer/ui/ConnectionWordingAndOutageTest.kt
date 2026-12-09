package com.jtn.frigateviewer.ui

import android.graphics.BitmapFactory
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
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
import com.jtn.frigateviewer.tunnel.startTunnel
import com.jtn.frigateviewer.tunnel.tunnelFile
import com.jtn.frigateviewer.tunnel.tunnelReport
import com.jtn.frigateviewer.waitUntil
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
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
import kotlinx.coroutines.runBlocking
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

/**
 * End-to-end checks for AN70 wording, Connection log/report split, external VPN statuses,
 * Review-only isolation, and Review-first outage detection when the live feed never confirms.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionWordingAndOutageTest {
    @get:Rule(order = 0)
    val temp = TemporaryFolder()

    @get:Rule(order = 1)
    val server = MockWebServerRule()

    @get:Rule(order = 2)
    val compose = createComposeRule()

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

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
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

        compose.onNodeWithText("Server requires a login", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Can't reach Frigate").assertIsDisplayed()
        compose.onNodeWithText("Away from home, connected through the tunnel.").assertDoesNotExist()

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

        compose.runOnIdle { remote.outage.reportObserved(ObservedOutage.UNREACHABLE, remote.networkGeneration) }
        compose.awaitText("Frigate is unreachable. Check your VPN connection.")
        compose.onNodeWithText("Frigate is reachable.").assertDoesNotExist()
        compose.onNodeWithText("Tunnel down").assertDoesNotExist()
        assertEquals("Frigate is unreachable. Check your VPN connection.", remote.displayStatus.english())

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

        route.otherVpn = true
        compose.runOnIdle { remote.check() }
        compose.awaitMain { remote.status == TunnelStatus.OtherVpn }
        assertEquals("Frigate is reachable through your VPN.", remote.displayStatus.english())
        assertFalse("tunnel" in remote.displayStatus.english().lowercase())

        compose.runOnIdle { remote.outage.reportObserved(ObservedOutage.UNCONFIRMED, remote.networkGeneration) }
        assertEquals("Can't reach Frigate", remote.displayStatus.english())
        compose.runOnIdle { remote.outage.reportObserved(ObservedOutage.UNREACHABLE, remote.networkGeneration) }
        assertEquals("Frigate is unreachable. Check your VPN connection.", remote.displayStatus.english())
        compose.runOnIdle { remote.outage.reportObserved(ObservedOutage.NONE) }

        // N4: manual tunnel start while "Use another VPN app" is on falls back to "Can't reach Frigate", not external VPN advice.
        runBlocking { store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = false)) }
        route.otherVpn = false
        route.reach = Reach.NOT_DIRECT
        compose.runOnIdle { remote.startTunnel(force = true) }
        compose.awaitMain { remote.status == TunnelStatus.Connected && remote.externalVpn }
        compose.runOnIdle { remote.outage.reportObserved(ObservedOutage.UNREACHABLE, remote.networkGeneration) }
        assertEquals("Can't reach Frigate", remote.displayStatus.english())
        compose.runOnIdle { remote.outage.reportObserved(ObservedOutage.NONE) }

        compose.runOnIdle { remote.background() }
        compose.awaitMain { remote.status == TunnelStatus.Inactive }
        assertEquals("Connection checks resume when the app opens.", remote.displayStatus.english())

        runBlocking {
            store.tunnelPreferences.setExternalVpn(false)
            store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = true))
        }
        route.reach = Reach.DIRECT
        compose.runOnIdle { remote.foreground() }
        compose.awaitMain { !remote.externalVpn && remote.status == TunnelStatus.Home }
        assertEquals("The server answers directly, so the tunnel is off.", remote.displayStatus.english())

        compose.runOnIdle { remote.outage.reportObserved(ObservedOutage.UNREACHABLE, remote.networkGeneration) }
        assertEquals("Can't reach Frigate", remote.displayStatus.english())
    }

    @Test
    fun routeHelpUsesExternalVpnCheckingWordingWhenExternalVpnIsOn() {
        val store = testSettingsStore(File(temp.root, "route-help-checking.preferences_pb"), scope)
        val url = "http://192.168.1.20:5000/"
        runBlocking {
            store.save(ServerSettings(baseUrl = url))
            store.tunnelPreferences.setExternalVpn(true)
        }
        val gate = CompletableDeferred<Unit>()
        val route = object : com.jtn.frigateviewer.tunnel.DirectRoute by FakeRoute(Reach.DIRECT) {
            override suspend fun check(baseUrl: String, ownTunnelUp: Boolean, fingerprint: String?): com.jtn.frigateviewer.tunnel.Probe {
                gate.await()
                return com.jtn.frigateviewer.tunnel.Probe(Reach.DIRECT, "ok", false, OriginAnswer.VERSION)
            }
        }
        val remote = RemoteAccess(main, store, FakeBackend(), route, "com.jtn.frigateviewer", handshakeMs = 100).also { it.start() }
        remote.foreground()
        compose.setContent {
            FrigateTheme {
                RouteHelp(remote, centered = true, shortUnreachable = true)
            }
        }
        try {
            compose.awaitText("Checking whether Frigate is reachable…")
            compose.onNodeWithText("answers directly", substring = true).assertDoesNotExist()
        } finally {
            gate.complete(Unit)
        }
    }

    private fun appWithExternalVpn(name: String, initialReach: Reach = Reach.DIRECT): Triple<AppViewModel, RemoteAccess, FakeRoute> {
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, name), scope)
        val url = server.server.url("/").toString()
        runBlocking {
            store.save(ServerSettings(baseUrl = url, noLoginConfirmed = setOf(FrigateApi.normalizeBaseUrl(url))))
            store.tunnelPreferences.setExternalVpn(true)
        }
        val route = FakeRoute(initialReach, otherVpn = false)
        val remote = RemoteAccess(main, store, FakeBackend(), route, "com.jtn.frigateviewer", handshakeMs = 100).also { it.start() }
        remote.foreground()
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        compose.setContent { FrigateTheme { App(vm) } }
        return Triple(vm, remote, route)
    }

    @Test
    fun reviewOnly503KeepsCamerasAndSettingsCleanWithZeroRouteChecks() {
        val reviewStatus = AtomicInteger(200)
        val configCalls = AtomicInteger()
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> {
                    configCalls.incrementAndGet()
                    json(singleCamera)
                }
                "/api/review" -> if (reviewStatus.get() == 200) json("[]") else json("{}", reviewStatus.get())
                "/api/front/latest.jpg" -> drivewayResponse()
                "/api/version" -> json("0.18.3")
                "/ws" -> MockResponse.Builder().webSocketUpgrade(activitySocket()).build()
                else -> json("{}")
            }
        }
        val (vm, remote, route) = appWithExternalVpn("review-only-clean.preferences_pb")
        compose.awaitMain {
            vm.startup.confirmed != null &&
                vm.reviews is Remote.Ready &&
                vm.feed.connected &&
                vm.feed.activity["front"]?.motion == true &&
                remote.status == TunnelStatus.Home
        }
        val checksBefore = route.checkedWithTunnel.size

        // HTTP 500 on /api/review does not trigger a camera read or route check.
        val configsBefore500 = configCalls.get()
        reviewStatus.set(500)
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitMain { vm.reviewStore.cachedAt != null && !vm.refreshingReviews }
        assertEquals("HTTP 500 on Review must not start a camera read", configsBefore500, configCalls.get())
        assertEquals(checksBefore, route.checkedWithTunnel.size)

        // HTTP 503 on /api/review while /api/fork/app/config answers 200 keeps Cameras and Settings clean with zero route checks.
        reviewStatus.set(503)
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitMain { vm.reviewStore.cachedAt != null && !vm.refreshingReviews && !vm.startup.reading }

        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onNodeWithText("PERSON +1", useUnmergedTree = true).assertIsDisplayed()
        assertEquals("Review-only 503 must not trigger route checks", checksBefore, route.checkedWithTunnel.size)

        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        compose.awaitText("Frigate is reachable.")
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        assertEquals(checksBefore, route.checkedWithTunnel.size)

        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitText("Couldn't update", substring = true)
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()

        // R7: manual Retry on Review during a Review-only 503 sends at most one silent camera read, not two.
        val configsBeforeManualRetry = configCalls.get()
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain { !vm.refreshingReviews && !vm.startup.reading && configCalls.get() >= configsBeforeManualRetry + 1 }
        assertEquals(
            "Manual Review retry during Review-only 503 must run one camera read, not two",
            configsBeforeManualRetry + 1,
            configCalls.get(),
        )
        assertEquals(checksBefore, route.checkedWithTunnel.size)

        compose.runOnIdle { vm.nav.openCamera("front") }
        compose.awaitText("Couldn't update", substring = true)
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()

        reviewStatus.set(200)
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain { vm.reviewStore.activityNotice == null && !vm.refreshingReviews }
        assertEquals(checksBefore, route.checkedWithTunnel.size)
    }

    @Test
    fun reviewFirstOutageWithoutFeedConfirmationReachesCamerasAndSettingsWithOneRouteCheck() {
        val restDown = AtomicBoolean(false)
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (restDown.get()) {
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                } else {
                    json(singleCamera)
                }
                "/api/review" -> if (restDown.get()) {
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                } else {
                    json("[]")
                }
                "/api/front/latest.jpg" -> drivewayResponse()
                "/api/version" -> json("0.18.3")
                // Keep WebSocket open the entire time so the live feed never confirms the outage.
                "/ws" -> MockResponse.Builder().webSocketUpgrade(activitySocket()).build()
                else -> json("{}")
            }
        }
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, "review-first-outage.preferences_pb"), scope)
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
            vm.startup.confirmed != null && vm.reviews is Remote.Ready && vm.feed.connected && remote.status == TunnelStatus.Home
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.waitForIdle()
        val checksBefore = route.checkedWithTunnel.size

        // REST stops answering while /ws stays open; only Review runs a refresh (no hand-called vm.refreshCameras()).
        restDown.set(true)
        route.reach = Reach.NOT_DIRECT
        compose.runOnIdle { vm.refreshReviews() }

        compose.awaitMain {
            vm.hasUnreachableCameraLoad &&
                remote.status == TunnelStatus.ExternalUnavailable &&
                route.checkedWithTunnel.size == checksBefore + 1
        }
        assertEquals("Live feed must not have confirmed", 0, vm.feed.confirmedOutageSignal)
        compose.awaitText("Can't reach Frigate")

        // Moving to Cameras and Settings shows the outage cleanly with zero extra route checks.
        compose.runOnIdle { vm.nav.tab = Tab.CAMERAS }
        compose.awaitText("Can't reach Frigate", substring = true)
        assertEquals(checksBefore + 1, route.checkedWithTunnel.size)

        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        compose.awaitText("Frigate is unreachable. Check your VPN connection.")
        assertEquals(checksBefore + 1, route.checkedWithTunnel.size)
    }

    @Test
    fun lateComposedCamerasRecoverAfterFeedReconnectsWithoutSavedGrid() {
        val offline = AtomicBoolean(true)
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (offline.get()) {
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                } else {
                    json(singleCamera)
                }
                "/api/review" -> if (offline.get()) {
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                } else {
                    json("[]")
                }
                "/api/front/latest.jpg" -> if (offline.get()) {
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                } else {
                    drivewayResponse()
                }
                "/api/stats" -> if (offline.get()) {
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                } else {
                    json("{}")
                }
                "/api/version" -> json("0.18.3")
                "/ws" -> if (offline.get()) {
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                } else {
                    MockResponse.Builder().webSocketUpgrade(activitySocket()).build()
                }
                else -> json("{}")
            }
        }
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, "late-composed-recover.preferences_pb"), scope)
        val url = server.server.url("/").toString()
        runBlocking {
            store.save(ServerSettings(baseUrl = url, noLoginConfirmed = setOf(FrigateApi.normalizeBaseUrl(url))))
            store.tunnelPreferences.setExternalVpn(true)
        }
        val route = FakeRoute(Reach.NOT_DIRECT, otherVpn = false)
        val remote = RemoteAccess(main, store, FakeBackend(), route, "com.jtn.frigateviewer", handshakeMs = 100).also { it.start() }
        remote.foreground()
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        compose.setContent { FrigateTheme { App(vm) } }
        compose.awaitMain { remote.status == TunnelStatus.ExternalUnavailable && vm.cameras is Remote.Failed }
        compose.awaitText("Can't reach Frigate", substring = true)

        // Move to Health, then bring the server back and let the feed connect: the session collector recovers right away.
        compose.runOnIdle { vm.nav.push(Overlay.Health) }
        compose.waitForIdle()
        offline.set(false)
        route.reach = Reach.DIRECT
        repeat(6) {
            if (vm.feed.connected && remote.status == TunnelStatus.Home) return@repeat
            compose.mainClock.advanceTimeBy(3_000L)
            compose.waitForIdle()
        }
        compose.awaitMain {
            vm.feed.connected &&
                vm.feed.connectGeneration >= 1 &&
                remote.status == TunnelStatus.Home &&
                vm.cameras is Remote.Ready &&
                vm.cameraStatus.cachedAt == null
        }

        // Returning to Cameras shows the already-recovered list with no stale outage banner.
        compose.runOnIdle { vm.nav.back() }
        compose.awaitMain { remote.status == TunnelStatus.Home && vm.cameras is Remote.Ready && vm.cameraStatus.cachedAt == null }
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
    }

    @Test
    fun api503WhileRouteStaysHomeKeepsRouteCheckToOneAcrossTabsAndEvent() {
        val now = System.currentTimeMillis() / 1000
        val alert = """[{"id":"r1","camera":"front","start_time":${now - 30},"end_time":${now - 10},
            "has_been_reviewed":false,"severity":"alert","thumb_path":"/media/frigate/clips/review/r1.webp",
            "data":{"objects":["person"],"zones":[],"audio":[]}}]"""
        val api503 = AtomicBoolean(false)
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (api503.get()) json("{}", 503) else json(singleCamera)
                "/api/review" -> if (api503.get()) json("{}", 503) else json(alert)
                "/api/front/latest.jpg" -> drivewayResponse()
                "/api/version" -> json("0.18.3")
                "/ws" -> MockResponse.Builder().webSocketUpgrade(activitySocket()).build()
                else -> json("{}")
            }
        }
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, "home-guard-503.preferences_pb"), scope)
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
            vm.startup.confirmed != null && vm.reviews is Remote.Ready && vm.feed.connected && remote.status == TunnelStatus.Home
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.waitForIdle()
        val checksBefore = route.checkedWithTunnel.size

        // REST returns 503 while route stays DIRECT (Home) and /ws stays open: exactly one automatic route check runs.
        api503.set(true)
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitMain { vm.hasUnreachableCameraLoad && route.checkedWithTunnel.size == checksBefore + 1 }
        assertEquals(TunnelStatus.Home, remote.status)

        // Navigating Review -> Cameras -> Review -> Event while route stays Home must not trigger a second route check.
        compose.runOnIdle { vm.nav.tab = Tab.CAMERAS }
        compose.waitForIdle()
        assertEquals(checksBefore + 1, route.checkedWithTunnel.size)

        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.waitForIdle()
        assertEquals(checksBefore + 1, route.checkedWithTunnel.size)

        compose.runOnIdle { vm.openEvent(requireNotNull(vm.reviewStore.byId("r1"))) }
        compose.waitForIdle()
        assertEquals(checksBefore + 1, route.checkedWithTunnel.size)
        assertEquals(TunnelStatus.Home, remote.status)
    }

    @Test
    fun quickProfileTimeoutAndPreloadCapBehaveAsExpected() = runTest {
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
        assertEquals(listOf("/api/profile" to 8_000, "/api/profile" to 30_000), timeouts.toList())

        // Preload caps eager decoding to the first 8 cameras so large grids do not decode every off-screen tile at launch.
        val store = testSettingsStore(File(temp.root, "preload-cap.preferences_pb"), this)
        store.startup.frames.directory = temp.newFolder()
        val owner = store.save(ServerSettings(baseUrl = "http://192.168.1.20:5000/"))
        val names = (1..12).map { "cam$it" }
        val cameras = names.mapIndexed { index, name -> Camera(name, name, index, true, emptyMap(), 16, 9) }
        store.startup.save(owner, StartupGrid(owner.pictureOwner, 1_000L, cameras))
        val disk = requireNotNull(store.startup.frames.pictures(owner))
        val bitmap = BitmapFactory.decodeByteArray(ScreenshotTest.driveway, 0, ScreenshotTest.driveway.size)
        names.forEach { disk.save(it, bitmap, 1_000L, offline = false) }
        val decoded = CopyOnWriteArrayList<String>()
        val snapshots = Snapshots(decode = { bytes, maxHeight ->
            decoded += "decoded"
            decodeFrame(bytes, maxHeight)
        })
        snapshots.attach(disk, scope)
        snapshots.preload(names, scope)
        waitUntil("8 preloaded pictures") { decoded.size == 8 }
        assertEquals("Preload should decode at most 8 cameras eagerly", 8, decoded.size)

        val log = TunnelLog(repeatMs = 0)
        log.add("Direct check: not reached", reportDetail = "2500 ms, route 3")
        assertEquals("Direct check: not reached", log.entries.single().text)
        assertEquals("Direct check: not reached (2500 ms, route 3)", log.entries.single().reportText)
    }
}
