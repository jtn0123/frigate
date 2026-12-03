package com.jtn.frigateviewer.data

import com.jtn.frigateviewer.ui.offsetRange
import com.jtn.frigateviewer.ui.validationError
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.junit4.MockWebServerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class SavedExportsTest {
    @get:Rule val server = MockWebServerRule()

    private fun selectedRange(start: Long, end: Long, from: String, to: String, now: Long) =
        offsetRange(start, end, from, to)?.takeIf { it.validationError(now) == null }

    @Test
    fun signedSecondsAllowTrimmingAndExtendingButOnlyToOrderedRecordedTimes() {
        assertEquals(ClipRange(95, 125), selectedRange(100, 120, "-5", "+5", 200))
        assertEquals(ClipRange(104, 117), selectedRange(100, 120, "4", "-3", 200))
        assertEquals(ClipRange(0, 200), selectedRange(100, 100, "-100", "100", 200))
        assertNull(selectedRange(100, 120, "-101", "5", 200))
        assertNull(selectedRange(100, 120, "", "5", 200))
        assertNull(selectedRange(100, 120, "0", "999999999999", 200))
        assertNull(selectedRange(100, 120, "20", "0", 200))
        assertNull(selectedRange(100, 120, "21", "0", 200))
        assertEquals(ClipRange(100, 380), selectedRange(100, 120, "0", "260", 200))
        assertNull(selectedRange(100, 120, "0", "261", 200))
        assertEquals(ClipRange(100, 3700), selectedRange(100, 120, "0", "3580", 4000))
        assertNull(selectedRange(100, 120, "0", "3581", 4000))
    }

    @Test
    fun serverListSortsRecordingTimesAndReportsAnObservedFailedJob() = runTest {
        val api = FrigateApi(buildHttpClient(null, null), server.server.url("/nvr/").toString())
        val pending = ExportInfo("expired", camera = "porch", date = 19.0, inProgress = true)
        server.server.enqueue(
            MockResponse.Builder().body(
                """[
            {"id":"old","camera":"front","date":10,"in_progress":true},
            {"id":"new","name":"Door/Clip","video_path":"/media/frigate/exports/Door Clip.mp4","date":20}
        ]""",
            ).build(),
        )
        server.server.enqueue(MockResponse.Builder().body("""{"status":"failed"}""").build())
        val rows = api.savedExports(listOf(pending))
        assertEquals(listOf("new", "expired", "old"), rows.map { it.id })
        assertEquals(listOf(ExportStatus.READY, ExportStatus.FAILED, ExportStatus.PREPARING), rows.map { it.status })
        assertEquals("Door_Clip.mp4", rows.first().fileName)
        assertEquals("/nvr/exports/Door%20Clip.mp4", api.exportUrl(rows.first()).encodedPath)
        assertEquals("/nvr/api/exports?limit=100", server.server.takeRequest().target)
        assertEquals("/nvr/api/jobs/export/expired", server.server.takeRequest().url.encodedPath)
    }
}
