package com.jtn.frigateviewer.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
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

    private fun setupLiveTimeline(
        clockSeconds: AtomicLong,
        recordedUntil: AtomicLong,
        players: MutableList<ExoPlayer>,
        playlistWindows: CopyOnWriteArrayList<FrameWindow>,
        coverageAfters: CopyOnWriteArrayList<Long>,
        eventLoads: AtomicInteger = AtomicInteger(),
    ): AppViewModel {
        val alertStart = windowStart - 120
        val reviewJson =
            """[{"id":"e1","camera":"driveway","start_time":$alertStart.0,"end_time":${alertStart + 15}.0,
                "severity":"alert","thumb_path":"/t.webp","data":{"objects":["person"],"zones":[],"audio":[]}}]"""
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
                path == "/api/fork/app/config" -> json("""{"cameras":{"driveway":{"friendly_name":"Driveway"}}}""")
                path == "/api/driveway/recordings/summary" -> json("""[{"day":"$date"}]""")
                path == "/api/driveway/recordings/coverage" -> coverageResponse(request, recordedUntil.get(), coverageAfters)
                path == "/api/review" -> {
                    if (request.url.queryParameter("cameras") != null) {
                        eventLoads.incrementAndGet()
                        json(reviewJson)
                    } else {
                        json("[]")
                    }
                }
                path == "/api/review/activity/motion" -> json("""[{"start_time":$windowStart.0,"motion":20,"camera":"driveway"}]""")
                path.endsWith(".m3u8") -> {
                    val window = checkNotNull(FrameWindow.fromPlaylist(request.url.toString()))
                    val files = (window.start until minOf(window.end, recordedUntil.get()) step 10).toList()
                    if (files.isEmpty()) return@showApp json("{}", 404)
                    playlistWindows += window
                    val clips = files.joinToString("\n#EXT-X-DISCONTINUITY\n") { "#EXTINF:10,\n$it.ts" }
                    MockResponse.Builder().body("#EXTM3U\n#EXT-X-TARGETDURATION:10\n$clips\n#EXT-X-ENDLIST\n").build()
                }
                path.endsWith(".ts") -> MockResponse.Builder().body(Buffer().write(segment)).build()
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.push(Overlay.Timeline("driveway", windowStart, rolling = true)) }
        compose.awaitMain(what = "initial rolling window loaded") {
            players.size == 1 &&
                playlistWindows.any { it.start == windowStart && it.end == initialEnd } &&
                players.single().duration == 30_000L
        }
        return vm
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
        val extendedEnd = initialEnd + 60 // 60 s of newer recordings exist after initialEnd
        val recordedUntil = AtomicLong(extendedEnd)
        val players = mutableListOf<ExoPlayer>()
        val playlistWindows = CopyOnWriteArrayList<FrameWindow>()
        val coverageAfters = CopyOnWriteArrayList<Long>()
        val eventLoads = AtomicInteger()

        setupLiveTimeline(clockSeconds, recordedUntil, players, playlistWindows, coverageAfters, eventLoads)
        val player = players.single()

        // While playback ran, 60 s of real time passed so newer recordings exist up to extendedEnd.
        clockSeconds.set(extendedEnd + LIVE_EDGE_SECONDS)
        compose.runOnIdle { player.seekTo(player.duration - 100) }

        // Playback reaches initialEnd, queries coverage for [initialEnd, extendedEnd), and seamlessly continues on the same player.
        compose.awaitMain(what = "Timeline extends window into newer footage") {
            playlistWindows.any { it.start == initialEnd && it.end == extendedEnd } &&
                player.duration == 60_000L &&
                player.playWhenReady
        }
        assertEquals("Reuses the same player with no reload", 1, players.size)
        assertTrue("Requested coverage starting at the old window end", initialEnd in coverageAfters)
        val state = compose.onNodeWithContentDescription("Timeline").fetchSemanticsNode()
            .config[SemanticsProperties.StateDescription]
        assertTrue(
            "Playhead stays at or past initialEnd without jumping back (was $state)",
            state.contains(formatClock(initialEnd.toDouble())) || !state.contains(formatClock(windowStart.toDouble())),
        )
        // Events refreshed in the background for the extended range while keeping Earlier event intact.
        compose.awaitMain { eventLoads.get() >= 2 }
        compose.onNodeWithText("Earlier event").assertExists()
    }

    @Test
    fun timelineStopsAtLiveEdgeWhenNoNewerFootageExists() {
        val clockSeconds = AtomicLong(openedAt)
        val recordedUntil = AtomicLong(initialEnd)
        val players = mutableListOf<ExoPlayer>()
        val playlistWindows = CopyOnWriteArrayList<FrameWindow>()
        val coverageAfters = CopyOnWriteArrayList<Long>()

        setupLiveTimeline(clockSeconds, recordedUntil, players, playlistWindows, coverageAfters)
        val player = players.single()
        val coverageCallsAtStart = coverageAfters.size

        // Clock is still at openedAt (at the live edge): playing to the end stays in STATE_ENDED with no extra polling.
        compose.runOnIdle { player.seekTo(player.duration - 100) }
        compose.awaitMain(what = "player reaches STATE_ENDED at the live edge") {
            player.playbackState == Player.STATE_ENDED
        }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        assertEquals("Stays on the initial playlist at the live edge", 1, playlistWindows.size)
        assertEquals("No extra coverage calls when already at the live edge", coverageCallsAtStart, coverageAfters.size)
        assertEquals(Player.STATE_ENDED, compose.runOnIdle { player.playbackState })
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

    private fun SemanticsNodeInteraction.assertTouchTargetIsAtLeast(size: Dp): SemanticsNodeInteraction {
        val bounds = fetchSemanticsNode().touchBoundsInRoot
        val least = with(compose.density) { size.toPx() }
        assertTrue("Touch target $bounds", bounds.width >= least && bounds.height >= least)
        return this
    }
}
