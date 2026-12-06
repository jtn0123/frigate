package com.jtn.frigateviewer.data

import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.nextRequest
import com.jtn.frigateviewer.ui.ReviewStore
import com.jtn.frigateviewer.ui.uiText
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

    private fun api(rows: List<ReviewItem> = alerts + detections, onRequest: (RecordedRequest) -> Unit = {}): FrigateApi {
        server.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                onRequest(request)
                val url = request.url
                if (url.encodedPath == "/api/reviews/viewed") return MockResponse.Builder().body("{}").build()
                val severity = url.queryParameter("severity")
                val camera = url.queryParameter("cameras")
                val before = url.queryParameter("before")?.toDouble() ?: Double.POSITIVE_INFINITY
                val limit = url.queryParameter("limit")!!.toInt()
                val page = rows.filter {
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
            val request = server.server.nextRequest().url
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
        assertEquals(uiText(R.string.rev_partial_day), store.pageLimitNotice)
    }

    @Test
    fun fullRefreshKeepsTheDeeperCursorOnFailureAndRestartsRowsAndCursorTogetherOnSuccess() = runTest {
        val store = ReviewStore(backgroundScope, limit = 10) {}
        val api = api()
        store.refresh(api)!!.join()
        val first = store.filtered.map { it.id }
        store.fetches.showOlder(api)!!.join()
        val second = store.filtered.map { it.id }
        assertTrue(second.size > first.size)
        server.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse.Builder().code(503).build()
        }
        store.refresh(api)!!.join()
        assertEquals(second, store.filtered.map { it.id })
        val cursors = mutableListOf<Double>()
        val recovered = api { req -> req.url.queryParameter("before")?.toDouble()?.let(cursors::add) }
        store.fetches.showOlder(recovered)!!.join()
        assertEquals(Math.nextUp(alerts.single { it.id == second.last() }.startTime), cursors.first(), 0.0)
        assertTrue(store.filtered.size > second.size)
        store.refresh(recovered)!!.join()
        assertEquals(first, store.filtered.map { it.id })
        store.fetches.showOlder(recovered)!!.join()
        assertEquals(second, store.filtered.map { it.id })
    }

    @Test
    fun aWarmRefreshKeepsCompleteCountsAndOnlyRetainsRowsBeyondTheFetchedBoundary() = runBlocking {
        var now = 87_406_000L
        val store = ReviewStore(this, limit = 10, clock = { now }, elapsed = { now }) {}
        val old = row("tail", "alert", 1.0, "front")
        val expired = old.copy(id = "expires", endTime = 1008.0)
        val extended = expired.copy(id = "latest", severity = "detection")
        val ended = old.copy(id = "ended")
        val removed = old.copy(id = "deleted from fetched range", startTime = 1004.0)
        val absentDetection = old.copy(id = "removed detection", severity = "detection")
        server.server.enqueue(
            MockResponse.Builder().body(Json.encodeToString(listOf(old, expired, ended, removed, absentDetection, extended))).build(),
        )
        store.refresh(FrigateApi(buildHttpClient(null, null), server.server.url("/").toString()))!!.join()

        val reached = List(2) { CountDownLatch(1) }
        val release = List(2) { CountDownLatch(1) }
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val firstPageExpiry = alerts.last().copy(endTime = 1008.0)
        val job = store.refresh(
            api(alerts.dropLast(1) + firstPageExpiry + detections) {
                val i = reads.getAndIncrement() - 1
                if (i in reached.indices) {
                    reached[i].countDown()
                    check(release[i].await(10, TimeUnit.SECONDS))
                }
            },
        )!!
        try {
            withContext(Dispatchers.IO) { assertTrue(reached[0].await(10, TimeUnit.SECONDS)) }
            assertFalse(store.capped)
            assertEquals(null, store.pageLimitNotice)
            assertEquals(firstPageExpiry, store.byId(firstPageExpiry.id))
            now += 3000
            store.expire()
            store.upsert(ended.copy(endTime = 2.0))
            release[0].countDown()
            withContext(Dispatchers.IO) { assertTrue(reached[1].await(10, TimeUnit.SECONDS)) }
            assertEquals(null, store.byId(expired.id))
            assertEquals(null, store.byId(firstPageExpiry.id))
            assertEquals(null, store.byId(ended.id))
            assertEquals(detections.first(), store.byId(extended.id))
            assertEquals(old, store.byId(old.id))
            assertFalse(store.capped)
        } finally {
            release.forEach { it.countDown() }
        }
        job.join()
        assertTrue(store.capped)
        assertEquals(old, store.byId(old.id))
        for (gone in listOf(removed, expired, firstPageExpiry, ended, absentDetection)) assertEquals(null, store.byId(gone.id))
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
