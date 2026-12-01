package com.jtn.frigateviewer.data

import com.jtn.frigateviewer.ui.ReviewStore
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test

class BusyHistoryTest {
    @get:Rule val server = MockWebServerRule()

    private val alerts = (1..1_005).map { row("a$it", "alert", it.coerceAtLeast(10).toDouble(), "front") }
    private val detections = listOf(row("latest", "detection", 2000.0, "yard"), row("same", "detection", 2000.0, "yard"))

    private fun row(id: String, severity: String, start: Double, camera: String) =
        ReviewItem(id, camera, start, severity = severity, thumbPath = "t.webp")

    private fun api(): FrigateApi {
        server.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.url
                val severity = url.queryParameter("severity")
                val camera = url.queryParameter("cameras")
                val before = url.queryParameter("before")?.toDouble() ?: Double.POSITIVE_INFINITY
                val limit = url.queryParameter("limit")!!.toInt()
                val page = (alerts + detections).filter {
                    it.startTime < before && (severity == null || it.severity == severity) && (camera == null || it.camera == camera)
                }.sortedWith(compareBy<ReviewItem> { it.severity }.thenByDescending { it.startTime }).take(limit)
                return MockResponse.Builder().body(Json.encodeToString(page)).build()
            }
        }
        return FrigateApi(buildHttpClient(null, pin = null), server.server.url("/").toString())
    }

    @Test
    fun searchLimitsTheChronologicalMergeAndKeepsItsFilters() = runTest {
        val api = api()
        val filter = SearchFilter(after = 1, before = 3000, labels = setOf("car"))
        val results = api.searchReviews(filter)
        assertEquals(listOf("latest", "same", "a1005"), results.take(3).map { it.id })
        assertEquals(SEARCH_LIMIT, results.size)
        repeat(2) {
            val request = server.server.takeRequest().url
            assertEquals("car", request.queryParameter("labels"))
            assertEquals("3000", request.queryParameter("before"))
        }
        assertEquals(listOf("latest", "same"), api.searchReviews(filter.copy(cameras = setOf("yard"))).map { it.id })
    }

    @Test
    fun reviewPagesTheWholeDaySoCameraFiltersAndCountsIncludeBothSeverities() = runTest {
        val store = ReviewStore(backgroundScope) {}
        store.refresh(api())!!.join()
        assertEquals(1007, store.counts.all)
        assertFalse(store.capped)
        store.cameraFilter = "yard"
        store.severity = Severity.DETECTION
        assertEquals(listOf("latest", "same"), store.filtered.map { it.id })
        assertEquals(2, store.counts.detections)
        assertEquals("latest", store.summaries["yard"]?.latest?.id)
    }
}
