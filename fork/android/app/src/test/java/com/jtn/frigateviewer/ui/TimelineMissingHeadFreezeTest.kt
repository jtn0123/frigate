package com.jtn.frigateviewer.ui

import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.source.MediaSource
import com.jtn.frigateviewer.data.MediaFiles
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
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
 * Reproduces and verifies the AN74 Timeline freeze fixes against real fMP4 HLS segments:
 * 1. Missing-head first segment (nginx-vod dropping clip 0 on rounded clipFrom) on an appended clipped window.
 * 2. Missing-head mid-playlist segment after seek (nginx-vod 8.93 s clip boundary shift) and clean reset on seek.
 * 3. Truncated last segment whose actual media ends earlier than declared `#EXTINF`.
 * 4. Uniform non-zero base PTS (must NOT be misclassified as a missing head or shortened).
 * 5. Pure detector and stats helpers.
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
class TimelineMissingHeadFreezeTest {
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
    private val initMp4 = checkNotNull(javaClass.getResource("/timeline/init.m4s")).readBytes()
    private val seg10s = checkNotNull(javaClass.getResource("/timeline/seg-10s.m4s")).readBytes()
    private val seg5s = checkNotNull(javaClass.getResource("/timeline/seg-5s.m4s")).readBytes()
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

    private fun withTfdtMs(segment: ByteArray, baseTimeMs: Long): ByteArray {
        val copy = segment.copyOf()
        val marker = byteArrayOf('t'.code.toByte(), 'f'.code.toByte(), 'd'.code.toByte(), 't'.code.toByte())
        val index = (0..(copy.size - 16)).first { offset ->
            marker.indices.all { copy[offset + it] == marker[it] }
        }
        val version = copy[index + 4].toInt() and 0xFF
        val ticks = baseTimeMs * FMP4_TIMESCALE / 1_000L
        if (version == 1) {
            ByteBuffer.wrap(copy, index + 8, 8).putLong(ticks)
        } else {
            ByteBuffer.wrap(copy, index + 8, 4).putInt(ticks.toInt())
        }
        return copy
    }

    private fun fmp4Playlist(segments: List<Pair<Double, String>>): MockResponse {
        val body = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-TARGETDURATION:15")
            appendLine("#EXT-X-PLAYLIST-TYPE:VOD")
            appendLine("#EXT-X-VERSION:6")
            appendLine("#EXT-X-MEDIA-SEQUENCE:1")
            appendLine("""#EXT-X-MAP:URI="init.mp4"""")
            for ((dur, name) in segments) {
                appendLine("#EXTINF:%.3f,".format(dur))
                appendLine(name)
            }
            appendLine("#EXT-X-ENDLIST")
        }
        return MockResponse.Builder().body(body).build()
    }

    private fun m4sResponse(segment: ByteArray, baseTimeMs: Long): MockResponse =
        MockResponse.Builder().body(Buffer().write(withTfdtMs(segment, baseTimeMs))).build()

    private fun uniformSpansJson(start: Long, count: Int): String = (0 until count).joinToString { i ->
        val s = start + i * 10L
        """{"start_time":$s,"end_time":${s + 10},"duration":10000}"""
    }

    private fun coverageJson(spans: String): MockResponse =
        json("""{"codecs_compatible":true,"spans":[],"timelines":{"auto":[$spans],"main":[$spans],"sub":[]}}""")

    private fun sequentialM4sResponse(path: String): MockResponse {
        val idx = path.substringAfterLast("seg-").substringBefore(".m4s").toInt()
        return m4sResponse(seg10s, (idx - 1) * 10_000L)
    }

    private fun playlistSegment(url: String, relativeStartUs: Long): HlsMediaPlaylist.Segment = HlsMediaPlaylist.Segment(
        url,
        null,
        "",
        10_000_000L,
        0,
        relativeStartUs,
        null,
        null,
        null,
        0L,
        C.LENGTH_UNSET.toLong(),
        false,
        emptyList(),
    )

    private fun setupFmp4Timeline(
        clockSeconds: AtomicLong,
        players: MutableList<ExoPlayer>,
        exportPaths: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
        firstStreamFrameUs: CopyOnWriteArrayList<Long> = CopyOnWriteArrayList(),
        startSeconds: Long = windowStart,
        expectedInitialDurationMs: Long = 30_000L,
        coverageHandler: (RecordedRequest) -> MockResponse,
        vodHandler: (RecordedRequest) -> MockResponse,
    ): AppViewModel {
        val vm = compose.showApp(
            server.server,
            temp.root,
            scope,
            media = fakeMedia,
            content = { model ->
                CompositionLocalProvider(
                    LocalPlayerFactory provides {
                        it.setRenderersFactory { _, _, _, _, _ -> arrayOf(TestVideoRenderer(firstStreamFrameUs)) }
                            .build()
                            .also(players::add)
                    },
                    LocalClock provides { clockSeconds.get() * 1000 },
                ) {
                    Phone(false) { App(model) }
                }
            },
        ) { request ->
            val path = request.url.encodedPath
            when {
                path == "/api/fork/app/config" -> json("""{"cameras":{"street":{"friendly_name":"Street"}}}""")
                path == "/api/street/recordings/summary" -> json("""[{"day":"$date"}]""")
                path == "/api/street/recordings/coverage" -> coverageHandler(request)
                path == "/api/review" -> json("[]")
                path == "/api/review/activity/motion" -> json("""[{"start_time":$startSeconds.0,"motion":20,"camera":"street"}]""")
                path.startsWith("/api/export/") -> {
                    exportPaths += path
                    json("""{"success":true,"export_id":"exp1"}""")
                }
                path.endsWith("/init.mp4") -> MockResponse.Builder().body(Buffer().write(initMp4)).build()
                path.startsWith("/vod/") -> vodHandler(request)
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.push(Overlay.Timeline("street", startSeconds, rolling = true)) }
        compose.awaitMain(what = "initial fMP4 window loaded with duration $expectedInitialDurationMs") {
            players.size == 1 && players.single().duration == expectedInitialDurationMs
        }
        return vm
    }

    private fun currentClockSeconds(range: LongRange = windowStart..secondEnd): Long {
        val state = compose.onNodeWithContentDescription("Timeline").fetchSemanticsNode()
            .config[SemanticsProperties.StateDescription]
        return range.first { formatClock(it.toDouble()) in state }
    }

    private fun missingHeadWindow2Vod(path: String, seg1Declared: Double, seg1TfdtMs: Long): MockResponse {
        val isWindow2 = path.contains("/start/$initialEnd/")
        return when {
            path.endsWith(".m3u8") && !isWindow2 ->
                fmp4Playlist(listOf(10.0 to "seg-1.m4s", 10.0 to "seg-2.m4s", 10.0 to "seg-3.m4s"))
            path.endsWith(".m3u8") -> fmp4Playlist(listOf(seg1Declared to "seg-1.m4s", 10.0 to "seg-2.m4s"))
            !isWindow2 && path.endsWith(".m4s") -> sequentialM4sResponse(path)
            path.endsWith("seg-1.m4s") -> m4sResponse(seg10s, seg1TfdtMs)
            path.endsWith("seg-2.m4s") -> m4sResponse(seg10s, seg1TfdtMs + 10_000L)
            else -> json("{}", 404)
        }
    }

    private fun awaitCrossedToWindow2(player: ExoPlayer, expectedDurationMs: Long, expectedClipStartMs: Long) {
        compose.awaitMain(timeoutMs = 10_000L, what = "cross into window 2 (dur=$expectedDurationMs, clip=$expectedClipStartMs)") {
            player.currentMediaItem?.localConfiguration?.uri?.path ==
                "/vod/street/start/$initialEnd/end/$secondEnd/index.m3u8" &&
                player.mediaItemCount == 1 &&
                player.playbackState == Player.STATE_READY &&
                player.duration == expectedDurationMs &&
                player.currentMediaItem?.clippingConfiguration?.startPositionMs == expectedClipStartMs
        }
    }

    @Test
    fun appendedWindowWithMissingHeadShortensDurationReducesOverClipAndAlignsClock() {
        val clockSeconds = AtomicLong(openedAt)
        val players = mutableListOf<ExoPlayer>()
        val exportPaths = CopyOnWriteArrayList<String>()
        val firstStreamFrameUs = CopyOnWriteArrayList<Long>()
        val win2Spans = listOf(
            """{"start_time":$initialEnd,"end_time":${initialEnd + 1.05},"duration":5000}""",
            """{"start_time":${initialEnd + 1.05},"end_time":${initialEnd + 11.05},"duration":10000}""",
            """{"start_time":${initialEnd + 11.05},"end_time":${initialEnd + 21.05},"duration":10000}""",
        ).joinToString()

        // Window 2 mimics QA v14 r1c2: clip 0 has 3.95 s lead-in (dur 5000 ms, wall 1.05 s),
        // followed by two 10 s clips (declared total = 25 s). nginx-vod drops clip 0 so seg-1
        // declares #EXTINF:15.000 but starts at tfdt = 5.000 s (10 s real media).
        setupFmp4Timeline(
            clockSeconds = clockSeconds,
            players = players,
            exportPaths = exportPaths,
            firstStreamFrameUs = firstStreamFrameUs,
            coverageHandler = { request ->
                val after = request.url.queryParameter("after")!!.toLong()
                coverageJson(if (after >= initialEnd) win2Spans else uniformSpansJson(windowStart, 3))
            },
            vodHandler = { request -> missingHeadWindow2Vod(request.url.encodedPath, 15.0, 5_000L) },
        )
        val player = players.single()

        compose.runOnIdle {
            clockSeconds.set(secondEnd + LIVE_EDGE_SECONDS)
            player.seekTo(player.duration - 2_000L)
        }
        awaitCrossedToWindow2(player, expectedDurationMs = 20_000L, expectedClipStartMs = 0L)
        assertTrue(
            "Window 2 rendered from start of real media (<= 500 ms), saw $firstStreamFrameUs",
            firstStreamFrameUs.size >= 2 && firstStreamFrameUs[1] <= 500_000L,
        )

        // Seeking 5 s into window 2 maps to real wall time (initialEnd + 1.05 s + 5 s = initialEnd + 6 s),
        // NOT 5 s early, and Save clip exports around that real wall time.
        compose.runOnIdle {
            player.pause()
            player.seekTo(5_000L)
        }
        compose.awaitMain(what = "clock at 5 s reflects +5 s missing-head shift (initialEnd + 6 s)") {
            currentClockSeconds() == initialEnd + 6
        }
        compose.onNodeWithContentDescription("Save clip").performClick()
        compose.awaitText("Save")
        compose.onNodeWithText("Save").performClick()
        compose.awaitMain(what = "clip export requested around shifted real wall time") { exportPaths.isNotEmpty() }
        val exportParts = exportPaths.single().split('/')
        val center = (exportParts[exportParts.indexOf("start") + 1].toLong() + exportParts[exportParts.indexOf("end") + 1].toLong()) / 2
        assertTrue("Save clip center ($center) aligns with real time ${initialEnd + 6}", center in (initialEnd + 5)..(initialEnd + 7))
    }

    @Test
    fun midPlaylistMissingHeadAfterSeekShortensDurationAndCleanSeekRestoresIt() {
        val clockSeconds = AtomicLong(openedAt)
        val players = mutableListOf<ExoPlayer>()

        // Window 1 mimics QA v14 r1c1: an 80 s window (beyond ExoPlayer's 50 s default buffer)
        // where seg-7 (60..70 s) declares #EXTINF:10.000 but only contains 5 s starting at
        // tfdt = 65 s (65..70 s), and seg-8 is 70..80 s.
        val longStart = initialEnd - 80L
        setupFmp4Timeline(
            clockSeconds = clockSeconds,
            players = players,
            startSeconds = longStart,
            expectedInitialDurationMs = 80_000L,
            coverageHandler = {
                val spans = (0 until 8).joinToString { i ->
                    val s = longStart + i * 10L
                    """{"start_time":$s,"end_time":${s + 10},"duration":10000}"""
                }
                json("""{"codecs_compatible":true,"spans":[],"timelines":{"auto":[$spans],"main":[$spans],"sub":[]}}""")
            },
            vodHandler = { request ->
                val path = request.url.encodedPath
                when {
                    path.endsWith(".m3u8") -> fmp4Playlist(
                        (1..8).map { i -> 10.0 to "seg-$i.m4s" },
                    )
                    path.endsWith("seg-7.m4s") -> MockResponse.Builder().body(Buffer().write(withTfdtMs(seg5s, 65_000L))).build()
                    path.endsWith(".m4s") -> {
                        val idx = path.substringAfterLast("seg-").substringBefore(".m4s").toInt()
                        MockResponse.Builder().body(Buffer().write(withTfdtMs(seg10s, (idx - 1) * 10_000L))).build()
                    }
                    else -> json("{}", 404)
                }
            },
        )
        val player = players.single()

        // Seek past the 50 s buffer directly into seg-7 (62 s): TimestampAdjuster resets and locks -5 s offset.
        compose.runOnIdle { player.seekTo(62_000L) }
        compose.awaitMain(what = "duration shortens from 80 s to 75 s after missing-head seek") {
            player.duration == 75_000L
        }
        compose.awaitMain(what = "wall clock accounts for +5 s shift") {
            currentClockSeconds(longStart..secondEnd) >= longStart + 67
        }

        // Seeking back past the buffer into clean seg-1 resets TimestampAdjuster to 0 and restores 80 s duration.
        compose.runOnIdle {
            player.pause()
            player.seekTo(2_000L)
        }
        compose.awaitMain(what = "clean seek restores full 80 s duration") {
            player.duration == 80_000L && currentClockSeconds(longStart..secondEnd) in (longStart + 1)..(longStart + 3)
        }
    }

    @Test
    fun seamlessCrossingOutOfMissingHeadWindowAdvancesAtActualMediaEnd() {
        val clockSeconds = AtomicLong(openedAt)
        val players = mutableListOf<ExoPlayer>()

        // Window 1 declares 25 s (seg-1 15 s + seg-2 10 s), but seg-1 starts at tfdt = 5 s (only 20 s real media).
        // With AN74, duration shortens to 20 s so playback prefetches Window 2 and crosses at 20 s without stalling.
        val win1Start = initialEnd - 25L
        setupFmp4Timeline(
            clockSeconds = clockSeconds,
            players = players,
            startSeconds = win1Start,
            expectedInitialDurationMs = 20_000L,
            coverageHandler = { request ->
                val after = request.url.queryParameter("after")!!.toLong()
                val spans = if (after >= initialEnd) {
                    (0 until 3).joinToString { i ->
                        val s = initialEnd + i * 10L
                        """{"start_time":$s,"end_time":${s + 10},"duration":10000}"""
                    }
                } else {
                    listOf(
                        """{"start_time":$win1Start,"end_time":${win1Start + 5},"duration":5000}""",
                        """{"start_time":${win1Start + 5},"end_time":${win1Start + 15},"duration":10000}""",
                        """{"start_time":${win1Start + 15},"end_time":${win1Start + 25},"duration":10000}""",
                    ).joinToString()
                }
                json("""{"codecs_compatible":true,"spans":[],"timelines":{"auto":[$spans],"main":[$spans],"sub":[]}}""")
            },
            vodHandler = { request ->
                val path = request.url.encodedPath
                val isWindow2 = path.contains("/start/$initialEnd/")
                when {
                    path.endsWith(".m3u8") && !isWindow2 -> fmp4Playlist(
                        listOf(15.0 to "seg-1.m4s", 10.0 to "seg-2.m4s"),
                    )
                    path.endsWith(".m3u8") -> fmp4Playlist(
                        listOf(10.0 to "seg-1.m4s", 10.0 to "seg-2.m4s", 10.0 to "seg-3.m4s"),
                    )
                    !isWindow2 && path.endsWith("seg-1.m4s") ->
                        MockResponse.Builder().body(Buffer().write(withTfdtMs(seg10s, 5_000L))).build()
                    !isWindow2 && path.endsWith("seg-2.m4s") ->
                        MockResponse.Builder().body(Buffer().write(withTfdtMs(seg10s, 15_000L))).build()
                    path.endsWith(".m4s") -> {
                        val idx = path.substringAfterLast("seg-").substringBefore(".m4s").toInt()
                        MockResponse.Builder().body(Buffer().write(withTfdtMs(seg10s, (idx - 1) * 10_000L))).build()
                    }
                    else -> json("{}", 404)
                }
            },
        )
        val player = players.single()

        compose.runOnIdle {
            clockSeconds.set(secondEnd + LIVE_EDGE_SECONDS)
            player.seekTo(player.duration - 1_500L)
        }
        compose.awaitMain(timeoutMs = 10_000L, what = "cross seamlessly out of shortened 20 s window into window 2") {
            player.currentMediaItem?.localConfiguration?.uri?.path ==
                "/vod/street/start/$initialEnd/end/$secondEnd/index.m3u8" &&
                player.mediaItemCount == 1 &&
                player.playbackState == Player.STATE_READY &&
                player.duration == 30_000L
        }
    }

    @Test
    fun partialLeadInReductionShrinksOverClipWithoutZeroingRemainingLeadIn() {
        val clockSeconds = AtomicLong(openedAt)
        val players = mutableListOf<ExoPlayer>()

        // Window 2 has 4.75 s lead-in (dur 5000 ms, wall 0.25 s) + 7 s + 10 s = 22 s declared,
        // and seg-1 drops 2 s from its head (#EXTINF:12.000, tfdt=2..12 s).
        // Effective clip start should shrink from 4750 ms to 2750 ms; duration = 22000 - 2000 - 2750 = 17250 ms.
        setupFmp4Timeline(
            clockSeconds = clockSeconds,
            players = players,
            coverageHandler = { request ->
                val after = request.url.queryParameter("after")!!.toLong()
                val spans = if (after >= initialEnd) {
                    listOf(
                        """{"start_time":$initialEnd,"end_time":${initialEnd + 0.25},"duration":5000}""",
                        """{"start_time":${initialEnd + 0.25},"end_time":${initialEnd + 7.25},"duration":7000}""",
                        """{"start_time":${initialEnd + 7.25},"end_time":${initialEnd + 17.25},"duration":10000}""",
                    ).joinToString()
                } else {
                    (0 until 3).joinToString { i ->
                        val s = windowStart + i * 10L
                        """{"start_time":$s,"end_time":${s + 10},"duration":10000}"""
                    }
                }
                json("""{"codecs_compatible":true,"spans":[],"timelines":{"auto":[$spans],"main":[$spans],"sub":[]}}""")
            },
            vodHandler = { request ->
                val path = request.url.encodedPath
                val isWindow2 = path.contains("/start/$initialEnd/")
                when {
                    path.endsWith(".m3u8") && !isWindow2 -> fmp4Playlist(
                        listOf(10.0 to "seg-1.m4s", 10.0 to "seg-2.m4s", 10.0 to "seg-3.m4s"),
                    )
                    path.endsWith(".m3u8") -> fmp4Playlist(
                        listOf(12.0 to "seg-1.m4s", 10.0 to "seg-2.m4s"),
                    )
                    !isWindow2 && path.endsWith(".m4s") -> {
                        val idx = path.substringAfterLast("seg-").substringBefore(".m4s").toInt()
                        MockResponse.Builder().body(Buffer().write(withTfdtMs(seg10s, (idx - 1) * 10_000L))).build()
                    }
                    path.endsWith("seg-1.m4s") -> MockResponse.Builder().body(Buffer().write(withTfdtMs(seg10s, 2_000L))).build()
                    path.endsWith("seg-2.m4s") -> MockResponse.Builder().body(Buffer().write(withTfdtMs(seg10s, 12_000L))).build()
                    else -> json("{}", 404)
                }
            },
        )
        val player = players.single()

        compose.runOnIdle {
            clockSeconds.set(secondEnd + LIVE_EDGE_SECONDS)
            player.seekTo(player.duration - 2_000L)
        }
        compose.awaitMain(timeoutMs = 10_000L, what = "cross into partially-reduced clipped window 2") {
            player.currentMediaItem?.localConfiguration?.uri?.path ==
                "/vod/street/start/$initialEnd/end/$secondEnd/index.m3u8" &&
                player.mediaItemCount == 1 &&
                player.playbackState == Player.STATE_READY &&
                player.duration == 17_250L &&
                player.currentMediaItem?.clippingConfiguration?.startPositionMs == 2_750L
        }
    }

    @Test
    fun truncatedLastSegmentShortensDurationToActualMediaEnd() {
        val clockSeconds = AtomicLong(openedAt)
        val players = mutableListOf<ExoPlayer>()

        // Declared 20 s (seg-1 10 s + seg-2 10 s), but seg-2 only holds 5 s of real media (10..15 s).
        setupFmp4Timeline(
            clockSeconds = clockSeconds,
            players = players,
            expectedInitialDurationMs = 15_000L,
            coverageHandler = {
                val spans = (0 until 2).joinToString { i ->
                    val s = windowStart + i * 10L
                    """{"start_time":$s,"end_time":${s + 10},"duration":10000}"""
                }
                json("""{"codecs_compatible":true,"spans":[],"timelines":{"auto":[$spans],"main":[$spans],"sub":[]}}""")
            },
            vodHandler = { request ->
                val path = request.url.encodedPath
                when {
                    path.endsWith(".m3u8") -> fmp4Playlist(listOf(10.0 to "seg-1.m4s", 10.0 to "seg-2.m4s"))
                    path.endsWith("seg-1.m4s") -> MockResponse.Builder().body(Buffer().write(withTfdtMs(seg10s, 0L))).build()
                    path.endsWith("seg-2.m4s") -> MockResponse.Builder().body(Buffer().write(withTfdtMs(seg5s, 10_000L))).build()
                    else -> json("{}", 404)
                }
            },
        )
        compose.runOnIdle {
            assertEquals(15_000L, players.single().duration)
        }
    }

    @Test
    fun uniformNonZeroBasePtsDoesNotShortenOrShift() {
        val clockSeconds = AtomicLong(openedAt)
        val players = mutableListOf<ExoPlayer>()

        // Every segment carries a uniform +5 s base PTS (seg-1 5..15 s, seg-2 15..25 s) with full 20 s media.
        setupFmp4Timeline(
            clockSeconds = clockSeconds,
            players = players,
            expectedInitialDurationMs = 20_000L,
            coverageHandler = {
                val spans = (0 until 2).joinToString { i ->
                    val s = windowStart + i * 10L
                    """{"start_time":$s,"end_time":${s + 10},"duration":10000}"""
                }
                json("""{"codecs_compatible":true,"spans":[],"timelines":{"auto":[$spans],"main":[$spans],"sub":[]}}""")
            },
            vodHandler = { request ->
                val path = request.url.encodedPath
                when {
                    path.endsWith(".m3u8") -> fmp4Playlist(listOf(10.0 to "seg-1.m4s", 10.0 to "seg-2.m4s"))
                    path.endsWith("seg-1.m4s") -> MockResponse.Builder().body(Buffer().write(withTfdtMs(seg10s, 5_000L))).build()
                    path.endsWith("seg-2.m4s") -> MockResponse.Builder().body(Buffer().write(withTfdtMs(seg10s, 15_000L))).build()
                    else -> json("{}", 404)
                }
            },
        )
        val player = players.single()
        compose.runOnIdle {
            player.pause()
            player.seekTo(5_000L)
        }
        compose.awaitMain(what = "uniform base PTS keeps full 20 s duration and unshifted clock") {
            player.duration == 20_000L && currentClockSeconds() == windowStart + 5
        }
    }

    @Test
    fun detectMissingHeadShiftUsDistinguishesDroppedHeadFromUniformPtsAndInvalidBounds() {
        // Missing 5 s head: declared 0..15 s, adjusted 0..10 s, offset -5 s.
        val missingHead = ChunkSampleWindow(
            initializedAdjuster = true,
            timestampOffsetUs = -5_000_000L,
            minSampleUs = 0L,
            maxSampleUs = 9_917_000L,
            estimatedEndUs = 10_000_000L,
        )
        assertEquals(5_000_000L, detectMissingHeadShiftUs(missingHead, 0L, 15_000_000L))

        // Uniform +5 s base PTS: declared 0..10 s, adjusted 0..10 s, offset -5 s -> 0 (not missing head).
        val uniformPts = ChunkSampleWindow(
            initializedAdjuster = true,
            timestampOffsetUs = -5_000_000L,
            minSampleUs = 0L,
            maxSampleUs = 9_917_000L,
            estimatedEndUs = 10_000_000L,
        )
        assertEquals(0L, detectMissingHeadShiftUs(uniformPts, 0L, 10_000_000L))

        // Positive offset (e.g. after discontinuity reset) -> 0.
        val positiveOffset = missingHead.copy(timestampOffsetUs = 20_000_000L)
        assertEquals(0L, detectMissingHeadShiftUs(positiveOffset, 20_000_000L, 30_000_000L))

        // Invalid or unset bounds -> null.
        assertNull(detectMissingHeadShiftUs(missingHead, C.TIME_UNSET, 15_000_000L))
        assertNull(detectMissingHeadShiftUs(missingHead, 15_000_000L, 15_000_000L))
        assertNull(detectMissingHeadShiftUs(missingHead.copy(timestampOffsetUs = C.TIME_UNSET), 0L, 15_000_000L))
        assertNull(detectMissingHeadShiftUs(missingHead.copy(minSampleUs = C.TIME_UNSET), 0L, 15_000_000L))
    }

    @Test
    fun trackSampleStatsAndLastSegmentMatchingCoverEdgeCases() {
        val stats = TrackSampleStats()
        assertEquals(C.TIME_UNSET, stats.estimatedEndUs())
        stats.record(C.TIME_UNSET)
        assertEquals(0, stats.count)
        stats.record(1_000_000L)
        assertEquals(1_100_000L, stats.estimatedEndUs())
        stats.record(1_500_000L)
        stats.record(2_000_000L)
        assertEquals(2_500_000L, stats.estimatedEndUs())
        stats.reset()
        assertEquals(0, stats.count)
        assertEquals(C.TIME_UNSET, stats.estimatedEndUs())

        val playlist = HlsMediaPlaylist(
            HlsMediaPlaylist.PLAYLIST_TYPE_VOD,
            "http://example.test/vod/street/index.m3u8",
            emptyList(),
            C.TIME_UNSET,
            false,
            0L,
            false,
            0,
            1L,
            6,
            10_000_000L,
            C.TIME_UNSET,
            false,
            true,
            false,
            null,
            listOf(playlistSegment("seg-1.m4s", 0L), playlistSegment("seg-2.m4s", 10_000_000L)),
            emptyList(),
            HlsMediaPlaylist.ServerControl(C.TIME_UNSET, false, C.TIME_UNSET, C.TIME_UNSET, false),
            emptyMap(),
            emptyList(),
            null,
        )
        val uri1 = Uri.parse("http://example.test/vod/street/seg-1.m4s")
        val uri2 = Uri.parse("http://example.test/vod/street/seg-2.m4s")
        assertFalse(isLastPlaylistSegment(uri1, uri1, 10_000_000L, playlist))
        assertTrue(isLastPlaylistSegment(uri2, uri2, 20_000_000L, playlist))
        assertTrue(isLastPlaylistSegment(uri1, uri1, 20_000_000L, playlist))
    }

    private companion object {
        const val FMP4_TIMESCALE = 16_384L
    }
}

/** Minimal JVM video renderer so ExoPlayer selects and loads H.264 fMP4 tracks under Robolectric. */
@OptIn(UnstableApi::class)
private class TestVideoRenderer(
    private val firstStreamFrameUs: MutableList<Long> = mutableListOf(),
) : BaseRenderer(C.TRACK_TYPE_VIDEO) {
    private val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
    private var ended = false
    private var streamOffsetUs = 0L
    private var recordedFirstFrame = false

    override fun getName(): String = "TestVideoRenderer"

    override fun supportsFormat(format: Format): Int =
        if (MimeTypes.isVideo(format.sampleMimeType)) {
            RendererCapabilities.create(C.FORMAT_HANDLED)
        } else {
            RendererCapabilities.create(C.FORMAT_UNSUPPORTED_TYPE)
        }

    override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) {
        ended = false
    }

    override fun onStreamChanged(
        formats: Array<Format>,
        startPositionUs: Long,
        offsetUs: Long,
        mediaPeriodId: MediaSource.MediaPeriodId,
    ) {
        ended = false
        streamOffsetUs = offsetUs
        recordedFirstFrame = false
    }

    override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
        while (!ended) {
            buffer.clear()
            when (readSource(formatHolder, buffer, 0)) {
                C.RESULT_BUFFER_READ -> {
                    if (buffer.isEndOfStream) {
                        ended = true
                    } else if (!recordedFirstFrame) {
                        recordedFirstFrame = true
                        firstStreamFrameUs += (buffer.timeUs - streamOffsetUs)
                    }
                }
                C.RESULT_FORMAT_READ -> Unit
                else -> return
            }
        }
    }

    override fun isReady(): Boolean = true

    override fun isEnded(): Boolean = ended
}
