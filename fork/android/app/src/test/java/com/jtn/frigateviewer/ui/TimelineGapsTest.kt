package com.jtn.frigateviewer.ui

import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Past-day landings, live-edge gaps, scrubbed gaps, empty days, and the timeline player bar. */
@RunWith(RobolectricTestRunner::class)
class TimelineGapsTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val zone = ZoneId.systemDefault()
    private val day = LocalDate.of(2024, 3, 8)
    private val now = day.atTime(12, 0).atZone(zone).toEpochSecond()
    private val dayStart = day.atStartOfDay(zone).toEpochSecond()
    private val olderDay = day.minusDays(3)
    private var openedAt = now + 86400 * 7
    private var fromCamera = false
    private var recordingMissing = false
    private var rootView: View? = null
    private var vodReply: ((String) -> MockResponse?)? = null
    private val players = mutableListOf<ExoPlayer>()
    private val vodRequests = CopyOnWriteArrayList<String>()
    private val coverageRequests = CopyOnWriteArrayList<HttpUrl>()
    private val daysRequests = AtomicInteger()
    private val reviewRequests = AtomicInteger()
    private val motionRequests = AtomicInteger()
    private val vodAttempts = AtomicInteger()

    @Volatile private var daysReply = json("""[{"day":"$day"},{"day":"$olderDay"}]""")

    @Volatile private var reviewReply = json("[]")

    @Volatile private var motionReply = json("[]")

    /** Recorded for 100 seconds from 7000 seconds ago, then nothing for 900 seconds, then 1000 seconds more. */
    private val recorded = listOf(now - 7000.0 to now - 6900.0, now - 6000.0 to now - 5000.0)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun vodResponse(path: String): MockResponse {
        vodAttempts.incrementAndGet()
        vodReply?.invoke(path)?.let { return it }
        if (recordingMissing) return json("{}", 404)
        return MockResponse.Builder().onResponseStart(SocketEffect.Stall).build().also { vodRequests += path }
    }

    private fun dispatchRequest(request: RecordedRequest, recordings: (RecordedRequest) -> MockResponse?): MockResponse? {
        val path = request.url.encodedPath
        return when {
            path.startsWith("/vod/") -> vodResponse(path)
            path == "/api/driveway/recordings/summary" -> daysReply.also { daysRequests.incrementAndGet() }
            path.startsWith("/api/driveway/recordings") -> recordings(request).also { coverageRequests += request.url }
            path == "/api/fork/app/config" -> json("""{"cameras": {"driveway": {"friendly_name": "Driveway"}}}""")
            path == "/api/review" -> reviewReply.also {
                if (request.url.queryParameter("cameras") != null) reviewRequests.incrementAndGet()
            }
            path == "/api/review/activity/motion" -> motionReply.also { motionRequests.incrementAndGet() }
            else -> null
        }
    }

    private fun show(start: Long, expectStrip: Boolean = true, recordings: (RecordedRequest) -> MockResponse? = { null }): AppViewModel {
        val vm = compose.showApp(serverRule.server, temp.root, scope, content = { vm ->
            rootView = LocalView.current
            CompositionLocalProvider(
                LocalPlayerFactory provides { it.build().also(players::add) },
                LocalClock provides { openedAt * 1000 },
            ) {
                Phone(false) { App(vm) }
            }
        }) { request -> dispatchRequest(request, recordings) }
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

    private fun coverageFor(spans: List<Pair<Double, Double>>, request: RecordedRequest): MockResponse {
        val after = request.url.queryParameter("after")!!.toDouble()
        val before = request.url.queryParameter("before")!!.toDouble()
        val overlaps = spans.filter { (start, end) -> end > after && start < before }
        val merged = overlaps.joinToString { (start, end) ->
            """{"start_time": ${maxOf(start, after)}, "end_time": ${minOf(end, before)}, "streams": ["main"]}"""
        }
        return if (request.url.queryParameter("timelines") == "true") {
            val auto = overlaps.joinToString { (start, end) ->
                val from = maxOf(start, after)
                val to = minOf(end, before)
                """{"start_time": $from, "end_time": $to, "duration": ${((to - from) * 1000).toLong()}}"""
            }
            json("""{"spans": [$merged], "codecs_compatible": true, "timelines": {"auto": [$auto], "main": [], "sub": []}}""")
        } else {
            json("""{"spans": [$merged], "codecs_compatible": true}""")
        }
    }

    /** Answers 404 for playlists that have no spans in [spans], matching nginx-vod. */
    private fun vodFor(spans: List<Pair<Double, Double>>): (String) -> MockResponse = { path ->
        val window = checkNotNull(FrameWindow.fromPlaylist("http://localhost$path"))
        val hasFootage = spans.any { (start, end) -> end > window.start && start < window.end }
        if (hasFootage) {
            MockResponse.Builder().onResponseStart(SocketEffect.Stall).build().also { vodRequests += path }
        } else {
            json("{}", 404)
        }
    }

    private fun at(): String = compose.onNodeWithContentDescription("Timeline").fetchSemanticsNode()
        .config[SemanticsProperties.StateDescription].substringAfter("At ").substringBefore(",")

    private fun clock(time: Long) = formatClock(time.toDouble())

    private fun awaitAt(time: Long) = compose.awaitMain { at() == clock(time) }

    private fun previousDayButton() = (hasContentDescription("Previous recorded day") and isEnabled()).let { enabled ->
        compose.awaitMain(what = "recorded days to enable Previous") { compose.onAllNodes(enabled).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(enabled)
    }

    @Test
    fun previousDayWithEveningFootageOpensAtLastFootageInsteadOfNotOnServer() {
        val yesterday = day.minusDays(1)
        val yesterdayEveningStart = yesterday.atTime(19, 0).atZone(zone).toEpochSecond().toDouble()
        val yesterdayEveningEnd = yesterday.atTime(19, 48).atZone(zone).toEpochSecond().toDouble()
        val olderMorningStart = olderDay.atTime(8, 0).atZone(zone).toEpochSecond().toDouble()
        val olderMorningEnd = olderDay.atTime(8, 20).atZone(zone).toEpochSecond().toDouble()
        val allSpans = recorded + (yesterdayEveningStart to yesterdayEveningEnd) + (olderMorningStart to olderMorningEnd)
        daysReply = json("""[{"day":"$day"},{"day":"$yesterday"},{"day":"$olderDay"}]""")
        vodReply = vodFor(allSpans)

        show(now - 7000) { coverageFor(allSpans, it) }
        previousDayButton().performClick()
        awaitAt(yesterdayEveningEnd.toLong() - 300)
        compose.onNodeWithText("This recording is not on the server.").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.awaitMain { vodRequests.any { it.contains("/start/${yesterdayEveningEnd.toLong() - 300}/") } }
        val yesterdayStart = yesterday.atStartOfDay(zone).toEpochSecond().toString()
        val dayLookup = coverageRequests.first { it.queryParameter("after") == yesterdayStart }
        assertNull("Day-level backward lookup omits timelines", dayLookup.queryParameter("timelines"))
        assertTrue(
            "Playable window lookup still asks for realized timelines",
            coverageRequests.any {
                it.queryParameter("after") == (yesterdayEveningEnd.toLong() - 300).toString() &&
                    it.queryParameter("timelines") == "true"
            },
        )

        previousDayButton().performClick()
        awaitAt(olderMorningEnd.toLong() - 300)
        compose.onNodeWithText("This recording is not on the server.").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
    }

    @Test
    fun liveEdgeWithoutRecentMinutesOpensAtNewestRecording() {
        openedAt = now
        fromCamera = true
        val newestStart = (now - 3600).toDouble()
        val newestEnd = (now - 1200).toDouble()
        val spans = listOf(newestStart to newestEnd)
        vodReply = vodFor(spans)

        show(now) { coverageFor(spans, it) }
        awaitAt(newestEnd.toLong() - 300)
        compose.onNodeWithText("This recording is not on the server.").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.awaitMain { vodRequests.any { it.contains("/start/${newestEnd.toLong() - 300}/") } }
    }

    @Test
    fun scrubbingPastLastFootageShowsGapWithJumpToNearestAndNoRetry() {
        vodReply = vodFor(recorded)
        show(now - 6000) { coverageFor(recorded, it) }
        awaitAt(now - 6000)

        val node = compose.onNodeWithContentDescription("Timeline").performScrollTo().fetchSemanticsNode()
        val forward = node.config[SemanticsActions.CustomActions].first { it.label == "Forward 1 hour" }
        compose.runOnIdle { forward.action() }

        compose.awaitText("No recording at this time")
        compose.onNodeWithText("This recording is not on the server.").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()

        compose.onNodeWithText("Go to last recording").performClick()
        awaitAt(now - 5300)
        compose.onNodeWithText("No recording at this time").assertDoesNotExist()
        compose.awaitMain { vodRequests.any { it.contains("/start/${now - 5300}/") } }
    }

    @Test
    fun dayListedInSummaryWithNoFootageShowsEmptyDayWithoutRetry() {
        vodReply = vodFor(emptyList())
        show(now - 900) { coverageFor(emptyList(), it) }

        compose.awaitText("No recordings on this day")
        compose.onNodeWithText("This recording is not on the server.").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.onNodeWithText("Go to last recording").assertDoesNotExist()
    }

    @Test
    fun missingPastRecordingShowsNotOnServerWithoutRetry() {
        recordingMissing = true
        show(now - 7100) { coverageFor(recorded, it) }
        awaitAt(now - 7000)

        compose.awaitText("This recording is not on the server.")
        compose.onNodeWithText("Retry").assertDoesNotExist()
    }

    @Test
    fun timelineHidesPlaylistTimeCounterInPlayerBar() {
        show(now - 7000) { coverageFor(recorded, it) }
        awaitAt(now - 7000)
        compose.runOnIdle {
            val timeView = checkNotNull(rootView?.rootView?.findViewById<View>(androidx.media3.ui.R.id.exo_time))
            assertEquals(View.GONE, timeView.visibility)
        }
    }

    @Test
    fun premature404WhileCheckingCoverageDoesNotFlashNotOnServer() {
        val yesterday = day.minusDays(1)
        val eveningStart = yesterday.atTime(19, 0).atZone(zone).toEpochSecond().toDouble()
        val eveningEnd = yesterday.atTime(19, 48).atZone(zone).toEpochSecond().toDouble()
        val allSpans = recorded + (eveningStart to eveningEnd)
        val holdCoverage = CountDownLatch(1)
        daysReply = json("""[{"day":"$day"},{"day":"$yesterday"}]""")
        vodReply = vodFor(allSpans)

        try {
            show(now - 7000) { request ->
                val after = request.url.queryParameter("after")!!.toLong()
                if (after < dayStart) holdCoverage.await(20, TimeUnit.SECONDS)
                coverageFor(allSpans, request)
            }
            previousDayButton().performClick()
            compose.awaitMain(what = "404 on the initial 23:55 playlist") { players.single().playerError != null }
            compose.onNodeWithContentDescription("Checking for recordings").assertExists()
            compose.onNodeWithText("This recording is not on the server.").assertDoesNotExist()
            compose.onNodeWithText("Retry").assertDoesNotExist()
        } finally {
            holdCoverage.countDown()
        }
        awaitAt(eveningEnd.toLong() - 300)
        compose.onNodeWithText("This recording is not on the server.").assertDoesNotExist()
    }

    @Test
    fun previousDayFailedBackwardLookupShowsConnectionRetryAndPreservesLatestLanding() {
        val yesterday = day.minusDays(1)
        val yesterdayStart = yesterday.atStartOfDay(zone).toEpochSecond()
        val eveningStart = yesterday.atTime(19, 0).atZone(zone).toEpochSecond().toDouble()
        val eveningEnd = yesterday.atTime(19, 48).atZone(zone).toEpochSecond().toDouble()
        val allSpans = recorded + (eveningStart to eveningEnd)
        val failBackward = AtomicBoolean(true)
        daysReply = json("""[{"day":"$day"},{"day":"$yesterday"}]""")
        vodReply = vodFor(allSpans)

        show(now - 7000) { request ->
            val after = request.url.queryParameter("after")!!.toLong()
            if (after == yesterdayStart && failBackward.get()) json("{}", 503) else coverageFor(allSpans, request)
        }
        previousDayButton().performClick()
        val failedMessage = "Can't reach Frigate"
        compose.awaitText(failedMessage)
        compose.onAllNodesWithText(failedMessage).assertCountEquals(1)
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        compose.onNodeWithText("Could not load recording times").assertDoesNotExist()
        compose.onNodeWithText("This recording is not on the server.").assertDoesNotExist()
        compose.onNodeWithText("No recording at this time").assertDoesNotExist()

        failBackward.set(false)
        compose.onNode(hasText("Retry") and hasAnySibling(hasText(failedMessage))).performClick()
        awaitAt(eveningEnd.toLong() - 300)
        compose.onNodeWithText(failedMessage).assertDoesNotExist()
        compose.onNodeWithText("No recording at this time").assertDoesNotExist()
        compose.awaitMain { vodRequests.any { it.contains("/start/${eveningEnd.toLong() - 300}/") } }
    }

    @Test
    fun rollingEmpty24HoursSaysLast24HoursWithoutRetry() {
        openedAt = now
        fromCamera = true
        vodReply = vodFor(emptyList())

        show(now) { coverageFor(emptyList(), it) }
        compose.awaitText("No recordings in the last 24 hours")
        compose.onNodeWithText("No recordings on this day").assertDoesNotExist()
        compose.onNodeWithText("This recording is not on the server.").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertDoesNotExist()
        compose.onNodeWithText("Go to last recording").assertDoesNotExist()
    }

    @Test
    fun missingPlaylistNearLiveEdgeKeepsRetry() {
        openedAt = now
        fromCamera = true
        val liveSpans = listOf((now - 300).toDouble() to (now - 30).toDouble())
        recordingMissing = true

        show(now) { coverageFor(liveSpans, it) }
        compose.awaitText("This recording is not on the server.")
        compose.onNodeWithText("Retry").assertExists()
    }

    @Test
    fun non404PlayerErrorOnPastDayKeepsRetry() {
        vodReply = { json("{}", 500) }
        show(now - 7100) { coverageFor(recorded, it) }
        awaitAt(now - 7000)

        compose.awaitText("The server could not send this recording.")
        compose.onNodeWithText("Retry").assertExists()
    }

    @Test
    fun scrubbingDuringInFlightCoverageDropsStaleResult() {
        val holdInitial = CountDownLatch(1)
        val initialStarted = CountDownLatch(1)
        val initialStart = now - 6500
        try {
            show(initialStart) { request ->
                val after = request.url.queryParameter("after")!!.toLong()
                if (after == initialStart) {
                    initialStarted.countDown()
                    holdInitial.await(20, TimeUnit.SECONDS)
                    coverageFor(emptyList(), request)
                } else {
                    coverageFor(recorded, request)
                }
            }
            compose.awaitMain(what = "initial coverage request in flight") { initialStarted.count == 0L }
            val node = compose.onNodeWithContentDescription("Timeline").performScrollTo().fetchSemanticsNode()
            val back = node.config[SemanticsActions.CustomActions].first { it.label == "Back 5 minutes" }
            compose.runOnIdle { back.action() }
            awaitAt(now - 6000)
        } finally {
            holdInitial.countDown()
        }
        compose.waitForIdle()
        assertEquals(clock(now - 6000), at())
        compose.onNodeWithText("No recording at this time").assertDoesNotExist()
    }

    @Test
    fun failedCoverageAnd404ShowsSingleRetryAndRecoversSameStart() {
        val failing = AtomicBoolean(true)
        vodReply = { path ->
            if (failing.get()) {
                json("{}", 404)
            } else {
                MockResponse.Builder().onResponseStart(SocketEffect.Stall).build().also { vodRequests += path }
            }
        }
        show(now - 7000) { request ->
            if (failing.get()) json("{}", 500) else coverageFor(recorded, request)
        }
        val failedMessage = "Could not check recordings on the server."
        compose.awaitText(failedMessage)
        compose.onNodeWithText("Could not load recording times").assertDoesNotExist()
        compose.onAllNodesWithText("Retry").assertCountEquals(1)

        failing.set(false)
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain { vodRequests.any { it.contains("/start/${now - 7000}/") } }
        compose.onNodeWithText(failedMessage).assertDoesNotExist()
        compose.onNodeWithText("This recording is not on the server.").assertDoesNotExist()
    }

    @Test
    fun unreachableServerInGapShowsSingleNoticeAndRecoversOnFirstRetry() {
        val unreachable = AtomicBoolean(false)
        val gapVod = vodFor(recorded)
        vodReply = { path ->
            if (unreachable.get()) {
                MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
            } else {
                gapVod(path)
            }
        }
        show(now - 6000) { request ->
            if (unreachable.get()) {
                MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
            } else {
                coverageFor(recorded, request)
            }
        }
        awaitAt(now - 6000)
        val requestsBeforeOutage = coverageRequests.size

        // Server becomes unreachable, then the user scrubs forward past the last footage into a gap.
        unreachable.set(true)
        val node = compose.onNodeWithContentDescription("Timeline").performScrollTo().fetchSemanticsNode()
        val forward = node.config[SemanticsActions.CustomActions].first { it.label == "Forward 1 hour" }
        compose.runOnIdle { forward.action() }

        compose.awaitMain(what = "coverage and player both settle during outage") {
            coverageRequests.size > requestsBeforeOutage &&
                (players.single().playerError != null || players.single().playbackState == Player.STATE_IDLE)
        }
        compose.awaitText("Can't reach Frigate")
        compose.onAllNodesWithText("Can't reach Frigate").assertCountEquals(1)
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        compose.runOnIdle {
            val buffering = rootView?.rootView?.findViewById<View>(androidx.media3.ui.R.id.exo_buffering)
            assertTrue("No buffering spinner under notice", buffering == null || buffering.visibility != View.VISIBLE)
        }
        compose.onNodeWithText("Could not connect to the server.").assertDoesNotExist()
        compose.onNodeWithText("Could not load recording times").assertDoesNotExist()
        compose.onNodeWithText("Could not check recordings on the server.").assertDoesNotExist()

        // Server returns: a single Retry resolves the gap cleanly without a second Retry.
        unreachable.set(false)
        compose.onNodeWithText("Retry").performClick()

        compose.awaitText("No recording at this time")
        compose.onNodeWithText("Go to last recording").assertExists()
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        compose.onNodeWithText("Could not check recordings on the server.").assertDoesNotExist()
        compose.onAllNodesWithText("Retry").assertCountEquals(0)

        compose.onNodeWithText("Go to last recording").performClick()
        awaitAt(now - 5300)
        compose.awaitMain { vodRequests.any { it.contains("/start/${now - 5300}/") } }
    }

    @Test
    fun unreachableServerOnTimelineOpenShowsSingleNoticeAndRecoversOnFirstRetry() {
        val unreachable = AtomicBoolean(true)
        daysReply = json("{}", 503)
        reviewReply = json("{}", 503)
        motionReply = json("{}", 503)
        vodReply = { path ->
            if (unreachable.get()) {
                json("{}", 503)
            } else {
                MockResponse.Builder().onResponseStart(SocketEffect.Stall).build().also { vodRequests += path }
            }
        }
        show(now - 7000) { request ->
            if (unreachable.get()) json("{}", 503) else coverageFor(recorded, request)
        }
        compose.awaitMain(what = "player and coverage settle while unreachable") {
            coverageRequests.isNotEmpty() &&
                (players.single().playerError != null || players.single().playbackState == Player.STATE_IDLE)
        }
        compose.awaitText("Can't reach Frigate")
        compose.onAllNodesWithText("Can't reach Frigate").assertCountEquals(1)
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        compose.onNodeWithText("Could not connect to the server.").assertDoesNotExist()
        compose.onNodeWithText("Could not load recording times").assertDoesNotExist()
        compose.onNodeWithText("Could not load recorded days").assertDoesNotExist()
        compose.onNodeWithText("Motion unavailable").assertDoesNotExist()
        compose.onNodeWithText("Could not load events").assertDoesNotExist()

        val daysBefore = daysRequests.get()
        val reviewsBefore = reviewRequests.get()
        val motionBefore = motionRequests.get()

        // Server returns: one Retry reloads video, coverage, recorded days, motion, and events.
        daysReply = json("""[{"day":"$day"},{"day":"$olderDay"}]""")
        reviewReply = json("[]")
        motionReply = json("[]")
        unreachable.set(false)
        compose.onNodeWithText("Retry").performClick()

        compose.awaitMain {
            vodRequests.any { it.contains("/start/${now - 7000}/") } &&
                daysRequests.get() > daysBefore &&
                reviewRequests.get() > reviewsBefore &&
                motionRequests.get() > motionBefore
        }
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        compose.onAllNodesWithText("Retry").assertCountEquals(0)
        // Enabled Previous day confirms recorded days reloaded and populated the picker.
        previousDayButton()
    }

    @Test
    fun unreachableLookupWhilePlayerBufferingShowsSingleNoticeBeforePlayerError() {
        val unreachable = AtomicBoolean(true)
        daysReply = json("{}", 503)
        reviewReply = json("{}", 503)
        motionReply = json("{}", 503)
        // VOD stays stalled (player buffering, no playerError yet) while all API calls fail unreachable.
        show(now - 6500) { request ->
            if (unreachable.get()) json("{}", 503) else coverageFor(recorded, request)
        }
        compose.awaitText("Can't reach Frigate")
        compose.awaitMain(what = "all timeline API requests settle while player still buffers") {
            coverageRequests.isNotEmpty() && daysRequests.get() > 0 && reviewRequests.get() > 0 && motionRequests.get() > 0
        }
        assertNull("Notice appears before ExoPlayer gives up", compose.runOnIdle { players.single().playerError })
        compose.runOnIdle {
            assertEquals("Player stopped while notice shows", Player.STATE_IDLE, players.single().playbackState)
            val buffering = rootView?.rootView?.findViewById<View>(androidx.media3.ui.R.id.exo_buffering)
            assertTrue("No buffering spinner under notice", buffering == null || buffering.visibility != View.VISIBLE)
        }
        compose.onAllNodesWithText("Can't reach Frigate").assertCountEquals(1)
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        compose.onNodeWithText("Could not load recording times").assertDoesNotExist()
        compose.onNodeWithText("Could not load recorded days").assertDoesNotExist()
        compose.onNodeWithText("Motion unavailable").assertDoesNotExist()
        compose.onNodeWithText("Could not load events").assertDoesNotExist()

        val daysBefore = daysRequests.get()
        val reviewsBefore = reviewRequests.get()
        val motionBefore = motionRequests.get()
        val vodBefore = vodAttempts.get()

        daysReply = json("""[{"day":"$day"},{"day":"$olderDay"}]""")
        reviewReply = json("[]")
        motionReply = json("[]")
        unreachable.set(false)
        compose.onNodeWithText("Retry").performClick()

        awaitAt(now - 6000)
        compose.awaitMain {
            daysRequests.get() > daysBefore &&
                reviewRequests.get() > reviewsBefore &&
                motionRequests.get() > motionBefore &&
                vodAttempts.get() > vodBefore
        }
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        compose.onAllNodesWithText("Retry").assertCountEquals(0)
    }

    @Test
    fun badGatewayAcrossServerShowsSingleCantReachFrigateAndRecoversOnFirstRetry() {
        val down = AtomicBoolean(true)
        daysReply = json("{}", 502)
        reviewReply = json("{}", 502)
        motionReply = json("{}", 502)
        vodReply = { path ->
            if (down.get()) {
                json("{}", 502)
            } else {
                MockResponse.Builder().onResponseStart(SocketEffect.Stall).build().also { vodRequests += path }
            }
        }
        show(now - 7000) { request ->
            if (down.get()) json("{}", 502) else coverageFor(recorded, request)
        }
        compose.awaitMain(what = "502 across API and VOD settles") {
            coverageRequests.isNotEmpty() &&
                (players.single().playerError != null || players.single().playbackState == Player.STATE_IDLE)
        }
        compose.awaitText("Can't reach Frigate")
        compose.onAllNodesWithText("Can't reach Frigate").assertCountEquals(1)
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        compose.onNodeWithText("The server could not put this clip together", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Could not load recording times").assertDoesNotExist()
        compose.onNodeWithText("Could not load recorded days").assertDoesNotExist()
        compose.onNodeWithText("Motion unavailable").assertDoesNotExist()
        compose.onNodeWithText("Could not load events").assertDoesNotExist()

        daysReply = json("""[{"day":"$day"},{"day":"$olderDay"}]""")
        reviewReply = json("[]")
        motionReply = json("[]")
        down.set(false)
        compose.onNodeWithText("Retry").performClick()

        compose.awaitMain { vodRequests.any { it.contains("/start/${now - 7000}/") } }
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        compose.onAllNodesWithText("Retry").assertCountEquals(0)
        previousDayButton()
    }

    @Test
    fun badGatewayOnlyOnVodKeepsClipNotReadyMessage() {
        vodReply = { json("{}", 502) }
        show(now - 7000) { coverageFor(recorded, it) }
        awaitAt(now - 7000)

        compose.awaitText("The server could not put this clip together. It may still be saving, so try again in a moment.")
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
    }

    @Test
    fun retryWhileServerStillDownKeepsSingleNoticeWithoutLooping() {
        daysReply = json("{}", 503)
        reviewReply = json("{}", 503)
        motionReply = json("{}", 503)
        vodReply = { json("{}", 503) }
        show(now - 7000) { json("{}", 503) }

        compose.awaitMain(what = "initial outage settles") {
            coverageRequests.isNotEmpty() &&
                (players.single().playerError != null || players.single().playbackState == Player.STATE_IDLE)
        }
        compose.awaitText("Can't reach Frigate")
        compose.onAllNodesWithText("Can't reach Frigate").assertCountEquals(1)
        compose.onAllNodesWithText("Retry").assertCountEquals(1)

        val coverageBefore = coverageRequests.size
        val daysBefore = daysRequests.get()
        compose.onNodeWithText("Retry").performClick()

        compose.awaitMain(what = "retry fails once while server stays down") {
            coverageRequests.size > coverageBefore &&
                daysRequests.get() > daysBefore &&
                (players.single().playerError != null || players.single().playbackState == Player.STATE_IDLE)
        }
        compose.awaitText("Can't reach Frigate")
        compose.waitForIdle()
        compose.onAllNodesWithText("Can't reach Frigate").assertCountEquals(1)
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        compose.onNodeWithText("Could not load recording times").assertDoesNotExist()
        compose.onNodeWithText("Could not load recorded days").assertDoesNotExist()
        compose.onNodeWithText("Motion unavailable").assertDoesNotExist()
        compose.onNodeWithText("Could not load events").assertDoesNotExist()
        assertEquals("Coverage retried once, no loop", coverageBefore + 1, coverageRequests.size)
        assertEquals("Recorded days retried once, no loop", daysBefore + 1, daysRequests.get())
    }

    @Test
    fun unreachablePlayerWithKnownCoverageShowsSingleNoticeAndRecoversOnFirstRetry() {
        val vodUnreachable = AtomicBoolean(true)
        vodReply = { path ->
            if (vodUnreachable.get()) {
                MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
            } else {
                MockResponse.Builder().onResponseStart(SocketEffect.Stall).build().also { vodRequests += path }
            }
        }
        show(now - 7000) { coverageFor(recorded, it) }
        awaitAt(now - 7000)
        compose.awaitText("Can't reach Frigate")
        compose.onAllNodesWithText("Can't reach Frigate").assertCountEquals(1)
        compose.onAllNodesWithText("Retry").assertCountEquals(1)
        compose.onNodeWithText("Could not connect to the server.").assertDoesNotExist()
        compose.onNodeWithText("Could not load recording times").assertDoesNotExist()
        val coverageCallsBeforeRetry = coverageRequests.size

        vodUnreachable.set(false)
        compose.onNodeWithText("Retry").performClick()

        compose.awaitMain { vodRequests.any { it.contains("/start/${now - 7000}/") } }
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        compose.onAllNodesWithText("Retry").assertCountEquals(0)
        assertEquals(coverageCallsBeforeRetry, coverageRequests.size)
    }

    @Test
    fun rollingEmptySummaryShowsWholeScreenLast24HoursEmptyState() {
        openedAt = now
        fromCamera = true
        daysReply = json("[]")

        show(now, expectStrip = false)
        compose.awaitText("No recordings in the last 24 hours")
        compose.onNodeWithText("No recordings on this day").assertDoesNotExist()
        compose.onNodeWithContentDescription("Timeline").assertDoesNotExist()
    }
}
