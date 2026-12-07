package com.jtn.frigateviewer.ui

import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelStatus
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class OutageSpeedAndRouteTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val singleCamera = """{"cameras":{"front":{"friendly_name":"Front"}},"go2rtc":{"streams":{}}}"""
    private val twoCameras = """{"cameras":{"lot":{"friendly_name":"Lot"},"street":{"friendly_name":"Street"}},"go2rtc":{"streams":{}}}"""

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun deadServerShowsNoticePromptlyAndClearsLiveBadges() {
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(singleCamera)
                "/api/review" -> if (down.get()) json("{}", 503) else json("[]")
                "/api/front/latest.jpg" -> if (down.get()) {
                    json("{}", 503)
                } else {
                    MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()
                }
                "/ws" -> if (down.get()) {
                    json("{}", 503)
                } else {
                    MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            socket.set(webSocket)
                            val payload = """{"front":{"motion":true,"objects":[{"label":"person"},{"label":"car"}]}}"""
                            webSocket.send("""{"topic":"camera_activity","payload":${JsonPrimitive(payload)}}""")
                        }

                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                            webSocket.close(code, null)
                        }
                    }).build()
                }
                else -> null
            }
        }
        compose.awaitMain { vm.feed.connected && vm.feed.activity["front"]?.objects == listOf("person", "car") }
        compose.onNodeWithText("PERSON +1", useUnmergedTree = true).assertIsDisplayed()

        // Server dies: socket closes and reconnect attempts fail with 503, confirming the outage without waiting 60s.
        down.set(true)
        socket.get()?.close(1001, "server down")
        compose.awaitMain { !vm.feed.connected }
        compose.onNodeWithText("PERSON +1", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()

        compose.mainClock.advanceTimeBy(2_500)
        compose.awaitMain { !vm.feed.connected }
        compose.mainClock.advanceTimeBy(4_500)
        compose.awaitText("Can't reach Frigate")
        compose.onNodeWithText("PERSON +1", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("MOTION", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun deadServerWithoutWebSocketConfirmsAfterTwoConsecutiveUnreachablePictures() {
        var now = 1_000_000L
        val down = AtomicBoolean(false)
        val snapshots = Snapshots(clock = { now })
        val vm = compose.showApp(server.server, temp.root, scope, snapshots = snapshots) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(singleCamera)
                "/api/review" -> if (down.get()) json("{}", 503) else json("[]")
                "/api/front/latest.jpg" -> if (down.get()) {
                    json("{}", 503)
                } else {
                    MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()
                }
                else -> null
            }
        }
        compose.awaitMain { vm.snapshots["front"].frame != null }

        down.set(true)
        now += 5_000
        compose.mainClock.advanceTimeBy(5_100)
        compose.awaitMain { vm.snapshots["front"].consecutiveUnreachable == 1 }
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()

        now += 5_000
        compose.mainClock.advanceTimeBy(5_100)
        compose.awaitMain { vm.snapshots["front"].consecutiveUnreachable >= 2 }
        compose.awaitText("Can't reach Frigate")
    }

    @Test
    fun singleSlowOrFailedRequestAndBriefBlipDoNotShowOutageNotice() {
        var now = 1_000_000L
        val pictureFails = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsConnections = AtomicInteger()
        val snapshots = Snapshots(clock = { now })
        val vm = compose.showApp(server.server, temp.root, scope, snapshots = snapshots) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(singleCamera)
                "/api/review" -> json("[]")
                "/api/front/latest.jpg" -> if (pictureFails.get()) {
                    MockResponse.Builder().onRequestStart(SocketEffect.CloseSocket()).build()
                } else {
                    MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()
                }
                "/ws" -> MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        wsConnections.incrementAndGet()
                        socket.set(webSocket)
                        val payload = """{"front":{"motion":true,"objects":[]}}"""
                        webSocket.send("""{"topic":"camera_activity","payload":${JsonPrimitive(payload)}}""")
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, null)
                    }
                }).build()
                else -> null
            }
        }
        compose.awaitMain { vm.feed.connected && vm.snapshots["front"].frame != null }
        compose.onNodeWithText("MOTION", useUnmergedTree = true).assertIsDisplayed()

        // A single failed picture must not show an outage notice or hide live badges.
        pictureFails.set(true)
        now += 5_000
        compose.mainClock.advanceTimeBy(5_100)
        compose.awaitMain { vm.snapshots["front"].failed }
        pictureFails.set(false)
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onNodeWithText("MOTION", useUnmergedTree = true).assertIsDisplayed()

        // A brief WebSocket drop that reconnects on its first retry must not show an outage notice.
        val before = wsConnections.get()
        socket.get()?.close(1001, "brief blip")
        compose.awaitMain { !vm.feed.connected }
        compose.mainClock.advanceTimeBy(2_200)
        compose.awaitMain { vm.feed.connected && wsConnections.get() > before }
        assertEquals(0, vm.feed.outageSignal)
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onNodeWithText("MOTION", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun reviewOnlyUnreachableHidesLiveBadgesWhileNoticeShows() {
        val reviewDown = AtomicBoolean(false)
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(singleCamera)
                "/api/review" -> if (reviewDown.get()) json("{}", 503) else json("[]")
                "/ws" -> MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        val payload = """{"front":{"motion":true,"objects":[{"label":"person"},{"label":"car"}]}}"""
                        webSocket.send("""{"topic":"camera_activity","payload":${JsonPrimitive(payload)}}""")
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, null)
                    }
                }).build()
                else -> null
            }
        }
        compose.awaitMain { vm.feed.connected && vm.feed.activity["front"]?.motion == true }
        compose.onNodeWithText("PERSON +1", useUnmergedTree = true).assertIsDisplayed()

        reviewDown.set(true)
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitText("Can't reach Frigate")
        compose.onNodeWithText("PERSON +1", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("MOTION", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun unreachableLoadTriggersExactlyOneRouteCheckAndShowsVpnHelpAndWiFiman() {
        val down = AtomicBoolean(false)
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(singleCamera)
                "/api/review" -> if (down.get()) json("{}", 503) else json("[]")
                "/api/front/latest.jpg" -> MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()
                "/api/version" -> json("0.18.3")
                else -> json("{}")
            }
        }
        val store = testSettingsStore(File(temp.root, "vpn-auto.preferences_pb"), scope)
        runBlocking {
            store.save(ServerSettings(baseUrl = server.server.url("/").toString()))
            store.tunnelPreferences.setExternalVpn(true)
        }
        val route = FakeRoute(Reach.DIRECT)
        val remote = RemoteAccess(scope, store, FakeBackend(), route, "test.viewer")
        remote.foreground()
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        compose.setContent { FrigateTheme { App(vm) } }
        compose.awaitMain { vm.startup.confirmed != null && remote.status == TunnelStatus.Home }
        val checksBeforeOutage = route.checkedWithTunnel.size

        // Server becomes unreachable without visiting Settings or tapping Retry.
        down.set(true)
        route.reach = Reach.NOT_DIRECT
        compose.runOnIdle {
            vm.refreshCameras()
            vm.refreshReviews()
        }
        compose.awaitMain { remote.status == TunnelStatus.ExternalUnavailable }
        compose.awaitText("Can't reach Frigate", substring = true)
        compose.onNodeWithText("Check your VPN connection.").assertIsDisplayed()
        compose.onNodeWithText("Open WiFiman").assertIsDisplayed()
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        assertEquals(checksBeforeOutage + 1, route.checkedWithTunnel.size)

        // Further failed loads during the same outage must not trigger a loop of route checks.
        compose.runOnIdle { vm.refreshCameras() }
        compose.awaitMain { !vm.cameraStatus.refreshing }
        assertEquals(checksBeforeOutage + 1, route.checkedWithTunnel.size)

        // Settings card status reflects the same automatic route check.
        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        compose.awaitText("Frigate is unreachable. Check your VPN connection.")

        // Returning to Cameras and recovering automatically updates route status back to Home.
        compose.runOnIdle { vm.nav.tab = Tab.CAMERAS }
        down.set(false)
        route.reach = Reach.DIRECT
        compose.runOnIdle {
            vm.refreshCameras()
            vm.refreshReviews()
        }
        compose.awaitMain { remote.status == TunnelStatus.Home && vm.cameraStatus.cachedAt == null }
        compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
        compose.onNodeWithText("Check your VPN connection.").assertDoesNotExist()
    }

    @Test
    fun unreachableWithoutVpnToggleStillOffersWiFimanOnNetworkAndHidesInAirplaneMode() {
        val down = AtomicBoolean(false)
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(singleCamera)
                "/api/review" -> if (down.get()) json("{}", 503) else json("[]")
                "/api/version" -> json("0.18.3")
                else -> json("{}")
            }
        }
        val store = testSettingsStore(File(temp.root, "no-vpn-toggle.preferences_pb"), scope)
        runBlocking {
            store.save(ServerSettings(baseUrl = server.server.url("/").toString()))
        }
        val route = FakeRoute(Reach.NOT_DIRECT)
        val remote = RemoteAccess(scope, store, FakeBackend(), route, "test.viewer")
        remote.foreground()
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        compose.setContent { FrigateTheme { App(vm) } }
        compose.awaitMain { vm.startup.confirmed != null && remote.status == TunnelStatus.NotSetUp }

        down.set(true)
        compose.runOnIdle {
            vm.refreshCameras()
            vm.refreshReviews()
        }
        compose.awaitText("Can't reach Frigate", substring = true)
        compose.onNodeWithText("Open WiFiman").assertIsDisplayed()
        compose.onNodeWithText("Check your VPN connection.").assertDoesNotExist()
        assertFalse(remote.hasTunnelLog)

        // With no network (airplane mode), Open WiFiman hides.
        route.reach = Reach.NO_NETWORK
        compose.runOnIdle { remote.check() }
        compose.awaitMain { !remote.hasNetwork }
        compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertIsDisplayed()
    }

    @Test
    fun quietTileDoesNotRepeatCantReachNotice() {
        val now = System.currentTimeMillis() / 1000
        val alert = """[{"id":"r1","camera":"street","start_time":$now,"end_time":null,
            "has_been_reviewed":false,"severity":"alert","data":{"objects":["person"],"zones":[],"audio":[]},
            "thumb_path":"/media/frigate/clips/review/r1.webp"}]"""
        val down = AtomicBoolean(false)
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(twoCameras)
                "/api/review" -> if (down.get()) json("{}", 503) else json(alert)
                else -> null
            }
        }
        compose.onNodeWithText("No activity in 24h", useUnmergedTree = true).assertIsDisplayed()

        down.set(true)
        compose.runOnIdle {
            vm.refreshCameras()
            vm.refreshReviews()
        }
        compose.awaitMain { vm.cameraStatus.cachedAt != null && vm.reviewStore.cachedAt != null }
        compose.onAllNodesWithText("Can't reach Frigate", useUnmergedTree = true).assertCountEquals(1)
        val lotDesc = compose.onNode(hasContentDescription("Lot", substring = true))
            .fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single()
        assertFalse(lotDesc, "Can't reach Frigate" in lotDesc)
        assertFalse(lotDesc, "No activity in 24h" in lotDesc)
        compose.onNodeWithText("Person", substring = true, useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun airplaneModeAndServerDownNoticesShareSingleLineLayout() {
        val down = AtomicBoolean(false)
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(singleCamera)
                "/api/review" -> if (down.get()) json("{}", 503) else json("[]")
                "/api/version" -> json("0.18.3")
                else -> json("{}")
            }
        }
        val store = testSettingsStore(File(temp.root, "airplane-layout.preferences_pb"), scope)
        runBlocking {
            store.save(ServerSettings(baseUrl = server.server.url("/").toString()))
            store.tunnelPreferences.setExternalVpn(true)
        }
        val route = FakeRoute(Reach.DIRECT)
        val remote = RemoteAccess(scope, store, FakeBackend(), route, "test.viewer")
        remote.foreground()
        val vmWithRemote = AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        val vmWithoutRemote = AppViewModel(SavedStateHandle(), store, remoteAccess = null).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        val switchState = androidx.compose.runtime.mutableStateOf(false)
        compose.setContent {
            FrigateTheme { App(if (switchState.value) vmWithRemote else vmWithoutRemote) }
        }
        compose.awaitMain { vmWithoutRemote.startup.confirmed != null }
        down.set(true)
        compose.runOnIdle {
            vmWithoutRemote.refreshCameras()
            vmWithoutRemote.refreshReviews()
        }
        val (serverDownText, serverDownRetry) = noticeBounds()
        assertTrue("Server-down Retry should sit inline to the right of the text", serverDownRetry.left >= serverDownText.right)

        // Switch to the airplane-mode state (TunnelStatus.NoNetwork) and compare exact layout.
        down.set(false)
        route.reach = Reach.DIRECT
        compose.runOnIdle { switchState.value = true }
        compose.awaitMain { vmWithRemote.startup.confirmed != null && remote.status == TunnelStatus.Home }
        down.set(true)
        route.reach = Reach.NO_NETWORK
        compose.runOnIdle { remote.check() }
        compose.awaitMain { remote.status == TunnelStatus.NoNetwork }
        val (airplaneText, airplaneRetry) = noticeBounds()
        compose.onNodeWithText("Open WiFiman").assertDoesNotExist()

        assertEquals("Airplane and server-down text should align horizontally", serverDownText.left, airplaneText.left, 1f)
        assertEquals("Airplane and server-down Retry should share vertical center", serverDownRetry.center.y, airplaneRetry.center.y, 2f)
        assertEquals("Airplane and server-down Retry should align horizontally", serverDownRetry.left, airplaneRetry.left, 2f)
        assertTrue("Airplane Retry should sit inline to the right of the text", airplaneRetry.left >= airplaneText.right)
    }

    private fun noticeBounds(): Pair<androidx.compose.ui.geometry.Rect, androidx.compose.ui.geometry.Rect> {
        compose.awaitText("Can't reach Frigate")
        val text = compose.onNodeWithText("Can't reach Frigate", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val retry = compose.onNodeWithText("Retry", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        return text to retry
    }
}
