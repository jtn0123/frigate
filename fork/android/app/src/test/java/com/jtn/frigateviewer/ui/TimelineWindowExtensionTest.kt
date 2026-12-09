package com.jtn.frigateviewer.ui

import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.jtn.frigateviewer.data.MotionBucket
import com.jtn.frigateviewer.data.ReviewItem
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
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

/**
 * Tests for Timeline live-window extension when newer recordings exist, stopping cleanly at the
 * live edge, and distinct Cameras header actions.
 */
@RunWith(RobolectricTestRunner::class)
class TimelineWindowExtensionTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val zone = ZoneId.systemDefault()
    private val date = LocalDate.of(2024, 3, 8)
    private val openedAt = date.atTime(8, 38, 9).atZone(zone).toEpochSecond()
    private val initialEnd = openedAt - LIVE_EDGE_SECONDS // 8:37:39
    private val windowStart = initialEnd - 30 // 30 s initial slice ending at 8:37:39
    private val segment = checkNotNull(javaClass.getResource("/timeline/segment.ts")).readBytes()

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun timelineDayAvailableEndExtendsRollingAndTodayButNotPastDays() {
        val la = ZoneId.of("America/Los_Angeles")
        val day = LocalDate.of(2026, 12, 1)
        val open = day.atTime(8, 38).atZone(la).toEpochSecond()
        val later = open + 600
        val nextMidnight = day.plusDays(1).atStartOfDay(la).toEpochSecond()

        val rolling = TimelineDay.rolling(open, la)
        assertEquals(later - LIVE_EDGE_SECONDS, rolling.availableEnd(later, la, rolling = true))
        // Never shrinks if the clock steps backward.
        assertEquals(rolling.end, rolling.availableEnd(open - 120, la, rolling = true))

        val today = TimelineDay.containing(open - 300, open, la)
        assertEquals(later - LIVE_EDGE_SECONDS, today.availableEnd(later, la, rolling = false))
        assertEquals(nextMidnight, today.availableEnd(nextMidnight + 3600, la, rolling = false))

        val yesterday = TimelineDay.containing(day.minusDays(1).atTime(12, 0).atZone(la).toEpochSecond(), open, la)
        assertEquals(yesterday.end, yesterday.availableEnd(later, la, rolling = false))
    }

    @Test
    fun nextWindowSearchEndEnforcesMinimumFloorAndMergesTailData() {
        assertNull("Below minimum floor does not extend", nextWindowSearchEnd(1000, 1000, 1000 + MIN_EXTENSION_SECONDS - 1))
        assertEquals(
            1000 + MIN_EXTENSION_SECONDS,
            nextWindowSearchEnd(1000, 1000, 1000 + MIN_EXTENSION_SECONDS),
        )
        assertNull(
            "Below minimum floor past checkedNoFootageEnd does not re-check",
            nextWindowSearchEnd(1000, 1000, 1100 + MIN_EXTENSION_SECONDS - 1, checkedNoFootageEnd = 1100),
        )
        assertEquals(
            "Internal 2h window boundary advances normally",
            2000L,
            nextWindowSearchEnd(1000, 2000, 2000),
        )
        assertNull(
            "Confirmed empty remainder of day stops",
            nextWindowSearchEnd(1000, 2000, 2000, checkedNoFootageEnd = 2000),
        )

        val motion = mergeMotionBuckets(
            listOf(MotionBucket(100.0, 1.0), MotionBucket(200.0, 2.0)),
            listOf(MotionBucket(200.0, 5.0), MotionBucket(300.0, 3.0)),
        )
        assertEquals(listOf(MotionBucket(100.0, 1.0), MotionBucket(200.0, 5.0), MotionBucket(300.0, 3.0)), motion)

        val oldItem = ReviewItem("r1", "c", 100.0, null, severity = "alert", thumbPath = "")
        val updatedItem = oldItem.copy(endTime = 120.0)
        val newItem = ReviewItem("r2", "c", 250.0, 260.0, severity = "alert", thumbPath = "")
        assertEquals(listOf(updatedItem, newItem), mergeTimelineEvents(listOf(oldItem), listOf(newItem, updatedItem)))
    }

    private fun setupLiveTimeline(
        clockSeconds: AtomicLong,
        recordedUntil: AtomicLong,
        players: MutableList<ExoPlayer>,
        playlistWindows: CopyOnWriteArrayList<FrameWindow>,
        coverageAfters: CopyOnWriteArrayList<Long>,
        eventAfters: CopyOnWriteArrayList<Long> = CopyOnWriteArrayList(),
        motionAfters: CopyOnWriteArrayList<Long> = CopyOnWriteArrayList(),
        tsPaths: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
        onRootView: (View) -> Unit = {},
        tailEventsReply: (RecordedRequest) -> MockResponse? = { null },
    ): AppViewModel {
        val vm = compose.showApp(
            server.server,
            temp.root,
            scope,
            content = { model ->
                onRootView(LocalView.current)
                CompositionLocalProvider(
                    LocalPlayerFactory provides { it.build().also(players::add) },
                    LocalClock provides { clockSeconds.get() * 1000 },
                ) {
                    Phone(false) { App(model) }
                }
            },
        ) { request ->
            if (request.url.encodedPath.endsWith(".ts")) tsPaths += request.url.encodedPath
            liveTimelineRoute(request, recordedUntil, playlistWindows, coverageAfters, eventAfters, motionAfters, tailEventsReply)
        }
        compose.runOnIdle { vm.nav.push(Overlay.Timeline("driveway", windowStart, rolling = true)) }
        compose.awaitMain(what = "initial rolling window loaded") {
            players.size == 1 &&
                playlistWindows.any { it.start == windowStart && it.end == initialEnd } &&
                players.single().duration == 30_000L
        }
        return vm
    }

    private fun liveTimelineRoute(
        request: RecordedRequest,
        recordedUntil: AtomicLong,
        playlistWindows: CopyOnWriteArrayList<FrameWindow>,
        coverageAfters: CopyOnWriteArrayList<Long>,
        eventAfters: CopyOnWriteArrayList<Long>,
        motionAfters: CopyOnWriteArrayList<Long>,
        tailEventsReply: (RecordedRequest) -> MockResponse?,
    ): MockResponse? {
        val path = request.url.encodedPath
        return when {
            path == "/api/fork/app/config" -> json("""{"cameras":{"driveway":{"friendly_name":"Driveway"}}}""")
            path == "/api/driveway/recordings/summary" -> json("""[{"day":"$date"}]""")
            path == "/api/driveway/recordings/coverage" -> coverageResponse(request, recordedUntil.get(), coverageAfters)
            path == "/api/review" -> reviewRoute(request, eventAfters, tailEventsReply)
            path == "/api/review/activity/motion" -> {
                motionAfters += request.url.queryParameter("after")!!.toLong()
                json("""[{"start_time":$windowStart.0,"motion":20,"camera":"driveway"}]""")
            }
            path.endsWith(".m3u8") -> playlistRoute(request, recordedUntil.get(), playlistWindows)
            path.endsWith(".ts") -> MockResponse.Builder().body(Buffer().write(segment)).build()
            else -> null
        }
    }

    private fun reviewRoute(
        request: RecordedRequest,
        eventAfters: CopyOnWriteArrayList<Long>,
        tailEventsReply: (RecordedRequest) -> MockResponse?,
    ): MockResponse {
        if (request.url.queryParameter("cameras") == null) return json("[]")
        val after = request.url.queryParameter("after")!!.toLong()
        eventAfters += after
        if (after >= initialEnd) return tailEventsReply(request) ?: json("[]")
        val alertStart = windowStart - 120
        return json(
            """[{"id":"e1","camera":"driveway","start_time":$alertStart.0,"end_time":${alertStart + 15}.0,
                "severity":"alert","thumb_path":"/t.webp","data":{"objects":["person"],"zones":[],"audio":[]}}]""",
        )
    }

    private fun playlistRoute(
        request: RecordedRequest,
        recordedUntil: Long,
        playlistWindows: CopyOnWriteArrayList<FrameWindow>,
    ): MockResponse {
        val window = checkNotNull(FrameWindow.fromPlaylist(request.url.toString()))
        val files = (window.start until minOf(window.end, recordedUntil) step 10).toList()
        if (files.isEmpty()) return json("{}", 404)
        playlistWindows += window
        val clips = files.joinToString("\n#EXT-X-DISCONTINUITY\n") { "#EXTINF:10,\n$it.ts" }
        return MockResponse.Builder().body("#EXTM3U\n#EXT-X-TARGETDURATION:10\n$clips\n#EXT-X-ENDLIST\n").build()
    }

    private fun coverageResponse(
        request: RecordedRequest,
        recordedUntil: Long,
        coverageAfters: CopyOnWriteArrayList<Long>,
    ): MockResponse {
        val after = request.url.queryParameter("after")!!.toLong()
        val before = request.url.queryParameter("before")!!.toLong()
        coverageAfters += after
        val files = (after until minOf(before, recordedUntil) step 10).toList()
        val spans = files.joinToString { """{"start_time":$it,"end_time":${it + 10},"duration":10000}""" }
        return json("""{"codecs_compatible":true,"spans":[],"timelines":{"auto":[$spans],"main":[$spans],"sub":[]}}""")
    }

    @Test
    fun timelineExtendsLoadedWindowAndKeepsPlayingWhenNewerFootageExists() {
        val clockSeconds = AtomicLong(openedAt)
        val extendedEnd = initialEnd + MIN_EXTENSION_SECONDS
        val recordedUntil = AtomicLong(extendedEnd)
        val players = mutableListOf<ExoPlayer>()
        val playlistWindows = CopyOnWriteArrayList<FrameWindow>()
        val coverageAfters = CopyOnWriteArrayList<Long>()
        val eventAfters = CopyOnWriteArrayList<Long>()
        val motionAfters = CopyOnWriteArrayList<Long>()

        setupLiveTimeline(clockSeconds, recordedUntil, players, playlistWindows, coverageAfters, eventAfters, motionAfters)
        val player = players.single()

        // While playback ran, MIN_EXTENSION_SECONDS of real time passed so newer recordings exist up to extendedEnd.
        clockSeconds.set(extendedEnd + LIVE_EDGE_SECONDS)
        compose.runOnIdle { player.seekTo(player.duration - 100) }

        // Playback reaches initialEnd, queries coverage for [initialEnd, extendedEnd), and seamlessly continues on the same player.
        compose.awaitMain(what = "Timeline extends window into newer footage") {
            playlistWindows.any { it.start == initialEnd && it.end == extendedEnd } &&
                player.duration == MIN_EXTENSION_SECONDS * 1000L &&
                player.playWhenReady
        }
        assertEquals("Reuses the same player with no reload", 1, players.size)
        assertTrue("Requested coverage starting at the old window end", initialEnd in coverageAfters)
        val state = compose.onNodeWithContentDescription("Timeline").fetchSemanticsNode()
            .config[SemanticsProperties.StateDescription]
        val validExtendedClocks = (initialEnd..extendedEnd).map { formatClock(it.toDouble()) }
        assertTrue(
            "Playhead must be at or past initialEnd without jumping back (was $state)",
            validExtendedClocks.any { it in state },
        )
        // Tail events and motion fetch only the newly added range [initialEnd, extendedEnd), not the whole day.
        compose.awaitMain { initialEnd in eventAfters && initialEnd in motionAfters }
        assertEquals("Full-day events loaded only once", 1, eventAfters.count { it < initialEnd })
        assertEquals("Full-day motion loaded only once", 1, motionAfters.count { it < initialEnd })
        compose.onNodeWithText("Earlier event").assertExists()
    }

    @Test
    fun timelinePrefetchesAndCrossesWindowEndWithoutEndedOrBufferingHold() {
        val clockSeconds = AtomicLong(openedAt)
        val extendedEnd = initialEnd + MIN_EXTENSION_SECONDS
        val recordedUntil = AtomicLong(extendedEnd)
        val players = mutableListOf<ExoPlayer>()
        val playlistWindows = CopyOnWriteArrayList<FrameWindow>()
        val coverageAfters = CopyOnWriteArrayList<Long>()
        val eventAfters = CopyOnWriteArrayList<Long>()
        val motionAfters = CopyOnWriteArrayList<Long>()
        val tsPaths = CopyOnWriteArrayList<String>()
        var rootView: View? = null

        setupLiveTimeline(
            clockSeconds, recordedUntil, players, playlistWindows, coverageAfters,
            eventAfters, motionAfters, tsPaths = tsPaths, onRootView = { rootView = it },
        )
        val player = players.single()
        val playerView = checkNotNull(findPlayerView(checkNotNull(rootView)))
        val statesDuringCrossing = CopyOnWriteArrayList<Pair<Int, Long>>()
        var controlsPoppedUp = false
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                statesDuringCrossing += playbackState to (System.nanoTime() / 1_000_000L)
                if (playerView.isControllerFullyVisible) controlsPoppedUp = true
            }
        }
        compose.runOnIdle {
            playerView.hideController()
            player.addListener(listener)
            clockSeconds.set(extendedEnd + LIVE_EDGE_SECONDS)
            player.seekTo(player.duration - 3_000L)
        }
        compose.awaitMain(what = "prefetch appends and pre-buffers next window before first window ends") {
            playlistWindows.any { it.start == initialEnd && it.end == extendedEnd } &&
                tsPaths.any { it.endsWith("/$initialEnd.ts") } &&
                player.mediaItemCount >= 2 &&
                player.currentMediaItemIndex == 0 &&
                player.playbackState == Player.STATE_READY
        }
        assertTrue("Coverage queried starting at old window end", initialEnd in coverageAfters)
        compose.runOnIdle {
            playerView.hideController()
            controlsPoppedUp = false
            statesDuringCrossing.clear()
        }
        compose.awaitMain(timeoutMs = 10_000L, what = "seamless transition across old window end") {
            player.currentMediaItem?.localConfiguration?.uri?.path ==
                "/vod/driveway/start/$initialEnd/end/$extendedEnd/index.m3u8" &&
                player.duration == MIN_EXTENSION_SECONDS * 1000L &&
                player.playbackState == Player.STATE_READY &&
                player.playWhenReady
        }
        compose.runOnIdle { player.removeListener(listener) }
        assertSeamlessExtension(players, playlistWindows, extendedEnd, statesDuringCrossing, controlsPoppedUp, playerView)
        assertTimelineClockIn(initialEnd..extendedEnd)
        compose.awaitMain { initialEnd in eventAfters && initialEnd in motionAfters }
        assertEquals("Full-day events loaded only once", 1, eventAfters.count { it < initialEnd })
        assertEquals("Full-day motion loaded only once", 1, motionAfters.count { it < initialEnd })
    }

    private fun assertTimelineClockIn(range: LongRange) {
        val state = compose.onNodeWithContentDescription("Timeline").fetchSemanticsNode()
            .config[SemanticsProperties.StateDescription]
        val validClocks = range.map { formatClock(it.toDouble()) }
        assertTrue("Playhead clock must be in $range (was $state)", validClocks.any { it in state })
    }

    private fun assertSeamlessExtension(
        players: List<ExoPlayer>,
        playlistWindows: List<FrameWindow>,
        extendedEnd: Long,
        statesDuringCrossing: List<Pair<Int, Long>>,
        controlsPoppedUp: Boolean,
        playerView: PlayerView,
    ) {
        val states = statesDuringCrossing.map { it.first }
        assertEquals("Reuses the same player", 1, players.size)
        assertEquals(1, playlistWindows.count { it.start == initialEnd && it.end == extendedEnd })
        assertFalse("Crossing old window end must never hit STATE_ENDED: $states", Player.STATE_ENDED in states)
        assertFalse("Crossing old window end must never hit STATE_IDLE: $states", Player.STATE_IDLE in states)
        assertTrue("No buffering hold across prefetched window end", maxBufferingDurationMs(statesDuringCrossing) < 500L)
        assertFalse("Player controls must not pop up across the boundary", controlsPoppedUp || playerView.isControllerFullyVisible)
        compose.runOnIdle {
            val player = players.single()
            assertEquals("Prior window dropped immediately at transition", 1, player.mediaItemCount)
            assertEquals("Active window is index 0 after drop", 0, player.currentMediaItemIndex)
            val viewPlayer = checkNotNull(playerView.player)
            assertFalse("Previous command unavailable after crossing", viewPlayer.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS))
            assertFalse("Previous absent from availableCommands", viewPlayer.availableCommands.contains(Player.COMMAND_SEEK_TO_PREVIOUS))
            assertFalse("Next command unavailable on Timeline", viewPlayer.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT))
        }
    }

    @Test
    fun timelinePrefetchAtLiveEdgeChecksOnceAndDoesNotLoop() {
        val clockSeconds = AtomicLong(openedAt)
        val recordedUntil = AtomicLong(initialEnd)
        val players = mutableListOf<ExoPlayer>()
        val playlistWindows = CopyOnWriteArrayList<FrameWindow>()
        val coverageAfters = CopyOnWriteArrayList<Long>()

        setupLiveTimeline(clockSeconds, recordedUntil, players, playlistWindows, coverageAfters)
        val player = players.single()
        val coverageCallsAtStart = coverageAfters.size

        // Clock moves past MIN_EXTENSION_SECONDS while playing inside the prefetch zone, but nothing newer exists.
        clockSeconds.set(openedAt + MIN_EXTENSION_SECONDS + 30)
        compose.runOnIdle { player.seekTo(player.duration - 5_000L) }
        compose.awaitMain(what = "prefetch checks coverage once before end") {
            coverageAfters.size == coverageCallsAtStart + 1 && initialEnd in coverageAfters
        }

        // Continuing to play and reaching the live edge must not issue any second coverage query.
        compose.runOnIdle { player.seekTo(player.duration - 100L) }
        compose.awaitMain(what = "clean STATE_ENDED at true live edge") {
            player.playbackState == Player.STATE_ENDED
        }
        for (extraSeconds in listOf(30L, 45L, 55L)) {
            clockSeconds.set(openedAt + MIN_EXTENSION_SECONDS + 30 + extraSeconds)
            compose.mainClock.advanceTimeBy(1_000)
            compose.waitForIdle()
        }
        assertEquals("Exactly one coverage check with no loop", coverageCallsAtStart + 1, coverageAfters.size)
        assertEquals("Stays on the initial playlist at live edge", 1, playlistWindows.size)
        assertEquals(Player.STATE_ENDED, compose.runOnIdle { player.playbackState })
    }

    @Test
    fun timelineHistoricalDayDoesNotPrefetchOrExtend() {
        val pastDay = date.minusDays(2)
        val pastEnd = pastDay.plusDays(1).atStartOfDay(zone).toEpochSecond()
        val pastStart = pastEnd - 30
        val clockSeconds = AtomicLong(openedAt)
        val recordedUntil = AtomicLong(openedAt)
        val players = mutableListOf<ExoPlayer>()
        val playlistWindows = CopyOnWriteArrayList<FrameWindow>()
        val coverageAfters = CopyOnWriteArrayList<Long>()

        val vm = compose.showApp(
            server.server,
            temp.root,
            scope,
            content = { model ->
                CompositionLocalProvider(
                    LocalPlayerFactory provides { it.build().also(players::add) },
                    LocalClock provides { clockSeconds.get() * 1000 },
                ) {
                    Phone(false) { App(model) }
                }
            },
        ) { request ->
            val path = request.url.encodedPath
            when {
                path == "/api/driveway/recordings/summary" -> json("""[{"day":"$pastDay"},{"day":"$date"}]""")
                else -> liveTimelineRoute(
                    request,
                    recordedUntil,
                    playlistWindows,
                    coverageAfters,
                    CopyOnWriteArrayList(),
                    CopyOnWriteArrayList(),
                ) { null }
            }
        }
        compose.runOnIdle { vm.nav.push(Overlay.Timeline("driveway", pastStart, rolling = false)) }
        compose.awaitMain(what = "historical day window loaded") {
            players.size == 1 &&
                playlistWindows.any { it.start == pastStart && it.end == pastEnd } &&
                players.single().duration == 30_000L
        }
        val player = players.single()
        val coverageCallsAtStart = coverageAfters.size

        // Advance clock well past MIN_EXTENSION_SECONDS and play past the end of the past day.
        clockSeconds.addAndGet(MIN_EXTENSION_SECONDS + 120)
        compose.runOnIdle { player.seekTo(player.duration - 200L) }
        compose.awaitMain(what = "historical day ends cleanly at midnight") {
            player.playbackState == Player.STATE_ENDED
        }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        assertEquals("Historical day must never query coverage to extend", coverageCallsAtStart, coverageAfters.size)
        assertEquals("Historical day must never append another window", 1, playlistWindows.size)
    }

    @Test
    fun timelineStopsAtLiveEdgeWhenClockMovesOnWithNoNewerFootage() {
        val clockSeconds = AtomicLong(openedAt)
        val recordedUntil = AtomicLong(initialEnd)
        val players = mutableListOf<ExoPlayer>()
        val playlistWindows = CopyOnWriteArrayList<FrameWindow>()
        val coverageAfters = CopyOnWriteArrayList<Long>()

        setupLiveTimeline(clockSeconds, recordedUntil, players, playlistWindows, coverageAfters)
        val player = players.single()
        val coverageCallsBeforeEnd = coverageAfters.size

        // Clock moves past the minimum extension floor, but the server has nothing newer after initialEnd.
        clockSeconds.set(openedAt + MIN_EXTENSION_SECONDS + 30)
        compose.runOnIdle { player.seekTo(player.duration - 100) }
        compose.awaitMain(what = "one coverage check confirms nothing newer at live edge") {
            coverageAfters.size == coverageCallsBeforeEnd + 1 &&
                initialEnd in coverageAfters &&
                player.playbackState == Player.STATE_ENDED
        }

        // Advancing both LocalClock and the Compose clock while stopped must produce zero further queries.
        for (extraSeconds in listOf(30L, 90L, 180L)) {
            clockSeconds.addAndGet(extraSeconds)
            compose.mainClock.advanceTimeBy(2_000)
            compose.waitForIdle()
        }
        assertEquals("Stays on the initial playlist at the live edge", 1, playlistWindows.size)
        assertEquals("Exactly one coverage check and no polling loop", coverageCallsBeforeEnd + 1, coverageAfters.size)
        assertEquals(Player.STATE_ENDED, compose.runOnIdle { player.playbackState })
    }

    @Test
    fun timelineDoesNotLoopTinyExtensionsNearLiveEdge() {
        val clockSeconds = AtomicLong(openedAt)
        val recordedUntil = AtomicLong(initialEnd + 120)
        val players = mutableListOf<ExoPlayer>()
        val playlistWindows = CopyOnWriteArrayList<FrameWindow>()
        val coverageAfters = CopyOnWriteArrayList<Long>()

        setupLiveTimeline(clockSeconds, recordedUntil, players, playlistWindows, coverageAfters)
        val player = players.single()
        val coverageCallsAtStart = coverageAfters.size

        // Only 30 s elapsed (< MIN_EXTENSION_SECONDS): must stop cleanly instead of looping tiny windows.
        clockSeconds.set(openedAt + 30)
        compose.runOnIdle { player.seekTo(player.duration - 100) }
        compose.awaitMain(what = "player reaches STATE_ENDED without extending tiny window") {
            player.playbackState == Player.STATE_ENDED
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        assertEquals("Does not load a tiny extension playlist", 1, playlistWindows.size)
        assertEquals("No coverage query below minimum extension size", coverageCallsAtStart, coverageAfters.size)
        assertEquals(Player.STATE_ENDED, compose.runOnIdle { player.playbackState })
    }

    @Test
    fun failedTailEventsReloadKeepsExistingMarksAndRetries() {
        val clockSeconds = AtomicLong(openedAt)
        val extendedEnd = initialEnd + MIN_EXTENSION_SECONDS
        val recordedUntil = AtomicLong(extendedEnd)
        val failTailEvents = AtomicBoolean(true)
        val players = mutableListOf<ExoPlayer>()
        val playlistWindows = CopyOnWriteArrayList<FrameWindow>()
        val coverageAfters = CopyOnWriteArrayList<Long>()
        val laterEventStart = initialEnd + 25
        val laterEventJson =
            """[{"id":"e2","camera":"driveway","start_time":$laterEventStart.0,"end_time":${laterEventStart + 10}.0,
                "severity":"alert","thumb_path":"/t2.webp","data":{"objects":["person"],"zones":[],"audio":[]}}]"""

        setupLiveTimeline(clockSeconds, recordedUntil, players, playlistWindows, coverageAfters) {
            if (failTailEvents.get()) json("{}", 500) else json(laterEventJson)
        }
        val player = players.single()
        clockSeconds.set(extendedEnd + LIVE_EDGE_SECONDS)
        compose.runOnIdle { player.seekTo(player.duration - 100) }

        compose.awaitMain(what = "extension loads and failed tail events exposes retry") {
            playlistWindows.any { it.start == initialEnd && it.end == extendedEnd } &&
                compose.onAllNodes(hasText("Could not load events")).fetchSemanticsNodes().isNotEmpty()
        }
        // Existing earlier mark is preserved while the failed tail offers Retry.
        compose.onNodeWithText("Earlier event").assertIsEnabled()

        failTailEvents.set(false)
        compose.onNode(hasText("Retry") and hasAnySibling(hasText("Could not load events"))).performScrollTo().performClick()
        compose.awaitMain(what = "retried tail events merge and enable Later event") {
            compose.onAllNodes(hasText("Could not load events")).fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithText("Later event").performScrollTo().assertIsEnabled()
        compose.onNodeWithText("Earlier event").assertIsEnabled()
    }

    @Test
    fun camerasHeaderIconsHaveDistinctLiveAndLayoutActionsAnd48dpTargets() {
        val vm = compose.showApp(server.server, temp.root, scope) { request ->
            when (request.url.encodedPath) {
                "/api/fork/app/config" -> json(
                    """{"cameras":{"driveway":{"friendly_name":"Driveway"},"garden":{"friendly_name":"Garden"}},"go2rtc":{"streams":{}}}""",
                )
                "/api/review" -> json("[]")
                else -> null
            }
        }
        compose.awaitMain { compose.onAllNodes(hasContentDescription("Watch several live")).fetchSemanticsNodes().isNotEmpty() }

        val watchLive = compose.onNodeWithContentDescription("Watch several live")
        watchLive.assertTouchTargetIsAtLeast(48.dp)

        val twoColumns = compose.onNodeWithContentDescription("Show two columns")
        twoColumns.assertTouchTargetIsAtLeast(48.dp)

        // Layout button toggles columns without affecting live-grid navigation.
        twoColumns.performClick()
        compose.awaitMain { compose.onAllNodes(hasContentDescription("Show one column")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Show one column").assertTouchTargetIsAtLeast(48.dp)

        // Watch several live still opens LiveGrid.
        watchLive.performClick()
        compose.awaitMain { vm.nav.overlays.lastOrNull() is Overlay.LiveGrid }
    }

    @Test
    fun tappingPlayAtEndedLiveEdgeRearmsEndedAndContinuesIntoNewFootage() {
        val clockSeconds = AtomicLong(openedAt)
        val recordedUntil = AtomicLong(initialEnd)
        val players = mutableListOf<ExoPlayer>()
        val playlistWindows = CopyOnWriteArrayList<FrameWindow>()
        val coverageAfters = CopyOnWriteArrayList<Long>()
        var rootView: View? = null

        setupLiveTimeline(
            clockSeconds,
            recordedUntil,
            players,
            playlistWindows,
            coverageAfters,
            onRootView = { rootView = it },
        )
        val player = players.single()
        val viewPlayer = checkNotNull(checkNotNull(findPlayerView(checkNotNull(rootView))).player)

        // Reach the live edge while no newer footage exists yet: onEnded fires once and sets stopAtEnd = true.
        compose.runOnIdle { player.seekTo(player.duration - 100L) }
        compose.awaitMain(what = "window reaches STATE_ENDED at live edge") {
            player.playbackState == Player.STATE_ENDED && player.playWhenReady
        }
        compose.mainClock.advanceTimeBy(600)
        compose.waitForIdle()
        assertFalse("No extension requested before newer footage exists", initialEnd in coverageAfters)

        // Newer footage becomes available so continueAtEnd is true, then Media3's Play button calls
        // seekToDefaultPosition() + play() on the ForwardingPlayer while playWhenReady is already true.
        val extendedEnd = initialEnd + MIN_EXTENSION_SECONDS
        recordedUntil.set(extendedEnd)
        clockSeconds.set(extendedEnd + LIVE_EDGE_SECONDS)
        compose.runOnIdle {
            viewPlayer.seekToDefaultPosition()
            viewPlayer.play()
        }
        compose.awaitMain(what = "tapping Play at ended live edge continues into newer footage") {
            initialEnd in coverageAfters &&
                playlistWindows.any { it.start == initialEnd && it.end == extendedEnd } &&
                player.duration == MIN_EXTENSION_SECONDS * 1000L
        }
    }

    private fun findPlayerView(root: View): PlayerView? = when (root) {
        is PlayerView -> root
        is ViewGroup -> (0 until root.childCount).firstNotNullOfOrNull { findPlayerView(root.getChildAt(it)) }
        else -> null
    }

    private fun maxBufferingDurationMs(transitions: List<Pair<Int, Long>>): Long {
        var startedAt: Long? = null
        var maxMs = 0L
        for ((state, atMs) in transitions) {
            if (state == Player.STATE_BUFFERING) {
                if (startedAt == null) startedAt = atMs
            } else if (startedAt != null) {
                maxMs = maxOf(maxMs, atMs - startedAt)
                startedAt = null
            }
        }
        return maxMs
    }

    private fun SemanticsNodeInteraction.assertTouchTargetIsAtLeast(size: Dp): SemanticsNodeInteraction {
        val bounds = fetchSemanticsNode().touchBoundsInRoot
        val least = with(compose.density) { size.toPx() }
        assertTrue("Touch target $bounds", bounds.width >= least && bounds.height >= least)
        return this
    }
}
