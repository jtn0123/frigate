package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.buildHttpClient
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.test.runTest
import mockwebserver3.junit4.MockWebServerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class ReviewRecordingDaysTest {
    @get:Rule val server = MockWebServerRule()

    @Test
    fun scopesSummariesByCameraAndDateAndRetriesRefreshFailures() = runTest {
        val api = FrigateApi(buildHttpClient(null, null), server.server.url("/").toString())
        val days = ReviewRecordingDays(backgroundScope) {}
        val today = LocalDate.of(2025, 3, 4)
        val all = ReviewDayScope(null, today, ZoneOffset.UTC)
        val camera = all.copy(camera = "front")
        server.server.enqueue(json("""{"$today":true}"""))
        days.load(api, all)!!.join()
        assertNull(days.load(api, all))
        server.server.enqueue(json("{}"))
        days.load(api, camera)!!.join()
        assertEquals(listOf(today), days[all])
        assertEquals(emptyList<LocalDate>(), days[camera])
        server.server.takeRequest()
        assertEquals("front", server.server.takeRequest().url.queryParameter("cameras"))
        server.server.enqueue(json("{}", 503))
        days.load(api, all, refresh = true)!!.join()
        assertEquals(listOf(today), days[all])
        server.server.enqueue(json("{}"))
        days.load(api, all)!!.join()
        assertEquals(emptyList<LocalDate>(), days[all])
        server.server.enqueue(json("{}"))
        days.load(api, all.copy(today = today.plusDays(1)))!!.join()
        assertNull(days[all])
        assertNull(days[camera])
    }
}
