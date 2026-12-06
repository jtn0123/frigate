package com.jtn.frigateviewer.ui

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.data.MediaFiles
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.waitOnMain
import java.io.File
import java.io.OutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Stepping through items from an open one, in fullscreen too, and the way back to the camera. */
@RunWith(RobolectricTestRunner::class)
class EventScreenTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val storeScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val config = """
        {"cameras": {"driveway": {"enabled": true, "friendly_name": "Driveway", "detect": {"width": 1280, "height": 720}}, "garden": {"friendly_name":"Garden"}}}
    """.trimIndent()

    /** Three alerts on one camera, newest first as Frigate lists them. */
    private val reviews = listOf("new" to 300, "middle" to 200, "old" to 100).joinToString(prefix = "[", postfix = "]") { (id, at) ->
        """{"id": "$id", "camera": "driveway", "start_time": 1700000$at.0, "end_time": 1700000${at + 10}.0,
            "has_been_reviewed": false, "severity": "alert", "thumb_path": "/t/$id.webp",
            "data": {"objects": ["person"], "zones": [], "audio": []}}"""
    }

    @After
    fun tearDown() {
        storeScope.cancel()
    }

    private val ticks = mutableListOf<HapticFeedbackType>()
    private val feedback = object : HapticFeedback {
        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
            ticks += hapticFeedbackType
        }
    }

    /** Saving and sharing are offered only with somewhere to put the files. */
    private val media = object : MediaFiles {
        override suspend fun savePicture(
            name: String,
            write: suspend (OutputStream) -> Unit,
        ): String = error("Unexpected picture save")

        override suspend fun saveVideo(name: String, write: suspend (OutputStream) -> Unit) = "content://media/video/1"

        override suspend fun shareable(name: String, bytes: ByteArray) = "content://files/shared/$name"
    }

    /** The app in a window of [window], or as it comes; [markOnOpen] as the setting, which leaves Mark reviewed to offer when off. */
    private fun show(window: DpSize? = null, markOnOpen: Boolean = true, rows: String = reviews): AppViewModel {
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/api/fork/app/config" -> MockResponse.Builder().body(config).build()
                "/api/review" -> MockResponse.Builder().body(rows).build()
                "/api/driveway/recordings/coverage" -> {
                    val start = request.url.queryParameter("after")!!.toLong()
                    json("""{"timelines":{"auto":[{"start_time":$start,"end_time":${start + 10},"duration":10000}]}}""")
                }
                "/api/garden/recordings/coverage" -> json("""{"timelines":{"auto":[]}}""")
                else -> json("{}")
            }
        }
        val store = testSettingsStore(File(temp.root, "server.preferences_pb"), storeScope)
        runBlocking { store.save(ServerSettings(baseUrl = serverRule.server.url("/").toString(), markReviewedOnOpen = markOnOpen)) }
        val vm = AppViewModel(SavedStateHandle(), store, media = media)
        compose.setContent {
            CompositionLocalProvider(LocalHapticFeedback provides feedback) {
                if (window != null) Window(window) { App(vm) } else App(vm)
            }
        }
        awaitMain { vm.reviews is Remote.Ready && vm.cameras is Remote.Ready }
        return vm
    }

    private fun AppViewModel.item(id: String): ReviewItem = reviewById(id)!!

    private fun AppViewModel.openEventId() = (nav.overlays.last() as Overlay.Event).reviewId

    @Test
    fun manualEventMarkOffersUndoAndReviewedCanBeClearedForAnEventOutsideTheList() {
        val vm = show(markOnOpen = false)
        val old = vm.item("middle").copy(id = "outside", reviewed = false)
        compose.runOnIdle { vm.openEvent(old) }
        compose.onNodeWithContentDescription("Mark reviewed").performClick()
        compose.awaitText("Undo")
        compose.onNodeWithText("Reviewed").assertHasClickAction().assertHeightIsAtLeast(48.dp)
        compose.onNodeWithText("Undo").performClick()
        compose.awaitMain { vm.reviewStore.pendingMarks.isEmpty() && vm.reviewById(old.id)?.reviewed == false }
        compose.onNodeWithContentDescription("Mark reviewed").performClick()
        compose.awaitText("Undo")
        compose.awaitMain { vm.reviewStore.pendingMarks.isEmpty() && vm.reviewById(old.id)?.reviewed == true }
        compose.onNodeWithText("Reviewed").performScrollTo().assertIsEnabled().performClick()
        compose.awaitMain { vm.reviewStore.pendingMarks.isEmpty() && vm.reviewById(old.id)?.reviewed == false }
    }

    @Test
    fun olderAndNewerStepThroughTheListAndStopAtItsEnds() {
        val vm = show()
        compose.runOnIdle { vm.openEvent(vm.item("middle")) }

        compose.onNodeWithText("Older").performClick()
        compose.runOnIdle { assertEquals("old", vm.openEventId()) }
        compose.onNodeWithText("Older").assertIsNotEnabled()

        compose.onNodeWithText("Newer").performClick()
        compose.onNodeWithText("Newer").performClick()
        compose.runOnIdle { assertEquals("new", vm.openEventId()) }
        compose.onNodeWithText("Newer").assertIsNotEnabled()
        compose.onNodeWithText("Older").assertIsEnabled()

        compose.runOnIdle { assertEquals("Stepping replaces the screen", 1, vm.nav.overlays.size) }
    }

    @Test
    fun eventStepsStayWithinTheCameraCountSeverityAndDoNotOfferItsCameraAgain() {
        val detection = """{"id":"motion","camera":"driveway","start_time":1700000250,"end_time":1700000260,
            "severity":"detection","thumb_path":"/t/motion.webp"}"""
        val rows = reviews.replaceFirst("\"person\"", "\"truck\"").dropLast(1) + ",$detection]"
        val vm = show(rows = rows)
        compose.runOnIdle { vm.nav.openCamera("driveway") }
        compose.onNodeWithText("Alerts").performClick()
        compose.onNode(hasContentDescription("Truck", substring = true)).performClick()
        compose.runOnIdle { assertEquals("new", vm.openEventId()) }
        compose.onNodeWithText("Watch Driveway live").assertDoesNotExist()
        compose.onNodeWithText("Older").performClick()
        compose.runOnIdle { assertEquals("middle", vm.openEventId()) }
        compose.onNodeWithText("Newer").performClick()
        compose.runOnIdle { assertEquals("new", vm.openEventId()) }
        compose.onNodeWithText("Newer").assertIsNotEnabled()
    }

    @Test
    fun camerasAtTheEventSecondOpenAndBackReturnsToTheSameEvent() {
        val vm = show()
        val item = vm.item("middle")
        compose.runOnIdle { vm.openEvent(item) }
        compose.onNodeWithContentDescription("Cameras at this moment").performClick()
        val grid = Overlay.Moment(item.startTime.toLong())
        compose.runOnIdle { assertEquals(grid, vm.nav.overlays.last()) }
        compose.onNodeWithText("Garden").performClick()
        compose.awaitText("No video at this time")
        compose.onNodeWithText("Open timeline").performClick()
        compose.runOnIdle {
            assertEquals(Overlay.Timeline("garden", grid.at), vm.nav.overlays.last())
            vm.nav.back()
            assertEquals(grid.copy(camera = "garden"), vm.nav.overlays.last())
            assertEquals(vm.nav.overlays.toList(), decodeOverlays(encodeOverlays(vm.nav.overlays)))
            vm.nav.back()
            vm.nav.back()
            assertEquals("middle", vm.openEventId())
        }
    }

    @Test
    fun anItemOpenedFromReviewOffersTheCameraLive() {
        val vm = show()
        compose.runOnIdle { vm.openEvent(vm.item("middle")) }

        compose.onNodeWithText("Watch Driveway live", substring = true).performScrollTo().performClick()

        compose.runOnIdle { assertEquals(Overlay.CameraDetail("driveway"), vm.nav.overlays.last()) }
    }

    @Test
    fun anOlderEventOpensItsOwnTimelineAndBackReturnsToIt() {
        val vm = show()
        val item = vm.item("middle")
        compose.runOnIdle { vm.openEvent(item) }
        compose.onNodeWithText("Show before and after").performScrollTo().performClick()
        compose.awaitText(formatClock(item.startTime - 5))
        val res = ApplicationProvider.getApplicationContext<Context>().resources
        compose.onNodeWithText(dayLabel(item.startTime).resolve(res)).assertExists()
        compose.onNodeWithContentDescription("Timeline").assertExists()
        compose.runOnIdle {
            assertEquals(Overlay.Timeline(item.camera, item.startTime.toLong(), eventEnd = item.endTime?.toLong()), vm.nav.overlays.last())
            vm.nav.back()
            assertEquals(Overlay.Event(item.id), vm.nav.overlays.last())
        }
    }

    @Test
    fun anItemOpenedFromItsCameraDoesNotOfferItAgain() {
        val vm = show()
        compose.runOnIdle {
            vm.nav.openCamera("driveway")
            vm.openEvent(vm.item("middle"))
        }

        compose.onNodeWithText("Older").assertExists()
        compose.onNodeWithText("Watch Driveway live", substring = true).assertDoesNotExist()
    }

    @Test
    fun fullscreenKeepsTheStepsAndActionsWithinReach() {
        val vm = show(PHONE_SIDEWAYS, markOnOpen = false)
        compose.runOnIdle { vm.openEvent(vm.item("middle")) }
        compose.onNodeWithContentDescription("Exit fullscreen").assertExists()

        listOf("Older", "Newer", "Share snapshot", "Save clip", "Mark reviewed", "Show before and after").forEach { action ->
            compose.onNodeWithContentDescription(action)
                .assertIsEnabled()
                .assertHasClickAction()
                .assertTouchTargetIsAtLeast(48.dp)
        }

        compose.onNodeWithContentDescription("Mark reviewed").performClick()
        assertEquals(listOf(HapticFeedbackType.SegmentTick), ticks)
        compose.runOnIdle { assertTrue(vm.item("middle").reviewed) }
        compose.onNodeWithContentDescription("Mark reviewed").assertDoesNotExist()

        compose.onNodeWithContentDescription("Older").performClick()
        compose.runOnIdle { assertEquals("old", vm.openEventId()) }
        compose.onNodeWithContentDescription("Older").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Show before and after").performClick()
        compose.onNodeWithContentDescription("Show timeline controls").performClick()
        compose.awaitText(formatClock(vm.item("old").startTime - 5))
        compose.onNodeWithContentDescription("Exit fullscreen").assertExists()
    }

    @Test
    fun steppingInFullscreenStaysFullscreen() {
        // A tablet held sideways has room for the details, so fullscreen is only by asking.
        val vm = show(TABLET_SIDEWAYS)
        compose.runOnIdle { vm.openEvent(vm.item("middle")) }
        compose.onNodeWithContentDescription("Fullscreen").performClick()

        compose.onNodeWithContentDescription("Newer").performClick()

        compose.runOnIdle { assertEquals("new", vm.openEventId()) }
        compose.onNodeWithContentDescription("Exit fullscreen").assertExists()
    }

    /** Asserts the node takes touches across at least [size] each way, however small it draws. */
    private fun SemanticsNodeInteraction.assertTouchTargetIsAtLeast(size: Dp): SemanticsNodeInteraction {
        val bounds = fetchSemanticsNode().touchBoundsInRoot
        val least = with(compose.density) { size.toPx() }
        assertTrue("Touch target $bounds", bounds.width >= least && bounds.height >= least)
        return this
    }

    /** Waits for [condition], running the main looper, where the view model's work resumes. */
    private fun awaitMain(condition: () -> Boolean) {
        waitOnMain(stepMs = 0, condition = condition)
        compose.waitForIdle()
    }

    private companion object {
        val PHONE_SIDEWAYS = DpSize(860.dp, 400.dp)
        val TABLET_SIDEWAYS = DpSize(1280.dp, 800.dp)
    }
}
