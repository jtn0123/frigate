package com.jtn.frigateviewer.data

import com.jtn.frigateviewer.nextRequest
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.junit4.MockWebServerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Replays the Python HTTP test's golden responses through the production client.
 * Android gate selection also triggers on docs/static/frigate-api.yaml.
 */
class ServerContractTest {
    @get:Rule val serverRule = MockWebServerRule()
    private val server get() = serverRule.server
    private val api by lazy { FrigateApi(buildHttpClient(null, null), server.url("/").toString()) }
    private val start = 1_700_000_000L
    private val camera = "front_door"
    private val day = LocalDate.of(2023, 11, 14)

    private fun reply(name: String) {
        val path = "/contract/$name." + if (name == "version") "txt" else "json"
        val body = requireNotNull(javaClass.getResource(path)) { path }.readText()
        server.enqueue(MockResponse.Builder().body(body).build())
    }

    private val requests by lazy {
        val fixture = requireNotNull(javaClass.getResource("/contract/requests.json"))
        frigateJson.decodeFromString<Map<String, Map<String, String>>>(fixture.readText())
    }

    @Test
    fun reviewRequestsMatchTheServerWindows() = runTest {
        val paths = requests.getValue("reviews")
        reply("reviews_rolling")
        reply("reviews_cursor")
        reply("reviews_after")
        reply("reviews_calendar")
        server.enqueue(MockResponse.Builder().code(404).build())

        api.reviewDay(limit = 3, window = null, rollingAfter = { start + 3600 - 86400 }) {}
        api.reviewPage(limit = 12, after = 0)
        val calendar = DayWindow.of(day.minusDays(1), ZoneOffset.UTC)
        api.reviewDay(limit = 12, window = calendar, rollingAfter = { error("Expected calendar bounds") }) {}

        val expected = listOf("rolling", "cursor", "after", "calendar").map(paths::getValue)
        assertEquals(expected, List(server.requestCount) { server.nextRequest().target })
    }

    @Test
    fun liveRequestsMatchTheStreamAdmissionContract() {
        val origin = server.url("/").toString().replaceFirst("http", "ws").removeSuffix("/")
        for ((stream, path) in requests.getValue("streams")) {
            assertEquals(origin + path, api.liveUrl(stream))
        }
    }

    @Test
    fun reviewsAndSearch() = runTest {
        reply("reviews")
        val review = api.reviews(Severity.ALERT, after = start - 10).single()
        assertEquals("review-id", review.id)
        assertEquals(camera, review.camera)
        assertEquals(start.toDouble(), review.startTime, 0.0)
        assertEquals((start + 20).toDouble(), review.endTime)
        assertEquals("/media/frigate/clips/review/view.webp", review.thumbPath)
        assertTrue(review.reviewed && review.isAlert)
        assertEquals(listOf("person"), review.data.objects)
        assertEquals(listOf("speech"), review.data.audio)
        assertEquals(listOf("event-id"), review.data.detections)
        assertEquals(listOf("porch"), review.data.zones)
        assertEquals(listOf("guest"), review.data.names)
        assertEquals("Arrival", review.data.summary)
        reply("review")
        assertEquals(review, api.review(review.id))
        reply("review_for_object")
        assertEquals(review, api.reviewForObject("event-id"))
        reply("review_summary")
        assertEquals(mapOf(day to DayCounts(1, 1)), api.dayCounts(ZoneOffset.UTC, camera))
        reply("mark_reviewed")
        api.markReviewed(listOf(review.id))
        reply("event")
        val event = api.trackedObject("event-id")
        assertEquals("event-id", event.id)
        assertEquals(camera, event.camera)
        assertEquals("person", event.label)
        assertEquals(start.toDouble(), event.startTime, 0.0)
        assertEquals((start + 20).toDouble(), event.endTime)
        assertEquals("Guest at door", event.description)
        assertEquals(listOf("SAMPLE"), event.plates)
        assertEquals(listOf("guest"), event.subLabels)
        assertEquals(listOf("face"), event.attributes)
        reply("search")
        assertEquals(event, api.searchDescriptions(SearchFilter(start - 10, start + 40, query = "guest")).single())
        reply("labels")
        assertEquals(listOf("person"), api.labels())
    }

    @Test
    fun exportLifecycle() = runTest {
        reply("start_export")
        val id = api.startExport(camera, start, start + 20, "Entrance")
        assertEquals("export-id", id)
        server.nextRequest()
        val paths = requests.getValue("exports")
        val expected = ExportInfo(id, "Entrance", camera, start.toDouble(), true, "/tmp/contract/export.mp4")
        reply("exports")
        assertEquals(listOf(expected), api.exportPage())
        assertEquals(paths.getValue("saved"), server.nextRequest().target)
        // The next page starts after the last row read; the server replays this request.
        reply("exports")
        api.exportPage(after = expected)
        assertEquals(paths.getValue("older"), server.nextRequest().target)
        reply("export")
        assertEquals(expected, api.exportInfo(id))
        assertEquals(paths.getValue("single"), server.nextRequest().target)
        reply("job")
        assertEquals(ExportJob("failed", "No frames", start.toDouble(), (start + 20).toDouble()), api.exportJob(id))
        reply("delete_export")
        api.deleteExport(id)
    }

    @Test
    fun boundedReviewRequestsMatchTheServer() = runTest {
        val paths = requests.getValue("reviews")
        reply("reviews_timeline")
        val marks = api.timelineEvents(camera, start - 10, start + 40)
        assertEquals(listOf("review-id", "detection-id", "new-detection"), marks.map { it.id })
        assertEquals(paths.getValue("timeline"), server.nextRequest().target)
        // A day page asks for the limit plus the rows tied where the last page ended, so this is the most it asks for.
        reply("reviews_largest")
        api.reviewPage(limit = FrigateApi.REVIEW_LIMIT * DAY_PAGE_LIMIT, after = 0)
        assertEquals(paths.getValue("largest"), server.nextRequest().target)
    }

    @Test
    fun recordingTimelineAndPtz() = runTest {
        val spans = listOf(
            RecordingSpan(start.toDouble(), (start + 10).toDouble(), 10_000),
            RecordingSpan((start + 15).toDouble(), (start + 25).toDouble(), 10_000),
        )
        reply("coverage")
        assertEquals(spans, api.recordingSpans(camera, start - 10, start + 40))
        server.enqueue(MockResponse.Builder().code(404).build())
        reply("recordings")
        assertEquals(spans, api.recordingSpans(camera, start - 10, start + 40))
        reply("recorded_days")
        assertEquals(listOf(day), api.recordedDays(camera, ZoneOffset.UTC))
        reply("motion")
        assertEquals(MotionBucket((start + 15).toDouble(), 100.0), api.motionActivity(camera, start - 10, start + 40, 5).last())
        reply("ptz")
        assertEquals(PtzInfo(true, true, listOf("Home")), api.ptzInfo(camera))
    }

    @Test
    fun configProfileAndHealth() = runTest {
        reply("viewer_config")
        val config = api.config()
        assertEquals(Camera(camera, "Front entrance", 7, true, mapOf("Main" to "entrance"), 1920, 1080, true), config.cameras.single())
        assertEquals(setOf("entrance"), config.liveStreams)
        assertEquals(90, config.refreshSeconds)
        assertTrue(config.semanticSearch)
        assertTrue(config.objectAttributes.containsAll(listOf("license_plate", "face")))
        server.enqueue(MockResponse.Builder().code(404).build())
        reply("config")
        assertEquals(config, api.config())
        reply("profile")
        assertEquals(Profile("admin", "admin", listOf(camera)), api.profile())
        reply("stats")
        val stats = api.stats()
        assertEquals(101113L, stats.uptimeSeconds)
        assertEquals("0.10.1", stats.version)
        assertEquals("0.11", stats.latestVersion)
        assertEquals(12.3, stats.cpuPercent)
        assertEquals(4.5, stats.memoryPercent)
        assertEquals(listOf(CameraStats(camera, 5.0, 4.0, 1.0, 3.0, false)), stats.cameras)
        assertEquals(listOf(GpuStats("gpu", 2.0, 3.0)), stats.gpus)
        assertTrue(DetectorStats("cpu1", 91.43) in stats.detectors)
        assertTrue(StorageStats("/dev/shm", 67.1, 16.6) in stats.storage)
        reply("health")
        val health = api.health()
        assertEquals(VerdictStatus.PROBLEM, health.verdict.status)
        assertEquals(2, health.verdict.problemCount)
        assertEquals(3, health.verdict.warningCount)
        assertEquals(
            setOf("camera", "system", "storage", "detector", "login"),
            health.verdict.issues.mapNotNull { it.kind }.toSet(),
        )
        assertEquals("0.18.4-contract", health.service.version)
        val cam = health.cameras.single()
        assertEquals(camera, cam.name)
        assertEquals(0.25, cam.ping!!.loss!!, 0.0)
        assertEquals(24, cam.states24h.size)
        assertEquals(86.5, health.detectors.single().loadPercent!!, 0.0)
        assertEquals(96.2, health.system!!.memPercent!!, 0.0)
        val storage = health.storage!!
        val recordings = storage.recordings!!
        assertEquals(5.4, recordings.daysCapacity!!, 0.0)
        assertEquals(7.0, recordings.daysConfigured!!, 0.0)
        assertTrue(storage.shm!!.ok!!)
        reply("version")
        assertEquals("0.17.0-contract", api.version())
    }
}
