package com.jtn.frigateviewer.ui

import android.content.Context
import android.content.Intent
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.Severity
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.MockResponse
import mockwebserver3.junit4.MockWebServerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class CameraStatusTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val config = """{"cameras":{"front":{"friendly_name":"Front"}},"go2rtc":{"streams":{}}}"""

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun permittedCameraStartsItsSnapshotWhileHistoryAndVersionStillWait() {
        val picture = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val vm = compose.showApp(server.server, temp.root, scope, waitForReviews = false) { request ->
                when (request.url.encodedPath) {
                    "/api/fork/app/config" -> json(config)
                    "/api/review", "/api/version" -> {
                        check(release.await(10, TimeUnit.SECONDS))
                        json("[]")
                    }
                    "/api/front/latest.jpg" -> {
                        picture.countDown()
                        json("{}", 503)
                    }
                    else -> null
                }
            }
            compose.awaitMain(what = "the visible camera's preview request") { picture.count == 0L }
            assertEquals(Remote.Loading, vm.reviews)
            assertEquals(Remote.Loading, vm.serverVersion)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun pullingKeepsTheGridWhileConfigIsSlowAndWhenItFails() {
        val configs = AtomicInteger()
        val reviews = AtomicInteger()
        val release = CountDownLatch(1)
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> when (configs.incrementAndGet()) {
                    2 -> {
                        check(release.await(10, TimeUnit.SECONDS))
                        json("{}", 503)
                    }
                    3 -> json("{}", 403)
                    else -> json(config)
                }
                "/api/review" -> {
                    reviews.incrementAndGet()
                    json("[]")
                }
                else -> null
            }
        }
        try {
            compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }
            compose.awaitMain { reviews.get() >= 2 && !vm.refreshingReviews && vm.cameraStatus.refreshing }
            compose.onNode(hasContentDescription("Front", substring = true)).assertExists()
        } finally {
            release.countDown()
        }
        compose.awaitText("Can't reach Frigate", substring = true)
        assertNotNull(compose.runOnIdle { vm.cameraByName("front") })
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain { vm.cameras is Remote.Failed }
        compose.onNode(hasContentDescription("Front", substring = true)).assertDoesNotExist()
    }

    @Test
    fun aFastCameraRefreshKeepsItsTilesWhileTheReviewRefreshStillWaits() {
        val configs = AtomicInteger()
        val reviews = AtomicInteger()
        val release = CountDownLatch(1)
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> {
                    configs.incrementAndGet()
                    json(config)
                }
                "/api/review" -> if (reviews.incrementAndGet() == 2) {
                    check(release.await(10, TimeUnit.SECONDS))
                    json("{}", 503)
                } else {
                    json("[]")
                }
                else -> null
            }
        }
        try {
            compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }
            compose.awaitMain { configs.get() == 2 && !vm.cameraStatus.refreshing && vm.refreshingReviews }
            compose.onNode(hasContentDescription("Front", substring = true)).assertExists()
            compose.onNodeWithText("Checking activity…").assertDoesNotExist()
            compose.onNode(hasContentDescription("Front", substring = true)).performClick()
            compose.onNodeWithText("Last activity").assertExists()
            compose.onNodeWithText("Checking activity…").assertDoesNotExist()
            compose.onNode(hasContentDescription("Back")).performClick()
        } finally {
            release.countDown()
        }
        compose.awaitMain { vm.reviewStore.activityNotice != null && !vm.refreshingReviews }
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onNode(hasContentDescription("Front", substring = true)).assertExists()
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitText("Couldn't update", substring = true)
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain { reviews.get() == 3 && vm.reviewStore.activityNotice == null }
    }

    @Test
    fun steppingUsesGridOrderAndPullingRefreshesTheOpenCamerasActivity() {
        val requests = AtomicInteger()
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json("""{"cameras":{"yard":{},"door":{}},"go2rtc":{"streams":{}}}""")
                "/api/review" -> {
                    requests.incrementAndGet()
                    json("[]")
                }
                else -> null
            }
        }
        val names = (vm.cameras as Remote.Ready).value.map { it.name }
        compose.runOnIdle { vm.nav.openCamera(names.first()) }
        compose.onNodeWithContentDescription("Previous camera").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Next camera").performClick()
        compose.onNodeWithContentDescription("Next camera").assertIsNotEnabled()
        compose.runOnIdle { assertEquals(listOf(Overlay.CameraDetail(names.last())), vm.nav.overlays.toList()) }
        val before = requests.get()
        compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown() }
        compose.awaitMain { requests.get() > before }
        compose.onNodeWithContentDescription("Previous camera").performClick()
        compose.runOnIdle { assertEquals(listOf(Overlay.CameraDetail(names.first())), vm.nav.overlays.toList()) }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.runOnIdle { assertEquals(emptyList<Overlay>(), vm.nav.overlays.toList()) }
    }

    @Test
    fun backingOutOfCameraCountsRestoresTheScreenAndDayThatWereOpen() {
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            if (request.url.encodedPath == "/api/fork/app/config") json(config) else null
        }
        val today = LocalDate.now()
        val yesterday = today.minusDays(1)
        compose.runOnIdle {
            vm.nav.tab = Tab.REVIEW
            vm.cameraFilter = "previous"
            vm.severity = Severity.DETECTION
            vm.reviewStore.calendar.selectDay(checkNotNull(vm.session).api, yesterday, today, ZoneId.systemDefault())
            vm.nav.openCamera("front")
        }
        compose.onNodeWithText("Alerts").performClick()
        compose.awaitText("No alerts on Front")
        compose.runOnIdle {
            assertEquals("front", vm.cameraFilter)
            assertEquals(Severity.ALERT, vm.severity)
            assertEquals(null, vm.reviewStore.calendar.pickedDay)
        }
        compose.onNodeWithContentDescription("Back").performClick()
        compose.runOnIdle {
            assertEquals(listOf(Overlay.CameraDetail("front")), vm.nav.overlays.toList())
            assertEquals("previous", vm.cameraFilter)
            assertEquals(Severity.DETECTION, vm.severity)
            assertEquals(yesterday, vm.reviewStore.calendar.pickedDay)
            assertEquals(Tab.REVIEW, vm.nav.tab)
        }
    }

    @Test
    fun aTimeChangeBroadcastRequestsOnlyTheClockWithoutReplacingTheHeldReviews() {
        val probes = AtomicInteger()
        val now = Instant.now()
        val end = now.epochSecond - REVIEW_DAY_SECONDS + 60
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            if (request.url.encodedPath != "/api/review") return@showApp null
            if (request.url.queryParameter("limit") == "1") {
                probes.incrementAndGet()
                val date = DateTimeFormatter.RFC_1123_DATE_TIME.format(now.plusSeconds(120).atZone(ZoneOffset.UTC))
                MockResponse.Builder().addHeader("Date", date).body("[]").build()
            } else {
                json(
                    """[{"id":"held","camera":"front","start_time":1,"severity":"alert","thumb_path":"/held.webp"},
                       {"id":"edge","camera":"front","start_time":1,"end_time":$end,"severity":"alert","thumb_path":"/edge.webp"}]""",
                )
            }
        }
        compose.runOnIdle { assertNotNull(vm.reviewStore.byId("edge")) }
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.sendBroadcast(Intent(Intent.ACTION_TIME_CHANGED))
        compose.awaitMain { probes.get() == 1 && vm.reviewStore.byId("edge") == null }
        compose.runOnIdle { assertNotNull(vm.reviewStore.byId("held")) }
    }

    @Test
    fun aCappedDayKeepsCameraAndReviewCountsWithoutOfferingRetry() {
        val epoch = System.currentTimeMillis() / 1000
        val page = (1..1000).joinToString(",", "[", "]") { id ->
            val severity = if (id == 1) "alert" else "detection"
            """{"id":"$id","camera":"front","start_time":$epoch,"severity":"$severity","thumb_path":"/$id.webp"}"""
        }
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(config)
                "/api/review" -> json(page)
                else -> null
            }
        }
        compose.onNodeWithText("1 camera · 1 alert to review · Partial\u00a0day").assertExists()
        compose.onNode(
            hasText("1+") and hasAnyAncestor(isSelectable() and hasAnyDescendant(hasText("Review"))),
            useUnmergedTree = true,
        ).assertExists()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.onNode(hasContentDescription("At least 1 alert to review", substring = true)).performClick()
        compose.onNodeWithText("1+").assertExists()
        compose.onNodeWithText("999+").assertExists()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.runOnIdle { vm.showReviews("front", Severity.ALL) }
        compose.onNodeWithText("Last 24 hours · 1000 to review").assertExists()
        compose.onNodeWithText("Partial\u00a0day").assertExists()
        compose.onNodeWithText("Alerts 1+").assertExists()
        compose.onNodeWithText("Detections 999+").assertExists()
        compose.onNodeWithText("All 1000+").assertExists()
        compose.runOnIdle { vm.cameraFilter = "other" }
        compose.onNodeWithText("No activity in these results").assertExists()
        compose.onNodeWithText("All 0+").assertExists()
        compose.onNodeWithText("All caught up", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
    }

    @Test
    fun slowAndFailedActivityNeverSaysQuietAndRetryRecovers() {
        val reviews = AtomicInteger()
        val release = CountDownLatch(1)
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(config)
                "/api/review" -> when (reviews.incrementAndGet()) {
                    1 -> json("{}", 503)
                    2 -> {
                        check(release.await(10, TimeUnit.SECONDS))
                        json("[]")
                    }
                    else -> json("{}", 500)
                }
                else -> null
            }
        }
        compose.awaitMain { vm.reviewStore.activityNotice != null && !vm.refreshingReviews }
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onNode(hasContentDescription("No activity in 24h", substring = true)).assertDoesNotExist()
        compose.onNode(hasContentDescription("Front", substring = true)).performClick()
        compose.awaitText("Activity unavailable")
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onNodeWithText("All quiet").assertDoesNotExist()
        compose.onNodeWithText("0").assertDoesNotExist()
        try {
            compose.onNodeWithText("Retry").performClick()
            compose.awaitText("Checking activity…")
            compose.onNodeWithText("All quiet").assertDoesNotExist()
            compose.onNodeWithText("0").assertDoesNotExist()
        } finally {
            release.countDown()
        }
        compose.awaitMain { vm.reviewStore.activityNotice == null }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("All quiet"))
        compose.onNodeWithText("All quiet").assertExists()
        compose.runOnIdle { vm.refreshReviews() }
        compose.awaitText("Couldn't update", substring = true)
        compose.onNodeWithText("Can't reach Frigate", substring = true).assertDoesNotExist()
        compose.onNodeWithText("All quiet").assertDoesNotExist()
        compose.onNodeWithText("0").assertDoesNotExist()
    }
}
