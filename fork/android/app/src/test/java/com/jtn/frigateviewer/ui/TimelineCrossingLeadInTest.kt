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
import java.util.concurrent.atomic.AtomicBoolean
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Tests that Timeline window crossings clip keyframe lead-in above the threshold on the appended
 * window so playback advances monotonically through the crossing without replaying footage, while
 * keeping Save clip, paused-frame lookup, state restoration, and coverage re-validation aligned.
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

    @After
    fun tearDown() = scope.cancel()

    private fun setupTimeline(
        clockSeconds: AtomicLong,
        players: MutableList<ExoPlayer>,
        leadInMs: Long = LEAD_IN_MS,
        prunedAfterRestore: AtomicBoolean = AtomicBoolean(false),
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
                path == "/api/driveway/recordings/coverage" -> coverageResponse(request, leadInMs, prunedAfterRestore.get())
                path == "/api/review" -> json("[]")
                path == "/api/review/activity/motion" -> json("""[{"start_time":$windowStart.0,"motion":20,"camera":"driveway"}]""")
                path.startsWith("/api/export/") -> {
                    exportPaths += path
                    json("""{"success":true,"export_id":"exp1"}""")
                }
                path.endsWith(".m3u8") -> playlistResponse(request, prunedAfterRestore.get())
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

    private fun coverageResponse(request: RecordedRequest, leadInMs: Long, pruned: Boolean): MockResponse {
        val after = request.url.queryParameter("after")!!.toLong()
        val before = request.url.queryParameter("before")!!.toLong()
        val spans = when {
            after >= initialEnd && pruned ->
                // Retention removed the leading clips: only one 3 s clip remains (shorter than 4.75 s) with no lead-in.
                """{"start_time":${initialEnd + 10},"end_time":${initialEnd + 13},"duration":3000}"""
            after >= initialEnd -> {
                val firstWallSpan = (10_000L - leadInMs) / 1000.0
                val first = """{"start_time":$initialEnd,"end_time":${initialEnd + firstWallSpan},"duration":10000}"""
                val rest = (0 until 5).map { i ->
                    val s = initialEnd + firstWallSpan + i * 10.0
                    """{"start_time":$s,"end_time":${s + 10.0},"duration":10000}"""
                }
                (listOf(first) + rest).joinToString()
            }
            else -> {
                val files = (after until minOf(before, initialEnd) step 10).toList()
                files.joinToString { """{"start_time":$it,"end_time":${it + 10},"duration":10000}""" }
            }
        }
        return json("""{"codecs_compatible":true,"spans":[],"timelines":{"auto":[$spans],"main":[$spans],"sub":[]}}""")
    }

    private fun playlistResponse(request: RecordedRequest, pruned: Boolean): MockResponse {
        val window = checkNotNull(FrameWindow.fromPlaylist(request.url.toString()))
        if (window.start >= initialEnd && pruned) {
            return MockResponse.Builder()
                .body("#EXTM3U\n#EXT-X-TARGETDURATION:3\n#EXTINF:3,\n${initialEnd + 10}.ts\n#EXT-X-ENDLIST\n")
                .build()
        }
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
    fun timelineCrossingClipsLeadInAndSamplesMonotonicallyThroughBoundary() {
        val clockSeconds = AtomicLong(openedAt)
        val players = mutableListOf<ExoPlayer>()
        val exportPaths = CopyOnWriteArrayList<String>()

        setupTimeline(clockSeconds, players, exportPaths = exportPaths)
        val player = players.single()

        compose.runOnIdle {
            clockSeconds.set(extendedEnd + LIVE_EDGE_SECONDS)
            player.seekTo(player.duration - 2_000L)
        }
        compose.awaitMain(what = "window 2 appended with clipping past 4.75 s lead-in") {
            player.mediaItemCount == 2 && player.currentMediaItemIndex == 0
        }
        compose.runOnIdle {
            assertEquals(LEAD_IN_MS, player.getMediaItemAt(1).clippingConfiguration.startPositionMs)
        }

        // Sample the displayed wall clock continuously from window 1 through the crossing and into window 2.
        val samples = mutableListOf<Long>()
        compose.awaitMain(timeoutMs = 10_000L, what = "continuous monotonic advance through crossing") {
            samples += currentClockSeconds()
            player.currentMediaItem?.localConfiguration?.uri?.path ==
                "/vod/driveway/start/$initialEnd/end/$extendedEnd/index.m3u8" &&
                player.mediaItemCount == 1 &&
                samples.last() >= initialEnd + 2
        }
        assertTrue("Samples must capture window 1 before crossing: $samples", samples.any { it < initialEnd })
        assertTrue("Samples must advance past crossing into window 2: $samples", samples.any { it > initialEnd })
        for (i in 1 until samples.size) {
            assertTrue("Wall clock must advance monotonically through crossing: $samples", samples[i] >= samples[i - 1])
        }
        compose.runOnIdle {
            assertEquals(LEAD_IN_MS, player.currentMediaItem?.clippingConfiguration?.startPositionMs)
            assertEquals("Clipped duration excludes 4.75 s lead-in", CLIPPED_WINDOW_MS, player.duration)
        }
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
        val center = (exportParts[exportParts.indexOf("start") + 1].toLong() + exportParts[exportParts.indexOf("end") + 1].toLong()) / 2
        assertTrue("Save clip center ($center) matches clipped wall time", center in (initialEnd + 8)..(initialEnd + 12))

        val api = FrigateApi(OkHttpClient(), server.server.url("/").toString())
        val frameTime = runBlocking {
            FrameWindow("driveway", initialEnd, extendedEnd).frameTime(api, 10_000L, CLIPPED_WINDOW_MS, LEAD_IN_MS)
        }
        assertEquals(initialEnd + 10.0, checkNotNull(frameTime), 0.01)
    }

    @Test
    fun timelineSmallLeadInBelowThresholdAppendsUnclipped() {
        val clockSeconds = AtomicLong(openedAt)
        val players = mutableListOf<ExoPlayer>()

        setupTimeline(clockSeconds, players, leadInMs = 100L)
        val player = players.single()

        compose.runOnIdle {
            clockSeconds.set(extendedEnd + LIVE_EDGE_SECONDS)
            player.seekTo(player.duration - 2_000L)
        }
        compose.awaitMain(what = "window 2 appended unclipped when lead-in is below 150 ms") {
            player.mediaItemCount == 2 && player.currentMediaItemIndex == 0
        }
        compose.runOnIdle {
            assertEquals(0L, player.getMediaItemAt(1).clippingConfiguration.startPositionMs)
        }
        compose.awaitMain(timeoutMs = 10_000L, what = "cross into unclipped window 2") {
            player.currentMediaItem?.localConfiguration?.uri?.path ==
                "/vod/driveway/start/$initialEnd/end/$extendedEnd/index.m3u8" &&
                player.duration == 60_000L &&
                player.playbackState == Player.STATE_READY
        }
        compose.runOnIdle {
            assertEquals(0L, player.currentMediaItem?.clippingConfiguration?.startPositionMs)
        }
    }

    @Test
    fun timelineStateRestoreAfterClippedCrossingKeepsClipOffsetAndResumePosition() {
        val restoration = StateRestorationTester(compose)
        val clockSeconds = AtomicLong(openedAt)
        val players = mutableListOf<ExoPlayer>()

        setupTimeline(clockSeconds, players, restoration = restoration)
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
            assertTrue("Resume stays near 15 s (was ${restored.currentPosition})", restored.currentPosition in 14_000L..16_500L)
            assertFalse("Paused state stays paused across restore", restored.playWhenReady)
        }
        compose.awaitMain(what = "restored wall clock stays at initialEnd + 15") {
            currentClockSeconds() == initialEnd + 15
        }
    }

    @Test
    fun timelineRestoreRevalidatesClipStartWhenRetentionRemovesFirstClip() {
        val restoration = StateRestorationTester(compose)
        val clockSeconds = AtomicLong(openedAt)
        val prunedAfterRestore = AtomicBoolean(false)
        val players = mutableListOf<ExoPlayer>()

        setupTimeline(clockSeconds, players, prunedAfterRestore = prunedAfterRestore, restoration = restoration)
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

        // Before restore, retention removes the first clip so surviving media is shorter than the saved 4.75 s clip start.
        prunedAfterRestore.set(true)
        restoration.emulateSavedInstanceStateRestore()
        compose.awaitMain(what = "restored player falls back to unclipped source with no error") {
            players.size == 2 &&
                players.last().currentMediaItem?.clippingConfiguration?.startPositionMs == 0L &&
                players.last().playbackState == Player.STATE_READY
        }
        val restored = players.last()
        compose.runOnIdle {
            assertNull("Re-validated restore must never produce a player error", restored.playerError)
            assertEquals(3_000L, restored.duration)
        }
        compose.awaitMain(what = "clock aligns with surviving clip") {
            currentClockSeconds() in (initialEnd + 10)..(initialEnd + 13)
        }
    }

    @Test
    fun timelineEndedFallbackCrossingAlsoClipsLeadIn() {
        val clockSeconds = AtomicLong(openedAt)
        val players = mutableListOf<ExoPlayer>()

        setupTimeline(clockSeconds, players)
        val player = players.single()

        compose.runOnIdle { player.seekTo(player.duration - 100L) }
        compose.awaitMain(what = "window 1 reaches STATE_ENDED before extension is ready") {
            player.playbackState == Player.STATE_ENDED
        }

        clockSeconds.set(extendedEnd + LIVE_EDGE_SECONDS)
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
