package com.jtn.frigateviewer.ui

import android.view.View
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.viewModelScope
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.data.AndroidMediaFiles
import com.jtn.frigateviewer.data.recordingSpans
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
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

/** A signed-in history trip through real Media3 HLS sources served only by MockWebServer. */
@RunWith(RobolectricTestRunner::class)
class TimelineHistoryTripTest {
    @get:Rule val compose = createComposeRule()

    @get:Rule val recorder = MockWebServerRule()

    @get:Rule val folder = TemporaryFolder()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val date = LocalDate.of(2024, 3, 8)
    private val midnight = date.atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
    private val edge = midnight + 7200
    private val dayEnd = date.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
    private var firstWindowOnly = false
    private val lastWindowRequested = CountDownLatch(1)
    private val playlistStarts = CopyOnWriteArrayList<Long>()
    private val nextCoverageRequested = CountDownLatch(1)
    private val releaseCoverage = CountDownLatch(1)
    private val coverageConsumed = CountDownLatch(1)

    // Ten seconds of synthetic blue H.264 video at 2 fps in an MPEG transport stream.
    private val segment = checkNotNull(javaClass.getResource("/timeline/segment.ts")).readBytes()
    private lateinit var root: View
    private lateinit var vm: AppViewModel
    private val exports = CopyOnWriteArrayList<String>()
    private val edgeCoverageReads = AtomicInteger()
    private lateinit var player: ExoPlayer

    @After
    fun close() {
        releaseCoverage.countDown()
        if (::vm.isInitialized) vm.viewModelScope.cancel()
        scope.cancel()
    }

    // Ten-second files throughout the day, with a one-minute outage just inside the second playlist.
    private fun recordings(start: Long, end: Long) = (start until end step 10).filterNot {
        it in edge + 120 until edge + 180 || (firstWindowOnly && it in edge until dayEnd)
    }

    private fun coverage(request: RecordedRequest): MockResponse {
        val start = request.url.queryParameter("after")!!.toLong()
        val end = request.url.queryParameter("before")!!.toLong()
        if (start == edge) {
            edgeCoverageReads.incrementAndGet()
            nextCoverageRequested.countDown()
            check(releaseCoverage.await(20, TimeUnit.SECONDS))
        }
        if (end == dayEnd) lastWindowRequested.countDown()
        val spans = recordings(start, end).joinToString { """{"start_time":$it,"end_time":${it + 10},"duration":10000}""" }
        return json("""{"codecs_compatible":true,"spans":[],"timelines":{"auto":[$spans],"main":[$spans],"sub":[]}}""")
    }

    private fun answer(request: RecordedRequest): MockResponse? {
        if (request.headers["Cookie"] != "frigate_token=history-fixture") return json("{}", 401)
        val path = request.url.encodedPath
        return when {
            path == "/api/fork/app/config" -> json("""{"cameras":{"driveway":{"friendly_name":"Driveway"}}}""")
            path == "/api/profile" -> json("""{"username":"viewer","role":"viewer","allowed_cameras":["driveway"]}""")
            path.endsWith("/summary") -> json(
                """[{"day":"$date","events":0,"hours":[]},{"day":"${date.plusDays(1)}","events":0,"hours":[]}]""",
            )
            path.endsWith("/coverage") -> coverage(request)
            path.endsWith(".m3u8") -> {
                val window = checkNotNull(FrameWindow.fromPlaylist(request.url.toString()))
                val files = recordings(window.start, window.end)
                if (files.size > 1080) return json("{}", 502)
                playlistStarts += window.start
                val clips = files.joinToString("\n#EXT-X-DISCONTINUITY\n") { "#EXTINF:10,\n$it.ts" }
                MockResponse.Builder().body("#EXTM3U\n#EXT-X-TARGETDURATION:10\n$clips\n#EXT-X-ENDLIST\n").build()
            }
            path.startsWith("/api/export/") -> {
                exports += "${request.method} $path"
                json("""{"export_id":"history-cut","status":"queued"}""", 202)
            }
            path == "/api/jobs/export/history-cut" -> json("""{"id":"history-cut","status":"running"}""")
            path.endsWith(".ts") -> MockResponse.Builder().body(Buffer().write(segment)).build()
            path == "/api/review/activity/motion" -> json("[]")
            else -> null
        }
    }

    private fun openOlderDay() {
        vm = compose.showApp(
            recorder.server,
            folder.root,
            scope,
            settings = { it.copy(username = "viewer", token = "history-fixture") },
            media = AndroidMediaFiles(ApplicationProvider.getApplicationContext()),
            content = { vm ->
                root = LocalView.current
                CompositionLocalProvider(
                    LocalPlayerFactory provides { it.build().also { opened -> player = opened } },
                    LocalRecordingSpans provides { api, camera, after, before ->
                        if (after == edge) currentCoroutineContext().job.invokeOnCompletion { coverageConsumed.countDown() }
                        api.recordingSpans(camera, after, before)
                    },
                ) { App(vm) }
            },
            routes = ::answer,
        )
        compose.runOnIdle { vm.nav.push(Overlay.Timeline("driveway", dayEnd)) }
        val resources = ApplicationProvider.getApplicationContext<android.content.Context>().resources
        val picker = hasText(dayLabel(date.plusDays(1)).resolve(resources)) and hasClickAction() and isEnabled()
        compose.awaitMain { compose.onAllNodes(picker).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(picker).performClick()
        compose.onNode(hasText(dayLabel(date).resolve(resources)) and hasAnyAncestor(isDialog())).performClick()
        compose.awaitMain(what = "two hours of older footage") { midnight in playlistStarts && player.duration == 7_200_000L }
    }

    private fun playToWindowBoundary() {
        compose.runOnIdle { player.seekTo(player.duration - 100) }
        compose.awaitMain(what = "coverage request for the next window") { nextCoverageRequested.count == 0L }
        compose.onNodeWithText(formatClock(edge.toDouble())).assertExists()
    }

    private fun tapPlayerPlay() {
        val button = root.rootView.findViewById<View>(androidx.media3.ui.R.id.exo_play_pause)
        assertTrue(checkNotNull(button).performClick())
    }

    private fun awaitSecondWindow() = compose.awaitMain(what = "handoff to the second playlist") {
        edge in playlistStarts && player.duration == 7_140_000L
    }

    @Test
    fun pausingDuringCoverageKeepsTheFirstPlaylistAtItsEndUntilPlayIsRequested() {
        openOlderDay()
        playToWindowBoundary()
        val pausedAt = compose.runOnIdle {
            player.pause()
            player.currentPosition
        }
        releaseCoverage.countDown()
        awaitCoverageConsumed()
        compose.runOnIdle {
            assertEquals(Player.STATE_ENDED, player.playbackState)
            assertEquals(pausedAt, player.currentPosition)
            assertEquals(midnight, FrameWindow.fromPlaylist(player.currentMediaItem?.localConfiguration?.uri.toString())?.start)
            tapPlayerPlay()
        }
        awaitSecondWindow()
        assertEquals("Play requests fresh coverage after the interrupted handoff", 2, edgeCoverageReads.get())
    }

    @Test
    fun seekingBackDuringCoverageKeepsTheSelectedPositionInTheFirstWindow() {
        openOlderDay()
        playToWindowBoundary()
        compose.runOnIdle { player.seekTo(90_000) }
        releaseCoverage.countDown()
        awaitCoverageConsumed()
        assertEquals(midnight, FrameWindow.fromPlaylist(player.currentMediaItem?.localConfiguration?.uri.toString())?.start)
        assertTrue(player.currentPosition in 90_000L until 120_000L)
    }

    @Test
    fun holdingAScrubDuringCoverageKeepsTheFirstWindowUntilRelease() {
        openOlderDay()
        playToWindowBoundary()
        val strip = compose.onNodeWithContentDescription("Timeline").performScrollTo()
        strip.performTouchInput {
            down(center)
            moveTo(center.copy(x = width * 0.25f))
        }
        releaseCoverage.countDown()
        awaitCoverageConsumed()
        assertEquals(midnight, FrameWindow.fromPlaylist(player.currentMediaItem?.localConfiguration?.uri.toString())?.start)
        strip.performTouchInput { up() }
        assertTrue(edge !in playlistStarts)
    }

    private fun awaitCoverageConsumed() {
        compose.awaitMain(what = "timeline to consume the held coverage result") { coverageConsumed.count == 0L }
        compose.waitForIdle()
    }

    @Test
    fun playDuringTheLastLookupRewindsWhenThereAreNoLaterRecordings() {
        firstWindowOnly = true
        openOlderDay()
        playToWindowBoundary()
        compose.runOnIdle { tapPlayerPlay() }
        releaseCoverage.countDown()
        compose.awaitMain(what = "requested replay in the first playlist") {
            lastWindowRequested.count == 0L && player.currentPosition < 30_000 && player.playWhenReady
        }
        assertEquals(midnight, FrameWindow.fromPlaylist(player.currentMediaItem?.localConfiguration?.uri.toString())?.start)
    }

    @Test
    fun playRewindsOnceCoverageConfirmsThereAreNoLaterRecordings() {
        firstWindowOnly = true
        openOlderDay()
        playToWindowBoundary()
        releaseCoverage.countDown()
        val client = checkNotNull(vm.session).client
        compose.awaitMain(what = "coverage through the end of the selected day") {
            lastWindowRequested.count == 0L && client.dispatcher.runningCalls().none { it.request().url.encodedPath.endsWith("/coverage") }
        }
        compose.runOnIdle {
            tapPlayerPlay()
            assertEquals(0L, player.currentPosition)
            assertEquals(midnight, FrameWindow.fromPlaylist(player.currentMediaItem?.localConfiguration?.uri.toString())?.start)
        }
    }

    @Test
    fun pastDayPlaysAcrossTheWindowAndExportsTheCutAtThePausedSeek() {
        openOlderDay()
        playToWindowBoundary()
        compose.runOnIdle {
            // Media3 shows Play at ENDED even while the automatic coverage lookup is in flight.
            val endedAt = player.currentPosition
            tapPlayerPlay()
            assertTrue(player.playWhenReady)
            assertEquals(endedAt, player.currentPosition)
        }
        releaseCoverage.countDown()
        awaitSecondWindow()
        assertEquals(listOf(midnight, edge), playlistStarts.filter { it in midnight..edge })
        val open = compose.onNodeWithContentDescription("Save clip").fetchSemanticsNode().config[SemanticsActions.OnClick]
        compose.runOnIdle {
            player.pause()
            player.seekTo(300_000)
            // Open in the same main-thread turn, before the next timeline clock tick.
            assertTrue(checkNotNull(open.action).invoke())
        }
        val shown = edge + 360 // Five minutes of media plus the one-minute outage.
        for (second in listOf(shown - 5, shown + 5)) {
            compose.onNode(hasText(formatClock(second.toDouble()), substring = true) and hasAnyAncestor(isDialog())).assertExists()
        }
        compose.onNodeWithText("Save").performClick()
        compose.awaitMain(what = "the recorder to accept the cut") { vm.clips.startedExports.contains("history-cut") }
        assertEquals(listOf("POST /api/export/driveway/start/${shown - 5}/end/${shown + 5}"), exports)
        compose.awaitText(formatClock(shown.toDouble()))
    }
}
