package com.jtn.frigateviewer.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jtn.frigateviewer.awaitValue
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Severity
import com.jtn.frigateviewer.data.buildHttpClient
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLPeerUnverifiedException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.junit4.MockWebServerRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The Review tab with one alert: its counts read right for one, and its day header is big enough to tap. */
@RunWith(RobolectricTestRunner::class)
class ReviewTabTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After
    fun tearDown() {
        scope.cancel()
    }

    private val alert = """[{"id": "r1", "camera": "cam1", "start_time": ${System.currentTimeMillis() / 1000}, "end_time": null,
        "has_been_reviewed": false, "severity": "alert", "thumb_path": "/media/frigate/clips/review/r1.webp"}]"""

    private fun show() {
        val vm = compose.showApp(serverRule.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json("""{"cameras": {"cam1": {}}}""")
                "/api/review" -> json(alert)
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
    }

    @Test
    fun retryRestoresThePickedDayAfterACertificateError() {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val picked = today.minusDays(2)
        val start = picked.atTime(12, 0).atZone(zone).toEpochSecond()
        val row = """[{"id":"picked","camera":"front","severity":"alert","start_time":$start,"thumb_path":"/t.webp"}]"""
        val vm = compose.showApp(serverRule.server, temp.root, scope) { req ->
            if (req.url.encodedPath == "/api/review" && req.url.queryParameter("before") != null) json(row) else null
        }
        val client = buildHttpClient(null, null).newBuilder().addInterceptor { throw SSLPeerUnverifiedException("hostname") }.build()
        val untrusted = FrigateApi(client, serverRule.server.url("/").toString())
        compose.runOnIdle {
            vm.nav.tab = Tab.REVIEW
            vm.reviewStore.calendar.selectDay(untrusted, picked, today, zone)
        }
        compose.awaitText("Could not verify the server's certificate")
        compose.onNodeWithText("Change server").performScrollTo().performClick()
        compose.onNodeWithText("Change server?").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Retry").performScrollTo().performClick()
        compose.awaitMain(what = "the picked day's row") { vm.filteredReviews.singleOrNull()?.id == "picked" }
        compose.onNodeWithText("Could not verify the server's certificate").assertDoesNotExist()
        assertEquals(picked, compose.runOnIdle { vm.reviewStore.calendar.pickedDay })
    }

    @Test
    fun oneAlertIsCountedInTheSingular() {
        show()

        compose.onNodeWithText("Last 24 hours · 1 to review").assertExists()
        compose.onNodeWithText("Alerts 1").assertExists()
        compose.onNodeWithText("Detections 0").assertExists()
        compose.onNodeWithContentDescription("Mark all as reviewed").performClick()
        compose.onNodeWithText("Mark 1 event as reviewed?").assertExists()
    }

    @Test
    fun arrowsUseRetainedDatesAndThePickerAnnouncesItsCurrentChoice() {
        val today = LocalDate.now()
        val oldest = today.minusDays(4)
        val visits = AtomicInteger()
        val vm = compose.showApp(serverRule.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/recordings/summary" -> {
                    visits.incrementAndGet()
                    json("""{"$oldest":true,"${today.plusDays(1)}":true}""")
                }
                "/api/review/summary" -> json("""{"$oldest":{"total_alert":0}}""")
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitText("Nothing in the last 24 hours.")
        compose.onNodeWithContentDescription("Next recorded day").assertIsNotEnabled()
        val previous = hasContentDescription("Previous recorded day")
        compose.awaitMain { vm.reviewStore.recordingDays[ReviewDayScope(null, today, ZoneId.systemDefault())] != null }
        compose.runOnIdle { vm.nav.tab = Tab.CAMERAS }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.onNode(previous).performClick()
        compose.awaitText("Nothing here for this day.")
        org.junit.Assert.assertEquals(oldest, compose.runOnIdle { vm.reviewStore.calendar.pickedDay })
        compose.onNode(previous).assertIsNotEnabled()
        compose.onNodeWithContentDescription("Choose day").performClick()
        compose.onNode(hasText("Last 24 hours") and hasAnyAncestor(isDialog())).assertIsNotSelected()
        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true) and hasAnyAncestor(isDialog())).assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithContentDescription("Next recorded day").performClick()
        compose.awaitMain { vm.reviewStore.calendar.pickedDay == null }
        assertEquals(1, visits.get())
        compose.onNodeWithContentDescription("Next recorded day").assertIsNotEnabled()
    }

    @Test
    fun aFailedSummaryAllowsCalendarStepsAndShowsTheDayWhileActivityLoadsOrFails() {
        val release = CountDownLatch(1)
        val reads = AtomicInteger()
        val vm = compose.showApp(serverRule.server, temp.root, scope) { req ->
            when {
                req.url.encodedPath == "/api/recordings/summary" -> {
                    reads.incrementAndGet()
                    json("{}", 503)
                }
                req.url.encodedPath == "/api/review" && req.url.queryParameter("before") != null -> {
                    check(release.await(10, TimeUnit.SECONDS))
                    json("{}", 503)
                }
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitMain { reads.get() > 0 }
        val previous = compose.onNodeWithContentDescription("Previous recorded day")
        try {
            previous.performClick()
            compose.onNodeWithText("Today · Checking activity…").assertIsDisplayed()
        } finally {
            release.countDown()
        }
        compose.awaitText("Today · Activity unavailable")
        previous.performClick()
        compose.awaitText("Yesterday · Activity unavailable")
        val next = compose.onNodeWithContentDescription("Next recorded day")
        next.performClick()
        compose.awaitText("Today · Activity unavailable")
        next.performClick()
        compose.awaitText("Nothing in the last 24 hours.")
        next.assertIsNotEnabled()
        org.junit.Assert.assertTrue(reads.get() >= 2)
    }

    @Test
    fun severityButtonsPersistOnlyOnTheMainReviewTab() {
        val settings = testSettingsStore(File(temp.root, "review.preferences_pb"), scope)
        val vm = compose.showApp(serverRule.server, temp.root, scope, settingsStore = settings)
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.onNodeWithText("Detections 0").performClick()
        compose.awaitMain { vm.savedSettings.reviewSeverity == Severity.DETECTION }
        assertEquals(Severity.DETECTION, settings.settings.awaitValue("saved settings").reviewSeverity)
        compose.runOnIdle { vm.visitCameraReviews("front", Severity.ALERT) }
        compose.onNodeWithText("All 0").performClick()
        compose.runOnIdle {
            assertEquals(Severity.ALL, vm.severity)
            vm.setTrackReviews(false)
        }
        compose.awaitMain { !vm.savedSettings.trackReviews }
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(Severity.DETECTION, compose.runOnIdle { vm.severity })
        assertEquals(Severity.DETECTION, settings.settings.awaitValue("saved settings").reviewSeverity)
        compose.onNodeWithText("Show everything").performScrollTo().assertIsDisplayed().performClick()
        compose.awaitMain { vm.savedSettings.reviewSeverity == Severity.ALL }
        assertEquals(Severity.ALL, settings.settings.awaitValue("saved settings").reviewSeverity)
    }

    @Test
    fun showOlderAtTheEndOfAnEmptyFilteredListRevealsTheOlderRow() {
        val history = BusyReviewDay(System.currentTimeMillis() / 1000)
        val vm = compose.showApp(serverRule.server, temp.root, scope) { req ->
            if (req.url.encodedPath == "/api/review") history.page(req) else null
        }
        compose.runOnIdle {
            vm.nav.tab = Tab.REVIEW
        }
        compose.awaitMain { vm.reviewStore.listFetches.pageLimitReached && !vm.refreshingReviews }
        compose.onNodeWithText("Show older").assertDoesNotExist()
        compose.runOnIdle { vm.cameraFilter = "driveway" }
        compose.onNode(hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            .performScrollToIndex(1)
        compose.onNodeWithText("Show older").assertIsDisplayed().performClick()
        compose.awaitMain { vm.filteredReviews.singleOrNull()?.camera == "driveway" }
        compose.onNode(hasContentDescription("Person: Alex", substring = true)).assertIsDisplayed()
        compose.onNodeWithText("Show older").assertDoesNotExist()
    }

    @Test
    fun tappingTheActiveTabReturnsItsListToTheTop() {
        val now = System.currentTimeMillis() / 1000
        val cameras = (1..40).joinToString { index -> """"cam$index":{"friendly_name":"Camera $index"}""" }
        val reviews = (1..40).joinToString { index ->
            """{"id":"r$index","camera":"cam1","start_time":${now - index},"severity":"alert","thumb_path":"t",
                "data":{"objects":["person"],"sub_labels":["Visitor $index"]}}"""
        }
        compose.showApp(serverRule.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json("""{"cameras":{$cameras}}""")
                "/api/review" -> json("[$reviews]")
                else -> null
            }
        }
        val firstCamera = hasContentDescription("Camera 1,", substring = true)
        compose.onNode(firstCamera).assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(30)
        compose.onNode(firstCamera).assertDoesNotExist()
        compose.onNode(hasClickAction() and hasText("Cameras")).performClick()
        compose.onNode(firstCamera).assertIsDisplayed()
        compose.onNode(hasClickAction() and hasText("Review")).performClick()
        val firstRow = hasContentDescription("Person: Visitor 1 alert", substring = true)
        compose.onNode(firstRow).assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction() and SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
            .performScrollToIndex(30)
        compose.onNode(firstRow).assertDoesNotExist()
        compose.onNode(hasClickAction() and hasText("Review")).performClick()
        compose.onNode(firstRow).assertIsDisplayed()
    }

    @Test
    fun aDayHeaderIsTallEnoughToTap() {
        show()

        compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded")).assertHeightIsAtLeast(48.dp)
    }

    @Test
    fun pickingTodayUsesMidnightAndReturningOnAnotherDayRestoresTheRollingFeed() {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now()
        val midnight = today.atStartOfDay(zone).toEpochSecond()
        var clock = (midnight + 600) * 1000
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.RESUMED }
            override val lifecycle: Lifecycle get() = registry
        }
        val before = """{"id":"prior","camera":"cam1","start_time":${midnight - 60},"severity":"alert","thumb_path":"t"}"""
        val current = """{"id":"current","camera":"cam1","start_time":${midnight + 60},"severity":"alert","thumb_path":"t"}"""
        val vm = compose.showApp(serverRule.server, temp.root, scope, content = { vm ->
            CompositionLocalProvider(LocalLifecycleOwner provides owner, LocalClock provides { clock }) { App(vm) }
        }) { request ->
            when (request.url.encodedPath) {
                "/api/review" -> if (request.url.queryParameter("before") == null) json("[$current,$before]") else json("[$current]")
                "/api/review/summary" -> json("""{"$today":{"total_alert":1}}""")
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.awaitText("Last 24 hours · 2 to review")
        compose.onNodeWithContentDescription("Choose day").performClick()
        val todayInPicker = hasText("Today · 1") and hasAnyAncestor(isDialog())
        compose.awaitMain { compose.onAllNodes(todayInPicker).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(todayInPicker).performClick()
        compose.awaitText("Today · 1 to review")
        compose.runOnIdle { owner.registry.currentState = Lifecycle.State.CREATED }
        compose.runOnIdle {
            clock = today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            owner.registry.currentState = Lifecycle.State.RESUMED
        }
        compose.awaitText("Last 24 hours · 2 to review")
    }

    @Test
    fun pickingYesterdayOpensItsRowsAndStepsWithinThatDay() {
        val yesterday = LocalDate.now().minusDays(1)
        val start = yesterday.atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
        fun row(id: String, time: Long, name: String) = """{"id":"$id","camera":"cam1","start_time":$time,"end_time":${time + 5},
            "severity":"alert","thumb_path":"/t.webp","data":{"objects":["person"],"sub_labels":["$name"],"detections":["$id"]}}"""
        val calls = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val vm = compose.showApp(serverRule.server, temp.root, scope) { request ->
            when (val path = request.url.encodedPath) {
                "/api/events/newer", "/api/events/older" -> {
                    calls.add(path)
                    val id = path.substringAfterLast('/')
                    json(
                        """{"id":"$id","camera":"cam1","label":"car","start_time":$start,"data":{
                        "recognized_license_plate":"PLATE-$id","description":"A car at $id"}}""",
                    )
                }
                "/api/review/summary" -> json("""{"$yesterday":{"total_alert":2,"total_detection":4}}""")
                "/api/review" -> if (request.url.queryParameter("before") != null) {
                    json("[${row("newer", start + 80, "Alex")},${row("older", start + 20, "Sam")}]")
                } else {
                    json(alert)
                }
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.tab = Tab.REVIEW }
        compose.onNodeWithContentDescription("Choose day").performClick()
        compose.awaitText("Yesterday · 2")
        compose.onNodeWithText("Yesterday · 2").performClick()
        compose.awaitText("Yesterday · 2 to review")
        compose.onNode(hasContentDescription("Person: Alex", substring = true)).performClick()
        compose.awaitText("Person: Alex")
        compose.awaitText("Car: PLATE-newer")
        compose.onNodeWithText("Older").performClick()
        compose.awaitText("Person: Sam")
        compose.awaitText("A car at older")
        compose.onNodeWithText("Car: PLATE-newer").assertDoesNotExist()
        compose.onNodeWithText("Newer").performClick()
        compose.awaitText("Car: PLATE-newer")
        org.junit.Assert.assertEquals(listOf("/api/events/newer", "/api/events/older"), calls.toList())
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Choose day").performClick()
        compose.onNodeWithText("Choose another date").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Yesterday · 2").assertExists()
        compose.runOnIdle {
            vm.showReviews("cam1", com.jtn.frigateviewer.data.Severity.ALERT)
            org.junit.Assert.assertEquals(listOf("r1"), vm.filteredReviews.map { it.id })
        }
        compose.awaitText("Last 24 hours · 1 to review")
    }
}
