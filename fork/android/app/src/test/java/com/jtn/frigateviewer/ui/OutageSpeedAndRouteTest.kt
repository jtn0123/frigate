package com.jtn.frigateviewer.ui

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.runMainLooper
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
    @get:Rule(order = 0)
    val temp = TemporaryFolder()

    @get:Rule(order = 1)
    val server = MockWebServerRule()

    @get:Rule(order = 2)
    val compose = createComposeRule()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val singleCamera = """{"cameras":{"front":{"friendly_name":"Front"}},"go2rtc":{"streams":{}}}"""
    private val twoCameras = """{"cameras":{"lot":{"friendly_name":"Lot"},"street":{"friendly_name":"Street"}},"go2rtc":{"streams":{}}}"""

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun deadServerConfirmsSilentlyWithoutSpinnerEvenAfterFiveMinutesAndTabSwitchDoesNotRefire() {
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val configCalls = AtomicInteger()
        val reviewCalls = AtomicInteger()
        val holdConfirm = AtomicReference<CountDownLatch?>(null)
        val confirmReached = CountDownLatch(1)
        val wsAttempts = AtomicInteger()
        var elapsedMs = 10_000L
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> {
                    configCalls.incrementAndGet()
                    holdConfirm.get()?.let { latch ->
                        confirmReached.countDown()
                        check(latch.await(10, TimeUnit.SECONDS))
                    }
                    if (down.get()) json("{}", 503) else json(singleCamera)
                }
                "/api/review" -> {
                    reviewCalls.incrementAndGet()
                    if (down.get()) json("{}", 503) else json("[]")
                }
                "/api/front/latest.jpg" -> if (down.get()) json("{}", 503) else drivewayResponse()
                "/ws" -> {
                    wsAttempts.incrementAndGet()
                    if (down.get()) json("{}", 503) else MockResponse.Builder().webSocketUpgrade(activitySocket(socket)).build()
                }
                else -> json("{}")
            }
        }
        val vm = appWithoutRemote("silent-five-min.preferences_pb", elapsed = { elapsedMs })
        compose.awaitMain { vm.feed.connected && vm.feed.activity["front"]?.objects == listOf("person", "car") }
        compose.onNodeWithText("PERSON +1", useUnmergedTree = true).assertIsDisplayed()

        // Advance past ReviewFetches.FULL_EVERY_MS (5 minutes) so a review catch-up would otherwise show a spinner.
        elapsedMs += 6 * 60_000L
        val reviewsBeforeOutage = reviewCalls.get()
        val latch = CountDownLatch(1)
        holdConfirm.set(latch)
        down.set(true)
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        try {
            assertTrue("Confirmation config read should start", confirmReached.await(5, TimeUnit.SECONDS))
            compose.runOnIdle {
                assertFalse("Silent camera confirmation must not show spinner", vm.cameraStatus.refreshing)
                assertFalse("Confirming outage after 5+ minutes must not show review spinner", vm.refreshingReviews)
            }
            assertEquals("Outage confirmation must not trigger a full review fetch", reviewsBeforeOutage, reviewCalls.get())
        } finally {
            holdConfirm.set(null)
            latch.countDown()
        }

        compose.awaitText("Can't reach Frigate")
        compose.onNodeWithText("PERSON +1", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("MOTION", useUnmergedTree = true).assertDoesNotExist()
        val callsBeforeSwitch = configCalls.get()
        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        compose.waitForIdle()
        compose.runOnIdle { vm.nav.tab = Tab.CAMERAS }
        compose.waitForIdle()
        assertEquals(callsBeforeSwitch, configCalls.get())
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
    fun singleTimeoutRetriesSilentlyAndSecondTimeoutConfirmsOutage() {
        val configCalls = AtomicInteger()
        val serverDown = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> {
                    configCalls.incrementAndGet()
                    if (serverDown.get()) json("{}", 503) else json(singleCamera)
                }
                "/api/review" -> if (serverDown.get()) json("{}", 503) else json("[]")
                "/api/front/latest.jpg" -> drivewayResponse()
                "/api/version" -> json("0.18.3")
                "/ws" -> MockResponse.Builder().webSocketUpgrade(activitySocket(socket)).build()
                else -> json("{}")
            }
        }
        val (vm, remote, route) = appWithRemote("single-timeout.preferences_pb", externalVpn = true)
        compose.awaitMain { vm.startup.confirmed != null && remote.status == TunnelStatus.Home }
        compose.awaitMain { vm.feed.connected }
        compose.onNodeWithText("PERSON +1", useUnmergedTree = true).assertIsDisplayed()
        val checksBefore = route.checkedWithTunnel.size

        // A single Timeout through CameraStartup.update does not show the notice, hide badges, or run a route check.
        val callsBeforeTimeout = configCalls.get()
        recordStartupTimeout(vm)
        compose.runOnIdle { vm.reviewStore.fetches.status.finish(vm.reviews, Remote.Failed(Failure.Timeout)) }
        compose.waitForIdle()
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onNodeWithText("PERSON +1", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(checksBefore, route.checkedWithTunnel.size)

        // CameraStartup's 5 s retry runs a real config read and clears the single timeout without flashing.
        runMainLooper(5_100)
        compose.awaitMain { configCalls.get() > callsBeforeTimeout && vm.cameraStatus.cachedAt == null }
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        assertEquals(checksBefore, route.checkedWithTunnel.size)

        // Two consecutive Timeouts confirm the outage: notice shows, badges vanish, and one route check runs.
        serverDown.set(true)
        route.reach = Reach.NOT_DIRECT
        recordStartupTimeout(vm)
        recordStartupTimeout(vm)
        compose.awaitMain { remote.status == TunnelStatus.ExternalUnavailable }
        compose.awaitText("Can't reach Frigate", substring = true)
        compose.onNodeWithText("Check your VPN connection.").assertIsDisplayed()
        compose.onNodeWithText("Open WiFiman").assertIsDisplayed()
        compose.onNodeWithText("PERSON +1", useUnmergedTree = true).assertDoesNotExist()
        assertEquals(checksBefore + 1, route.checkedWithTunnel.size)
    }

    @Test
    fun staleSingleTimeoutPlusFeedConfirmationRunsSilentReadBeforeNoticeOrRouteCheck() {
        val wsDown = AtomicBoolean(false)
        val configDown = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        val holdConfirm = AtomicReference<CountDownLatch?>(null)
        val confirmReached = AtomicReference(CountDownLatch(1))
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> {
                    holdConfirm.get()?.let { latch ->
                        confirmReached.get().countDown()
                        check(latch.await(10, TimeUnit.SECONDS))
                    }
                    if (configDown.get()) json("{}", 503) else json(singleCamera)
                }
                "/api/review" -> json("[]")
                "/api/front/latest.jpg" -> drivewayResponse()
                "/api/version" -> json("0.18.3")
                "/ws" -> {
                    wsAttempts.incrementAndGet()
                    if (wsDown.get()) json("{}", 503) else MockResponse.Builder().webSocketUpgrade(activitySocket(socket)).build()
                }
                else -> json("{}")
            }
        }
        val (vm, remote, route) = appWithRemote("stale-timeout-ping.preferences_pb", externalVpn = true)
        compose.awaitMain { vm.startup.confirmed != null && remote.status == TunnelStatus.Home }
        compose.awaitMain { vm.feed.connected }
        val checksBefore = route.checkedWithTunnel.size

        // Record a stale single timeout before any feed drop, then drop the feed while holding the fresh confirming read.
        recordStartupTimeout(vm)
        compose.runOnIdle { vm.reviewStore.fetches.status.finish(vm.reviews, Remote.Failed(Failure.Timeout)) }
        val latch = CountDownLatch(1)
        holdConfirm.set(latch)
        wsDown.set(true)
        route.reach = Reach.NOT_DIRECT
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 1)
        try {
            assertTrue("Fresh confirming silent read should start", confirmReached.get().await(5, TimeUnit.SECONDS))
            compose.waitForIdle()
            compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
            compose.onNodeWithText("Check your VPN connection.").assertDoesNotExist()
            assertEquals("Route check must wait for confirming read failure", checksBefore, route.checkedWithTunnel.size)
        } finally {
            holdConfirm.set(null)
            latch.countDown()
        }

        // Confirming read succeeded: cached camera timeout clears with no notice flash and no route check.
        compose.awaitMain { vm.cameraStatus.cachedAt == null }
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        assertEquals(checksBefore, route.checkedWithTunnel.size)

        // When a fresh confirming read fails after a stale single timeout + feed drop, notice and route check fire.
        wsDown.set(false)
        compose.mainClock.advanceTimeBy(9_000)
        compose.awaitMain { vm.feed.connected }
        recordStartupTimeout(vm)
        wsDown.set(true)
        configDown.set(true)
        confirmFeedOutage(vm, socket, wsAttempts, expectedSignal = 2)
        compose.awaitMain { remote.status == TunnelStatus.ExternalUnavailable }
        compose.awaitText("Can't reach Frigate", substring = true)
        compose.onNodeWithText("Check your VPN connection.").assertIsDisplayed()
        assertEquals(checksBefore + 1, route.checkedWithTunnel.size)
    }

    @Test
    fun singleFailedPictureAndBriefBlipDoNotShowOutageNotice() {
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
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                } else {
                    drivewayResponse()
                }
                "/ws" -> MockResponse.Builder().webSocketUpgrade(activitySocket(socket, wsConnections)).build()
                else -> null
            }
        }
        compose.awaitMain { vm.feed.connected && vm.snapshots["front"].frame != null }
        compose.onNodeWithText("PERSON +1", useUnmergedTree = true).assertIsDisplayed()

        pictureFails.set(true)
        now += 5_000
        compose.mainClock.advanceTimeBy(5_100)
        compose.awaitMain { vm.snapshots["front"].failed }
        pictureFails.set(false)
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onNodeWithText("PERSON +1", useUnmergedTree = true).assertIsDisplayed()

        val before = wsConnections.get()
        socket.get()?.close(1001, "brief blip")
        compose.awaitMain { !vm.feed.connected }
        compose.mainClock.advanceTimeBy(2_200)
        compose.awaitMain { vm.feed.connected && wsConnections.get() > before }
        assertEquals(0, vm.feed.outageSignal)
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onNodeWithText("PERSON +1", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun reviewOnlyUnreachableKeepsCamerasLiveAndShowsReviewOnlyNotice() {
        val reviewDown = AtomicBoolean(false)
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(singleCamera)
                "/api/review" -> if (reviewDown.get()) json("{}", 503) else json("[]")
                "/ws" -> MockResponse.Builder().webSocketUpgrade(activitySocket()).build()
                else -> null
            }
        }
        compose.awaitMain { vm.feed.connected && vm.feed.activity["front"]?.motion == true }
        compose.onNodeWithText("PERSON +1", useUnmergedTree = true).assertIsDisplayed()

        reviewDown.set(true)
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitMain { vm.reviewStore.cachedAt != null && !vm.refreshingReviews }
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onNodeWithText("PERSON +1", useUnmergedTree = true).assertIsDisplayed()

        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitText("Couldn't update", substring = true)
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
    }

    @Test
    fun feedOutageTriggersOneRouteCheckAndRecoversAutomaticallyOnClock() {
        val down = AtomicBoolean(false)
        val socket = AtomicReference<WebSocket?>(null)
        val wsAttempts = AtomicInteger()
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(singleCamera)
                "/api/review" -> if (down.get()) json("{}", 503) else json("[]")
                "/api/front/latest.jpg" -> MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()
                "/api/version" -> json("0.18.3")
                "/ws" -> {
                    wsAttempts.incrementAndGet()
                    if (down.get()) json("{}", 503) else MockResponse.Builder().webSocketUpgrade(activitySocket(socket)).build()
                }
                else -> json("{}")
            }
        }
        val (vm, remote, route) = appWithRemote("vpn-auto.preferences_pb", externalVpn = true)
        compose.awaitMain { vm.startup.confirmed != null && remote.status == TunnelStatus.Home }
        compose.awaitMain { vm.feed.connected }
        val checksBeforeOutage = route.checkedWithTunnel.size

        // Outage starts from the live feed (no manual refresh call from the test).
        down.set(true)
        route.reach = Reach.NOT_DIRECT
        val beforeDrop = wsAttempts.get()
        socket.get()?.close(1001, "paused")
        compose.awaitMain { !vm.feed.connected }
        compose.mainClock.advanceTimeBy(2_500)
        compose.awaitMain { wsAttempts.get() >= beforeDrop + 1 }
        compose.mainClock.advanceTimeBy(4_500)
        compose.awaitMain { remote.status == TunnelStatus.ExternalUnavailable && vm.cameraStatus.cachedAt != null }
        compose.awaitText("Can't reach Frigate", substring = true)
        compose.onNodeWithText("Check your VPN connection.").assertIsDisplayed()
        compose.onNodeWithText("Open WiFiman").assertIsDisplayed()
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        assertEquals(checksBeforeOutage + 1, route.checkedWithTunnel.size)

        // Settings card reflects the same automatic route check.
        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        compose.awaitText("Frigate is unreachable. Check your VPN connection.")

        // Bring the server back with no manual refresh; advance the clock so the live feed reconnects and recovers automatically.
        compose.runOnIdle { vm.nav.tab = Tab.CAMERAS }
        down.set(false)
        route.reach = Reach.DIRECT
        repeat(6) {
            if (remote.status == TunnelStatus.Home && vm.cameraStatus.cachedAt == null) return@repeat
            compose.mainClock.advanceTimeBy(3_000)
            compose.waitForIdle()
        }
        compose.awaitMain { remote.status == TunnelStatus.Home && vm.cameraStatus.cachedAt == null }
        compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
        compose.onNodeWithText("Check your VPN connection.").assertDoesNotExist()
    }

    @Test
    fun pictureOnlyCheckDisarmsGuardWhenPicturesRecoverSoLaterRealOutageChecksRoute() {
        var now = 1_000_000L
        val pictureDown = AtomicBoolean(false)
        val serverDown = AtomicBoolean(false)
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (serverDown.get()) {
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                } else {
                    json(singleCamera)
                }
                "/api/review" -> if (serverDown.get()) {
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                } else {
                    json("[]")
                }
                "/api/front/latest.jpg" -> if (pictureDown.get()) {
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                } else {
                    drivewayResponse()
                }
                "/api/version" -> json("0.18.3")
                else -> json("{}")
            }
        }
        val (vm, remote, route) = appWithRemote("picture-disarm.preferences_pb", externalVpn = true, snapshots = Snapshots(clock = { now }))
        compose.awaitMain { vm.startup.confirmed != null && remote.status == TunnelStatus.Home }
        compose.awaitMain { vm.snapshots["front"].frame != null }
        val checksBefore = route.checkedWithTunnel.size

        // Pictures alone fail twice while route is still DIRECT -> triggers one route check.
        pictureDown.set(true)
        now += 5_000
        compose.mainClock.advanceTimeBy(5_100)
        compose.awaitMain { vm.snapshots["front"].consecutiveUnreachable == 1 }
        now += 5_000
        compose.mainClock.advanceTimeBy(5_100)
        compose.awaitMain { route.checkedWithTunnel.size == checksBefore + 1 }

        // Pictures recover -> disarms the outage guard.
        pictureDown.set(false)
        repeat(4) {
            if (vm.snapshots["front"].consecutiveUnreachable == 0) return@repeat
            now += 5_000
            compose.mainClock.advanceTimeBy(5_100)
            compose.waitForIdle()
        }
        compose.awaitMain { vm.snapshots["front"].consecutiveUnreachable == 0 }

        // A later real outage still gets its automatic route check and VPN help line.
        serverDown.set(true)
        route.reach = Reach.NOT_DIRECT
        compose.runOnIdle { vm.refreshCameras() }
        compose.awaitMain { remote.status == TunnelStatus.ExternalUnavailable }
        compose.onNodeWithText("Check your VPN connection.").assertIsDisplayed()
        assertEquals(checksBefore + 2, route.checkedWithTunnel.size)
    }

    @Test
    fun wifiManShowsOnTransportOutageWithoutToggleAndHidesOn503OrAirplaneMode() {
        val mode = AtomicReference("ok")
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
                else -> json("{}")
            }
        }
        val (vm, remote, route) = appWithRemote("no-vpn-toggle.preferences_pb", externalVpn = false, initialReach = Reach.NOT_DIRECT)
        compose.awaitMain { vm.startup.confirmed != null && remote.status == TunnelStatus.NotSetUp }

        // 503 means the phone reached home and Frigate itself is down: hide Open WiFiman and VPN hint.
        mode.set("503")
        compose.runOnIdle {
            vm.refreshCameras()
            vm.refreshReviews()
        }
        compose.awaitMain { vm.cameraStatus.lastFailure is Failure.Http && vm.reviewStore.fetches.status.lastFailure is Failure.Http }
        compose.awaitText("Can't reach Frigate", substring = true)
        compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
        compose.onNodeWithText("Check your VPN connection.").assertDoesNotExist()
        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        compose.awaitText("Can't reach Frigate")
        compose.onNodeWithText("Frigate is unreachable.", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.runOnIdle { vm.nav.tab = Tab.CAMERAS }

        // Transport failure on a network offers Open WiFiman together with the short VPN line, and Settings agrees.
        mode.set("offline")
        compose.runOnIdle {
            vm.refreshCameras()
            vm.refreshReviews()
        }
        compose.awaitMain { vm.cameraStatus.lastFailure == Failure.Offline }
        compose.awaitText("Open WiFiman")
        compose.onNodeWithText("Check your VPN connection.").assertIsDisplayed()
        assertFalse(remote.hasTunnelLog)
        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        compose.awaitText("Frigate is unreachable. Check your VPN connection.")
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
        compose.runOnIdle { vm.nav.tab = Tab.CAMERAS }

        // With no network (airplane mode), Open WiFiman and the VPN line hide while Retry remains, and Settings agrees.
        route.reach = Reach.NO_NETWORK
        compose.runOnIdle { remote.check() }
        compose.awaitMain { !remote.hasNetwork }
        compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
        compose.onNodeWithText("Check your VPN connection.").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertIsDisplayed()
        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        compose.awaitText("No network connection. The app connects when you are back online.")
        compose.runOnIdle { vm.nav.tab = Tab.CAMERAS }

        // Recovery clears both Cameras and Settings back to quiet.
        route.reach = Reach.DIRECT
        mode.set("ok")
        compose.runOnIdle { remote.check() }
        compose.awaitMain { vm.cameraStatus.cachedAt == null }
        runMainLooper(31_000)
        compose.awaitMain { vm.reviewStore.cachedAt == null }
        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        compose.waitForIdle()
        compose.onNodeWithText("Frigate is unreachable.", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onNodeWithText("No network connection.", substring = true).assertDoesNotExist()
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
        assertTrue(lotDesc, "No activity in 24h" in lotDesc)
        compose.onNodeWithText("No activity in 24h", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Person", substring = true, useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun airplaneModeAndServerDownNoticesShareLayoutWithRemoteAccess() {
        val mode = AtomicReference("ok")
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (mode.get() == "ok") json(singleCamera) else json("{}", 503)
                "/api/review" -> if (mode.get() == "ok") json("[]") else json("{}", 503)
                "/api/version" -> json("0.18.3")
                else -> json("{}")
            }
        }
        val (vm, remote, route) = appWithRemote("airplane-layout.preferences_pb", externalVpn = true)
        compose.awaitMain { vm.startup.confirmed != null && remote.status == TunnelStatus.Home }

        // Server-down (HTTP 503 on a working route, no WiFiman): icon + text + inline Retry.
        mode.set("503")
        compose.runOnIdle {
            vm.refreshCameras()
            vm.refreshReviews()
        }
        val (serverDownText, serverDownRetry) = noticeBounds()
        compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
        assertTrue("Server-down Retry should sit inline to the right", serverDownRetry.left >= serverDownText.right)

        // Airplane mode (NoNetwork, no WiFiman): exact same single-line layout.
        route.reach = Reach.NO_NETWORK
        compose.runOnIdle { remote.check() }
        compose.awaitMain { remote.status == TunnelStatus.NoNetwork }
        val (airplaneText, airplaneRetry) = noticeBounds()
        compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
        assertEquals("Same icon inset", serverDownText.left, airplaneText.left, 1f)
        assertEquals("Same Retry vertical center", serverDownRetry.center.y, airplaneRetry.center.y, 2f)
        assertEquals("Same Retry left", serverDownRetry.left, airplaneRetry.left, 2f)

        // VPN outage on a network: same icon inset, with VPN line and Retry + Open WiFiman below.
        route.reach = Reach.NOT_DIRECT
        compose.runOnIdle { remote.check() }
        compose.awaitMain { remote.status == TunnelStatus.ExternalUnavailable }
        val (vpnText, vpnRetry) = noticeBounds()
        compose.onNodeWithText("Open WiFiman").assertIsDisplayed()
        assertEquals("Same icon inset when WiFiman is shown", airplaneText.left, vpnText.left, 1f)
        assertEquals("Retry aligns with notice text when paired with WiFiman", vpnText.left, vpnRetry.left, 1f)
    }

    private fun appWithoutRemote(fileName: String, elapsed: () -> Long): AppViewModel {
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, fileName), scope)
        runBlocking { store.save(ServerSettings(baseUrl = server.server.url("/").toString())) }
        val vm = AppViewModel(SavedStateHandle(), store, elapsed = elapsed).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        compose.setContent { FrigateTheme { App(vm) } }
        compose.awaitMain { vm.cameras !is Remote.Loading && vm.reviews !is Remote.Loading }
        return vm
    }

    private fun confirmFeedOutage(
        vm: AppViewModel,
        socket: AtomicReference<WebSocket?>,
        wsAttempts: AtomicInteger,
        expectedSignal: Int,
    ) {
        val beforeDrop = wsAttempts.get()
        socket.get()?.close(1001, "server down")
        compose.awaitMain { !vm.feed.connected }
        compose.mainClock.advanceTimeBy(2_500)
        compose.awaitMain { wsAttempts.get() >= beforeDrop + 1 }
        compose.mainClock.advanceTimeBy(4_500)
        compose.awaitMain { vm.feed.outageSignal >= expectedSignal }
    }

    private fun recordStartupTimeout(vm: AppViewModel) {
        compose.runOnIdle {
            runBlocking {
                vm.startup.update(vm.savedSettings, Remote.Failed(Failure.Timeout), null, foreground = true)
            }
        }
    }

    private fun appWithRemote(
        fileName: String,
        externalVpn: Boolean,
        initialReach: Reach = Reach.DIRECT,
        snapshots: Snapshots = Snapshots(),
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
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote, snapshots = snapshots).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        compose.setContent { FrigateTheme { App(vm) } }
        return Triple(vm, remote, route)
    }

    private fun activitySocket(
        socketRef: AtomicReference<WebSocket?>? = null,
        connections: AtomicInteger? = null,
    ) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            connections?.incrementAndGet()
            socketRef?.set(webSocket)
            val payload = """{"front":{"motion":true,"objects":[{"label":"person"},{"label":"car"}]}}"""
            webSocket.send("""{"topic":"camera_activity","payload":${JsonPrimitive(payload)}}""")
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
        }
    }

    private fun drivewayResponse(): MockResponse = MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()

    private fun noticeBounds(): Pair<Rect, Rect> {
        compose.awaitText("Can't reach Frigate")
        val text = compose.onNodeWithText("Can't reach Frigate", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val retry = compose.onNodeWithText("Retry", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        return text to retry
    }
}
