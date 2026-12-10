package com.jtn.frigateviewer.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.StartupGrid
import com.jtn.frigateviewer.data.pictureOwner
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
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
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.Buffer
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
class OutageRecoveryTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val config = """{"cameras":{"front":{"friendly_name":"Front"}},"go2rtc":{"streams":{}}}"""
    private val driveway = Camera("driveway", "Driveway", 0, true, emptyMap(), 16, 9)

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun liveBadgeSurvivesPictureFailureAnd403AndHidesDuringOutageThenRecovers() {
        val configDown = AtomicBoolean(false)
        val pictureDown = AtomicBoolean(false)
        val reviewStatus = AtomicInteger(200)
        val socket = AtomicReference<WebSocket?>(null)
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (configDown.get()) json("{}", 503) else json(config)
                "/api/review" -> json(if (reviewStatus.get() == 200) "[]" else "{}", reviewStatus.get())
                "/api/front/latest.jpg" -> if (pictureDown.get()) {
                    json("{}", 503)
                } else {
                    MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()
                }
                "/ws" -> MockResponse.Builder().webSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        socket.set(webSocket)
                        val payload = """{"front":{"motion":true,"objects":[]}}"""
                        webSocket.send("""{"topic":"camera_activity","payload":${JsonPrimitive(payload)}}""")
                    }
                }).build()
                else -> null
            }
        }

        // Healthy live feed shows MOTION badge on the tile.
        compose.awaitMain { vm.feed.connected && vm.feed.activity["front"]?.motion == true }
        compose.onNodeWithText("MOTION", useUnmergedTree = true).assertIsDisplayed()

        // A single failed picture or a 403 on activity does not hide the live badge.
        pictureDown.set(true)
        reviewStatus.set(403)
        compose.runOnIdle {
            vm.snapshots.reloadAll()
            vm.refreshReviews()
        }
        compose.awaitMain { vm.snapshots["front"].failed && vm.reviews is Remote.Failed }
        compose.onNodeWithText("MOTION", useUnmergedTree = true).assertIsDisplayed()

        // Confirmed unreachable camera list hides the stale live badge even while the socket is open.
        configDown.set(true)
        compose.runOnIdle { vm.refreshCameras() }
        compose.awaitMain { vm.cameraStatus.lastFailure?.isUnreachable == true }
        compose.onNodeWithText("MOTION", useUnmergedTree = true).assertDoesNotExist()

        // Recovery brings the live badge back.
        configDown.set(false)
        compose.runOnIdle { vm.refreshCameras() }
        compose.awaitMain { vm.cameraStatus.cachedAt == null }
        compose.onNodeWithText("MOTION", useUnmergedTree = true).assertIsDisplayed()

        // Disconnecting the live feed hides the live badge.
        socket.get()?.close(1000, "closed")
        compose.awaitMain { !vm.feed.connected }
        compose.onNodeWithText("MOTION", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun coldStartOverTunnelWithNoSavedGridUsesCantReachFrigate() {
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = json("{}", 503)
        }
        val store = testSettingsStore(File(temp.root, "tunnel-cold.preferences_pb"), scope)
        runBlocking {
            store.save(ServerSettings(baseUrl = server.server.url("/").toString()))
            store.tunnelPreferences.setExternalVpn(true)
        }
        val remote = RemoteAccess(scope, store, FakeBackend(), FakeRoute(Reach.NOT_DIRECT), "test.viewer")
        remote.foreground()
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        compose.setContent {
            CompositionLocalProvider(LocalClock provides { FIXED_TEST_NOW_MS }) { FrigateTheme { App(vm) } }
        }
        compose.awaitText("Can't reach Frigate")
        compose.onAllNodesWithText("Can't reach Frigate", substring = true).assertCountEquals(1)
        compose.onNodeWithText("Check your VPN connection.").assertIsDisplayed()
        compose.onNodeWithText("Frigate is unreachable.", substring = true).assertDoesNotExist()
        compose.onNodeWithText("The server reported HTTP error 503").assertDoesNotExist()
        compose.onNodeWithText("Could not connect to the server").assertDoesNotExist()
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
    }

    @Test
    fun routeHelpRetryReloadsCamerasActivityAndPictures() {
        val offline = AtomicBoolean(false)
        val configCalls = AtomicInteger()
        val reviewCalls = AtomicInteger()
        val pictureCalls = AtomicInteger()
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> {
                    configCalls.incrementAndGet()
                    if (offline.get()) json("{}", 503) else json("""{"cameras":{"driveway":{"friendly_name":"Driveway"}}}""")
                }
                "/api/review" -> {
                    reviewCalls.incrementAndGet()
                    if (offline.get()) json("{}", 503) else json("[]")
                }
                "/api/driveway/latest.jpg" -> {
                    pictureCalls.incrementAndGet()
                    if (offline.get()) {
                        json("{}", 503)
                    } else {
                        MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()
                    }
                }
                "/api/version" -> json("0.18.3")
                else -> json("{}")
            }
        }
        val store = testSettingsStore(File(temp.root, "route-retry.preferences_pb"), scope)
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
        compose.setContent {
            CompositionLocalProvider(LocalClock provides { FIXED_TEST_NOW_MS }) { FrigateTheme { App(vm) } }
        }
        compose.awaitMain { vm.startup.confirmed != null && vm.snapshots["driveway"].frame != null }

        // Enter confirmed-grid route outage where compact RouteHelp + Retry shows.
        offline.set(true)
        route.reach = Reach.NOT_DIRECT
        compose.runOnIdle {
            remote.check()
            vm.refreshReviews()
        }
        compose.awaitMain { vm.cameraStatus.cachedAt != null && vm.reviewStore.cachedAt != null }
        compose.awaitText("Can't reach Frigate", substring = true)
        compose.onAllNodesWithText("Retry").assertCountEquals(1)

        // Tap Retry while route recovers: reloads route, cameras, activity, and pictures.
        val configsBefore = configCalls.get()
        val reviewsBefore = reviewCalls.get()
        val picturesBefore = pictureCalls.get()
        route.reach = Reach.DIRECT
        offline.set(false)
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain {
            remote.routeReady &&
                configCalls.get() > configsBefore &&
                reviewCalls.get() > reviewsBefore &&
                pictureCalls.get() > picturesBefore &&
                vm.cameraStatus.cachedAt == null &&
                vm.reviewStore.cachedAt == null
        }
        org.junit.Assert.assertEquals(configsBefore + 1, configCalls.get())
    }

    @Test
    fun tunnelOutageOverCachedGridHidesDuplicateActivityNotice() {
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = json("{}", 503)
        }
        val twoMinutesAgo = FIXED_TEST_NOW_MS - 2 * 60_000L
        val store = testSettingsStore(File(temp.root, "tunnel-outage.preferences_pb"), scope)
        runBlocking {
            val owner = store.save(ServerSettings(baseUrl = server.server.url("/").toString()))
            store.tunnelPreferences.setExternalVpn(true)
            store.startup.save(owner, StartupGrid(owner.pictureOwner, twoMinutesAgo, listOf(driveway)))
        }
        val remote = RemoteAccess(scope, store, FakeBackend(), FakeRoute(Reach.NOT_DIRECT), "test.viewer")
        remote.foreground()
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        compose.setContent {
            CompositionLocalProvider(LocalClock provides { FIXED_TEST_NOW_MS }) { FrigateTheme { App(vm) } }
        }
        compose.awaitMain { vm.reviews is Remote.Failed && vm.cameraStatus.cachedAt != null }
        compose.awaitText("Can't reach Frigate · Last updated 2m ago")
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        compose.onNodeWithText("Activity unavailable", substring = true).assertDoesNotExist()
    }

    @Test
    fun reviewCachedOutageUsesUnifiedWordingInHeaderAndBanner() {
        val now = FIXED_TEST_NOW_SEC
        val alert = """[{"id":"r1","camera":"front","start_time":$now,"end_time":null,
            "has_been_reviewed":false,"severity":"alert","thumb_path":"/media/frigate/clips/review/r1.webp"}]"""
        val down = AtomicBoolean(false)
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> if (down.get()) json("{}", 503) else json(config)
                "/api/review" -> if (down.get()) json("{}", 503) else json(alert)
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitText("Last 24 hours · 1 to review")

        down.set(true)
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitMain { vm.cameraStatus.cachedAt != null && vm.reviewStore.cachedAt != null && !vm.refreshingReviews }
        compose.onNodeWithText("Last 24 hours · 1 to review").assertIsDisplayed()
        compose.onAllNodesWithText("Can't reach Frigate").assertCountEquals(1)
        compose.onNodeWithText("Can't reach Frigate").assertIsDisplayed()
        compose.onNodeWithText("Activity unavailable", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Activity update failed", substring = true).assertDoesNotExist()
    }

    @Test
    fun showOlderDuringOutageShowsSingleNoticeDisablesRetryWhileRefreshingAndRecovers() {
        val history = BusyReviewDay(FIXED_TEST_NOW_SEC)
        val down = AtomicBoolean(false)
        val holdRetry = AtomicReference<CountDownLatch?>(null)
        val vm = compose.showApp(server.server, temp.root, scope) { req ->
            when (req.url.encodedPath) {
                "/api/fork/app/config" -> {
                    holdRetry.get()?.let { check(it.await(10, TimeUnit.SECONDS)) }
                    if (down.get()) json("{}", 503) else null
                }
                "/api/review" -> {
                    holdRetry.get()?.let { check(it.await(10, TimeUnit.SECONDS)) }
                    if (down.get()) json("{}", 503) else history.page(req)
                }
                else -> null
            }
        }
        compose.runOnIdle {
            vm.nav.tab = Tab.REVIEW
            vm.cameraFilter = "driveway"
        }
        compose.awaitMain { vm.reviewStore.listFetches.pageLimitReached && !vm.refreshingReviews }
        val list = compose.onNode(hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
        list.performScrollToIndex(1)
        compose.onNodeWithText("Show older").assertIsDisplayed()

        // Outage when tapping Show older: single notice, single Retry, no top banner.
        down.set(true)
        compose.onNodeWithText("Show older").performClick()
        compose.awaitMain {
            vm.cameraStatus.cachedAt != null && vm.reviewStore.listFetches.olderFailure != null && !vm.refreshingReviews
        }
        compose.onNodeWithText("Show older").assertDoesNotExist()
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        val olderRetry = hasText("Retry") and hasAnySibling(hasText("Can't reach Frigate"))
        compose.onNodeWithText("Can't reach Frigate").assertIsDisplayed()
        compose.onNode(olderRetry).assertIsDisplayed()

        // While a retry is running, the Retry button is disabled so taps are not silently dropped.
        val latch = CountDownLatch(1)
        holdRetry.set(latch)
        down.set(false)
        try {
            compose.onNode(olderRetry).performClick()
            compose.awaitMain { vm.refreshingReviews }
            compose.onNode(olderRetry).assertIsNotEnabled()
        } finally {
            holdRetry.set(null)
            latch.countDown()
        }

        compose.awaitMain { vm.filteredReviews.singleOrNull()?.camera == "driveway" && vm.cameraStatus.cachedAt == null }
        compose.onNode(hasContentDescription("Person: Alex", substring = true)).assertIsDisplayed()
        compose.onNodeWithText("Show older").assertDoesNotExist()
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
    }

    @Test
    fun showOlderServerErrorAndHeadFailureKeepConsistentWordingAndSingleRetry() {
        val history = BusyReviewDay(FIXED_TEST_NOW_SEC)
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

        // Head refresh fails with 500, then Show older fails with 500: never "Can't reach Frigate", only one notice and one Retry.
        fail500.set(true)
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitMain { vm.reviewStore.cachedAt != null && !vm.refreshingReviews }
        compose.onNodeWithText("Last 24 hours").assertIsDisplayed()
        compose.onAllNodesWithText("Couldn't update", substring = true).assertCountEquals(1)
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onAllNodesWithText("Retry").assertCountEquals(1)

        compose.onNodeWithText("Show older").performClick()
        compose.awaitMain { vm.reviewStore.listFetches.olderFailure != null && !vm.refreshingReviews }
        compose.onNodeWithText("Couldn't load older items").assertIsDisplayed()
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onAllNodesWithText("Retry").assertCountEquals(1)

        fail500.set(false)
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitMain { vm.reviewStore.listFetches.olderFailure == null && !vm.refreshingReviews }
        list.performScrollToIndex(1)
        compose.onNodeWithText("Show older").assertIsDisplayed()
    }

    @Test
    fun refreshFailureAfterFailedShowOlderClearsOlderFailureAndShowsTopRetry() {
        val history = BusyReviewDay(FIXED_TEST_NOW_SEC)
        val status = AtomicInteger(200)
        val calls = AtomicInteger()
        val vm = compose.showApp(server.server, temp.root, scope) { req ->
            when (req.url.encodedPath) {
                "/api/fork/app/config" -> if (status.get() == 503) json("{}", 503) else null
                "/api/review" -> {
                    calls.incrementAndGet()
                    val code = status.get()
                    if (code == 200) history.page(req) else json("{}", code)
                }
                else -> null
            }
        }
        compose.runOnIdle {
            vm.nav.tab = Tab.REVIEW
            vm.cameraFilter = "driveway"
        }
        compose.awaitMain { vm.reviewStore.listFetches.pageLimitReached && !vm.refreshingReviews }
        val list = compose.onNode(hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
        list.performScrollToIndex(1)

        // Show older fails with 500 while head is healthy.
        status.set(500)
        compose.onNodeWithText("Show older").performClick()
        compose.awaitMain { vm.reviewStore.listFetches.olderFailure != null && !vm.refreshingReviews }
        compose.onNodeWithText("Couldn't load older items").assertIsDisplayed()
        compose.onAllNodesWithText("Retry").assertCountEquals(1)

        // A later server 503 outage: list failure wins, olderFailure clears, single banner notice without header duplicate.
        status.set(503)
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitMain {
            vm.cameraStatus.cachedAt != null &&
                vm.reviewStore.cachedAt != null &&
                vm.reviewStore.listFetches.olderFailure == null &&
                !vm.refreshingReviews
        }
        compose.onNodeWithText("Last 24 hours").assertIsDisplayed()
        compose.onAllNodesWithText("Can't reach Frigate", substring = true).assertCountEquals(1)
        compose.onNodeWithText("Couldn't load older items").assertDoesNotExist()
        compose.onAllNodesWithText("Retry").assertCountEquals(1)

        // Tapping that single Retry reloads the list and clears the outage.
        val beforeRetry = calls.get()
        status.set(200)
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain { calls.get() > beforeRetry && vm.reviewStore.cachedAt == null && !vm.refreshingReviews }
        compose.onAllNodesWithText("Retry").assertCountEquals(0)
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
    }
}
