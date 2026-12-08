package com.jtn.frigateviewer.ui

import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import java.time.Duration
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
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Edge-case tests for Timeline window prefetch and playlist append: multi-boundary pruning,
 * state restoration with a queued window, 502 coverage backoff, seeking, and outage recovery.
 */
@RunWith(RobolectricTestRunner::class)
class TimelinePrefetchEdgeCaseTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val server = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val zone = ZoneId.systemDefault()
    private val date = LocalDate.of(2024, 3, 8)
    private val openedAt = date.atTime(8, 38, 9).atZone(zone).toEpochSecond()
    private val initialEnd = openedAt - LIVE_EDGE_SECONDS
    private val windowStart = initialEnd - 30
    private val segment = checkNotNull(javaClass.getResource("/timeline/segment.ts")).readBytes()

    @After
    fun tearDown() = scope.cancel()

    private fun setupLiveTimeline(
        clockSeconds: AtomicLong,
        recordedUntil: AtomicLong,
        players: MutableList<ExoPlayer>,
        tsPaths: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
        restoration: StateRestorationTester? = null,
        wrapPlayer: (ExoPlayer) -> ExoPlayer = { it },
        configDown: AtomicBoolean = AtomicBoolean(false),
        coverageOverride: (RecordedRequest) -> MockResponse? = { null },
    ): AppViewModel {
        val vm = compose.showApp(
            server.server,
            temp.root,
            scope,
            restoration = restoration,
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
            if (path.endsWith(".ts")) tsPaths += path
            when {
                path == "/api/fork/app/config" -> if (configDown.get()) {
                    json(
                        "{}",
                        503,
                    )
                } else {
                    json("""{"cameras":{"driveway":{"friendly_name":"Driveway"}}}""")
                }
                path == "/api/driveway/recordings/summary" -> json("""[{"day":"$date"}]""")
                path == "/api/driveway/recordings/coverage" ->
                    coverageOverride(request) ?: coverageResponse(request, recordedUntil.get())
                path == "/api/review" -> reviewResponse(request)
                path == "/api/review/activity/motion" -> json("""[{"start_time":$windowStart.0,"motion":20,"camera":"driveway"}]""")
                path.endsWith(".m3u8") -> playlistResponse(request, recordedUntil.get())
                path.endsWith(".ts") -> MockResponse.Builder().body(Buffer().write(segment)).build()
                else -> null
            }
        }
        compose.runOnIdle { vm.nav.push(Overlay.Timeline("driveway", windowStart, rolling = true)) }
        compose.awaitMain(what = "initial rolling window loaded") {
            players.size == 1 && players.single().duration == 30_000L
        }
        return vm
    }

    private fun reviewResponse(request: RecordedRequest): MockResponse {
        if (request.url.queryParameter("cameras") == null) return json("[]")
        val after = request.url.queryParameter("after")!!.toLong()
        if (after >= initialEnd) return json("[]")
        val alertStart = windowStart - 120
        return json(
            """[{"id":"e1","camera":"driveway","start_time":$alertStart.0,"end_time":${alertStart + 15}.0,
                "severity":"alert","thumb_path":"/t.webp","data":{"objects":["person"],"zones":[],"audio":[]}}]""",
        )
    }

    private fun playlistResponse(request: RecordedRequest, recordedUntil: Long): MockResponse {
        val window = checkNotNull(FrameWindow.fromPlaylist(request.url.toString()))
        val files = (window.start until minOf(window.end, recordedUntil) step 10).toList()
        if (files.isEmpty()) return json("{}", 404)
        val clips = files.joinToString("\n#EXT-X-DISCONTINUITY\n") { "#EXTINF:10,\n$it.ts" }
        return MockResponse.Builder().body("#EXTM3U\n#EXT-X-TARGETDURATION:10\n$clips\n#EXT-X-ENDLIST\n").build()
    }

    private fun coverageResponse(request: RecordedRequest, recordedUntil: Long): MockResponse {
        val after = request.url.queryParameter("after")!!.toLong()
        val before = request.url.queryParameter("before")!!.toLong()
        val files = (after until minOf(before, recordedUntil) step 10).toList()
        val spans = files.joinToString { """{"start_time":$it,"end_time":${it + 10},"duration":10000}""" }
        return json("""{"codecs_compatible":true,"spans":[],"timelines":{"auto":[$spans],"main":[$spans],"sub":[]}}""")
    }

    private fun assertTimelineClockIn(range: LongRange) {
        val state = compose.onNodeWithContentDescription("Timeline").fetchSemanticsNode()
            .config[SemanticsProperties.StateDescription]
        val validClocks = range.map { formatClock(it.toDouble()) }
        assertTrue("Playhead clock must be in $range (was $state)", validClocks.any { it in state })
    }

    @Test
    fun timelineCrossesTwoBoundariesAndDropsPriorItems() {
        val clockSeconds = AtomicLong(openedAt)
        val secondEnd = initialEnd + MIN_EXTENSION_SECONDS
        val thirdEnd = secondEnd + MIN_EXTENSION_SECONDS
        val recordedUntil = AtomicLong(thirdEnd)
        val players = mutableListOf<ExoPlayer>()
        val tsPaths = CopyOnWriteArrayList<String>()

        setupLiveTimeline(clockSeconds, recordedUntil, players, tsPaths = tsPaths)
        val player = players.single()
        val states = CopyOnWriteArrayList<Int>()
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                states += playbackState
            }
        }
        compose.runOnIdle {
            player.addListener(listener)
            clockSeconds.set(secondEnd + LIVE_EDGE_SECONDS)
            player.seekTo(player.duration - 3_000L)
        }
        compose.awaitMain(what = "window 2 prefetched and pre-buffered") {
            tsPaths.any { it.endsWith("/$initialEnd.ts") } && player.mediaItemCount == 2 && player.currentMediaItemIndex == 0
        }
        states.clear()
        compose.awaitMain(timeoutMs = 10_000L, what = "first crossing drops window 1") {
            player.currentMediaItem?.localConfiguration?.uri?.path ==
                "/vod/driveway/start/$initialEnd/end/$secondEnd/index.m3u8" &&
                player.mediaItemCount == 1 &&
                player.currentMediaItemIndex == 0 &&
                player.playbackState == Player.STATE_READY
        }
        assertFalse("First crossing must not hit STATE_ENDED: $states", Player.STATE_ENDED in states)

        compose.runOnIdle {
            clockSeconds.set(thirdEnd + LIVE_EDGE_SECONDS)
            player.seekTo(player.duration - 3_000L)
        }
        compose.awaitMain(what = "window 3 prefetched and pre-buffered") {
            tsPaths.any { it.endsWith("/$secondEnd.ts") } && player.mediaItemCount == 2 && player.currentMediaItemIndex == 0
        }
        states.clear()
        compose.awaitMain(timeoutMs = 10_000L, what = "second crossing drops window 2") {
            player.currentMediaItem?.localConfiguration?.uri?.path ==
                "/vod/driveway/start/$secondEnd/end/$thirdEnd/index.m3u8" &&
                player.mediaItemCount == 1 &&
                player.currentMediaItemIndex == 0 &&
                player.playbackState == Player.STATE_READY &&
                player.playWhenReady
        }
        compose.runOnIdle { player.removeListener(listener) }
        assertFalse("Second crossing must not hit STATE_ENDED: $states", Player.STATE_ENDED in states)
        assertEquals("Single player across all three windows", 1, players.size)
        assertTimelineClockIn(secondEnd..thirdEnd)
    }

    @Test
    fun timelineRestoresPositionWithPrefetchedItemQueued() {
        val restoration = StateRestorationTester(compose)
        val clockSeconds = AtomicLong(openedAt)
        val extendedEnd = initialEnd + MIN_EXTENSION_SECONDS
        val recordedUntil = AtomicLong(extendedEnd)
        val players = mutableListOf<ExoPlayer>()

        setupLiveTimeline(clockSeconds, recordedUntil, players, restoration = restoration)
        val initialPlayer = players.single()
        compose.runOnIdle {
            clockSeconds.set(extendedEnd + LIVE_EDGE_SECONDS)
            initialPlayer.seekTo(20_000L)
        }
        compose.awaitMain(what = "window 2 queued while playing inside last 25 s of window 1") {
            initialPlayer.mediaItemCount == 2 &&
                initialPlayer.currentMediaItemIndex == 0 &&
                initialPlayer.currentPosition >= 20_000L &&
                initialPlayer.playbackState == Player.STATE_READY
        }
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()

        restoration.emulateSavedInstanceStateRestore()
        compose.awaitMain(what = "restored player keeps position in window 1 instead of resetting to 0") {
            players.size == 2 && players.last().playbackState == Player.STATE_READY
        }
        val restored = players.last()
        compose.runOnIdle {
            assertEquals(
                "Saved playTo and extendedEnd stay consistent on restore",
                "/vod/driveway/start/$windowStart/end/$initialEnd/index.m3u8",
                restored.currentMediaItem?.localConfiguration?.uri?.path,
            )
            assertTrue(
                "Restore must preserve position near 20 s rather than jumping to 0 (was ${restored.currentPosition})",
                restored.currentPosition >= 18_000L,
            )
        }
        assertTimelineClockIn((windowStart + 18)..initialEnd)
        compose.awaitMain(what = "restored player prefetches window 2 again") {
            restored.mediaItemCount == 2 && restored.currentMediaItemIndex == 0
        }
        compose.runOnIdle { restored.seekTo(restored.duration - 2_000L) }
        compose.awaitMain(timeoutMs = 10_000L, what = "restored player crosses cleanly into window 2") {
            restored.currentMediaItem?.localConfiguration?.uri?.path ==
                "/vod/driveway/start/$initialEnd/end/$extendedEnd/index.m3u8" &&
                restored.mediaItemCount == 1 &&
                restored.currentMediaItemIndex == 0
        }
    }

    @Test
    fun timelinePrefetchCoverage502BacksOffWithoutRequestBurst() {
        val clockSeconds = AtomicLong(openedAt)
        val extendedEnd = initialEnd + MIN_EXTENSION_SECONDS
        val recordedUntil = AtomicLong(extendedEnd)
        val players = mutableListOf<ExoPlayer>()
        val failedTailReads = CopyOnWriteArrayList<Long>()

        setupLiveTimeline(
            clockSeconds,
            recordedUntil,
            players,
            coverageOverride = { request ->
                val after = request.url.queryParameter("after")!!.toLong()
                if (after >= initialEnd) {
                    failedTailReads += after
                    json("{}", 502)
                } else {
                    null
                }
            },
        )
        val player = players.single()
        compose.runOnIdle {
            clockSeconds.set(extendedEnd + LIVE_EDGE_SECONDS)
            player.seekTo(10_000L)
        }
        compose.awaitMain(what = "first failed prefetch coverage read") { failedTailReads.size == 1 }

        // Wall clock advances every second during the 8 s backoff: zero extra requests may fire.
        repeat(6) {
            clockSeconds.incrementAndGet()
            compose.mainClock.advanceTimeBy(1_000)
            compose.waitForIdle()
        }
        assertEquals("Backoff suppresses retries during the first 6 s", 1, failedTailReads.size)

        // After the 8 s backoff, exactly one retry runs, fails with 502, and stops further prefetching.
        clockSeconds.incrementAndGet()
        compose.mainClock.advanceTimeBy(3_000)
        compose.awaitMain(what = "single backoff retry runs after 8 s") { failedTailReads.size == 2 }
        repeat(12) {
            clockSeconds.incrementAndGet()
            compose.mainClock.advanceTimeBy(1_000)
            compose.waitForIdle()
        }
        assertEquals("No further prefetch retries after second 502 failure", 2, failedTailReads.size)

        // Reaching the natural end makes at most one final ended-path attempt and then stops cleanly.
        compose.runOnIdle { player.seekTo(player.duration - 100L) }
        compose.awaitMain(what = "natural end stops cleanly after final attempt") {
            player.playbackState == Player.STATE_ENDED && failedTailReads.size == 3
        }
        repeat(3) {
            clockSeconds.incrementAndGet()
            compose.mainClock.advanceTimeBy(1_000)
            compose.waitForIdle()
        }
        assertEquals("Bounded total coverage reads with no burst", 3, failedTailReads.size)
    }

    @Test
    fun timelineSeekWhilePrefetchedItemQueuedWorksForInWindowAndScrub() {
        val clockSeconds = AtomicLong(openedAt)
        val extendedEnd = initialEnd + MIN_EXTENSION_SECONDS
        val recordedUntil = AtomicLong(extendedEnd)
        val players = mutableListOf<ExoPlayer>()

        setupLiveTimeline(clockSeconds, recordedUntil, players)
        val player = players.single()
        compose.runOnIdle {
            clockSeconds.set(extendedEnd + LIVE_EDGE_SECONDS)
            player.seekTo(20_000L)
        }
        compose.awaitMain(what = "window 2 queued before seeking") {
            player.mediaItemCount == 2 && player.currentMediaItemIndex == 0
        }

        // Seeking earlier inside window 1 stays on window 1 with the queued item intact.
        compose.runOnIdle { player.seekTo(5_000L) }
        compose.awaitMain(what = "in-window seek updates position without dropping window 1") {
            player.currentPosition in 4_000L..12_000L && player.currentMediaItemIndex == 0
        }
        assertEquals(2, compose.runOnIdle { player.mediaItemCount })

        // Jumping to an earlier review outside window 1 replaces the two-item playlist cleanly.
        compose.onNodeWithText("Earlier event").performScrollTo().performClick()
        val earlierStart = windowStart - 120 - 5
        compose.awaitMain(what = "scrub to earlier event replaces queued playlist") {
            player.currentMediaItem?.localConfiguration?.uri?.path ==
                "/vod/driveway/start/$earlierStart/end/$initialEnd/index.m3u8" &&
                player.mediaItemCount == 1 &&
                player.currentMediaItemIndex == 0
        }
    }

    @Test
    fun timelineOutagePauseAndResumeWithPrefetchedItemQueued() {
        val clockSeconds = AtomicLong(openedAt)
        val extendedEnd = initialEnd + MIN_EXTENSION_SECONDS
        val recordedUntil = AtomicLong(extendedEnd)
        val configDown = AtomicBoolean(false)
        val players = mutableListOf<ExoPlayer>()
        val harness = PlayerTestHarness()

        val vm = setupLiveTimeline(
            clockSeconds,
            recordedUntil,
            players,
            wrapPlayer = harness::wrap,
            configDown = configDown,
        )
        val player = harness.real
        compose.runOnIdle {
            clockSeconds.set(extendedEnd + LIVE_EDGE_SECONDS)
            player.seekTo(18_000L)
        }
        compose.awaitMain(what = "window 2 queued before outage") {
            player.mediaItemCount == 2 && player.currentMediaItemIndex == 0 && player.playbackState == Player.STATE_READY
        }
        compose.mainClock.advanceTimeBy(300)
        compose.waitForIdle()
        val positionBeforeOutage = compose.runOnIdle { player.currentPosition }

        // Confirmed outage while buffering pauses cleanly without discarding the queued playlist.
        configDown.set(true)
        compose.runOnIdle { vm.refreshCamerasSilently() }
        compose.awaitMain { vm.hasUnreachableCameraLoad }
        compose.runOnIdle { harness.notifyState(Player.STATE_BUFFERING) }
        compose.awaitMain(what = "outage pauses player with two items still queued") {
            player.playbackState == Player.STATE_IDLE &&
                player.mediaItemCount == 2 &&
                player.currentMediaItemIndex == 0
        }
        compose.awaitText("Can't reach Frigate")

        // Server returns: resumes from saved position in window 1 and crosses into window 2.
        configDown.set(false)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10_500))
        compose.waitForIdle()
        compose.awaitMain(what = "outage recovery resumes window 1 at saved position") {
            !vm.hasUnreachableCameraLoad &&
                player.playbackState == Player.STATE_READY &&
                player.currentMediaItemIndex == 0 &&
                player.currentPosition >= positionBeforeOutage - 2_000L
        }
        compose.onNodeWithText("Can't reach Frigate").assertDoesNotExist()
        compose.runOnIdle { player.seekTo(player.duration - 2_000L) }
        compose.awaitMain(timeoutMs = 10_000L, what = "resumed player crosses cleanly into queued window 2") {
            player.currentMediaItem?.localConfiguration?.uri?.path ==
                "/vod/driveway/start/$initialEnd/end/$extendedEnd/index.m3u8" &&
                player.mediaItemCount == 1 &&
                player.currentMediaItemIndex == 0
        }
    }
}
