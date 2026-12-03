package com.jtn.frigateviewer.data

import com.jtn.frigateviewer.ui.offsetRange
import com.jtn.frigateviewer.ui.validationError
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.junit4.MockWebServerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    fun aPageIsKeptInTheServersOrderAndTheNextOneStartsAfterItsLastRow() = runTest {
        val api = FrigateApi(buildHttpClient(null, null), server.server.url("/nvr/").toString())
        server.server.enqueue(
            MockResponse.Builder().body(
                """[
            {"id":"new","name":"Door/Clip","video_path":"/media/frigate/exports/Door Clip.mp4","date":20},
            {"id":"old","camera":"front","date":10,"in_progress":true}
        ]""",
            ).build(),
        )
        val page = api.exportPage(limit = 2)
        val pages = ExportPages().plus(page, limit = 2)
        assertEquals(listOf("new", "old"), pages.rows.map { it.id })
        assertEquals(listOf(ExportStatus.READY, ExportStatus.PREPARING), pages.rows.map { it.status })
        assertEquals("old", pages.cursor?.id)
        assertTrue(pages.more)
        assertEquals("Door_Clip.mp4", pages.rows.first().fileName)
        assertEquals("/nvr/exports/Door%20Clip.mp4", api.exportUrl(pages.rows.first()).encodedPath)
        assertEquals("/nvr/api/exports?limit=2", server.server.takeRequest().target)

        server.server.enqueue(MockResponse.Builder().body("[]").build())
        val last = pages.plus(api.exportPage(pages.cursor, limit = 2), limit = 2)
        assertEquals("/nvr/api/exports?limit=2&before=10.0&before_id=old", server.server.takeRequest().target)
        assertFalse(last.more)
        assertEquals("An empty page keeps the cursor", "old", last.cursor?.id)
    }

    @Test
    fun aPageWithNoDateOrMoreRowsThanAskedForIsTheLast() {
        // Newest first, as the server sends them.
        val dated = (3 downTo 1).map { ExportInfo("e$it", date = it.toDouble()) }
        assertFalse("More rows than asked for", ExportPages().plus(dated, limit = 2).more)
        val undated = ExportPages().plus(listOf(dated[0], ExportInfo("undated")), limit = 2)
        assertFalse("A last row with no date has no cursor", undated.more)
        val first = ExportPages().plus(dated.take(2), limit = 2)
        assertTrue(first.more)
        val merged = first.merged(mapOf("e3" to null, "e1" to dated[2]))
        assertEquals(listOf("e2", "e1"), merged.rows.map { it.id })
        assertEquals("Merging leaves the cursor", "e2", merged.cursor?.id)
    }

    @Test
    fun anExportInProgressIsReadAgainAndOneThatVanishedIsFailedOnlyWhenItsJobSaysSo() = runTest {
        val api = FrigateApi(buildHttpClient(null, null), server.server.url("/nvr/").toString())
        val expired = ExportInfo("expired", camera = "porch", date = 19.0, inProgress = true)
        val dropped = ExportInfo("dropped", camera = "porch", date = 18.0, inProgress = true)
        val making = ExportInfo("making", camera = "porch", date = 17.0, inProgress = true)
        server.server.enqueue(MockResponse.Builder().code(404).body("{}").build())
        server.server.enqueue(MockResponse.Builder().body("""{"status":"failed"}""").build())
        server.server.enqueue(MockResponse.Builder().code(404).body("{}").build())
        server.server.enqueue(MockResponse.Builder().code(404).body("{}").build())
        val ready = """{"id":"making","date":17,"in_progress":false,"video_path":"/a.mp4"}"""
        server.server.enqueue(MockResponse.Builder().body(ready).build())

        val now = api.exportsNow(listOf(expired, dropped, making))

        assertEquals(ExportStatus.FAILED, now.getValue("expired")?.status)
        assertTrue(now.getValue("expired")!!.failedJob)
        assertTrue("dropped" in now)
        assertNull(now.getValue("dropped"))
        assertEquals(ExportStatus.READY, now.getValue("making")?.status)
        assertEquals(
            listOf(
                "/nvr/api/exports/expired",
                "/nvr/api/jobs/export/expired",
                "/nvr/api/exports/dropped",
                "/nvr/api/jobs/export/dropped",
                "/nvr/api/exports/making",
            ),
            List(5) { server.server.takeRequest().url.encodedPath },
        )
    }
}
