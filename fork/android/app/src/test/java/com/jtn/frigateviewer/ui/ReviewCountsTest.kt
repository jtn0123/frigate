package com.jtn.frigateviewer.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.jtn.frigateviewer.QueuedServerRule
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Severity
import com.jtn.frigateviewer.data.buildHttpClient
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The Review tab's counts are worked out when the list or filters change, not as its times move on. */
@RunWith(RobolectricTestRunner::class)
class ReviewCountsTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val serverRule = QueuedServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After
    fun tearDown() {
        scope.cancel()
    }

    /** The app's clock, which the test moves on by hand. */
    @Volatile private var clock = 0L

    private fun review(id: String, camera: String, severity: String, start: Long, reviewed: Boolean = false) =
        """{"id":"$id","camera":"$camera","start_time":$start,"end_time":${start + 10},
            "has_been_reviewed":$reviewed,"severity":"$severity","thumb_path":"/t/$id.webp",
            "data":{"objects":["person"],"zones":[],"audio":[]}}"""

    /** Newest first, as Frigate returns them. */
    private fun sample(start: Long) = listOf(
        review("a3", "front", "alert", start + 30),
        review("d2", "back", "detection", start + 20),
        review("a2", "back", "alert", start + 15, reviewed = true),
        review("a1", "front", "alert", start),
    ).joinToString(",", "[", "]")

    @Test
    fun countsFollowTheCameraAndSeverity() {
        val store = ReviewStore(scope) {}
        val api = FrigateApi(buildHttpClient(null, pin = null), serverRule.server.url("/").toString())
        serverRule.server.enqueue(MockResponse.Builder().body(sample(1_000)).build())
        runBlocking { store.refresh(api)!!.join() }

        // Severity counts track totals and unreviewed per severity for the chosen camera; unreviewed, of those shown.
        assertEquals(
            ReviewCounts(alerts = 3, detections = 1, all = 4, unreviewed = 2, unreviewedAlerts = 2, unreviewedDetections = 1),
            store.counts,
        )
        assertSame("Read again, not counted again", store.counts, store.counts)
        store.cameraFilter = "back"
        assertEquals(
            ReviewCounts(alerts = 1, detections = 1, all = 2, unreviewed = 0, unreviewedAlerts = 0, unreviewedDetections = 1),
            store.counts,
        )
        store.severity = Severity.ALL
        assertEquals(
            ReviewCounts(alerts = 1, detections = 1, all = 2, unreviewed = 1, unreviewedAlerts = 0, unreviewedDetections = 1),
            store.counts,
        )
    }

    @Test
    fun markAllAndUndoChangeOnlyTheUnreviewedRowsInTheVisibleFilter() {
        val vm = compose.showApp(serverRule.server, temp.root, scope) { request ->
            if (request.url.encodedPath == "/api/review") json(sample(System.currentTimeMillis() / 1000 - 60)) else null
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.onNodeWithContentDescription("Mark all as reviewed").performClick()
        compose.onNodeWithText("Mark reviewed").performClick()
        compose.awaitText("Undo")
        assertEquals(setOf("a3", "a1"), compose.runOnIdle { vm.reviewMessage!!.undoIds })
        compose.onNodeWithText("Undo").performClick()
        compose.awaitMain { vm.reviewStore.pendingMarks.isEmpty() && vm.reviewCounts.unreviewed == 2 }
        assertEquals(
            setOf("a2"),
            compose.runOnIdle {
                (vm.reviews as com.jtn.frigateviewer.data.Remote.Ready).value
                    .filter { it.reviewed }.map { it.id }.toSet()
            },
        )
    }

    @Test
    fun theMinutesTickLeavesTheCountsAlone() {
        // Two minutes before midnight, with alerts from the minute before that, so the tick shows on the day's label.
        val midnight = LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
        clock = (midnight - 120) * 1_000
        val vm = compose.showApp(
            serverRule.server,
            temp.root,
            scope,
            content = { vm -> CompositionLocalProvider(LocalClock provides { clock }) { App(vm) } },
        ) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json("""{"cameras": {"front": {}, "back": {}}}""")
                "/api/review" -> json(sample(midnight - 180))
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.onNodeWithText("Today · 3").assertExists()
        val counts = compose.runOnIdle { vm.reviewCounts }

        clock += 60_000
        compose.mainClock.advanceTimeBy(60_000)
        compose.runOnIdle { assertSame(counts, vm.reviewCounts) }

        clock += THREE_MINUTES_MS
        compose.mainClock.advanceTimeBy(THREE_MINUTES_MS)

        compose.onNodeWithText("Yesterday · 3").assertExists()
        compose.onNodeWithText("Last 24 hours · 2 to review").assertExists()
        compose.runOnIdle {
            val unread = vm.filteredReviews.filterNot { it.reviewed }
            assertEquals(unread.size, vm.unreviewedAlerts)
            listOf("front", "back").forEach { camera ->
                assertEquals(unread.count { it.camera == camera }, vm.reviewSummary(camera).unreviewedAlerts)
            }
        }
    }

    @Test
    fun segmentCountsAgreeWithHeaderAndBadgeWhenSomeItemsAreReviewed() {
        val now = System.currentTimeMillis() / 1000
        val ongoing = """{"id":"a4","camera":"front","start_time":${now - 10},"end_time":null,
            "has_been_reviewed":false,"severity":"alert","thumb_path":"/t/a4.webp",
            "data":{"objects":["person"],"zones":[],"audio":[]}}"""
        val items = listOf(
            ongoing,
            review("a3", "front", "alert", now - 30, reviewed = false),
            review("a2", "front", "alert", now - 60, reviewed = true),
            review("d2", "front", "detection", now - 90, reviewed = false),
            review("d1", "front", "detection", now - 120, reviewed = true),
        ).joinToString(",", "[", "]")
        val vm = compose.showApp(serverRule.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json("""{"cameras": {"front": {"friendly_name": "Front"}}}""")
                "/api/review" -> json(items)
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }

        // 2 unreviewed alerts (including the ongoing one) + 1 reviewed alert; 1 unreviewed detection + 1 reviewed detection.
        compose.awaitText("Last 24 hours · 2 to review")
        compose.onNodeWithText("Alerts 2").assertExists()
        compose.onNodeWithText("Detections 1").assertExists()
        compose.onNodeWithText("All 3").assertExists()
        compose.onNodeWithText("2", useUnmergedTree = true).assertExists()

        // Switching to All matches header "3 to review" with "All 3".
        compose.onNodeWithText("All 3").performClick()
        compose.awaitText("Last 24 hours · 3 to review")

        // Marking one unreviewed alert reviewed updates badge, header, and segment counts together.
        compose.runOnIdle { vm.markReviewed(vm.reviewById("a3")!!) }
        compose.awaitText("Last 24 hours · 2 to review")
        compose.onNodeWithText("Alerts 1").assertExists()
        compose.onNodeWithText("Detections 1").assertExists()
        compose.onNodeWithText("All 2").assertExists()
        compose.onNodeWithText("1", useUnmergedTree = true).assertExists()

        // Turning off review tracking shows total counts (including reviewed items) in the segments.
        compose.runOnIdle { vm.setTrackReviews(false) }
        compose.awaitMain { !vm.trackReviews }
        compose.onNodeWithText("Alerts 3").assertExists()
        compose.onNodeWithText("Detections 2").assertExists()
        compose.onNodeWithText("All 5").assertExists()
    }

    private companion object {
        const val THREE_MINUTES_MS = 3 * 60_000L
    }
}
