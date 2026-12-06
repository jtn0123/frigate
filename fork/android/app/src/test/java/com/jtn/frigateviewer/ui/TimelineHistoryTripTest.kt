package com.jtn.frigateviewer.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.jtn.frigateviewer.data.AndroidMediaFiles
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
    private val playlistStarts = CopyOnWriteArrayList<Long>()
    private val nextCoverageRequested = CountDownLatch(1)
    private val releaseCoverage = CountDownLatch(1)

    // Ten seconds of synthetic blue H.264 video at 2 fps in an MPEG transport stream.
    private val segment = checkNotNull(javaClass.getResource("/timeline/segment.ts")).readBytes()
    private lateinit var player: ExoPlayer

    @After
    fun close() {
        scope.cancel()
    }

    // Ten-second files throughout the day, with a one-minute outage just inside the second playlist.
    private fun recordings(start: Long, end: Long) = (start until end step 10).filterNot { it in edge + 120 until edge + 180 }

    private fun answer(request: RecordedRequest): MockResponse? {
        if (request.headers["Cookie"] != "frigate_token=history-fixture") return json("{}", 401)
        val path = request.url.encodedPath
        return when {
            path == "/api/fork/app/config" -> json("""{"cameras":{"driveway":{"friendly_name":"Driveway"}}}""")
            path == "/api/profile" -> json("""{"username":"viewer","role":"viewer","allowed_cameras":["driveway"]}""")
            path.endsWith("/summary") -> json(
                """[{"day":"$date","events":0,"hours":[]},{"day":"${date.plusDays(1)}","events":0,"hours":[]}]""",
            )
            path.endsWith("/coverage") -> {
                val start = request.url.queryParameter("after")!!.toLong()
                val end = request.url.queryParameter("before")!!.toLong()
                if (start == edge) {
                    nextCoverageRequested.countDown()
                    check(releaseCoverage.await(20, TimeUnit.SECONDS))
                }
                val spans = recordings(start, end).joinToString { """{"start_time":$it,"end_time":${it + 10},"duration":10000}""" }
                json("""{"codecs_compatible":true,"spans":[],"timelines":{"auto":[$spans],"main":[$spans],"sub":[]}}""")
            }
            path.endsWith(".m3u8") -> {
                val window = checkNotNull(FrameWindow.fromPlaylist(request.url.toString()))
                val files = recordings(window.start, window.end)
                if (files.size > 1080) return json("{}", 502)
                playlistStarts += window.start
                val clips = files.joinToString("\n#EXT-X-DISCONTINUITY\n") { "#EXTINF:10,\n$it.ts" }
                MockResponse.Builder().body("#EXTM3U\n#EXT-X-TARGETDURATION:10\n$clips\n#EXT-X-ENDLIST\n").build()
            }
            path.endsWith(".ts") -> MockResponse.Builder().body(Buffer().write(segment)).build()
            path == "/api/review/activity/motion" -> json("[]")
            else -> null
        }
    }

    @Test
    fun pastDayPlaysAcrossTheWindowAndOpensTheCutAtThePausedSeek() {
        val vm = compose.showApp(
            recorder.server,
            folder.root,
            scope,
            settings = { it.copy(username = "viewer", token = "history-fixture") },
            media = AndroidMediaFiles(ApplicationProvider.getApplicationContext()),
            content = { vm ->
                CompositionLocalProvider(LocalPlayerFactory provides { it.build().also { opened -> player = opened } }) { App(vm) }
            },
            routes = ::answer,
        )
        compose.runOnIdle { vm.nav.push(Overlay.Timeline("driveway", midnight + 86400)) }
        val resources = ApplicationProvider.getApplicationContext<android.content.Context>().resources
        val picker = hasText(dayLabel(date.plusDays(1)).resolve(resources)) and isEnabled()
        compose.awaitMain { compose.onAllNodes(picker).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(picker).performClick()
        compose.onNode(hasText(dayLabel(date).resolve(resources)) and hasAnyAncestor(isDialog())).performClick()
        compose.awaitMain(what = "two hours of older footage") { midnight in playlistStarts && player.duration == 7_200_000L }
        try {
            compose.runOnIdle { player.seekTo(player.duration - 100) }
            compose.awaitMain(what = "the clock at the end of the first playlist") { nextCoverageRequested.count == 0L }
            compose.onNodeWithText(formatClock(edge.toDouble())).assertExists()
        } finally {
            releaseCoverage.countDown()
        }
        compose.awaitMain(what = "automatic handoff to the second playlist") { edge in playlistStarts && player.duration == 7_140_000L }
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
        compose.onNodeWithText("Cancel").performClick()
        compose.awaitText(formatClock(shown.toDouble()))
    }
}
