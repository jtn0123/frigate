package com.jtn.frigateviewer.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.MediaFiles
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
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

/**
 * Tests that Timeline window crossings clip keyframe lead-in on the appended window so playback
 * advances monotonically without replaying footage, while keeping scrubbing, Save clip, paused-frame
 * lookup, and state restoration aligned with wall time.
 */
@RunWith(RobolectricTestRunner::class)
class TimelineCrossingLeadInTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val zone = ZoneId.systemDefault()
    private val date = LocalDate.of(2024, 3, 8)
    private val openedAt = date.atTime(8, 38, 9).atZone(zone).toEpochSecond()
    private val initialEnd = openedAt - LIVE_EDGE_SECONDS // 8:37:39
    private val windowStart = initialEnd - 30 // 30 s initial slice ending at 8:37:39
    private val extendedEnd = initialEnd + MIN_EXTENSION_SECONDS // 8:38:39
    private val segment = checkNotNull(javaClass.getResource("/timeline/segment.ts")).readBytes()

    @After
    fun tearDown() = scope.cancel()

    private val fakeMedia = object : MediaFiles {
        override suspend fun saveVideo(name: String, write: suspend (OutputStream) -> Unit): String {
            write(ByteArrayOutputStream())
            return "content://files/video/$name"
        }

        override suspend fun savePicture(name: String, write: suspend (OutputStream) -> Unit): String {
            write(ByteArrayOutputStream())
            return "content://files/picture/$name"
        }

        override suspend fun shareable(name: String, bytes: ByteArray) = "content://files/share/$name"
    }

    private fun setupTimelineWithLeadIn(
        clockSeconds: AtomicLong,
        players: MutableList<ExoPlayer>,
        restoration: StateRestorationTester? = null,
        exportPaths: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
    ): AppViewModel {
        val vm = compose.showApp(
            server.server,
            temp.root,
            scope,
            media = fakeMedia,
            restoration = restoration,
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
                path == "/api/driveway/recordings/coverage" -> coverageWithLeadIn(request)
                path == "/api/review" -> json("[]")
                path == "/api/review/activity/motion" -> json("""[{"start_time":$windowStart.0,"motion":20,"camera":"driveway"}]""")
                path.startsWith("/api/export/") -> {
                    exportPaths += path
                    json("""{"success":true,"export_id":"exp1"}""")
                }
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

    private fun coverageWithLeadIn(request: RecordedRequest): MockResponse {
        val after = request.url.queryParameter("after")!!.toLong()
        val before = request.url.queryParameter("before")!!.toLong()
        val spans = if (after >= initialEnd) {
            // Window 2 starts mid-segment: 4.75 s of keyframe lead-in (10 s media for 5.25 s wall span),
            // followed by five 10 s clips (raw media 60 s, clipped media 55.25 s).
            val first = """{"start_time":$initialEnd,"end_time":${initialEnd + 5.25},"duration":10000}"""
            val rest = (0 until 5).map { i ->
                val s = initialEnd + 5.25 + i * 10.0
                """{"start_time":$s,"end_time":${s + 10.0},"duration":10000}"""
            }
            (listOf(first) + rest).joinToString()
        } else {
            val files = (after until minOf(before, initialEnd) step 10).toList()
            files.joinToString { """{"start_time":$it,"end_time":${it + 10},"duration":10000}""" }
        }
        return json("""{"codecs_compatible":true,"spans":[],"timelines":{"auto":[$spans],"main":[$spans],"sub":[]}}""")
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
        return (windowStart..extendedEnd).first { formatClock(it.toDouble()) in state }
    }

    @Test
    fun timelineCrossingClipsAppendedWindowLeadInAndAdvancesMonotonically() {
        val clockSeconds = AtomicLong(openedAt)
        val players = mutableListOf<ExoPlayer>()
        val exportPaths = CopyOnWriteArrayList<String>()

        setupTimelineWithLeadIn(clockSeconds, players, exportPaths = exportPaths)
        val player = players.single()

        compose.runOnIdle {
            clockSeconds.set(extendedEnd + LIVE_EDGE_SECONDS)
            player.seekTo(player.duration - 2_000L)
        }
        compose.awaitMain(what = "window 2 appended with clipping past 4.75 s lead-in") {
            player.mediaItemCount == 2 && player.currentMediaItemIndex == 0
        }
        compose.runOnIdle {
            val appended = player.getMediaItemAt(1)
            assertEquals(
                "/vod/driveway/start/$initialEnd/end/$extendedEnd/index.m3u8",
                appended.localConfiguration?.uri?.path,
            )
            assertEquals(
                "Appended window must clip off the 4.75 s keyframe lead-in",
                LEAD_IN_MS,
                appended.clippingConfiguration.startPositionMs,
            )
        }

        // Cross into window 2 and verify clipped duration and monotonic wall clock with no 4.75 s hold.
        compose.awaitMain(timeoutMs = 10_000L, what = "seamless transition into clipped window 2") {
            player.currentMediaItem?.localConfiguration?.uri?.path ==
                "/vod/driveway/start/$initialEnd/end/$extendedEnd/index.m3u8" &&
                player.mediaItemCount == 1 &&
                player.playbackState == Player.STATE_READY
        }
        compose.runOnIdle {
            assertEquals(LEAD_IN_MS, player.currentMediaItem?.clippingConfiguration?.startPositionMs)
            assertEquals("Clipped duration excludes 4.75 s lead-in", CLIPPED_WINDOW_MS, player.duration)
        }

        val samples = mutableListOf<Long>()
        val firstSample = currentClockSeconds()
        samples += firstSample
        assertTrue("Clock after crossing must be at or past initialEnd (was $firstSample)", firstSample >= initialEnd)

        // Advance well inside the old 4.75 s lead-in window (2 s in): wall clock must already have advanced past initialEnd.
        compose.runOnIdle { player.seekTo(2_000L) }
        compose.awaitMain(what = "wall clock advances immediately at 2 s into clipped window") {
            val nowSec = currentClockSeconds()
            samples += nowSec
            nowSec >= initialEnd + 2
        }
        for (i in 1 until samples.size) {
            assertTrue("Wall clock must never step backward across crossing: $samples", samples[i] >= samples[i - 1])
        }

        // Seeking inside the clipped window maps accurately to wall time and Save clip uses that exact wall time.
        assertClipSaveAndFrameTimeAligned(player, exportPaths)
    }

    private fun assertClipSaveAndFrameTimeAligned(player: ExoPlayer, exportPaths: CopyOnWriteArrayList<String>) {
        compose.runOnIdle {
            player.pause()
            player.seekTo(10_000L)
        }
        compose.awaitMain(what = "10 s into clipped window maps to initialEnd + 10 s") {
            currentClockSeconds() == initialEnd + 10
        }
        compose.onNodeWithContentDescription("Save clip").performClick()
        compose.awaitText("Save")
        compose.onNodeWithText("Save").performClick()
        compose.awaitMain(what = "clip export requested around clipped wall time") { exportPaths.isNotEmpty() }
        val exportParts = exportPaths.single().split('/')
        val exportStart = exportParts[exportParts.indexOf("start") + 1].toLong()
        val exportEnd = exportParts[exportParts.indexOf("end") + 1].toLong()
        val center = (exportStart + exportEnd) / 2
        assertTrue(
            "Save clip center ($center) should match clipped wall time (${initialEnd + 10})",
            center in (initialEnd + 8)..(initialEnd + 12),
        )

        // FrameWindow.frameTime also aligns when given the active item's clipStartMs.
        val api = FrigateApi(OkHttpClient(), server.server.url("/").toString())
        val frameTime = runBlocking {
            FrameWindow("driveway", initialEnd, extendedEnd).frameTime(api, 10_000L, CLIPPED_WINDOW_MS, LEAD_IN_MS)
        }
        assertEquals(initialEnd + 10.0, checkNotNull(frameTime), 0.01)
    }

    @Test
    fun timelineStateRestoreAfterClippedCrossingKeepsClipOffsetAndResumePosition() {
        val restoration = StateRestorationTester(compose)
        val clockSeconds = AtomicLong(openedAt)
        val players = mutableListOf<ExoPlayer>()

        setupTimelineWithLeadIn(clockSeconds, players, restoration = restoration)
        val initialPlayer = players.single()

        compose.runOnIdle {
            clockSeconds.set(extendedEnd + LIVE_EDGE_SECONDS)
            initialPlayer.seekTo(initialPlayer.duration - 2_000L)
        }
        compose.awaitMain(timeoutMs = 10_000L, what = "cross into clipped window 2") {
            initialPlayer.currentMediaItem?.localConfiguration?.uri?.path ==
                "/vod/driveway/start/$initialEnd/end/$extendedEnd/index.m3u8" &&
                initialPlayer.playbackState == Player.STATE_READY
        }
        compose.runOnIdle {
            initialPlayer.pause()
            initialPlayer.seekTo(15_000L)
        }
        compose.awaitMain(what = "position settled at 15 s in clipped window 2") {
            initialPlayer.currentPosition >= 14_500L && currentClockSeconds() == initialEnd + 15
        }

        restoration.emulateSavedInstanceStateRestore()
        compose.awaitMain(what = "restored player preserves clip start and resume position") {
            players.size == 2 && players.last().playbackState == Player.STATE_READY
        }
        val restored = players.last()
        compose.runOnIdle {
            assertEquals(LEAD_IN_MS, restored.currentMediaItem?.clippingConfiguration?.startPositionMs)
            assertEquals(CLIPPED_WINDOW_MS, restored.duration)
            assertTrue(
                "Resume position must stay near 15 s instead of jumping back by lead-in (was ${restored.currentPosition})",
                restored.currentPosition in 14_000L..16_500L,
            )
            assertFalse("Paused state stays paused across restore", restored.playWhenReady)
        }
        compose.awaitMain(what = "restored wall clock stays at initialEnd + 15") {
            currentClockSeconds() == initialEnd + 15
        }
    }

    @Test
    fun timelineEndedFallbackCrossingAlsoClipsLeadIn() {
        val clockSeconds = AtomicLong(openedAt)
        val players = mutableListOf<ExoPlayer>()

        setupTimelineWithLeadIn(clockSeconds, players)
        val player = players.single()

        // Reach the end of window 1 before newer footage is available, then advance clock and cross via ended path.
        compose.runOnIdle { player.seekTo(player.duration - 100L) }
        compose.awaitMain(what = "window 1 reaches STATE_ENDED before extension is ready") {
            player.playbackState == Player.STATE_ENDED
        }

        clockSeconds.set(extendedEnd + LIVE_EDGE_SECONDS)
        // Re-trigger playback from near the end so the ended path loads window 2 directly.
        compose.runOnIdle {
            player.seekTo(player.duration - 50L)
            player.play()
        }
        compose.awaitMain(timeoutMs = 10_000L, what = "ended-path extension clips window 2 lead-in") {
            player.currentMediaItem?.localConfiguration?.uri?.path ==
                "/vod/driveway/start/$initialEnd/end/$extendedEnd/index.m3u8" &&
                player.duration == CLIPPED_WINDOW_MS &&
                player.playbackState == Player.STATE_READY
        }
        compose.runOnIdle {
            assertEquals(LEAD_IN_MS, player.currentMediaItem?.clippingConfiguration?.startPositionMs)
        }
    }

    private companion object {
        const val LEAD_IN_MS = 4_750L
        const val CLIPPED_WINDOW_MS = 60_000L - LEAD_IN_MS
    }
}
