package com.jtn.frigateviewer.ui

import android.graphics.BitmapFactory
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.StartupGrid
import com.jtn.frigateviewer.data.pictureOwner
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelStatus
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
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
 * AN67 regressions: Settings external-VPN status following observed outages and recoveries without
 * extra route checks, sign-in error/advice order with one primary action, Review other-camera
 * header counts during outages, quiet camera tile labels alongside cached picture tags, and
 * LiveFeed wake-up after HTTP recovery so a follow-up Timeline outage is never delayed.
 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp-xxhdpi")
class SettingsVpnStatusTest {
    @get:Rule(order = 0)
    val temp = TemporaryFolder()

    @get:Rule(order = 1)
    val server = MockWebServerRule()

    @get:Rule(order = 2)
    val compose = createComposeRule()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val singleCamera = """{"cameras":{"front":{"friendly_name":"Front"}},"go2rtc":{"streams":{}}}"""
    private val twoCameras = """{"cameras":{"lot":{"friendly_name":"Lot"},"street":{"friendly_name":"Street"}},"go2rtc":{"streams":{}}}"""
    private val day = LocalDate.of(2024, 3, 8)
    private val fixedNow = day.atTime(12, 0).atZone(ZoneId.systemDefault()).toEpochSecond()

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun settingsExternalVpnEntersAndLeavesOutageWhileOpenWithZeroExtraRouteChecks() {
        val mode = AtomicReference("ok")
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> when (mode.get()) {
                    "offline" -> MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                    "503" -> json("{}", 503)
                    else -> json(singleCamera)
                }
                "/api/review" -> when (mode.get()) {
                    "offline" -> MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                    "503" -> json("{}", 503)
                    else -> json("[]")
                }
                "/api/version" -> json("0.18.3")
                "/ws" -> {
                    wsAttempts.incrementAndGet()
                    when (mode.get()) {
                        "offline" -> MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                        "503" -> json("{}", 503)
                        else -> MockResponse.Builder().webSocketUpgrade(openSocket(socket)).build()
                    }
                }
                else -> json("{}")
            }
        }
        val (vm, remote, route) = appWithRemote("settings-enter-outage.preferences_pb", externalVpn = true)
        compose.awaitMain { vm.startup.confirmed != null && remote.status == TunnelStatus.Home && vm.feed.connected }

        // Sit on Settings with "Use another VPN app" on.
        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        compose.awaitText("Frigate is reachable.")
        val checksBefore = route.checkedWithTunnel.size

        // Outage starts while Settings stays open: feed confirms it and Settings updates without a route check.
        mode.set("offline")
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        compose.awaitText("Frigate is unreachable. Check your VPN connection.")
        assertEquals("Entering outage on Settings must not run an extra route check", checksBefore, route.checkedWithTunnel.size)

        // Server returns while Settings stays open: status clears back to Home without a route check.
        mode.set("ok")
        repeat(6) {
            if (vm.cameraStatus.cachedAt == null && vm.feed.connected) return@repeat
            compose.mainClock.advanceTimeBy(3_000)
            compose.waitForIdle()
        }
        compose.awaitText("Frigate is reachable.")
        assertEquals("Recovering on Settings must not run an extra route check", checksBefore, route.checkedWithTunnel.size)

        // HTTP 503 while Settings stays open shows plain "Can't reach Frigate" without the VPN line or a route check.
        mode.set("503")
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 2)
        compose.awaitText("Can't reach Frigate")
        compose.onNodeWithText("Check your VPN connection.", substring = true).assertDoesNotExist()
        assertEquals("503 outage on Settings must not run an extra route check", checksBefore, route.checkedWithTunnel.size)
    }

    @Test
    fun settingsExternalVpnClearsExternalUnavailableOnRecoveryWithoutRouteCheck() {
        val offline = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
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
        val (vm, remote, route) = appWithRemote("settings-leave-outage.preferences_pb", externalVpn = true)
        compose.awaitMain { vm.startup.confirmed != null && remote.status == TunnelStatus.Home && vm.feed.connected }
        val checksBeforeOutage = route.checkedWithTunnel.size

        // Outage starts on Cameras -> one automatic route check puts RemoteAccess in ExternalUnavailable.
        offline.set(true)
        route.reach = Reach.NOT_DIRECT
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        compose.awaitMain { remote.status == TunnelStatus.ExternalUnavailable && vm.cameraStatus.cachedAt != null }
        assertEquals("One automatic route check on outage", checksBeforeOutage + 1, route.checkedWithTunnel.size)

        // Open Settings, then unpause the server while staying on Settings (and report another VPN active).
        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        compose.awaitText("Frigate is unreachable. Check your VPN connection.")
        offline.set(false)
        route.otherVpn = true
        repeat(6) {
            if (remote.status == TunnelStatus.OtherVpn && vm.cameraStatus.cachedAt == null) return@repeat
            compose.mainClock.advanceTimeBy(3_000)
            compose.waitForIdle()
        }
        compose.awaitMain { remote.status == TunnelStatus.OtherVpn && vm.cameraStatus.cachedAt == null }
        compose.awaitText("Frigate is reachable through your VPN.")
        assertEquals(
            "Recovery on Settings must clear ExternalUnavailable without a new route check",
            checksBeforeOutage + 1,
            route.checkedWithTunnel.size,
        )

        // A later outage on Cameras still gets its own single automatic route check.
        compose.runOnIdle { vm.nav.tab = Tab.CAMERAS }
        compose.awaitMain { vm.feed.connected }
        offline.set(true)
        route.reach = Reach.NOT_DIRECT
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 2)
        compose.awaitMain { remote.status == TunnelStatus.ExternalUnavailable }
        assertEquals(checksBeforeOutage + 2, route.checkedWithTunnel.size)
    }

    @Test
    fun signInShowsErrorAboveAdviceWithSingleConnectAction() {
        val offline = AtomicBoolean(true)
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when {
                offline.get() -> MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                request.url.encodedPath == "/api/login" -> MockResponse.Builder()
                    .code(200)
                    .addHeader("Set-Cookie", "frigate_token=tok; Path=/")
                    .body("{}")
                    .build()
                request.url.encodedPath == "/api/fork/app/config" -> json(singleCamera)
                request.url.encodedPath == "/api/review" -> json("[]")
                request.url.encodedPath == "/api/profile" -> json("""{"username":"admin","role":"admin"}""")
                request.url.encodedPath == "/api/version" -> json("0.18.3")
                else -> json("{}")
            }
        }
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, "signin-order.preferences_pb"), scope)
        val url = server.server.url("/").toString()
        runBlocking {
            store.save(
                ServerSettings(
                    baseUrl = url,
                    signedOut = true,
                    noLoginConfirmed = setOf(com.jtn.frigateviewer.data.FrigateApi.normalizeBaseUrl(url)),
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
        compose.setContent { FrigateTheme { App(vm) } }
        compose.awaitMain { vm.loaded && remote.status == TunnelStatus.ExternalUnavailable }

        // Tap Connect while server is unreachable: error comes first, then VPN advice + WiFiman, with no duplicate Retry.
        compose.onNodeWithText("Connect").performScrollTo().performClick()
        compose.awaitMain { vm.loginError != null && !vm.loggingIn }
        compose.onNodeWithText("Retry").assertDoesNotExist()
        val errorText = requireNotNull(vm.loginError).english()
        compose.onNodeWithText(errorText).performScrollTo()
        val errorBounds = compose.onNodeWithText(errorText).fetchSemanticsNode().boundsInRoot
        val adviceBounds = compose.onNodeWithText("Check your VPN connection.").fetchSemanticsNode().boundsInRoot
        val wifiManBounds = compose.onNodeWithText("Open WiFiman").fetchSemanticsNode().boundsInRoot
        val connectBounds = compose.onNodeWithText("Connect").performScrollTo().fetchSemanticsNode().boundsInRoot
        assertTrue("Error must sit above VPN advice: $errorBounds vs $adviceBounds", errorBounds.bottom <= adviceBounds.top + 1f)
        assertTrue("VPN advice must sit above WiFiman: $adviceBounds vs $wifiManBounds", adviceBounds.bottom <= wifiManBounds.top + 1f)
        assertTrue("WiFiman must sit above Connect: $wifiManBounds vs $connectBounds", wifiManBounds.bottom <= connectBounds.top + 1f)

        // When the route recovers, tapping Connect rechecks the route and signs in.
        offline.set(false)
        route.reach = Reach.DIRECT
        val checksBeforeConnect = route.checkedWithTunnel.size
        compose.onNodeWithText("Connect").performScrollTo().performClick()
        compose.awaitMain { vm.session != null && remote.status == TunnelStatus.Home }
        assertEquals(checksBeforeConnect + 1, route.checkedWithTunnel.size)
    }

    @Test
    fun reviewHeaderKeepsOtherCameraAlertsDuringOutageAndWrapsWithoutEllipsis() {
        val down = AtomicBoolean(false)
        val nowEpoch = System.currentTimeMillis() / 1000
        val alerts = """[
            {"id":"a1","camera":"street","start_time":${nowEpoch - 30},"end_time":null,"has_been_reviewed":false,
             "severity":"alert","data":{"objects":["person"],"zones":[],"audio":[]},"thumb_path":"/media/frigate/clips/review/a1.webp"},
            {"id":"a2","camera":"street","start_time":${nowEpoch - 90},"end_time":${nowEpoch - 60},"has_been_reviewed":false,
             "severity":"alert","data":{"objects":["car"],"zones":[],"audio":[]},"thumb_path":"/media/frigate/clips/review/a2.webp"}
        ]"""
        var fontScale = 1f
        val vm = compose.showApp(
            server.server,
            temp.root,
            scope,
            content = { model ->
                val base = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = fontScale)) {
                    FrigateTheme { App(model) }
                }
            },
        ) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(twoCameras)
                "/api/review" -> if (down.get()) json("{}", 503) else json(alerts)
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitText("Last 24 hours · 2 to review")
        compose.onNodeWithText("Lot").performClick()
        compose.awaitText("Last 24 hours · 2 alerts on other cameras")

        // Outage while filtered to Lot keeps "2 alerts on other cameras" alongside the single outage banner.
        down.set(true)
        compose.runOnIdle {
            vm.refreshCameras()
            vm.refreshReviews()
        }
        compose.awaitText("Can't reach Frigate")
        val header = "Last 24 hours · 2 alerts on other cameras"
        compose.onNodeWithText(header).assertIsDisplayed()
        assertNoVisualOverflow(header)

        // Also wraps cleanly without ellipsis at 2x font scale.
        compose.runOnIdle { fontScale = 2f }
        compose.waitForIdle()
        compose.onNodeWithText(header).assertIsDisplayed()
        assertNoVisualOverflow(header)
    }

    @Test
    fun quietCameraTileKeepsNoActivityAlongsideLastAvailableImageDuringOutage() {
        var now = 1_000_000L
        val down = AtomicBoolean(false)
        val epoch = now / 1000
        val alert = """[{"id":"r1","camera":"street","start_time":$epoch,"end_time":null,
            "has_been_reviewed":false,"severity":"alert","data":{"objects":["person"],"zones":[],"audio":[]},
            "thumb_path":"/media/frigate/clips/review/r1.webp"}]"""
        val snapshots = Snapshots(clock = { now })
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(twoCameras)
                "/api/review" -> if (down.get()) json("{}", 503) else json(alert)
                "/api/lot/latest.jpg", "/api/street/latest.jpg" -> if (down.get()) json("{}", 503) else drivewayResponse()
                "/api/version" -> json("0.18.3")
                else -> json("{}")
            }
        }
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, "lot-cached-label.preferences_pb"), scope)
        store.startup.frames.directory = temp.newFolder()
        runBlocking {
            val owner = store.save(ServerSettings(baseUrl = server.server.url("/").toString()))
            val lot = Camera("lot", "Lot", 0, true, emptyMap(), 16, 9)
            val street = Camera("street", "Street", 1, true, emptyMap(), 16, 9)
            store.startup.save(owner, StartupGrid(owner.pictureOwner, now - 120_000L, listOf(lot, street)))
            val bitmap = BitmapFactory.decodeByteArray(ScreenshotTest.driveway, 0, ScreenshotTest.driveway.size)
            requireNotNull(store.startup.frames.pictures(owner)).save("lot", bitmap, now - 120_000L, offline = false)
        }
        val vm = AppViewModel(SavedStateHandle(), store, snapshots = snapshots).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        compose.setContent { FrigateTheme { App(vm) } }
        compose.awaitMain {
            vm.startup.confirmed != null &&
                vm.reviews is Remote.Ready &&
                vm.snapshots["lot"].frame != null &&
                !vm.snapshots["lot"].cached
        }
        compose.onNodeWithText("No activity in 24h", useUnmergedTree = true).assertIsDisplayed()

        // Pause server, leave Cameras, and come back after stale window so Lot shows "Last available image".
        down.set(true)
        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        compose.waitForIdle()
        now += 150_000L
        compose.runOnIdle {
            vm.refreshCameras()
            vm.refreshReviews()
            vm.nav.tab = Tab.CAMERAS
        }
        compose.awaitMain {
            vm.cameraStatus.cachedAt != null && vm.reviewStore.cachedAt != null && vm.snapshots["lot"].cached
        }
        compose.awaitText("Can't reach Frigate", substring = true)
        compose.onNode(
            hasText("Last available image") and hasAnyAncestor(hasContentDescription("Lot", substring = true)),
            useUnmergedTree = true,
        ).assertIsDisplayed()
        compose.onNodeWithText("No activity in 24h", useUnmergedTree = true).assertIsDisplayed()
        val lotDesc = compose.onNode(hasContentDescription("Lot", substring = true))
            .fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single()
        assertTrue(lotDesc, "last available image" in lotDesc)
        assertTrue(lotDesc, "No activity in 24h" in lotDesc)
        assertFalse(lotDesc, "Can't reach Frigate" in lotDesc)
        assertFalse(lotDesc, "last seen" in lotDesc)
    }

    @Test
    fun timelineSecondOutageAfterHttpRecoveryWakesBackedOffFeedPromptly() {
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val players = mutableListOf<ExoPlayer>()
        val vm = compose.showApp(
            server.server,
            temp.root,
            scope,
            content = { model ->
                CompositionLocalProvider(
                    LocalPlayerFactory provides { it.build().also(players::add) },
                    LocalClock provides { fixedNow * 1000 },
                ) {
                    Phone(false) { App(model) }
                }
            },
        ) { request ->
            when {
                request.url.encodedPath == "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(singleCamera)
                request.url.encodedPath == "/api/front/recordings/summary" -> json("""[{"day":"$day"}]""")
                request.url.encodedPath.startsWith("/api/front/recordings") -> json(coverageJson())
                request.url.encodedPath == "/api/review" -> json("[]")
                request.url.encodedPath == "/api/review/activity/motion" -> json("[]")
                request.url.encodedPath.startsWith("/vod/") ->
                    MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
                request.url.encodedPath == "/ws" -> {
                    wsAttempts.incrementAndGet()
                    if (down.get()) json("{}", 503) else MockResponse.Builder().webSocketUpgrade(openSocket(socket)).build()
                }
                else -> null
            }
        }
        compose.awaitMain { vm.feed.connected }
        compose.runOnIdle { vm.nav.push(Overlay.Timeline("front", fixedNow - 6000)) }
        compose.awaitMain { players.size == 1 && players.single().playbackState == Player.STATE_BUFFERING }

        // Outage 1: push LiveFeed deep into reconnect backoff (2s -> 4s -> 8s -> 16s -> 32s).
        down.set(true)
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        compose.awaitText("Can't reach Frigate")
        compose.awaitMain { players.single().playbackState == Player.STATE_IDLE }
        // Advance past 8s and 16s failures so LiveFeed enters a 32s backoff sleep.
        val attemptsBeforeDeepBackoff = wsAttempts.get()
        compose.mainClock.advanceTimeBy(8_500)
        compose.awaitMain { wsAttempts.get() > attemptsBeforeDeepBackoff }
        val attemptsAt16s = wsAttempts.get()
        compose.mainClock.advanceTimeBy(16_500)
        compose.awaitMain { wsAttempts.get() > attemptsAt16s }

        // Server recovers and CameraStartup HTTP retry succeeds while LiveFeed would otherwise sleep 32s.
        down.set(false)
        compose.runOnIdle { vm.refreshCamerasSilently() }
        compose.awaitMain(what = "HTTP recovery wakes backed-off LiveFeed immediately") {
            vm.cameraStatus.cachedAt == null && vm.feed.connected && !vm.feed.outageConfirmed
        }
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        assertEquals(Player.STATE_BUFFERING, players.single().playbackState)

        // Second outage right after recovery still increments outageSignal and shows Timeline notice promptly.
        down.set(true)
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 2)
        compose.awaitText("Can't reach Frigate")
        compose.onAllNodesWithText("Can't reach Frigate").assertCountEquals(1)
        compose.awaitMain { players.single().playbackState == Player.STATE_IDLE }
    }

    @Test
    fun observeReachableGuardsNoNetworkBackgroundAndUnmanagedModes() {
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, "observe-guards.preferences_pb"), scope)
        runBlocking {
            store.save(ServerSettings(baseUrl = "https://frigate.example/"))
            store.tunnelPreferences.setExternalVpn(true)
        }
        val route = FakeRoute(Reach.NOT_DIRECT)
        val remote = RemoteAccess(scope, store, FakeBackend(), route, "test.viewer")
        remote.foreground()
        compose.awaitMain { remote.status == TunnelStatus.ExternalUnavailable }
        val checks = route.checkedWithTunnel.size

        // Without a network, observeReachable does not flip ExternalUnavailable to Home.
        route.reach = Reach.NO_NETWORK
        remote.outage.observeReachable()
        compose.waitForIdle()
        assertEquals(TunnelStatus.ExternalUnavailable, remote.status)

        // With a network, observeReachable clears ExternalUnavailable to Home with zero route checks.
        route.reach = Reach.DIRECT
        remote.outage.observeReachable()
        compose.awaitMain { remote.status == TunnelStatus.Home }
        assertEquals(checks, route.checkedWithTunnel.size)

        // In background, observeReachable leaves Inactive alone.
        remote.background()
        compose.awaitMain { remote.status == TunnelStatus.Inactive }
        remote.outage.observeReachable()
        assertEquals(TunnelStatus.Inactive, remote.status)
    }

    private fun assertNoVisualOverflow(text: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        val node = compose.onNodeWithText(text).fetchSemanticsNode()
        node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        assertTrue("Expected layout result for '$text'", layouts.isNotEmpty())
        assertFalse("Header '$text' must wrap without ellipsis or clipping", layouts.first().hasVisualOverflow)
    }

    private fun coverageJson(): String {
        val from = fixedNow - 7000
        val to = fixedNow - 5000
        return """{"spans":[{"start_time":$from,"end_time":$to,"streams":["main"]}],"codecs_compatible":true,""" +
            """"timelines":{"auto":[{"start_time":$from,"end_time":$to,"duration":2000000}],"main":[],"sub":[]}}"""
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

    private fun drivewayResponse(): MockResponse = MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()
}
