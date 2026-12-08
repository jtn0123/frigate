package com.jtn.frigateviewer.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import java.time.LocalDate
import java.time.ZoneId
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Tests multi-crossing clipping, scrubbing back across a clipped boundary, and outage + Retry
 * recovery on a clipped Timeline window.
 */
@RunWith(RobolectricTestRunner::class)
class TimelineClippedScrubAndOutageTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val zone = ZoneId.systemDefault()
    private val date = LocalDate.of(2024, 3, 8)
    private val openedAt = date.atTime(8, 38, 9).atZone(zone).toEpochSecond()
    private val initialEnd = openedAt - LIVE_EDGE_SECONDS
    private val windowStart = initialEnd - 30
    private val secondEnd = initialEnd + MIN_EXTENSION_SECONDS
    private val thirdEnd = secondEnd + MIN_EXTENSION_SECONDS
    private val earlierAlertStart = windowStart - 120
    private val segment = checkNotNull(javaClass.getResource("/timeline/segment.ts")).readBytes()

    @After
    fun tearDown() = scope.cancel()

    private fun setupTimeline(
        clockSeconds: AtomicLong,
        players: MutableList<ExoPlayer>,
        configDown: AtomicBoolean = AtomicBoolean(false),
        wrapPlayer: (ExoPlayer) -> ExoPlayer = { it },
    ): AppViewModel {
        val vm = compose.showApp(
            server.server,
            temp.root,
            scope,
            content = { model ->
                CompositionLocalProvider(
                    LocalPlayerFactory provides { wrapPlayer(it.build().also(players::add)) },
                    LocalClock provides { clockSeconds.get() * 1000 },
                ) {
                    Phone(false) { App(model) }
                }
            },
        ) { request ->
            val path = request.url.encodedPath
            when {
                path == "/api/fork/app/config" -> if (configDown.get()) {
                    json("{}", 503)
                } else {
                    json("""{"cameras":{"driveway":{"friendly_name":"Driveway"}}}""")
                }
                path == "/api/driveway/recordings/summary" -> json("""[{"day":"$date"}]""")
                path == "/api/driveway/recordings/coverage" -> coverageResponse(request)
                path == "/api/review" -> reviewResponse(request)
                path == "/api/review/activity/motion" -> json("""[{"start_time":$windowStart.0,"motion":20,"camera":"driveway"}]""")
                path.endsWith(".m3u8") -> playlistResponse(request)
                path.endsWith(".ts") -> MockResponse.Builder().body(Buffer().write(segment)).build()
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.push(Overlay.Timeline("driveway", windowStart, rolling = true)) }
        compose.awaitMain(what = "initial window loaded") {
            players.size == 1 && players.single().duration == 30_000L
        }
        return vm
    }

    private fun reviewResponse(request: RecordedRequest): MockResponse {
        if (request.url.queryParameter("cameras") == null) return json("[]")
        val after = request.url.queryParameter("after")!!.toLong()
        if (after >= initialEnd) return json("[]")
        return json(
            """[{"id":"e1","camera":"driveway","start_time":$earlierAlertStart.0,"end_time":${earlierAlertStart + 15}.0,
                "severity":"alert","thumb_path":"/t.webp","data":{"objects":["person"],"zones":[],"audio":[]}}]""",
        )
    }

    private fun coverageResponse(request: RecordedRequest): MockResponse {
        val after = request.url.queryParameter("after")!!.toLong()
        val before = request.url.queryParameter("before")!!.toLong()
        val spans = when {
            after >= secondEnd -> leadInSpans(secondEnd, SECOND_LEAD_IN_MS)
            after >= initialEnd -> leadInSpans(initialEnd, FIRST_LEAD_IN_MS)
            else -> {
                val files = (after until minOf(before, initialEnd) step 10).toList()
                files.joinToString { """{"start_time":$it,"end_time":${it + 10},"duration":10000}""" }
            }
        }
        return json("""{"codecs_compatible":true,"spans":[],"timelines":{"auto":[$spans],"main":[$spans],"sub":[]}}""")
    }

    private fun leadInSpans(start: Long, leadInMs: Long): String {
        val firstWallSpan = (10_000L - leadInMs) / 1000.0
        val first = """{"start_time":$start,"end_time":${start + firstWallSpan},"duration":10000}"""
        val rest = (0 until 5).map { i ->
            val s = start + firstWallSpan + i * 10.0
            """{"start_time":$s,"end_time":${s + 10.0},"duration":10000}"""
        }
        return (listOf(first) + rest).joinToString()
    }

    private fun playlistResponse(request: RecordedRequest): MockResponse {
        val window = checkNotNull(FrameWindow.fromPlaylist(request.url.toString()))
        val count = if (window.start >= initialEnd) 6 else ((window.end - window.start) / 10).toInt()
        if (count <= 0) return json("{}", 404)
        val clips = (0 until count).joinToString("\n#EXT-X-DISCONTINUITY\n") { i ->
            "#EXTINF:10,\n${window.start + i * 10}.ts"
        }
        return MockResponse.Builder().body("#EXTM3U\n#EXT-X-TARGETDURATION:10\n$clips\n#EXT-X-ENDLIST\n").build()
    }

    private fun currentClockSeconds(): Long {
        val state = compose.onNodeWithContentDescription("Timeline").fetchSemanticsNode()
            .config[SemanticsProperties.StateDescription]
        return ((earlierAlertStart - 10)..thirdEnd).first { formatClock(it.toDouble()) in state }
    }

    @Test
    fun timelineScrubBackAcrossBoundaryAfterClippedCrossingResetsClipStart() {
        val clockSeconds = AtomicLong(openedAt)
        val players = mutableListOf<ExoPlayer>()

        setupTimeline(clockSeconds, players)
        val player = players.single()

        compose.runOnIdle {
            clockSeconds.set(secondEnd + LIVE_EDGE_SECONDS)
            player.seekTo(player.duration - 2_000L)
        }
        compose.awaitMain(timeoutMs = 10_000L, what = "cross into clipped window 2") {
            player.currentMediaItem?.localConfiguration?.uri?.path ==
                "/vod/driveway/start/$initialEnd/end/$secondEnd/index.m3u8" &&
                player.playbackState == Player.STATE_READY
        }
        compose.runOnIdle {
            assertEquals(FIRST_LEAD_IN_MS, player.currentMediaItem?.clippingConfiguration?.startPositionMs)
        }

        // Scrub back across the boundary to the earlier event before initialEnd.
        compose.onNodeWithText("Earlier event").performScrollTo().performClick()
        val expectedStart = earlierAlertStart - 5
        compose.awaitMain(what = "scrubbing back across boundary resets clip start to 0") {
            player.currentMediaItem?.localConfiguration?.uri?.path ==
                "/vod/driveway/start/$expectedStart/end/$secondEnd/index.m3u8" &&
                player.currentMediaItem?.clippingConfiguration?.startPositionMs == 0L &&
                player.mediaItemCount == 1 &&
                player.playbackState == Player.STATE_READY
        }
        compose.awaitMain(what = "wall clock matches earlier scrubbed window") {
            currentClockSeconds() in expectedStart..(expectedStart + 10)
        }
    }

    @Test
    fun timelineCrossesTwoClippedWindowsInARow() {
        val clockSeconds = AtomicLong(openedAt)
        val players = mutableListOf<ExoPlayer>()

        setupTimeline(clockSeconds, players)
        val player = players.single()

        compose.runOnIdle {
            clockSeconds.set(secondEnd + LIVE_EDGE_SECONDS)
            player.seekTo(player.duration - 2_000L)
        }
        compose.awaitMain(timeoutMs = 10_000L, what = "first clipped crossing to window 2") {
            player.currentMediaItem?.localConfiguration?.uri?.path ==
                "/vod/driveway/start/$initialEnd/end/$secondEnd/index.m3u8" &&
                player.mediaItemCount == 1 &&
                player.playbackState == Player.STATE_READY
        }
        compose.runOnIdle {
            assertEquals(FIRST_LEAD_IN_MS, player.currentMediaItem?.clippingConfiguration?.startPositionMs)
            assertEquals(60_000L - FIRST_LEAD_IN_MS, player.duration)
            clockSeconds.set(thirdEnd + LIVE_EDGE_SECONDS)
            player.seekTo(player.duration - 2_000L)
        }
        compose.awaitMain(what = "window 3 appended with its own 2.3 s lead-in") {
            player.mediaItemCount == 2 && player.currentMediaItemIndex == 0
        }
        compose.runOnIdle {
            assertEquals(SECOND_LEAD_IN_MS, player.getMediaItemAt(1).clippingConfiguration.startPositionMs)
        }
        compose.awaitMain(timeoutMs = 10_000L, what = "second clipped crossing to window 3") {
            player.currentMediaItem?.localConfiguration?.uri?.path ==
                "/vod/driveway/start/$secondEnd/end/$thirdEnd/index.m3u8" &&
                player.mediaItemCount == 1 &&
                player.playbackState == Player.STATE_READY
        }
        compose.runOnIdle {
            assertEquals(SECOND_LEAD_IN_MS, player.currentMediaItem?.clippingConfiguration?.startPositionMs)
            assertEquals(60_000L - SECOND_LEAD_IN_MS, player.duration)
        }
        compose.awaitMain(what = "wall clock advances inside clipped window 3") {
            currentClockSeconds() in secondEnd..thirdEnd
        }
    }

    @Test
    fun timelineOutageAndRetryOnClippedWindowResumesAtRightWallTime() {
        val clockSeconds = AtomicLong(openedAt)
        val configDown = AtomicBoolean(false)
        val players = mutableListOf<ExoPlayer>()
        val harness = PlayerTestHarness()

        val vm = setupTimeline(clockSeconds, players, configDown = configDown, wrapPlayer = harness::wrap)
        val player = harness.real

        compose.runOnIdle {
            clockSeconds.set(secondEnd + LIVE_EDGE_SECONDS)
            player.seekTo(player.duration - 2_000L)
        }
        compose.awaitMain(timeoutMs = 10_000L, what = "cross into clipped window 2") {
            player.currentMediaItem?.localConfiguration?.uri?.path ==
                "/vod/driveway/start/$initialEnd/end/$secondEnd/index.m3u8" &&
                player.playbackState == Player.STATE_READY
        }
        compose.runOnIdle { player.seekTo(12_000L) }
        compose.awaitMain(what = "playing near initialEnd + 12 s before outage") {
            currentClockSeconds() >= initialEnd + 12
        }
        val wallBeforeOutage = currentClockSeconds()

        // Confirmed outage pauses playback on the clipped item.
        configDown.set(true)
        compose.runOnIdle { vm.refreshCamerasSilently() }
        compose.awaitMain { vm.hasUnreachableCameraLoad }
        compose.runOnIdle { harness.notifyState(Player.STATE_BUFFERING) }
        compose.awaitMain(what = "clipped player paused for outage") { player.playbackState == Player.STATE_IDLE }
        compose.awaitText("Can't reach Frigate")

        // Server recovers and user taps Retry: resumes on the clipped item at the saved wall time.
        configDown.set(false)
        compose.onNodeWithText("Retry").performClick()
        compose.awaitMain(what = "Retry resumes clipped window at right wall time") {
            player.playbackState == Player.STATE_READY && !vm.hasUnreachableCameraLoad
        }
        compose.runOnIdle {
            assertEquals(FIRST_LEAD_IN_MS, player.currentMediaItem?.clippingConfiguration?.startPositionMs)
            assertEquals(60_000L - FIRST_LEAD_IN_MS, player.duration)
        }
        val wallAfterRetry = currentClockSeconds()
        assertTrue(
            "Wall time after Retry ($wallAfterRetry) must resume near $wallBeforeOutage without jumping back by lead-in",
            wallAfterRetry in (wallBeforeOutage - 1)..(wallBeforeOutage + 4),
        )
    }

    private companion object {
        const val FIRST_LEAD_IN_MS = 4_750L
        const val SECOND_LEAD_IN_MS = 2_300L
    }
}
