package com.jtn.frigateviewer.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.RecordingSpan
import com.jtn.frigateviewer.data.ServerSettings
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.recordingSpans
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.SocketEffect
import mockwebserver3.junit4.MockWebServerRule
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Regression tests for in-place [Session] replacement in [TimelineScreen] after the
 * source-change reset moved into [androidx.compose.runtime.SideEffect].
 */
@RunWith(RobolectricTestRunner::class)
class TimelineSessionSwapTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val serverRule = MockWebServerRule()

    @get:Rule val temp = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val zone = ZoneId.systemDefault()
    private val day = LocalDate.of(2024, 3, 8)
    private val now = day.atTime(12, 0).atZone(zone).toEpochSecond()
    private val camera = Camera("driveway", "Driveway", 0, true, emptyMap(), 1280, 720)
    private val segment = checkNotNull(javaClass.getResource("/timeline/segment.ts")).readBytes()

    @After
    fun tearDown() = scope.cancel()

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

    private fun mountTimeline(
        entry: Overlay.Timeline,
        activeSession: State<Session?>,
        players: MutableList<ExoPlayer>,
        clockMs: () -> Long,
        readSpans: suspend (FrigateApi, String, Long, Long) -> List<RecordingSpan> = FrigateApi::recordingSpans,
        routes: (RecordedRequest) -> MockResponse?,
    ) {
        compose.showApp(
            serverRule.server,
            temp.root,
            scope,
            content = { vm ->
                val session = activeSession.value ?: vm.session
                if (session != null) {
                    CompositionLocalProvider(
                        LocalPlayerFactory provides { it.build().also(players::add) },
                        LocalClock provides clockMs,
                        LocalRecordingSpans provides readSpans,
                    ) {
                        Phone(false) { TimelineScreen(vm, session, camera, entry) }
                    }
                }
            },
            routes = routes,
        )
    }

    private fun baseTimelineRoute(path: String): MockResponse? = when (path) {
        "/api/fork/app/config" -> json("""{"cameras": {"driveway": {"friendly_name": "Driveway"}}}""")
        "/api/driveway/recordings/summary" -> json("""[{"day":"$day"}]""")
        "/api/review", "/api/review/activity/motion" -> json("[]")
        else -> null
    }

    private fun hlsPlaylist(): MockResponse = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "application/vnd.apple.mpegurl")
        .body(
            """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:30
            #EXT-X-MEDIA-SEQUENCE:0
            #EXTINF:30.0,
            seg.ts
            #EXT-X-ENDLIST
            """.trimIndent(),
        )
        .build()

    @Test
    fun inPlaceSessionSwapWhileGapIsShowingDoesNotStopFreshlyPreparedPlayer() {
        val spans = AtomicReference<List<Pair<Double, Double>>>(emptyList())
        val players = mutableListOf<ExoPlayer>()
        val vodRequests = CopyOnWriteArrayList<String>()
        val coverageRequests = CopyOnWriteArrayList<String>()
        val targetStart = now - 900
        val activeSession = mutableStateOf<Session?>(null)

        mountTimeline(
            entry = Overlay.Timeline("driveway", targetStart),
            activeSession = activeSession,
            players = players,
            clockMs = { (now + 86400 * 7) * 1000 },
        ) { request ->
            val path = request.url.encodedPath
            when {
                path.startsWith("/vod/") -> vodResponse(path, spans.get(), vodRequests)
                path.startsWith("/api/driveway/recordings") ->
                    coverageFor(spans.get(), request).also { coverageRequests += request.url.toString() }
                else -> baseTimelineRoute(path)
            }
        }
        compose.awaitText("No recordings on this day")
        assertEquals(1, players.size)
        assertEquals("Gap must stop the initial player", Player.STATE_IDLE, players.single().playbackState)

        // Footage is now present for the same window when the session is replaced in place.
        spans.set(listOf(targetStart.toDouble() to (targetStart + 600).toDouble()))
        val coverageBeforeSwap = coverageRequests.size
        val replacement = Session(ServerSettings(baseUrl = serverRule.server.url("/").toString()))
        compose.runOnIdle { activeSession.value = replacement }

        compose.awaitMain(what = "in-place session swap creates replacement player") { players.size == 2 }
        compose.awaitMain(what = "replacement session resolves footage and clears gap") {
            coverageRequests.size > coverageBeforeSwap &&
                compose.onAllNodes(hasText("No recordings on this day")).fetchSemanticsNodes().isEmpty()
        }
        compose.runOnIdle {
            assertNotEquals(
                "Stale gap must not stop the freshly prepared replacement player",
                Player.STATE_IDLE,
                players.last().playbackState,
            )
        }
        compose.awaitMain(what = "replacement player requests VOD for the window") {
            vodRequests.any { it.contains("/start/$targetStart/") }
        }
    }

    private fun vodResponse(path: String, spans: List<Pair<Double, Double>>, recordedVod: MutableList<String>): MockResponse {
        val window = checkNotNull(FrameWindow.fromPlaylist("http://localhost$path"))
        val hasFootage = spans.any { (start, end) -> end > window.start && start < window.end }
        return if (hasFootage) {
            MockResponse.Builder().onResponseStart(SocketEffect.Stall).build().also { recordedVod += path }
        } else {
            json("{}", 404)
        }
    }

    @Test
    fun inPlaceSessionSwapWhilePrefetchIsPendingDoesNotFetchStalePrefetchOnNewSession() {
        val openedAt = day.atTime(8, 38, 9).atZone(zone).toEpochSecond()
        val initialEnd = openedAt - LIVE_EDGE_SECONDS
        val windowStart = initialEnd - 30
        val clockSeconds = AtomicLong(openedAt)
        val players = mutableListOf<ExoPlayer>()
        val prefetchStarted = CompletableDeferred<Unit>()
        val holdPrefetch = CompletableDeferred<Unit>()
        val replacementSpansAfter = CopyOnWriteArrayList<Long>()
        val replacementRef = AtomicReference<FrigateApi?>(null)
        val activeSession = mutableStateOf<Session?>(null)

        mountTimeline(
            entry = Overlay.Timeline("driveway", windowStart, rolling = true),
            activeSession = activeSession,
            players = players,
            clockMs = { clockSeconds.get() * 1000 },
            readSpans = { api, cam, after, before ->
                if (api === replacementRef.get()) replacementSpansAfter += after
                if (api !== replacementRef.get() && after >= initialEnd) {
                    prefetchStarted.complete(Unit)
                    holdPrefetch.await()
                }
                api.recordingSpans(cam, after, before)
            },
        ) { request ->
            val path = request.url.encodedPath
            when {
                path.startsWith("/api/driveway/recordings") ->
                    coverageFor(listOf(windowStart.toDouble() to (initialEnd + 60).toDouble()), request)
                path.endsWith(".m3u8") -> if (replacementRef.get() != null) {
                    MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
                } else {
                    hlsPlaylist()
                }
                path.endsWith(".ts") -> MockResponse.Builder().body(Buffer().write(segment)).build()
                else -> baseTimelineRoute(path)
            }
        }

        compose.awaitMain(what = "initial rolling window loaded") {
            players.size == 1 && players.single().duration == 30_000L
        }
        // Advance the live clock so the player approaches the end and starts a prefetch while active.
        clockSeconds.set(openedAt + 60)
        compose.runOnIdle { players.single().seekTo(10_000L) }
        compose.awaitMain(what = "initial session starts prefetch") { prefetchStarted.isCompleted }

        val replacement = Session(ServerSettings(baseUrl = serverRule.server.url("/").toString()))
        replacementRef.set(replacement.api)
        try {
            compose.runOnIdle { activeSession.value = replacement }

            compose.awaitMain(what = "replacement session runs its normal window lookup") {
                players.size == 2 && replacementSpansAfter.contains(windowStart)
            }
            compose.waitForIdle()
            assertFalse(
                "Stale prefetchTargetEnd must not trigger a prefetch request on the replacement session",
                replacementSpansAfter.any { it >= initialEnd },
            )
        } finally {
            holdPrefetch.complete(Unit)
        }
    }

    @Test
    fun inPlaceSessionSwapResolvingSameGapBeforeNextFrameStopsReplacementPlayer() {
        val players = mutableListOf<ExoPlayer>()
        val targetStart = day.atStartOfDay(zone).toEpochSecond()
        val replacementLookups = CopyOnWriteArrayList<Long>()
        val replacementRef = AtomicReference<FrigateApi?>(null)
        val activeSession = mutableStateOf<Session?>(null)

        mountTimeline(
            entry = Overlay.Timeline("driveway", targetStart),
            activeSession = activeSession,
            players = players,
            clockMs = { (now + 86400 * 7) * 1000 },
            // Return synchronously so the replacement lookup writes the identical Gap(null) before frame 2 composes.
            readSpans = { api, _, after, _ ->
                if (api === replacementRef.get()) replacementLookups += after
                emptyList()
            },
        ) { request ->
            val path = request.url.encodedPath
            when {
                path.startsWith("/vod/") -> MockResponse.Builder().onResponseStart(SocketEffect.Stall).build()
                else -> baseTimelineRoute(path)
            }
        }
        compose.awaitText("No recordings on this day")
        assertEquals(1, players.size)
        assertEquals(Player.STATE_IDLE, players.single().playbackState)

        val replacement = Session(ServerSettings(baseUrl = serverRule.server.url("/").toString()))
        replacementRef.set(replacement.api)
        compose.runOnIdle { activeSession.value = replacement }

        compose.awaitMain(what = "replacement session resolves same gap") {
            players.size == 2 && replacementLookups.isNotEmpty()
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(
                "Gap effect must relaunch after source reset when replacement resolves to the same gap",
                Player.STATE_IDLE,
                players.last().playbackState,
            )
        }
    }

    private companion object {
        const val LIVE_EDGE_SECONDS = 30L
    }
}
