package com.jtn.frigateviewer.ui

import android.content.Context
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.data.AndroidMediaFiles
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.MediaFiles
import com.jtn.frigateviewer.data.ReviewItem
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.HttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Scrubbing a camera's day and playing from the chosen point. */
@RunWith(RobolectricTestRunner::class)
class TimelineScreenTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @After
    fun tearDown() {
        scope.cancel()
    }

    private val zone = ZoneId.systemDefault()
    private val day = LocalDate.of(2024, 3, 8)

    // Fixed historical times keep every fixture in one local day, even if tests run near midnight.
    private val now = day.atTime(12, 0).atZone(zone).toEpochSecond()
    private val dayStart = day.atStartOfDay(zone).toEpochSecond()
    private var openedAt = now + 86400 * 7
    private var fromCamera = false
    private var holdSummary: CountDownLatch? = null
    private var holdOlderReviews: CountDownLatch? = null
    private var landscape by mutableStateOf(false)
    private val olderDay = day.minusDays(3)

    @Volatile private var daysReply = json("""[{"day":"$day"},{"day":"$olderDay"}]""")

    @Volatile private var eventStatus = 200

    /** When set, the day's events reply has this many, as many as one request returns. */
    @Volatile private var dayMarks: Int? = null
    private val eventReads = CopyOnWriteArrayList<HttpUrl>()
    private val summaries = CopyOnWriteArrayList<HttpUrl>()

    /** Two alerts, 2 and 1 hours ago, newest first like Frigate lists them. */
    private val reviews = listOf("late" to now - 3600, "early" to now - 7200).joinToString(prefix = "[", postfix = "]") { (id, at) ->
        """{"id": "$id", "camera": "driveway", "start_time": $at.0, "end_time": ${at + 20}.0, "severity": "alert",
            "thumb_path": "/t.webp", "data": {"objects": ["person"], "zones": [], "audio": []}}"""
    }

    /** The recordings requests the screen made, in order. */
    private val players = mutableListOf<ExoPlayer>()
    private val restore = StateRestorationTester(compose)
    private var recordingMissing = false
    private val vodRequests = CopyOnWriteArrayList<String>()
    private val asked = CopyOnWriteArrayList<HttpUrl>()

    private fun show(
        start: Long,
        expectStrip: Boolean = true,
        media: MediaFiles? = null,
        recordings: (RecordedRequest) -> MockResponse? = {
            null
        },
    ): AppViewModel {
        val vm = compose.showApp(serverRule.server, temp.root, scope, restoration = restore, media = media, content = { vm ->
            CompositionLocalProvider(
                LocalPlayerFactory provides {
                    it.build().also(players::add)
                },
                LocalClock provides { openedAt * 1000 },
            ) {
                Phone(landscape) { App(vm) }
            }
        }) { request ->
            val path = request.url.encodedPath
            when {
                path.startsWith("/vod/") -> if (recordingMissing) {
                    json("{}", 404)
                } else {
                    MockResponse.Builder().onResponseStart(SocketEffect.Stall).build().also { vodRequests += path }
                }
                path == "/api/driveway/recordings/summary" -> summaryReply(request.url)
                path.startsWith("/api/driveway/recordings") -> recordings(request).also { asked += request.url }
                path == "/api/fork/app/config" -> json("""{"cameras": {"driveway": {"friendly_name": "Driveway"}}}""")
                path == "/api/review" -> reviewReply(request.url)
                path == "/api/review/activity/motion" -> json("""[{"start_time": ${now - 600}.0, "motion": 40, "camera": "driveway"}]""")
                else -> null
            }
        }
        if (fromCamera) {
            compose.runOnIdle { vm.nav.openCamera("driveway") }
            compose.onNodeWithText("Timeline").performScrollTo().performClick()
        } else {
            compose.runOnIdle { vm.nav.push(Overlay.Timeline("driveway", start)) }
        }
        if (expectStrip) {
            compose.awaitMain { compose.onAllNodes(hasContentDescription("Timeline")).fetchSemanticsNodes().isNotEmpty() }
        }
        return vm
    }

    private fun summaryReply(url: HttpUrl): MockResponse {
        summaries += url
        holdSummary?.await(20, TimeUnit.SECONDS)
        return daysReply
    }

    private fun reviewReply(url: HttpUrl): MockResponse {
        if (url.queryParameter("cameras") == null) return json("[]")
        eventReads += url
        if (url.queryParameter("after") == olderDay.atStartOfDay(zone).toEpochSecond().toString()) {
            holdOlderReviews?.await(20, TimeUnit.SECONDS)
        }
        val today = url.queryParameter("after") == dayStart.toString()
        return json(if (today) dayMarks?.let(::manyMarks) ?: reviews else "[]", eventStatus)
    }

    /** [count] alerts, 30 seconds apart from early in the day. */
    private fun manyMarks(count: Int) = (0 until count).joinToString(prefix = "[", postfix = "]") { index ->
        val at = dayStart + 60 + index * 30L
        """{"id": "mark$index", "camera": "driveway", "start_time": $at.0, "end_time": ${at + 10}.0, "severity": "alert",
            "thumb_path": "/t.webp", "data": {"objects": ["person"], "zones": [], "audio": []}}"""
    }

    /** The time under the playhead, as the timeline tells a screen reader. */
    private fun at(): String = compose.onNodeWithContentDescription("Timeline").fetchSemanticsNode()
        .config[SemanticsProperties.StateDescription].substringAfter("At ").substringBefore(",")

    private fun label(date: LocalDate) = dayLabel(date).resolve(ApplicationProvider.getApplicationContext<Context>().resources)

    private fun clock(time: Long) = formatClock(time.toDouble())

    @Test
    fun itPlaysFromWhereItOpens() {
        show(now - 900)

        assertEquals(clock(now - 900), at())
        compose.onNodeWithText(clock(now - 900)).assertExists()
    }

    @Test
    fun eventButtonsJumpToTheNeighboringAlerts() {
        show(now - 900)

        val earlier = awaitEventButton("Earlier event").performScrollTo()
        val pane = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange))
        fun scroll() = pane.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        val before = scroll()
        assertTrue("The event controls are below the initial viewport", before > 0f)
        earlier.performClick()
        assertEquals(before, scroll(), 1f)
        assertEquals("Five seconds before the later alert", clock(now - 3605), at())

        awaitEventButton("Earlier event").performScrollTo().performClick()
        assertEquals(clock(now - 7205), at())

        awaitEventButton("Later event").performScrollTo().performClick()
        assertEquals(clock(now - 3605), at())
    }

    @Test
    fun draggingTheStripPlaysFromWhereItIsLetGo() {
        show(now - 7000)

        compose.onNodeWithContentDescription("Timeline").performScrollTo().performTouchInput { swipeLeft() }
        compose.waitForIdle()

        assertNotEquals("Dragging moves the playhead", clock(now - 7000), at())
    }

    @Test
    fun draggingBackAcrossThePlaylistStartReplacesTheSourceOnceOnTheSamePlayer() {
        show(now - 7000, recordings = ::coverage)
        compose.awaitMain { asked.size == 1 }
        val player = compose.runOnIdle { players.single().also { it.pause() } }
        val oldItem = compose.runOnIdle { player.currentMediaItem }
        compose.onNodeWithContentDescription("Timeline").performScrollTo().performTouchInput { swipeRight() }
        compose.awaitMain { asked.size >= 2 }
        compose.runOnIdle {
            assertEquals(player, players.single())
            assertNotEquals(oldItem, player.currentMediaItem)
            assertTrue(!player.playWhenReady)
            assertEquals(2, asked.size)
            assertTrue(asked.last().queryParameter("after")!!.toLong() < now - 7000)
        }
    }

    @Test
    fun tappingTheStripCentersThatTimeAndTheOverviewOffersTimeSteps() {
        show(now)
        val strip = compose.onNodeWithContentDescription("Timeline").performScrollTo()
        strip.performTouchInput { click(Offset(width * 0.75f, centerY)) }
        awaitAt(now + 1800)
        val overview = compose.onNodeWithContentDescription("Day overview").performScrollTo()
        overview.assertHeightIsAtLeast(48.dp)
        val step = overview.fetchSemanticsNode().config[SemanticsActions.CustomActions].single { it.label == "Forward 1 hour" }
        compose.runOnIdle { step.action() }
        awaitAt(now + 5400)
        overview.performTouchInput { click(Offset(0f, centerY)) }
        awaitAt(dayStart)
    }

    @Test
    fun screenReadersCanStepThroughTime() {
        show(now - 7000)

        val node = compose.onNodeWithContentDescription("Timeline").performScrollTo().fetchSemanticsNode()
        val back = node.config[SemanticsActions.CustomActions].first { it.label == "Back 5 minutes" }
        compose.runOnIdle { back.action() }

        assertEquals(clock(now - 7300), at())
    }

    /** Recorded for 100 seconds from 7000 seconds ago, then nothing for 900 seconds, then 1000 seconds more. */
    private val recorded = listOf(now - 7000.0 to now - 6900.0, now - 6000.0 to now - 5000.0)

    /** The coverage timeline the server realizes for a request: the recordings cut to its range. */
    private fun coverage(request: RecordedRequest): MockResponse {
        val after = request.url.queryParameter("after")!!.toDouble()
        val before = request.url.queryParameter("before")!!.toDouble()
        val spans = recorded.filter { (start, end) -> end > after && start < before }.joinToString { (start, end) ->
            val from = maxOf(start, after)
            val to = minOf(end, before)
            """{"start_time": $from, "end_time": $to, "duration": ${((to - from) * 1000).toLong()}}"""
        }
        return json("""{"spans": [], "codecs_compatible": true, "timelines": {"auto": [$spans], "main": [], "sub": []}}""")
    }

    private fun awaitEventButton(label: String): SemanticsNodeInteraction {
        val enabled = hasText(label) and isEnabled()
        compose.awaitMain { compose.onAllNodes(enabled).fetchSemanticsNodes().isNotEmpty() }
        return compose.onNode(enabled)
    }

    private fun awaitAt(time: Long) = compose.awaitMain { at() == clock(time) }

    @Test
    fun openingInAGapStartsAtTheNextRecording() {
        show(now - 6500, recordings = ::coverage)

        awaitAt(now - 6000)
        compose.onNodeWithText(clock(now - 6000)).assertExists()
        val request = asked.single()
        assertEquals("One call for the range", "/api/driveway/recordings/coverage", request.encodedPath)
        assertEquals("${now - 6500}", request.queryParameter("after"))
    }

    @Test
    fun emptyFirstWindowOpensTheNextRecordedWindowOnTheSamePlayer() {
        val start = now - 15000
        show(start, recordings = ::coverage)
        awaitAt(now - 7000)
        val nextPlaylist = "/vod/driveway/start/${start + 7200}/end/${start + 14400}/index.m3u8"
        compose.awaitMain { nextPlaylist in vodRequests }
        compose.runOnIdle { assertEquals(nextPlaylist, players.single().currentMediaItem?.localConfiguration?.uri?.path) }
    }

    @Test
    fun steppingIntoAGapPlaysFromTheNextRecording() {
        show(now - 7100, recordings = ::coverage)
        awaitAt(now - 7000)

        val node = compose.onNodeWithContentDescription("Timeline").performScrollTo().fetchSemanticsNode()
        val forward = node.config[SemanticsActions.CustomActions].first { it.label == "Forward 5 minutes" }
        compose.runOnIdle { forward.action() }

        awaitAt(now - 6000)
        assertEquals(1, asked.size)
        compose.runOnIdle { assertEquals(100_000L, players.single().currentPosition) }
        compose.runOnIdle { forward.action() }
        awaitAt(now - 5700)
        val back = node.config[SemanticsActions.CustomActions].first { it.label == "Back 5 minutes" }
        compose.runOnIdle { back.action() }
        awaitAt(now - 6000)
        assertEquals(1, asked.size)
        val playlist = compose.runOnIdle {
            players.single().pause()
            players.single().currentMediaItem
        }
        restore.emulateSavedInstanceStateRestore()
        awaitAt(now - 6000)
        compose.runOnIdle {
            val resumed = players.last()
            assertEquals(playlist, resumed.currentMediaItem)
            assertEquals(100_000L, resumed.currentPosition)
            assertTrue(!resumed.playWhenReady)
        }
    }

    @Test
    fun scrubbingAwayFromAFailedPlaylistTriesTheNewRange() {
        recordingMissing = true
        show(now - 7100, recordings = ::coverage)
        awaitAt(now - 7000)
        compose.awaitText("This recording is not on the server.")
        val node = compose.onNodeWithContentDescription("Timeline").fetchSemanticsNode()
        val forward = node.config[SemanticsActions.CustomActions].first { it.label == "Forward 5 minutes" }
        compose.runOnIdle { forward.action() }
        awaitAt(now - 6000)
        assertEquals(1, players.size)
        assertEquals((now - 6700).toString(), asked.last().queryParameter("after"))
    }

    @Test
    fun aServerWithoutCoverageIsReadFromItsRecordings() {
        show(now - 6500) { request ->
            if (request.url.encodedPath.endsWith("/coverage")) {
                json("""{"detail": "Not Found"}""", code = 404)
            } else {
                json("""[{"start_time": ${now - 6100}.0, "end_time": ${now - 5000}.0, "duration": 1100.0}]""")
            }
        }

        awaitAt(now - 6100)
    }

    @Test
    fun withoutItsRecordingsTheTimelineCountsOnFromWhereItStarts() {
        show(now - 6500) { json("{}", code = 500) }
        compose.awaitMain { asked.isNotEmpty() }

        assertEquals(clock(now - 6500), at())
    }

    @Test
    fun retryingCoverageRestoresTheGapAwareClockOnTheSamePlaylist() {
        val failing = java.util.concurrent.atomic.AtomicBoolean(true)
        landscape = true
        show(now - 6500, expectStrip = false, media = AndroidMediaFiles(ApplicationProvider.getApplicationContext())) { request ->
            if (failing.get()) json("{}", 503) else coverage(request)
        }
        val message = "Could not load recording times"
        compose.awaitText(message)
        compose.onNodeWithContentDescription("Hide timeline controls").assertIsOn()
        val save = compose.onNodeWithContentDescription("Save clip")
        save.assertIsNotEnabled()
        failing.set(false)
        compose.onNode(hasText("Retry") and hasAnySibling(hasText(message))).performScrollTo().performClick()
        awaitAt(now - 6000)
        compose.onNodeWithText(message).assertDoesNotExist()
        save.assertIsEnabled()
        assertEquals(1, players.size)
    }

    private fun previousDayButton() = (hasContentDescription("Previous recorded day") and isEnabled()).let { enabled ->
        compose.awaitMain(what = "recorded days to enable Previous") { compose.onAllNodes(enabled).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(enabled)
    }

    @Test
    fun switchingRecordedDaysSkipsGapsAndKeepsThePausedPlayer() {
        show(now - 900)
        val player = compose.runOnIdle { players.single().also { it.pause() } }
        val previous = previousDayButton()
        assertEquals(zone.id, summaries.single().queryParameter("timezone"))
        compose.onNodeWithContentDescription("Next recorded day").assertIsNotEnabled()
        previous.performClick()
        val olderStart = olderDay.atStartOfDay(zone).toEpochSecond()
        compose.awaitMain { eventReads.any { it.queryParameter("after") == olderStart.toString() } }
        assertEquals(clock(olderDay.plusDays(1).atStartOfDay(zone).toEpochSecond() - 300), at())
        compose.onNodeWithContentDescription("Previous recorded day").assertIsNotEnabled()
        compose.onNodeWithText("Earlier event").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Next recorded day").performClick()
        awaitAt(dayStart)
        compose.runOnIdle {
            assertEquals(player, players.single())
            assertTrue(!player.playWhenReady)
        }
        assertEquals(day.plusDays(1).atStartOfDay(zone).toEpochSecond().toString(), eventReads.first().queryParameter("before"))
    }

    @Test
    fun aDayWithAsManyEventsAsOneReadReturnsSaysSomeMayBeMissing() {
        val notice = "This day has too many events to mark them all; some may be missing."
        dayMarks = FrigateApi.REVIEW_LIMIT
        val release = CountDownLatch(1)
        holdSummary = release
        try {
            show(now - 900)
            compose.awaitText(notice)
            compose.onNodeWithContentDescription("Previous recorded day").assertIsNotEnabled()
        } finally {
            release.countDown()
        }
        previousDayButton().performClick()
        val olderStart = olderDay.atStartOfDay(zone).toEpochSecond()
        compose.awaitMain { eventReads.any { it.queryParameter("after") == olderStart.toString() } }
        compose.awaitMain { compose.onAllNodes(hasText(notice)).fetchSemanticsNodes().isEmpty() }
    }

    @Test
    fun aDayWithFewerEventsThanOneReadReturnsHasNoNotice() {
        dayMarks = FrigateApi.REVIEW_LIMIT - 1
        show(now - 900)
        // Every mark is before the playhead, so the earlier one's button is on once they are read.
        awaitEventButton("Earlier event")
        compose.onNodeWithText("This day has too many events to mark them all; some may be missing.").assertDoesNotExist()
    }

    @Test
    fun aDayWithoutFootageOpensTheRecordedDayPickerAfterCoverageConfirmsTheGap() {
        val missingDay = day.plusDays(1)
        show(missingDay.atStartOfDay(zone).toEpochSecond(), expectStrip = false, recordings = ::coverage)
        compose.awaitText("No recordings on this day")
        compose.onNodeWithContentDescription("Timeline").assertDoesNotExist()
        val picker = compose.onNodeWithText(label(missingDay))
        assertEquals("Choose a recorded day", picker.fetchSemanticsNode().config[SemanticsActions.OnClick].label)
        picker.performClick()
        compose.onNodeWithText(label(olderDay)).performClick()
        compose.awaitMain { eventReads.any { it.queryParameter("after") == olderDay.atStartOfDay(zone).toEpochSecond().toString() } }
        assertEquals(clock(olderDay.atStartOfDay(zone).toEpochSecond()), at())
    }

    @Test
    fun failedDayAndEventReadsCanBeRetriedWhileTheSelectedMomentStillPlays() {
        daysReply = json("{}", 500)
        eventStatus = 500
        show(now - 900)
        compose.awaitText("Could not load events")
        assertEquals(clock(now - 900), at())
        daysReply = json("""[{"day":"$day"},{"day":"$olderDay"}]""")
        eventStatus = 200
        for (message in listOf("Could not load recorded days", "Could not load events")) {
            compose.onNode(hasText("Retry") and hasAnySibling(hasText(message))).performScrollTo().performClick()
            compose.awaitMain { compose.onAllNodes(hasText(message)).fetchSemanticsNodes().isEmpty() }
        }
        awaitEventButton("Earlier event").performScrollTo().performClick()
        awaitAt(now - 3605)
        assertEquals(1, players.size)
    }

    @Test
    fun anEmptySummaryShowsTheSharedEmptyStateHeading() {
        daysReply = json("[]")
        show(now, expectStrip = false)
        compose.awaitText("No recordings on this day")
        compose.onNode(hasText("No recordings on this day") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).assertExists()
        compose.onNodeWithText(label(day)).assertHasNoClickAction()
        compose.onNodeWithContentDescription("Next recorded day").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Previous recorded day").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Timeline").assertDoesNotExist()
    }

    @Test
    fun turningSidewaysCanRevealScrubAndHideTheSameControlsWithoutRestarting() {
        show(now - 900)
        compose.runOnIdle { landscape = true }
        compose.onNodeWithContentDescription("Timeline").assertDoesNotExist()
        compose.onNodeWithContentDescription("Show timeline controls").assertIsOff().performClick()
        compose.onNodeWithContentDescription("Day overview").assertExists()
        awaitEventButton("Earlier event").performScrollTo().performClick()
        awaitAt(now - 3605)
        compose.onNodeWithText("Later event").assertExists()
        compose.runOnIdle { landscape = false }
        compose.runOnIdle { landscape = true }
        compose.onNodeWithContentDescription("Hide timeline controls").assertIsOn().performClick()
        compose.onNodeWithContentDescription("Day overview").assertDoesNotExist()
        compose.runOnIdle { landscape = false }
        assertEquals(clock(now - 3605), at())
        assertEquals(1, players.size)
    }

    @Test
    fun cameraAtTenPastMidnightHasYesterdayAndTodaysLiveGuard() {
        openedAt = dayStart + 600
        fromCamera = true
        val end = openedAt - 30
        val releaseDays = CountDownLatch(1)
        holdSummary = releaseDays
        try {
            show(openedAt)
            compose.awaitMain { eventReads.any { it.queryParameter("after") == (openedAt - 86400).toString() } }
            assertEquals(end.toString(), eventReads.first().queryParameter("before"))
            assertEquals(clock(openedAt - 300), at())
            compose.onNodeWithText("Last 24 hours").assertHasNoClickAction()
        } finally {
            releaseDays.countDown()
        }
        val picker = hasText("Last 24 hours") and hasClickAction() and isEnabled()
        compose.awaitMain(what = "recorded days to enable the day picker") { compose.onAllNodes(picker).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(picker).performClick()
        compose.onNode(hasText(label(day)) and hasAnyAncestor(isDialog())).performClick()
        compose.awaitMain { eventReads.any { it.queryParameter("after") == dayStart.toString() } }
        compose.onNodeWithText(label(day)).performClick()
        compose.onNode(hasText(label(day)) and hasAnyAncestor(isDialog())).assertIsSelected()
        compose.onNodeWithText("Cancel").performClick()
        val step = compose.onNodeWithContentDescription("Timeline").fetchSemanticsNode()
            .config[SemanticsActions.CustomActions].first { it.label == "Forward 1 hour" }
        compose.runOnIdle { step.action() }
        awaitAt(end - 1)
        compose.awaitMain { asked.any { it.queryParameter("after") == (end - 1).toString() } }
        assertTrue(asked.all { it.queryParameter("before") == end.toString() })
    }

    @Test
    fun lateSummaryCannotInterruptRetainedFootageReportedUnderAnotherDate() {
        daysReply = json("""[{"day":"${day.minusDays(1)}"},{"day":"${day.plusDays(1)}"}]""")
        val latch = CountDownLatch(1)
        holdSummary = latch
        try {
            show(now - 7000, recordings = ::coverage)
            val loading = compose.onNodeWithContentDescription("Loading recorded days")
            loading.assertHeightIsEqualTo(24.dp)
            val previous = compose.onNodeWithContentDescription("Previous recorded day")
            assertEquals(previous.fetchSemanticsNode().boundsInRoot.center.y, loading.fetchSemanticsNode().boundsInRoot.center.y, 1f)
            compose.awaitMain { asked.isNotEmpty() }
            assertEquals(clock(now - 7000), at())
        } finally {
            latch.countDown()
        }
        compose.awaitMain { asked.any { it.queryParameter("after") == dayStart.toString() } }
        assertEquals(clock(now - 7000), at())
        compose.onNodeWithText("No recordings on this day").assertDoesNotExist()
    }

    @Test
    fun malformedSummaryDateOffersRetryWithoutStoppingPlayback() {
        daysReply = json("""[{"day":"2024-02-31"}]""")
        show(now - 900)
        compose.awaitText("Could not load recorded days")
        assertEquals(clock(now - 900), at())
    }

    @Test
    fun rapidDaySwitchDiscardsTheLatePreviousDayReply() {
        val latch = CountDownLatch(1)
        holdOlderReviews = latch
        try {
            show(now - 900)
            compose.awaitMain { summaries.isNotEmpty() && eventReads.isNotEmpty() }
            previousDayButton().performClick()
            compose.awaitMain { eventReads.any { it.queryParameter("after") == olderDay.atStartOfDay(zone).toEpochSecond().toString() } }
            compose.onNodeWithContentDescription("Next recorded day").performClick()
            compose.awaitMain { eventReads.count { it.queryParameter("after") == dayStart.toString() } == 2 }
        } finally {
            latch.countDown()
        }
        awaitEventButton("Later event").performScrollTo().performClick()
        awaitAt(now - 7205)
        assertEquals(1, players.size)
    }

    @Test
    fun neighborsSkipTheOnePlaying() {
        val items = listOf(100.0, 200.0).map { ReviewItem(id = "$it", camera = "c", startTime = it, severity = "alert", thumbPath = "") }

        assertEquals(100.0, previousReview(items, 195)!!.startTime, 0.0)
        assertNull("The one just started is not earlier", previousReview(items, 104))
        assertEquals(200.0, nextReview(items, 150)!!.startTime, 0.0)
        assertNull(nextReview(items, 200))
        assertNull("An overlapping mark started on the previous day", previousReview(items, 195, from = 110))
        assertNull("Not the one it is waiting to start", nextReview(items, 195))
    }

    @Test
    fun neighborsAreFoundWithoutWalkingTheWholeList() {
        val items = (0 until 10_000).map {
            ReviewItem(id = "$it", camera = "c", startTime = it * 100.0, severity = "alert", thumbPath = "")
        }
        var reads = 0
        val counting = object : AbstractList<ReviewItem>() {
            override val size = items.size

            override fun get(index: Int): ReviewItem {
                reads++
                return items[index]
            }
        }

        assertEquals("4999", previousReview(counting, 500_000)?.id)
        assertEquals("5001", nextReview(counting, 500_000)?.id)
        assertTrue("A binary search, not a filter of every item, at each step: $reads reads", reads < 64)
    }
}
