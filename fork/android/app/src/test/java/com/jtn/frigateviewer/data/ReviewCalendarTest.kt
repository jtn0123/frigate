package com.jtn.frigateviewer.data

import com.jtn.frigateviewer.ui.ReviewSearch
import com.jtn.frigateviewer.ui.ReviewStore
import com.jtn.frigateviewer.ui.SearchInputs
import com.jtn.frigateviewer.ui.json
import com.jtn.frigateviewer.ui.title
import com.jtn.frigateviewer.withinDeadline
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ReviewCalendarTest {
    @get:Rule val server = MockWebServerRule()
    private val api get() = FrigateApi(buildHttpClient(null, null), server.server.url("/").toString())
    private val zone = ZoneId.of("America/Los_Angeles")
    private val day = LocalDate.of(2026, 3, 8)
    private val window = DayWindow.of(day, zone)
    private val requests = CopyOnWriteArrayList<RecordedRequest>()

    private fun respond(reply: (RecordedRequest) -> MockResponse) {
        server.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                return reply(request)
            }
        }
    }

    @Test
    fun rollingDayKeepsItsLowerBoundWhenPagingBySeverity() = runBlocking {
        val now = 200_000L
        val cutoff = now - 86_400
        val recent = ReviewItem("recent", "yard", now - 30.0, severity = "alert", thumbPath = "t")
        val old = recent.copy(id = "old", startTime = cutoff - 60.0, endTime = cutoff - 30.0)
        respond { req ->
            val url = req.url
            val rows = when {
                url.queryParameter("severity") == "detection" -> emptyList()
                url.queryParameter("before") == null -> listOf(recent)
                url.queryParameter("after") == cutoff.toString() -> listOf(recent)
                else -> listOf(recent, old)
            }
            json(Json.encodeToString(rows))
        }
        val store = ReviewStore(this, limit = 1, clock = { now * 1000 }) {}
        store.refresh(api)!!.join()
        assertNull(requests.first().url.queryParameter("after"))
        assertEquals(cutoff.toString(), requests.single { it.url.queryParameter("before") != null }.url.queryParameter("after"))
        assertEquals(listOf(recent), store.filtered)
    }

    @Test
    fun reconnectAfterFiveMinutesKeepsExpandedRollingRowsUntilManualRefresh() = runBlocking {
        var elapsed = 0L
        val now = 200_000L
        val rows = (1..50).map { ReviewItem("r$it", "yard", now - it.toDouble(), severity = "alert", thumbPath = "t") }
        respond { req ->
            val query = req.url
            val before = query.queryParameter("before")?.toDouble() ?: Double.POSITIVE_INFINITY
            val matches = rows.filter { it.startTime < before && query.queryParameter("severity") != "detection" }
            json(Json.encodeToString(matches.take(query.queryParameter("limit")!!.toInt())))
        }
        val store = ReviewStore(this, limit = 2, clock = { now * 1000 + elapsed }, elapsed = { elapsed }) {}
        withinDeadline("refresh review page") { store.refresh(api)!!.join() }
        val initial = store.filtered
        withinDeadline("showOlder review page") { store.listFetches.showOlder(api)!!.join() }
        val expanded = store.filtered
        assertTrue(expanded.size > initial.size)
        elapsed += com.jtn.frigateviewer.ui.FULL_EVERY_MS + 1
        withinDeadline("refreshRecent review page") { store.refreshRecent(api)!!.join() }
        assertEquals(expanded, store.filtered)
        withinDeadline("showOlder review page") { store.listFetches.showOlder(api)!!.join() }
        assertTrue(store.filtered.size > expanded.size)
        withinDeadline("refresh review page") { store.refresh(api)!!.join() }
        assertEquals(initial, store.filtered)
    }

    @Test
    fun countsAreCalendarDaysInTheSameZoneAndCameraAsThePicker() = runBlocking {
        respond { json("""{"last24Hours":{"total_alert":99},"other":{},"$day":{"total_alert":2,"total_detection":3}}""") }
        assertEquals(23 * 3600L, window.before - window.after)
        assertEquals(25 * 3600L, DayWindow.of(LocalDate.of(2026, 11, 1), zone).let { it.before - it.after })
        val counts = api.dayCounts(zone, "yard")
        assertEquals(setOf(day), counts.keys)
        assertEquals(listOf(5, 2, 3), Severity.entries.map { counts.getValue(day).count(it) })
        assertEquals(zone.id, requests.single().url.queryParameter("timezone"))
        assertEquals("yard", requests.single().url.queryParameter("cameras"))
    }

    @Test
    fun oldDayPublishesImmediatelyAndKeepsItsOwnMarksBoundsAndCache() = runBlocking {
        val wait = CountDownLatch(1)
        val release = CountDownLatch(1)
        val start = window.after.toDouble()
        fun row(id: String, time: Double, severity: String) =
            ReviewItem(id, "yard", time, endTime = time + 30, severity = severity, thumbPath = "t")
        val first = listOf(row("first", start + 42, "alert"), row("second", start + 40, "alert"))
        var status = 200
        respond { req ->
            when {
                req.url.encodedPath.endsWith("/viewed") -> json("{}")
                status != 200 -> json("{}", status)
                req.url.queryParameter("severity") == "detection" -> {
                    wait.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    json(Json.encodeToString(listOf(row("det", start + 50, "detection"))))
                }
                req.url.queryParameter(
                    "severity",
                ) == "alert" -> json(Json.encodeToString(listOf(first.last(), row("prior", start - 10, "alert"))))
                else -> json(Json.encodeToString(first))
            }
        }
        val store = ReviewStore(this, limit = 2) {}
        val api = api
        store.calendar.selectDay(api, day, day.plusDays(2), zone)
        try {
            withContext(Dispatchers.IO) { assertTrue(wait.await(10, TimeUnit.SECONDS)) }
            assertEquals(first, store.filtered)
            assertTrue(store.listFetches.capped)
            store.markReviewed(api, first)!!.join()
        } finally {
            release.countDown()
        }
        withinDeadline("selected day refresh") { while (store.listFetches.refreshing) yield() }
        assertTrue(store.filtered.all { it.reviewed })
        assertEquals(listOf("first", "second"), store.filtered.map { it.id })
        assertEquals(1, store.counts.detections)
        assertTrue(store.forCamera("yard").isEmpty())
        requests.filter { it.url.encodedPath == "/api/review" }.forEach {
            assertEquals(window.after.toString(), it.url.queryParameter("after"))
            assertTrue(it.url.queryParameter("before")!!.toDouble() <= window.before)
        }
        status = 503
        store.listFetches.refresh(api)!!.join()
        assertTrue(store.listFetches.status.cachedAt != null)
        assertEquals(2, store.filtered.size)
        status = 403
        store.listFetches.refresh(api)!!.join()
        assertEquals(Remote.Failed(Failure.Forbidden), store.listReviews)
        store.calendar.onForeground(day.plusDays(2))
        assertEquals(day, store.calendar.pickedDay)
        store.calendar.onForeground(day.plusDays(3))
        assertNull(store.calendar.pickedDay)
    }

    @Test
    fun theLongDayUsesAllItsHoursAndCapsRequestsWhileKeepingLiveUpdates() = runBlocking {
        val fall = LocalDate.of(2026, 11, 1)
        val start = DayWindow.of(fall, zone).after
        val rows = (1..40).map { ReviewItem("r$it", "yard", start + it.toDouble(), severity = "alert", thumbPath = "t") }
        respond { request ->
            val url = request.url
            val until = url.queryParameter("before")!!.toDouble()
            val page = if (url.queryParameter("severity") == "detection") {
                emptyList()
            } else {
                rows.asReversed()
                    .filter { it.startTime < until }.take(url.queryParameter("limit")!!.toInt())
            }
            json(Json.encodeToString(page))
        }
        val store = ReviewStore(this, limit = 2) {}
        store.calendar.selectDay(api, fall, fall, zone)
        withinDeadline("selected day refresh") { while (store.listFetches.refreshing) yield() }
        assertEquals(DAY_PAGE_LIMIT, requests.size)
        assertTrue(store.listFetches.capped)
        assertTrue(store.filtered.size > 2)
        store.upsert(rows.last().copy(id = "live"))
        assertTrue(store.filtered.any { it.id == "live" })
        store.upsert(rows.first().copy(id = "yesterday", startTime = start - 1.0))
        assertFalse(store.filtered.any { it.id == "yesterday" })
        val firstBatch = store.filtered.map { it.id }.toSet()
        val nextRequest = requests.size
        store.listFetches.showOlder(api)!!.join()
        assertTrue(requests[nextRequest].url.queryParameter("before")!!.toDouble() < DayWindow.of(fall, zone).before)
        assertTrue(store.filtered.map { it.id }.containsAll(firstBatch))
        withinDeadline("last review page") { while (store.listFetches.pageLimitReached) store.listFetches.showOlder(api)!!.join() }
        assertEquals(rows.map { it.id }.toSet() + "live", store.filtered.map { it.id }.toSet())
        assertNull(store.listFetches.showOlder(api))
        store.calendar.denied(Remote.Failed(Failure.Forbidden))
        assertEquals(Remote.Failed(Failure.Forbidden), store.listReviews)
    }

    @Test
    fun olderRetriesBothSeverityCursorsAcrossTiesWithoutRepeatingTheFirstPage() = runBlocking {
        val rows = (0 until 70).map {
            ReviewItem(
                "r$it",
                "yard",
                window.after + (it / 6).toDouble(),
                severity = if (it % 2 == 0) "alert" else "detection",
                thumbPath = "t",
            )
        }
        var status = 200
        respond { req ->
            val query = req.url
            val before = query.queryParameter("before")!!.toDouble()
            val severity = query.queryParameter("severity")
            val page = rows.filter { it.startTime < before && (severity == null || it.severity == severity) }
                .sortedWith(compareBy<ReviewItem> { it.severity }.thenByDescending { it.startTime })
                .take(query.queryParameter("limit")!!.toInt())
            if (status == 200) json(Json.encodeToString(page)) else json("{}", status)
        }
        val store = ReviewStore(this, limit = 2) {}
        store.severity = Severity.ALL
        val api = api
        store.calendar.selectDay(api, day, day, zone)
        val source = store.listFetches
        withinDeadline("selected day refresh") { while (source.refreshing) yield() }
        val first = store.filtered
        status = 503
        source.showOlder(api)!!.join()
        assertEquals(first, store.filtered)
        val retryAt = requests.last().url
        status = 200
        val retry = requests.size
        source.showOlder(api)!!.join()
        assertEquals(retryAt, requests[retry].url)
        withinDeadline("last review page") { while (source.pageLimitReached) source.showOlder(api)!!.join() }
        assertEquals(rows.size, store.filtered.size)
        assertEquals(rows.map { it.id }.toSet(), store.filtered.map { it.id }.toSet())
        assertEquals(1, requests.count { it.url.queryParameter("severity") == null })
        assertTrue(requests.all { it.url.queryParameter("after") == window.after.toString() })
    }

    @Test
    fun malformedOptionalDetailsLeaveTheRecordReadable() {
        fun item(extra: String): ReviewData = frigateJson.decodeFromString(extra)
        assertNull(item("""{"metadata":false,"sub_labels":{"unexpected":1}}""").summary)
        assertTrue(item("""{"sub_labels":{"unexpected":1}}""").names.isEmpty())
        val data =
            item("""{"sub_labels":[[" Justin ",0.98],"Justin",null,{},5,"ABC123"],"metadata":{"shortSummary":" ","title":"A delivery"}}""")
        assertEquals(listOf("Justin", "ABC123"), data.names)
        assertEquals("A delivery", data.summary)
        assertEquals(
            "Person: Justin, ABC123",
            ReviewItem("1", "yard", 1.0, severity = "alert", thumbPath = "t", data = data.copy(objects = listOf("person"))).title(),
        )
        fun found(
            extra: String,
        ) = frigateJson.decodeFromString<TrackedObject>("""{"id":"e","camera":"yard","label":"car","start_time":1,$extra}""")
        val car = found(""""sub_label":"Van","data":{"recognized_license_plate":"ABC123","description":" A van parks " }""")
        assertEquals("Car: Van, ABC123", car.title(emptySet()))
        assertEquals("A van parks", car.description)
        val logo = found(""""sub_label":"amazon","data":{"attributes":[{"label":"amazon"}]}""")
        assertEquals("Car · amazon", logo.title(emptySet()))
        val config = FrigateApi.parseConfig("""{"models":[{"all_attributes":["amazon"]}],"model":{"attributes_map":{"car":["ups"]}}}""")
        assertEquals(setOf("amazon", "ups"), config.objectAttributes)
        val edited = ReviewItem(
            "r",
            "yard",
            1.0,
            severity = "alert",
            thumbPath = "t",
            data = item("""{"objects":["car"],"sub_labels":["amazon"]}"""),
        )
        assertEquals("Car · amazon", edited.title(config.objectAttributes))
        assertEquals("Car · amazon", found(""""sub_label":"amazon"""").title(config.objectAttributes))
        assertNull(found(""""sub_label":0.3,"data":[]""").description)
        assertEquals("Car", found(""""data":null""").title(emptySet()))
    }

    @Test
    fun showMoreKeepsEveryTimestampTieAndRetriesAtTheSameCursor() = runBlocking {
        val rows = (0 until 212).map {
            ReviewItem("r$it", "yard", if (it < 208) 55.25 else 52.0, severity = if (it % 3 == 0) "alert" else "detection", thumbPath = "t")
        }
        var status = 200
        respond { request ->
            val url = request.url
            if (status != 200) {
                json("{}", status)
            } else {
                val severity = url.queryParameter("severity")
                val result = rows.filter {
                    (severity == null || it.severity == severity) &&
                        it.startTime < url.queryParameter("before")!!.toDouble()
                }
                    .sortedWith(compareBy<ReviewItem> { it.severity }.thenByDescending { it.startTime })
                    .take(url.queryParameter("limit")!!.toInt())
                json(Json.encodeToString(result))
            }
        }
        val search = ReviewSearch(this) {}
        search.inputs = SearchInputs(cameras = setOf("yard"))
        val api = api
        search.run(api)!!.join()
        fun hits() = (search.results as Remote.Ready).value
        assertEquals(200, hits().reviews.size)
        status = 503
        search.more(api)!!.join()
        assertTrue(hits().hasMore)
        assertTrue(search.notice != null)
        status = 200
        search.more(api)!!.join()
        assertEquals(rows.map { it.id }.toSet(), hits().reviews.map { it.id }.toSet())
        assertEquals(rows.size, hits().reviews.size)
        assertFalse(hits().hasMore)
        assertNull(search.more(api))
        assertTrue(requests.all { it.url.queryParameter("cameras") == "yard" })
    }

    @Test
    fun semanticSearchStopsAtBothSourcesCandidateLimit() = runBlocking {
        respond {
            json(Json.encodeToString((0 until SEARCH_LIMIT).map { TrackedObject("e$it", "yard", "car", it.toDouble()) }))
        }
        val search = ReviewSearch(this) {}
        search.inputs = SearchInputs(query = "van")
        search.run(api)!!.join()
        val hits = (search.results as Remote.Ready).value
        assertEquals(200, hits.objects.size)
        assertFalse(hits.hasMore)
        assertNull(search.more(api))
        assertEquals(1, requests.size)
    }
}
