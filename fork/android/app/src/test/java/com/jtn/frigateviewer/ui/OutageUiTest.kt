package com.jtn.frigateviewer.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.StartupGrid
import com.jtn.frigateviewer.data.pictureOwner
import java.io.File
import java.io.IOException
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.OkHttpClient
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
    fun tileChipIsRedOnlyForServerOfflineAndStaysRedDuringOutage() {
        var now = 1_000_000L
        val snapshots = Snapshots(clock = { now })
        runBlocking {
            snapshots.refresh("driveway", 5_000) { PreviewFrame(ScreenshotTest.driveway, offline = false) }
            now += 90_000
            snapshots.refresh("driveway", 5_000) { throw IOException("down") }
        }
        var alertColor = Color.Unspecified
        var outage by mutableStateOf(false)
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
                        outage = outage,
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

        // Server explicitly marks the camera offline: red chip.
        runBlocking {
            snapshots.refresh("driveway", 5_000) { PreviewFrame(ScreenshotTest.driveway, offline = true) }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Camera offline · Last available image", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(alertColor, textColor("Camera offline · Last available image"))

        // A later server outage must keep the server-confirmed offline camera red even when tile ages hide.
        runBlocking {
            now += 120_000
            snapshots.refresh("driveway", 5_000) { throw IOException("server down") }
        }
        compose.runOnIdle { outage = true }
        compose.waitForIdle()
        compose.onNodeWithText("Camera offline · Last available image", useUnmergedTree = true).assertIsDisplayed()
        assertEquals(alertColor, textColor("Camera offline · Last available image"))
        compose.onNodeWithText("Last seen", substring = true, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun cachedStartupPictureUsesNeutralChipRatherThanRed() {
        var now = 1_000_000L
        val snapshots = Snapshots(clock = { now })
        runBlocking {
            snapshots.refresh("driveway", 5_000) { PreviewFrame(ScreenshotTest.driveway, offline = false) }
        }
        now += 90_000
        val follower = CoroutineScope(Dispatchers.Main.immediate).launch {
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
    fun nonUnreachableCachedErrorsNeverSayCantReachFrigate() {
        val now = FIXED_TEST_NOW_SEC
        val alert = """[{"id":"r1","camera":"front","start_time":$now,"end_time":null,
            "has_been_reviewed":false,"severity":"alert","thumb_path":"/media/frigate/clips/review/r1.webp"}]"""
        val mode = AtomicReference("ok")
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> when (mode.get()) {
                    "500" -> json("{}", 500)
                    "html" -> MockResponse.Builder().code(200).body("<html>login</html>").build()
                    else -> json(config)
                }
                "/api/review" -> when (mode.get()) {
                    "500" -> json("{}", 500)
                    "html" -> MockResponse.Builder().code(200).body("<html>login</html>").build()
                    else -> json(alert)
                }
                else -> null
            }
        }

        for (case in listOf("500", "html")) {
            mode.set(case)
            compose.runOnIdle {
                vm.nav.tab = Tab.CAMERAS
                vm.refreshCameras()
                vm.refreshReviews()
            }
            compose.awaitMain { vm.cameraStatus.cachedAt != null && vm.reviewStore.cachedAt != null }
            compose.onAllNodesWithText("Couldn't update", substring = true).assertCountEquals(1)
            compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
            compose.onAllNodesWithText("Retry").assertCountEquals(1)

            compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
            compose.awaitText("Couldn't update")
            compose.onNodeWithText("Last 24 hours · 1 to review").assertIsDisplayed()
            compose.onAllNodesWithText("Couldn't update").assertCountEquals(1)
            compose.onAllNodesWithText("Retry").assertCountEquals(1)
            compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()

            mode.set("ok")
            compose.runOnIdle {
                vm.refreshCameras()
                vm.refreshReviews()
            }
            compose.awaitMain { vm.cameraStatus.cachedAt == null && vm.reviewStore.cachedAt == null }
        }
    }

    @Test
    fun healthyColdStartWithSavedGridShowsNeutralUpdatingWithoutRetry() {
        val releaseConfig = CountDownLatch(1)
        val fiveMinutesAgo = FIXED_TEST_NOW_MS - 5 * 60_000L
        server.server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest) = when (request.url.encodedPath) {
                "/api/fork/app/config" -> {
                    check(releaseConfig.await(10, TimeUnit.SECONDS))
                    json(config)
                }
                "/api/review" -> json("[]")
                "/api/version" -> json("0.18.3")
                else -> json("{}")
            }
        }
        val store = testSettingsStore(File(temp.root, "saved-cold.preferences_pb"), scope)
        runBlocking {
            val owner = store.save(ServerSettings(baseUrl = server.server.url("/").toString()))
            val saved = Camera("front", "Front", 1, true, emptyMap(), 16, 9)
            store.startup.save(owner, StartupGrid(owner.pictureOwner, fiveMinutesAgo, listOf(saved)))
        }
        val vm = AppViewModel(SavedStateHandle(), store).also { model ->
            scope.coroutineContext.job.invokeOnCompletion { model.viewModelScope.cancel() }
        }
        try {
            compose.setContent {
                CompositionLocalProvider(LocalClock provides { FIXED_TEST_NOW_MS }) { FrigateTheme { App(vm) } }
            }
            compose.awaitText("Updating · Saved 5m ago")
            compose.onNode(hasContentDescription("Front", substring = true)).assertExists()
            compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
            compose.onNodeWithText("Retry").assertDoesNotExist()
        } finally {
            releaseConfig.countDown()
        }
        compose.awaitMain { vm.startup.confirmed != null && vm.cameraStatus.cachedAt == null }
        compose.onNodeWithText("Updating", substring = true).assertDoesNotExist()
    }

    @Test
    fun camerasGridShowsOneNoticeAndOneRetryThatReloadsCamerasActivityAndPictures() {
        val down = AtomicBoolean(false)
        val configCalls = AtomicInteger()
        val reviewCalls = AtomicInteger()
        val pictureCalls = AtomicInteger()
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
                "/api/front/latest.jpg" -> {
                    pictureCalls.incrementAndGet()
                    if (down.get()) {
                        json("{}", 503)
                    } else {
                        MockResponse.Builder().body(Buffer().write(ScreenshotTest.driveway)).build()
                    }
                }
                else -> null
            }
        }
        compose.awaitMain { pictureCalls.get() >= 1 }

        down.set(true)
        compose.runOnIdle {
            vm.refreshCameras()
            vm.refreshReviews()
        }
        compose.awaitMain { vm.cameraStatus.cachedAt != null && vm.reviewStore.cachedAt != null }
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        // Under a minute old, omit "Last updated just now".
        compose.onAllNodesWithText("Can't reach Frigate").assertCountEquals(1)
        compose.onNodeWithText("Last updated just now", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Camera list update failed", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Activity update failed", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Saved cameras", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Activity unavailable", substring = true).assertDoesNotExist()

        val configsBefore = configCalls.get()
        val reviewsBefore = reviewCalls.get()
        val picturesBefore = pictureCalls.get()
        down.set(false)
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain {
            configCalls.get() > configsBefore &&
                reviewCalls.get() > reviewsBefore &&
                pictureCalls.get() > picturesBefore &&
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
}
