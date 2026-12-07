package com.jtn.frigateviewer.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.StartupGrid
import com.jtn.frigateviewer.data.pictureOwner
import com.jtn.frigateviewer.tunnel.FakeBackend
import com.jtn.frigateviewer.tunnel.FakeRoute
import com.jtn.frigateviewer.tunnel.Reach
import com.jtn.frigateviewer.tunnel.RemoteAccess
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.OkHttpClient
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

@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
class OutageUiTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val config = """{"cameras":{"front":{"friendly_name":"Front"}},"go2rtc":{"streams":{}}}"""
    private val driveway = Camera("driveway", "Driveway", 0, true, emptyMap(), 16, 9)

    @After
    fun tearDown() = scope.cancel()

    private fun textColor(text: String): Color {
        val node = compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        return layouts.first().layoutInput.style.color
    }

    private fun failingApi(): FrigateApi {
        val client = OkHttpClient.Builder().addInterceptor { throw IOException("offline") }.build()
        return FrigateApi(client, "http://camera.invalid/")
    }

    @Test
    fun tileChipIsRedOnlyForServerOfflineAndNeutralWithAgeDuringOutage() {
        var now = 1_000_000L
        val snapshots = Snapshots(clock = { now })
        runBlocking {
            snapshots.refresh("driveway", 5_000) { PreviewFrame(ScreenshotTest.driveway, offline = false) }
            now += 90_000
            snapshots.refresh("driveway", 5_000) { throw IOException("down") }
        }
        var alertColor = Color.Unspecified
        compose.setContent {
            CompositionLocalProvider(LocalSnapshots provides snapshots) {
                FrigateTheme {
                    alertColor = Palette.Alert
                    CameraTile(
                        api = failingApi(),
                        camera = driveway,
                        summary = CameraSummary.NONE,
                        activityNotice = null,
                        now = null,
                        compact = false,
                        trackReviews = true,
                        visible = false,
                    ) {}
                }
            }
        }
        compose.onNodeWithText("Last seen 1m ago", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(Color.White, textColor("Last seen 1m ago"))
        compose.onNodeWithText("Offline", substring = true, useUnmergedTree = true).assertDoesNotExist()
        val unreachableDesc = compose.onNode(hasContentDescription("Driveway", substring = true))
            .fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single()
        assertTrue(unreachableDesc, "last seen 1m ago" in unreachableDesc)
        assertFalse(unreachableDesc, "offline" in unreachableDesc)

        runBlocking {
            snapshots.refresh("driveway", 5_000) { PreviewFrame(ScreenshotTest.driveway, offline = true) }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Camera offline · Last available image", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(alertColor, textColor("Camera offline · Last available image"))
    }

    @Test
    fun cachedStartupPictureUsesNeutralChipRatherThanRed() {
        var now = 1_000_000L
        val snapshots = Snapshots(clock = { now })
        runBlocking {
            snapshots.refresh("driveway", 5_000) { PreviewFrame(ScreenshotTest.driveway, offline = false) }
        }
        now += 90_000
        val follower = kotlinx.coroutines.CoroutineScope(Dispatchers.Main.immediate).launch {
            snapshots.follow("driveway", 5_000) { kotlinx.coroutines.awaitCancellation() }
        }
        try {
            compose.setContent {
                CompositionLocalProvider(LocalSnapshots provides snapshots) {
                    FrigateTheme {
                        CameraTile(
                            api = failingApi(),
                            camera = driveway,
                            summary = CameraSummary.NONE,
                            activityNotice = null,
                            now = null,
                            compact = false,
                            trackReviews = true,
                            visible = false,
                        ) {}
                    }
                }
            }
            compose.onNodeWithText("Last available image", useUnmergedTree = true).assertIsDisplayed()
            assertEquals(Color.White, textColor("Last available image"))
        } finally {
            follower.cancel()
        }
    }

    @Test
    fun forbiddenReviewShowsUnavailableInsteadOfCantReach() {
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(config)
                "/api/review" -> json("{}", 403)
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitText("Last 24 hours · Activity unavailable")
        compose.onNodeWithText("Could not load this").assertIsDisplayed()
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
    }

    @Test
    fun staleActivityBadgesHideDuringOutageAndShowWhenHealthy() {
        val snapshots = Snapshots()
        runBlocking {
            snapshots.refresh("driveway", 5_000) { PreviewFrame(ScreenshotTest.driveway, offline = false) }
        }
        var outage by mutableStateOf(false)
        var activityNotice by mutableStateOf<UiText?>(null)
        compose.setContent {
            CompositionLocalProvider(LocalSnapshots provides snapshots) {
                FrigateTheme {
                    CameraTile(
                        api = failingApi(),
                        camera = driveway,
                        summary = CameraSummary.NONE,
                        activityNotice = activityNotice,
                        now = "Motion",
                        compact = false,
                        trackReviews = true,
                        visible = false,
                        outage = outage,
                    ) {}
                }
            }
        }
        compose.onNodeWithText("MOTION", useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(hasContentDescription("Motion now", substring = true)).assertExists()

        // Activity outage hides the stale live badge.
        activityNotice = uiText(R.string.status_cant_reach)
        compose.waitForIdle()
        compose.onNodeWithText("MOTION", useUnmergedTree = true).assertDoesNotExist()
        compose.onNode(hasContentDescription("Motion now", substring = true)).assertDoesNotExist()

        // Initial loading keeps live activity visible.
        activityNotice = uiText(R.string.status_activity_loading)
        compose.waitForIdle()
        compose.onNodeWithText("MOTION", useUnmergedTree = true).assertIsDisplayed()

        // Camera list or route outage hides the stale live badge.
        activityNotice = null
        outage = true
        compose.waitForIdle()
        compose.onNodeWithText("MOTION", useUnmergedTree = true).assertDoesNotExist()

        // Snapshot failure alone hides the stale live badge too.
        outage = false
        runBlocking { snapshots.refresh("driveway", 5_000) { throw IOException("down") } }
        compose.waitForIdle()
        compose.onNodeWithText("MOTION", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun camerasGridShowsOneNoticeAndOneRetryThatReloadsBoth() {
        val down = AtomicBoolean(false)
        val configCalls = AtomicInteger()
        val reviewCalls = AtomicInteger()
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> {
                    configCalls.incrementAndGet()
                    if (down.get()) json("{}", 503) else json(config)
                }
                "/api/review" -> {
                    reviewCalls.incrementAndGet()
                    if (down.get()) json("{}", 503) else json("[]")
                }
                else -> null
            }
        }

        down.set(true)
        compose.runOnIdle {
            vm.refreshCameras()
            vm.refreshReviews()
        }
        compose.awaitMain { vm.cameraStatus.cachedAt != null && vm.reviewStore.cachedAt != null }
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        compose.onAllNodesWithText("Can't reach Frigate · Last updated", substring = true).assertCountEquals(1)
        compose.onNodeWithText("Camera list update failed", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Activity update failed", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Saved cameras", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Activity unavailable", substring = true).assertDoesNotExist()

        val configsBefore = configCalls.get()
        val reviewsBefore = reviewCalls.get()
        down.set(false)
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain {
            configCalls.get() > configsBefore &&
                reviewCalls.get() > reviewsBefore &&
                vm.cameraStatus.cachedAt == null &&
                vm.reviewStore.activityNotice == null
        }
        compose.onAllNodesWithText("Retry").assertCountEquals(0)
    }

    @Test
    fun coldStartOutageOnCamerasAndReviewUsesUnifiedWordingAndSingleRetry() {
        val down = AtomicBoolean(true)
        val configCalls = AtomicInteger()
        val reviewCalls = AtomicInteger()
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> {
                    configCalls.incrementAndGet()
                    if (down.get()) json("{}", 503) else json(config)
                }
                "/api/review" -> {
                    reviewCalls.incrementAndGet()
                    if (down.get()) json("{}", 503) else json("[]")
                }
                else -> null
            }
        }
        compose.awaitText("Can't reach Frigate")
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        compose.onNodeWithText("Could not load this").assertDoesNotExist()
        compose.onNodeWithText("Activity unavailable").assertDoesNotExist()

        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitText("Last 24 hours · Can't reach Frigate")
        compose.onNodeWithText("Can't reach Frigate").assertIsDisplayed()
        compose.onNodeWithText("Could not load this").assertDoesNotExist()
        compose.onNodeWithText("Activity unavailable", substring = true).assertDoesNotExist()

        compose.runOnIdle { vm.nav.tab = Tab.CAMERAS }
        val configsBefore = configCalls.get()
        val reviewsBefore = reviewCalls.get()
        down.set(false)
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain {
            configCalls.get() > configsBefore &&
                reviewCalls.get() > reviewsBefore &&
                vm.cameras is Remote.Ready &&
                vm.reviews is Remote.Ready
        }
    }

    @Test
    fun tunnelOutageOverCachedGridHidesDuplicateActivityNotice() {
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = json("{}", 503)
        }
        val store = testSettingsStore(File(temp.root, "tunnel-outage.preferences_pb"), scope)
        runBlocking {
            val owner = store.save(ServerSettings(baseUrl = server.server.url("/").toString()))
            store.tunnelPreferences.setExternalVpn(true)
            store.startup.save(owner, StartupGrid(owner.pictureOwner, System.currentTimeMillis(), listOf(driveway)))
        }
        val remote = RemoteAccess(scope, store, FakeBackend(), FakeRoute(Reach.NOT_DIRECT), "test.viewer")
        remote.foreground()
        val vm = AppViewModel(SavedStateHandle(), store, remoteAccess = remote).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        compose.setContent { FrigateTheme { App(vm) } }
        compose.awaitMain { vm.reviews is Remote.Failed && vm.cameraStatus.cachedAt != null }
        compose.awaitText("Can't reach Frigate · Last updated", substring = true)
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        compose.onNodeWithText("Activity unavailable", substring = true).assertDoesNotExist()
    }

    @Test
    fun reviewCachedOutageUsesUnifiedWordingInHeaderAndBanner() {
        val now = System.currentTimeMillis() / 1000
        val alert = """[{"id":"r1","camera":"front","start_time":$now,"end_time":null,
            "has_been_reviewed":false,"severity":"alert","thumb_path":"/media/frigate/clips/review/r1.webp"}]"""
        val down = AtomicBoolean(false)
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(config)
                "/api/review" -> if (down.get()) json("{}", 503) else json(alert)
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitText("Last 24 hours · 1 to review")

        down.set(true)
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitMain { vm.reviewStore.cachedAt != null && !vm.refreshingReviews }
        compose.onNodeWithText("Last 24 hours · Can't reach Frigate").assertIsDisplayed()
        compose.onNodeWithText("Can't reach Frigate · Last updated", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Activity unavailable", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Activity update failed", substring = true).assertDoesNotExist()
    }

    @Test
    fun showOlderDuringOutageShowsFailureWithRetryAndRecovers() {
        val history = BusyReviewDay(System.currentTimeMillis() / 1000)
        val down = AtomicBoolean(false)
        val vm = compose.showApp(server.server, temp.root, scope) { req ->
            if (req.url.encodedPath == "/api/review") {
                if (down.get()) json("{}", 503) else history.page(req)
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
        compose.onNodeWithText("Show older").assertIsDisplayed()

        down.set(true)
        compose.onNodeWithText("Show older").performClick()
        compose.awaitMain { vm.reviewStore.listFetches.olderFailure != null && !vm.refreshingReviews }
        compose.onNodeWithText("Show older").assertDoesNotExist()
        val olderRetry = hasText("Retry") and hasAnySibling(hasText("Can't reach Frigate"))
        compose.onNodeWithText("Can't reach Frigate").assertIsDisplayed()
        compose.onNode(olderRetry).assertIsDisplayed()

        down.set(false)
        compose.onNode(olderRetry).performClick()
        compose.awaitMain { vm.filteredReviews.singleOrNull()?.camera == "driveway" }
        compose.onNode(hasContentDescription("Person: Alex", substring = true)).assertIsDisplayed()
        compose.onNodeWithText("Show older").assertDoesNotExist()
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
    }

    @Test
    fun showOlderServerErrorShowsDistinctMessageAndClearsOnRefresh() {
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

        fail500.set(true)
        compose.onNodeWithText("Show older").performClick()
        compose.awaitMain { vm.reviewStore.listFetches.olderFailure != null && !vm.refreshingReviews }
        compose.onNodeWithText("Couldn't load older items").assertIsDisplayed()

        fail500.set(false)
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitMain { vm.reviewStore.listFetches.olderFailure == null && !vm.refreshingReviews }
        list.performScrollToIndex(1)
        compose.onNodeWithText("Show older").assertIsDisplayed()
    }
}
