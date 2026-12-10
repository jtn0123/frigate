package com.jtn.frigateviewer.ui

import androidx.compose.runtime.LaunchedEffect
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
import kotlinx.coroutines.launch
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
        compose.confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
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
            if (down) json("{}", 503) else drivewayResponse()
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
        val (vm, remote, route) = compose.appWithRemote(
            server.server.url("/").toString(),
            File(temp.root, "session-screens.preferences_pb"),
            scope,
        )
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
            compose.confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = index + 1)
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

    @Test
    fun appViewModelForegroundToggleControlsOutageCollector() {
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val configCalls = AtomicInteger()
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> {
                    configCalls.incrementAndGet()
                    if (down.get()) json("{}", 503) else json(twoCameras)
                }
                "/api/review" -> json("[]")
                "/api/version" -> json("0.18.3")
                "/ws" -> {
                    wsAttempts.incrementAndGet()
                    if (down.get()) json("{}", 503) else MockResponse.Builder().webSocketUpgrade(openSocket(socket)).build()
                }
                else -> json("{}")
            }
        }
        val (vm, _, _) = headlessViewModel("vm-foreground-wiring.preferences_pb", withRemote = false)
        compose.setContent { LaunchedEffect(vm.session?.client) { if (vm.session != null) vm.feed.follow() } }
        compose.awaitMain { vm.startup.confirmed != null && vm.feed.connected }

        // Backgrounding AppViewModel must stop the collector so a confirmed feed outage does not read cameras.
        compose.runOnIdle {
            vm.foreground(true)
            vm.foreground(false)
        }
        val callsBefore = configCalls.get()
        down.set(true)
        compose.confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        compose.waitForIdle()
        assertEquals("Backgrounded AppViewModel must not confirm outages", callsBefore, configCalls.get())
        assertFalse(vm.hasUnreachableCameraLoad)

        // Returning to foreground starts the collector again and confirms the pending outage once.
        compose.runOnIdle { vm.foreground(true) }
        compose.awaitMain(what = "foregrounded AppViewModel confirms pending feed outage") {
            configCalls.get() == callsBefore + 1 && vm.hasUnreachableCameraLoad
        }
    }

    @Test
    fun signingOutDuringConfirmedOutageResetsCollectorViaStartupOnEnd() {
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(twoCameras)
                "/api/review" -> json("[]")
                "/api/version" -> json("0.18.3")
                "/api/logout" -> json("{}")
                "/ws" -> {
                    wsAttempts.incrementAndGet()
                    if (down.get()) json("{}", 503) else MockResponse.Builder().webSocketUpgrade(openSocket(socket)).build()
                }
                else -> json("{}")
            }
        }
        val (vm, remote, route) = headlessViewModel("vm-signout-reset.preferences_pb")
        val activeRemote = requireNotNull(remote)
        val activeRoute = requireNotNull(route)
        compose.setContent { LaunchedEffect(vm.session?.client) { if (vm.session != null) vm.feed.follow() } }
        compose.awaitMain { vm.startup.confirmed != null && activeRemote.status == TunnelStatus.Home && vm.feed.connected }

        // Background the ViewModel after foregrounding it so handledSignal stays 0 until sign-out runs startup.onEnd.
        compose.runOnIdle {
            vm.foreground(true)
            vm.foreground(false)
        }
        down.set(true)
        compose.confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        assertEquals(1, vm.feed.confirmedOutageFlow.value)
        assertEquals(0, vm.outageCollector.handledOutageSignal)

        // Keep /ws failing through sign-out so confirmedOutageFlow stays 1 and only collector.reset() suppresses replay.
        val checksBeforeSignOut = activeRoute.checkedWithTunnel.size
        activeRoute.reach = Reach.NOT_DIRECT
        compose.runOnIdle { vm.logout() }
        compose.awaitMain(what = "sign-out completes and resets collector via startup.onEnd") { vm.session == null }
        assertEquals(
            "Precondition: confirmedOutageFlow must remain 1 after sign-out so a missing reset() would replay it",
            1,
            vm.feed.confirmedOutageFlow.value,
        )
        assertEquals(
            "startup.onEnd must call collector.reset() so the collector adopts the old session's confirmed signal",
            1,
            vm.outageCollector.handledOutageSignal,
        )
        assertEquals(TunnelStatus.Home, activeRemote.status)

        // Starting the collector right after sign-out must not replay the old session's signal 1.
        compose.runOnIdle { vm.outageCollector.start(vm.viewModelScope) }
        compose.waitForIdle()
        assertEquals(
            "startup.onEnd must call collector.reset() so old confirmed signal does not trigger a route check",
            checksBeforeSignOut,
            activeRoute.checkedWithTunnel.size,
        )
        assertEquals(TunnelStatus.Home, activeRemote.status)
        compose.runOnIdle { vm.outageCollector.stop() }

        // Positive control: prove a route check was genuinely runnable after sign-out (not blocked by reportUnreachable() == null).
        compose.runOnIdle { vm.viewModelScope.launch { vm.outageCollector.confirmOutage() } }
        compose.awaitMain(what = "direct confirmOutage runs a route check after sign-out") {
            activeRoute.checkedWithTunnel.size == checksBeforeSignOut + 1 &&
                activeRemote.status == TunnelStatus.ExternalUnavailable
        }
    }

    private fun headlessViewModel(
        fileName: String,
        withRemote: Boolean = true,
    ): Triple<AppViewModel, RemoteAccess?, FakeRoute?> {
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, fileName), scope)
        runBlocking {
            store.save(ServerSettings(baseUrl = server.server.url("/").toString()))
            if (withRemote) store.tunnelPreferences.setExternalVpn(true)
        }
        val route = if (withRemote) FakeRoute(Reach.DIRECT) else null
        val remote = route?.let {
            RemoteAccess(scope, store, FakeBackend(), it, "test.viewer").apply { foreground() }
        }
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        return Triple(vm, remote, route)
    }
}
