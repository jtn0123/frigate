package com.jtn.frigateviewer.ui

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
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

/**
 * Verifies that session-scoped outage confirmation and recovery work on screens that previously
 * had no per-screen observer (live detail, live grid, Search, Health, tunnel log, Saved Clips list).
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class SessionOutageScreensTest {
    @get:Rule(order = 0)
    val temp = TemporaryFolder()

    @get:Rule(order = 1)
    val server = MockWebServerRule()

    @get:Rule(order = 2)
    val compose = createComposeRule()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val twoCameras =
        """{"cameras":{"front":{"friendly_name":"Front"},"yard":{"friendly_name":"Yard"}},"go2rtc":{"streams":{}}}"""

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun cameraDetailDetectsOutageAndRecoversAutomaticallyThroughSessionCollector() {
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            detailResponse(request.url.encodedPath, down.get(), socket, wsAttempts)
        }
        compose.awaitMain { vm.feed.connected && vm.startup.confirmed != null }
        compose.runOnIdle { vm.nav.openCamera("front") }
        compose.awaitText("Front")

        down.set(true)
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        compose.awaitMain(what = "session collector confirms outage on CameraDetail") {
            vm.hasUnreachableCameraLoad && vm.cameraStatus.cachedAt != null
        }

        down.set(false)
        advanceUntilRecovered(vm)
        compose.awaitMain(what = "session collector recovers on CameraDetail") {
            vm.feed.connected && !vm.hasUnreachableCameraLoad && vm.cameraStatus.cachedAt == null
        }
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
    }

    private fun detailResponse(
        path: String,
        down: Boolean,
        socket: AtomicReference<WebSocket?>,
        wsAttempts: AtomicInteger,
    ): MockResponse? = when (path) {
        "/api/fork/app/config" -> if (down) json("{}", 503) else json(twoCameras)
        "/api/review" -> if (down) json("{}", 503) else json("[]")
        "/api/front/latest.jpg", "/api/yard/latest.jpg" ->
            if (down) json("{}", 503) else MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()
        "/ws" -> {
            wsAttempts.incrementAndGet()
            if (down) json("{}", 503) else MockResponse.Builder().webSocketUpgrade(openSocket(socket)).build()
        }
        else -> null
    }

    private fun advanceUntilRecovered(vm: AppViewModel) {
        repeat(6) {
            if (vm.feed.connected && !vm.hasUnreachableCameraLoad) return
            compose.mainClock.advanceTimeBy(3_000)
            compose.waitForIdle()
        }
    }

    @Test
    fun searchHealthLiveGridAndTunnelLogAllBenefitFromSessionOutageCollector() {
        val offline = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (offline.get()) {
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                } else {
                    json(twoCameras)
                }
                "/api/review" -> if (offline.get()) {
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                } else {
                    json("[]")
                }
                "/api/stats" -> json("""{"cpu_usages":{},"detectors":{},"service":{"uptime":10,"version":"0.18.3"}}""")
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
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, "session-screens.preferences_pb"), scope)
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
        compose.awaitMain { vm.startup.confirmed != null && remote.status == TunnelStatus.Home && vm.feed.connected }

        val overlays = listOf(Overlay.Search, Overlay.Health, Overlay.LiveGrid(), Overlay.TunnelLog)
        overlays.forEachIndexed { index, overlay ->
            compose.runOnIdle {
                vm.nav.clear()
                vm.nav.push(overlay)
            }
            compose.waitForIdle()
            val checksBefore = route.checkedWithTunnel.size

            offline.set(true)
            route.reach = Reach.NOT_DIRECT
            confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = index + 1)
            compose.awaitMain(what = "outage detected on $overlay") { remote.status == TunnelStatus.ExternalUnavailable }
            assertEquals("Single route check on $overlay", checksBefore + 1, route.checkedWithTunnel.size)
            assertTrue(vm.allowAutomaticRouteChecks)

            offline.set(false)
            route.reach = Reach.DIRECT
            repeat(6) {
                if (vm.feed.connected && remote.status == TunnelStatus.Home && vm.cameraStatus.cachedAt == null) return@repeat
                compose.mainClock.advanceTimeBy(3_000)
                compose.waitForIdle()
            }
            compose.awaitMain(what = "auto-recovery on $overlay") {
                vm.feed.connected && remote.status == TunnelStatus.Home && vm.cameraStatus.cachedAt == null
            }
            assertFalse(vm.hasUnreachableCameraLoad)
        }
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
}
