package com.jtn.frigateviewer.data

import com.jtn.frigateviewer.ui.ReviewStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class BusyHistoryTest {
    @get:Rule val server = MockWebServerRule()

    private val alerts = (1..1_005).map { row("a$it", "alert", it.coerceAtLeast(10).toDouble(), "front") }
    private val detections = listOf(row("latest", "detection", 2000.0, "yard"), row("same", "detection", 2000.0, "yard"))

    private fun row(id: String, severity: String, start: Double, camera: String) =
        ReviewItem(id, camera, start, severity = severity, thumbPath = "t.webp")

    private fun api(onRequest: (RecordedRequest) -> Unit = {}): FrigateApi {
        server.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                onRequest(request)
                val url = request.url
                if (url.encodedPath == "/api/reviews/viewed") return MockResponse.Builder().body("{}").build()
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
    fun firstPageIsReadableWhileOlderRequestsWaitAndTheRefreshHasAFixedBudget() = runBlocking {
        val waiting = CountDownLatch(1)
        val release = CountDownLatch(1)
        val store = ReviewStore(this, limit = 10) {}
        val api = api { request ->
            if (request.url.queryParameter("severity") == "detection") {
                waiting.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        val job = store.refresh(api)!!
        try {
            withContext(Dispatchers.IO) {
                assertTrue(waiting.await(5, TimeUnit.SECONDS))
            }
            assertEquals("a1005", store.filtered.first().id)
            assertEquals(10, store.counts.all)
            assertTrue(store.refreshing && store.capped)
            store.markReviewed(api, listOf(store.filtered.first()))!!.join()
            store.upsert(row("push", "detection", 3000.0, "side"))
        } finally {
            release.countDown()
        }
        job.join()
        assertEquals(DAY_PAGE_LIMIT + 1, server.server.requestCount) // Includes the mark.
        assertEquals("a1005", store.filtered.first().id)
        assertEquals("latest", store.forCamera("yard").first().id)
        assertTrue(store.filtered.first().reviewed)
        assertEquals("push", store.forCamera("side").single().id)
        assertTrue(store.capped && store.counts.all > 10)
    }

    @Test
    fun aLaterFailureKeepsVisibleRowsOnlyForCacheableErrors() = runTest {
        val api = FrigateApi(buildHttpClient(null, pin = null), server.server.url("/").toString())
        var now = 1000L
        val store = ReviewStore(backgroundScope, limit = 2, clock = { now }) {}
        val old = row("old", "alert", 1.0, "yard")
        val busy = alerts.takeLast(2)
        server.server.enqueue(MockResponse.Builder().body(Json.encodeToString(listOf(old))).build())
        store.refresh(api)!!.join()
        now = 2000L
        for (code in listOf(503, 403)) {
            server.server.enqueue(MockResponse.Builder().body(Json.encodeToString(busy)).build())
            server.server.enqueue(MockResponse.Builder().code(code).build())
            store.refresh(api)!!.join()
            if (code == 503) {
                assertEquals(listOf("a1005", "a1004", "old"), store.filtered.map { it.id })
                assertEquals(1000L, store.cachedAt)
            } else {
                assertEquals(Remote.Failed(Failure.Forbidden), store.reviews)
            }
        }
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
