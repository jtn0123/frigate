package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.buildHttpClient
import com.jtn.frigateviewer.nextRequest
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
    fun missingSummariesLimitCalendarFallbackWhileKnownRecordingsCanBeOlder() {
        val today = LocalDate.of(2025, 3, 4)
        assertEquals(today, previousReviewDate(null, null, today))
        assertEquals(today.minusDays(30), previousReviewDate(null, today.minusDays(29), today))
        assertNull(previousReviewDate(null, today.minusDays(30), today))
        val old = today.minusDays(100)
        assertEquals(old, previousReviewDate(listOf(old), today, today))
    }

    @Test
    fun scopesSummariesByCameraAndDateAndRetriesRefreshFailures() = runTest {
        val api = FrigateApi(buildHttpClient(null, null), server.server.url("/").toString())
        var elapsed = 0L
        val days = ReviewRecordingDays(backgroundScope, { elapsed }) {}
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
        server.server.nextRequest()
        assertEquals("front", server.server.nextRequest().url.queryParameter("cameras"))
        elapsed += FULL_EVERY_MS
        server.server.enqueue(json("""{"$today":true}"""))
        days.load(api, camera)!!.join()
        assertEquals(listOf(today), days[camera])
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
