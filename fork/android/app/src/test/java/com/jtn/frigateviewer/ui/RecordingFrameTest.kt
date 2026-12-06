package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.RecordingSpan
import com.jtn.frigateviewer.data.recordingFrame
import com.jtn.frigateviewer.data.recordingFrameUrl
import com.jtn.frigateviewer.data.vodUrl
import com.jtn.frigateviewer.nextRequest
import java.io.IOException
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.junit4.MockWebServerRule
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test

class RecordingFrameTest {
    @get:Rule val server = MockWebServerRule()
    private val api get() = FrigateApi(OkHttpClient(), server.server.url("/nvr/").toString())

    @Test
    fun pausedPositionCrossesAGapAndKeepsFractionalSecondsAndServerPrefix() = runBlocking {
        val jpg = byteArrayOf(-1, -40, 1, 2, -1, -39)
        server.server.enqueue(
            json(
                """{"timelines":{"auto":[
            {"start_time":100,"end_time":102,"duration":2000},{"start_time":110,"end_time":114,"duration":4000}]}}""",
            ),
        )
        server.server.enqueue(MockResponse.Builder().body(Buffer().write(jpg)).build())
        val window = checkNotNull(FrameWindow.fromPlaylist(api.vodUrl("porch", 100, 114)))
        val time = checkNotNull(window.frameTime(api, 2375, 6007))
        assertEquals(110.375, time, 0.0)
        assertArrayEquals(jpg, api.recordingFrame(window.camera, time))
        val coverage = server.server.nextRequest().url
        assertEquals("100", coverage.queryParameter("after"))
        assertEquals("114", coverage.queryParameter("before"))
        val picture = server.server.nextRequest().url
        assertEquals("/nvr/api/porch/recordings/110.375/snapshot.jpg", picture.encodedPath)
        assertNull(picture.query)
    }

    @Test
    fun aPlaylistWhoseLeadingMediaHasSinceExpiredUsesTheDisplayedFrame() = runBlocking {
        server.server.enqueue(json("""{"timelines":{"auto":[{"start_time":110,"end_time":114,"duration":4000}]}}"""))
        assertNull(FrameWindow("porch", 100, 114).frameTime(api, 2375, 6000))
        assertEquals(1, server.server.requestCount)
    }

    @Test
    fun onlyKnownFramesAreRequestedFromTheServer() {
        assertNull(FrameWindow.fromPlaylist(null))
        assertNull(FrameWindow.fromPlaylist("http://camera.invalid/exports/saved.mp4"))
        val clock = TimelineClock(100, 120, listOf(RecordingSpan(100.0, 108.0, 10000)))
        assertNull(clock.frameTimeAt(1750))
        assertEquals(100.25, clock.frameTimeAt(2250))
        assertNull(clock.frameTimeAt(10000))
        assertNull(TimelineClock(100, 120, emptyList()).frameTimeAt(100))
    }

    @Test
    fun thumbnailSizeIsOptionalAndEpochSecondsArePlainDecimals() {
        assertEquals(
            server.server.url("/nvr/api/front%20door/recordings/1700000000.125/snapshot.jpg?height=240").toString(),
            api.recordingFrameUrl("front door", 1700000000.125, 240),
        )
    }

    @Test
    fun aLoginPageOrTruncatedJpegIsNeverSavedAsAPicture() {
        for (bad in listOf("<html/>".toByteArray(), byteArrayOf(-1, -40, 1))) {
            server.server.enqueue(MockResponse.Builder().body(Buffer().write(bad)).build())
            assertThrows(IOException::class.java) { runBlocking { api.recordingFrame("porch", 100.0) } }
        }
    }

    @Test
    fun cameraTapStartsAtThatSecondIncludingKeyframePrerollAndNeverSkipsToALaterRecording() {
        assertEquals(2000L, momentOffset(100, 120, listOf(RecordingSpan(100.0, 108.0, 10000))))
        assertNull(momentOffset(100, 120, listOf(RecordingSpan(104.0, 108.0, 4000))))
        assertNull(momentOffset(100, 120, emptyList()))
    }
}
