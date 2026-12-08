package com.jtn.frigateviewer.ui

import android.graphics.BitmapFactory
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.StartupGrid
import com.jtn.frigateviewer.data.TunnelSettings
import com.jtn.frigateviewer.data.pictureOwner
import com.jtn.frigateviewer.runMainLooper
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.ObservedOutage
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import com.jtn.frigateviewer.tunnel.TunnelStatus
import com.jtn.frigateviewer.tunnel.tunnelFile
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
import org.junit.Assert.assertNull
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
class CamerasOutagePolishTest {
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
    fun airplaneModeReturnDoesNotOfferWiFimanUntilNewNetworkFails() {
        val mode = AtomicReference("ok")
        val holdReload = AtomicReference<CountDownLatch?>(null)
        val reloadStarted = AtomicReference(CountDownLatch(1))
        server.server.dispatcher = latchedOutageDispatcher(mode, holdReload, reloadStarted)
        val (vm, remote, route) = appWithRemote("airplane-return.preferences_pb", externalVpn = false, initialReach = Reach.DIRECT)
        compose.awaitMain { vm.startup.confirmed != null && remote.status == TunnelStatus.NotSetUp }

        // Enter airplane mode: notice appears with no WiFiman and no VPN line.
        mode.set("offline")
        route.reach = Reach.NO_NETWORK
        compose.runOnIdle {
            remote.check()
            vm.refreshCameras()
            vm.refreshReviews()
        }
        compose.awaitMain { !remote.hasNetwork && vm.cameraStatus.lastFailure == Failure.Offline }
        compose.awaitText("Can't reach Frigate", substring = true)
        compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
        compose.onNodeWithText("Check your VPN connection.").assertDoesNotExist()

        // Turn off airplane mode while the new network's reload is still in flight: still no WiFiman flash.
        whileReloadHeld(holdReload, reloadStarted, remote, route, Reach.NOT_DIRECT) {
            compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
            compose.onNodeWithText("Check your VPN connection.").assertDoesNotExist()
            compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
            compose.awaitText("Can't reach Frigate")
            compose.onNodeWithText("Check your VPN connection.", substring = true).assertDoesNotExist()
            compose.runOnIdle { vm.nav.tab = Tab.CAMERAS }
        }

        // Once the reload actually fails on the new network, WiFiman and the VPN line appear together.
        compose.awaitText("Open WiFiman")
        compose.onNodeWithText("Check your VPN connection.").assertIsDisplayed()

        // Repeat airplane mode -> network returns -> server answers: recovers without ever flashing WiFiman.
        route.reach = Reach.NO_NETWORK
        compose.runOnIdle { remote.check() }
        compose.awaitMain { !remote.hasNetwork }
        compose.onNodeWithText("Open WiFiman").assertDoesNotExist()

        mode.set("ok")
        whileReloadHeld(holdReload, reloadStarted, remote, route, Reach.DIRECT) {
            compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
            compose.onNodeWithText("Check your VPN connection.").assertDoesNotExist()
        }
        compose.awaitMain { vm.cameraStatus.cachedAt == null }
        runMainLooper(31_000)
        compose.awaitMain { vm.reviewStore.cachedAt == null }
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
    }

    @Test
    fun outageKeepsHeaderAndTileAlertCountsMatchingReviewBadgeAndDropsTileAge() {
        var now = 1_000_000L
        val epoch = now / 1000
        val alerts = """[
            {"id":"r1","camera":"street","start_time":$epoch,"end_time":null,"has_been_reviewed":false,"severity":"alert",
             "data":{"objects":["person"],"zones":[],"audio":[]},"thumb_path":"/media/frigate/clips/review/r1.webp"},
            {"id":"r2","camera":"street","start_time":${epoch - 60},"end_time":${epoch - 30},"has_been_reviewed":false,"severity":"alert",
             "data":{"objects":["car"],"zones":[],"audio":[]},"thumb_path":"/media/frigate/clips/review/r2.webp"}
        ]"""
        val down = AtomicBoolean(false)
        val snapshots = Snapshots(clock = { now })
        val vm = compose.showApp(server.server, temp.root, scope, snapshots = snapshots) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(twoCameras)
                "/api/review" -> if (down.get()) json("{}", 503) else json(alerts)
                "/api/lot/latest.jpg", "/api/street/latest.jpg" -> if (down.get()) json("{}", 503) else drivewayResponse()
                "/ws" -> if (down.get()) {
                    json("{}", 503)
                } else {
                    MockResponse.Builder().webSocketUpgrade(streetActivitySocket()).build()
                }
                else -> null
            }
        }
        compose.awaitMain { vm.feed.connected && vm.snapshots["street"].frame != null && vm.snapshots["lot"].frame != null }
        compose.onNodeWithText("2 cameras · 2 alerts to review").assertIsDisplayed()
        compose.onNodeWithText("PERSON +1", useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(hasContentDescription("2 alerts to review", substring = true)).assertExists()
        compose.onNode(
            hasText("2") and hasAnyAncestor(isSelectable() and hasAnyDescendant(hasText("Review"))),
            useUnmergedTree = true,
        ).assertExists()

        // During an outage, live badges hide and tile "Last seen" ages drop so they never disagree with the notice,
        // while past unreviewed alert counts stay in the header and tiles, matching the Review tab badge.
        down.set(true)
        now += 150_000
        compose.runOnIdle {
            vm.refreshCameras()
            vm.refreshReviews()
        }
        compose.mainClock.advanceTimeBy(5_100)
        compose.awaitMain {
            vm.cameraStatus.cachedAt != null && vm.reviewStore.cachedAt != null && vm.snapshots["street"].staleMs != null
        }
        compose.awaitText("Can't reach Frigate", substring = true)
        compose.onNodeWithText("2 cameras · 2 alerts to review").assertIsDisplayed()
        compose.onNode(hasContentDescription("2 alerts to review", substring = true)).assertExists()
        compose.onNode(
            hasText("2") and hasAnyAncestor(isSelectable() and hasAnyDescendant(hasText("Review"))),
            useUnmergedTree = true,
        ).assertExists()
        compose.onNodeWithText("PERSON +1", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Last seen", substring = true, useUnmergedTree = true).assertDoesNotExist()
        val streetDesc = compose.onNode(hasContentDescription("Street", substring = true))
            .fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single()
        assertFalse(streetDesc, "last seen" in streetDesc)
        assertTrue(streetDesc, "2 alerts to review" in streetDesc)
    }

    @Test
    fun coldStartAndDisabledTunnelAlignVpnHintWithWiFimanAndSettings() {
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config", "/api/review" -> MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                "/api/version" -> json("0.18.3")
                else -> json("{}")
            }
        }
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, "disabled-tunnel.preferences_pb"), scope)
        runBlocking {
            store.save(ServerSettings(baseUrl = server.server.url("/").toString()))
            store.saveTunnel(TunnelSettings(tunnelFile(), "home", enabled = false))
        }
        val route = FakeRoute(Reach.NOT_DIRECT)
        val remote = RemoteAccess(scope, store, FakeBackend(), route, "test.viewer")
        remote.foreground()
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        compose.setContent { FrigateTheme { App(vm) } }

        // Cold start with a disabled WireGuard file offers Open WiFiman alongside "Check your VPN connection.".
        compose.awaitMain { vm.cameras is Remote.Failed && remote.status == TunnelStatus.Off }
        compose.awaitText("Can't reach Frigate")
        compose.onNodeWithText("Check your VPN connection.").assertIsDisplayed()
        compose.onNodeWithText("Open WiFiman").assertIsDisplayed()

        // Settings > Remote access shows the same unreachable status on the disabled tunnel row.
        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        compose.awaitText("Frigate is unreachable. Check your VPN connection.")
    }

    @Test
    fun wifiToMobileSwitchViaWatchCallbackAndBackgroundVpnChangeBumpGeneration() {
        val mode = AtomicReference("ok")
        val holdReload = AtomicReference<CountDownLatch?>(null)
        val reloadStarted = AtomicReference(CountDownLatch(1))
        server.server.dispatcher = latchedOutageDispatcher(mode, holdReload, reloadStarted)
        val (vm, remote, route) = appWithRemote("wifi-mobile.preferences_pb", externalVpn = false, initialReach = Reach.DIRECT)
        route.network = "wifi"
        compose.awaitMain { vm.startup.confirmed != null && remote.status == TunnelStatus.NotSetUp }

        // Fail on Wi-Fi: WiFiman and VPN hint show.
        mode.set("offline")
        compose.runOnIdle {
            vm.refreshCameras()
            vm.refreshReviews()
        }
        compose.awaitText("Open WiFiman")
        compose.onNodeWithText("Check your VPN connection.").assertIsDisplayed()

        // Switch Wi-Fi -> mobile via watch callback: generation bumps immediately in markChanged(), hiding WiFiman
        // until the mobile reload fails.
        val latch = CountDownLatch(1)
        reloadStarted.set(CountDownLatch(1))
        holdReload.set(latch)
        val beforeGen = remote.networkGeneration
        try {
            route.network = "mobile"
            route.onChange?.invoke()
            compose.awaitMain { remote.networkGeneration == beforeGen + 1 }
            compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
            compose.onNodeWithText("Check your VPN connection.").assertDoesNotExist()
            compose.awaitMain { reloadStarted.get().count == 0L }
            compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
        } finally {
            holdReload.set(null)
            latch.countDown()
        }
        compose.awaitText("Open WiFiman")
        compose.onNodeWithText("Check your VPN connection.").assertIsDisplayed()

        // Background VPN change (null key + otherVpn flip) is detected by update() on foreground return.
        val genBeforeBg = remote.networkGeneration
        compose.runOnIdle { remote.background() }
        compose.awaitMain { remote.status == TunnelStatus.Inactive }
        route.otherVpn = true
        route.network = null
        compose.runOnIdle { remote.foreground() }
        compose.awaitMain { remote.status == TunnelStatus.NotSetUp && remote.otherVpnActive }
        assertEquals(genBeforeBg + 1, remote.networkGeneration)
        compose.runOnIdle { remote.background() }
        compose.awaitMain { remote.status == TunnelStatus.Inactive }
        route.otherVpn = false
        compose.runOnIdle { remote.foreground() }
        compose.awaitMain { remote.status == TunnelStatus.NotSetUp && !remote.otherVpnActive }
        assertEquals(genBeforeBg + 2, remote.networkGeneration)
    }

    @Test
    fun lateOldNetworkReviewFailureDoesNotOfferWiFimanOnNewNetwork() {
        val holdReview = AtomicReference<CountDownLatch?>(null)
        val reviewStarted = CountDownLatch(1)
        val reviewFails = AtomicBoolean(false)
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(singleCamera)
                "/api/review" -> {
                    holdReview.get()?.let { latch ->
                        reviewStarted.countDown()
                        check(latch.await(10, TimeUnit.SECONDS))
                    }
                    if (reviewFails.get()) MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build() else json("[]")
                }
                "/api/version" -> json("0.18.3")
                else -> json("{}")
            }
        }
        val (vm, remote, route) = appWithRemote("late-failure.preferences_pb", externalVpn = false, initialReach = Reach.DIRECT)
        route.network = "wifi"
        compose.awaitMain { vm.startup.confirmed != null && vm.reviews is Remote.Ready }

        // Start a review fetch on Wi-Fi, switch to mobile while it is in flight, then fail the old Wi-Fi fetch.
        val latch = CountDownLatch(1)
        holdReview.set(latch)
        reviewFails.set(true)
        val beforeGen = remote.networkGeneration
        try {
            compose.runOnIdle { vm.refreshReviews() }
            assertTrue("Old-network review read should start", reviewStarted.await(5, TimeUnit.SECONDS))
            route.network = "mobile"
            route.onChange?.invoke()
            compose.awaitMain { remote.networkGeneration == beforeGen + 1 }
        } finally {
            holdReview.set(null)
            latch.countDown()
        }
        compose.awaitMain { vm.reviewStore.fetches.status.lastFailure == Failure.Offline }
        assertEquals(beforeGen, vm.reviewStore.fetches.status.failureNetworkGeneration)
        compose.waitForIdle()
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
        compose.onNodeWithText("Check your VPN connection.").assertDoesNotExist()
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitText("Couldn't update", substring = true)
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Open WiFiman").assertDoesNotExist()
        compose.onNodeWithText("Check your VPN connection.").assertDoesNotExist()
    }

    @Test
    fun coldStartWithoutCacheShowsWiFimanAfterWatchChangeWithoutRetry() {
        val configCalls = AtomicInteger()
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> {
                    configCalls.incrementAndGet()
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                }
                "/api/review" -> MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                "/api/version" -> json("0.18.3")
                else -> json("{}")
            }
        }
        val (vm, remote, route) = appWithRemote("cold-watch.preferences_pb", externalVpn = false, initialReach = Reach.NOT_DIRECT)
        route.network = "wifi"
        compose.awaitMain { vm.cameras is Remote.Failed && remote.status == TunnelStatus.NotSetUp }

        // Watch callback bumps generation immediately; a failure on the new network during the 1s settle
        // stays current after settle finishes so WiFiman and the VPN hint show without tapping Retry.
        val beforeCalls = configCalls.get()
        route.network = "mobile"
        route.onChange?.invoke()
        compose.awaitMain { remote.networkGeneration >= 1 }
        compose.runOnIdle { vm.refreshCameras() }
        compose.awaitMain { configCalls.get() > beforeCalls && vm.cameras is Remote.Failed }
        val genDuringSettle = remote.networkGeneration
        compose.mainClock.advanceTimeBy(1_200)
        compose.waitForIdle()
        assertEquals(genDuringSettle, remote.networkGeneration)
        compose.awaitText("Can't reach Frigate")
        compose.onNodeWithText("Check your VPN connection.").assertIsDisplayed()
        compose.onNodeWithText("Open WiFiman").assertIsDisplayed()
    }

    @Test
    fun outageKeepsCachedPictureLabelAndRestoresLastSeenAfterRecovery() {
        var now = 1_000_000L
        val outageDown = AtomicBoolean(true)
        val pictureDown = AtomicBoolean(true)
        val snapshots = Snapshots(clock = { now })
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (outageDown.get()) json("{}", 503) else json(singleCamera)
                "/api/review" -> if (outageDown.get()) json("{}", 503) else json("[]")
                "/api/front/latest.jpg" -> if (pictureDown.get()) json("{}", 503) else drivewayResponse()
                "/api/version" -> json("0.18.3")
                else -> json("{}")
            }
        }
        useDefaultNetwork(networkCapabilities(metered = false))
        val store = testSettingsStore(File(temp.root, "cached-recovery.preferences_pb"), scope)
        store.startup.frames.directory = temp.newFolder()
        runBlocking {
            val owner = store.save(ServerSettings(baseUrl = server.server.url("/").toString()))
            val saved = Camera("front", "Front", 1, true, emptyMap(), 16, 9)
            store.startup.save(owner, StartupGrid(owner.pictureOwner, now - 120_000L, listOf(saved)))
            val bitmap = BitmapFactory.decodeByteArray(ScreenshotTest.driveway, 0, ScreenshotTest.driveway.size)
            requireNotNull(store.startup.frames.pictures(owner)).save("front", bitmap, now - 120_000L, offline = false)
        }
        val vm = AppViewModel(SavedStateHandle(), store, snapshots = snapshots).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        compose.setContent { FrigateTheme { App(vm) } }

        // Restored cached picture during an outage keeps "Last available image" visible and spoken, not "Last seen".
        compose.awaitMain { vm.cameraStatus.lastFailure != null && vm.snapshots["front"].failed && vm.snapshots["front"].cached }
        compose.onNodeWithText("Last available image", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Last seen", substring = true, useUnmergedTree = true).assertDoesNotExist()
        val cachedDesc = compose.onNode(hasContentDescription("Front", substring = true))
            .fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single()
        assertTrue(cachedDesc, "last available image" in cachedDesc)

        // Recover server and picture, then fail only the camera picture: "Last seen" returns outside the outage.
        outageDown.set(false)
        pictureDown.set(false)
        compose.runOnIdle {
            vm.refreshCameras()
            vm.refreshReviews()
            vm.snapshots.reloadAll()
        }
        compose.awaitMain { vm.cameraStatus.cachedAt == null && !vm.snapshots["front"].cached && !vm.snapshots["front"].failed }
        pictureDown.set(true)
        now += 90_000L
        compose.mainClock.advanceTimeBy(5_100)
        compose.awaitMain { vm.snapshots["front"].staleMs != null }
        compose.onNodeWithText("Last seen 1m ago", useUnmergedTree = true).assertIsDisplayed()
        val recoveredDesc = compose.onNode(hasContentDescription("Front", substring = true))
            .fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single()
        assertTrue(recoveredDesc, "last seen 1m ago" in recoveredDesc)
    }

    @Test
    fun settingsCardClearsOnSignOutAndServerSwitch() {
        val offline = AtomicBoolean(false)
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
                else -> json("{}")
            }
        }
        val (vm, remote, _) = appWithRemote("signout-clear.preferences_pb", externalVpn = false, initialReach = Reach.DIRECT)
        compose.awaitMain { vm.startup.confirmed != null && remote.status == TunnelStatus.NotSetUp }

        offline.set(true)
        compose.runOnIdle {
            vm.refreshCameras()
            vm.refreshReviews()
        }
        compose.awaitMain { remote.observedOutage == ObservedOutage.UNREACHABLE }
        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        compose.awaitText("Frigate is unreachable. Check your VPN connection.")

        // Signing out resets observedOutage immediately, and signing into a working server stays quiet.
        offline.set(false)
        compose.runOnIdle { vm.logout() }
        compose.awaitMain { vm.session == null }
        assertEquals(ObservedOutage.NONE, remote.observedOutage)
        assertNull(remote.unmanagedOutageStatus)

        compose.runOnIdle { vm.login(server.server.url("/").toString(), "", "", selfSignedCert = false) }
        compose.awaitMain { vm.session != null && vm.startup.confirmed != null }
        compose.runOnIdle { vm.nav.tab = Tab.SETTINGS }
        compose.waitForIdle()
        compose.onNodeWithText("Frigate is unreachable.", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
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

    private fun latchedOutageDispatcher(
        mode: AtomicReference<String>,
        holdReload: AtomicReference<CountDownLatch?>,
        reloadStarted: AtomicReference<CountDownLatch>,
    ) = object : mockwebserver3.Dispatcher() {
        override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
            "/api/fork/app/config" -> {
                holdReload.get()?.let { latch ->
                    reloadStarted.get().countDown()
                    check(latch.await(10, TimeUnit.SECONDS))
                }
                if (mode.get() == "offline") {
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                } else {
                    json(singleCamera)
                }
            }
            "/api/review" -> {
                holdReload.get()?.let { latch -> check(latch.await(10, TimeUnit.SECONDS)) }
                if (mode.get() == "offline") {
                    MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                } else {
                    json("[]")
                }
            }
            "/api/version" -> json("0.18.3")
            else -> json("{}")
        }
    }

    private fun whileReloadHeld(
        holdReload: AtomicReference<CountDownLatch?>,
        reloadStarted: AtomicReference<CountDownLatch>,
        remote: RemoteAccess,
        route: FakeRoute,
        reach: Reach,
        checkWhilePending: () -> Unit,
    ) {
        val latch = CountDownLatch(1)
        reloadStarted.set(CountDownLatch(1))
        holdReload.set(latch)
        route.reach = reach
        try {
            compose.runOnIdle { remote.check() }
            compose.awaitMain { remote.hasNetwork }
            assertTrue("New-network reload should start", reloadStarted.get().await(5, TimeUnit.SECONDS))
            compose.waitForIdle()
            checkWhilePending()
        } finally {
            holdReload.set(null)
            latch.countDown()
        }
    }

    private fun streetActivitySocket() = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            val payload = """{"street":{"motion":true,"objects":[{"label":"person"},{"label":"car"}]}}"""
            webSocket.send("""{"topic":"camera_activity","payload":${JsonPrimitive(payload)}}""")
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
        }
    }

    private fun drivewayResponse(): MockResponse = MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()
}
