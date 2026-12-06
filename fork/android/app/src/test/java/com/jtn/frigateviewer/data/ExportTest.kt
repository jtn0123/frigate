package com.jtn.frigateviewer.data

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Waiting for a clip the server is cutting: its export job is polled where the
 * server has one, and the export itself is read once at the end. Runs on
 * virtual time, so the 2 second polls take no real time.
 */
class ExportTest {
    @get:Rule val serverRule = MockWebServerRule()

    private val done = """{"id": "front_1", "in_progress": false, "video_path": "/media/frigate/exports/front_1.mp4"}"""
    private val running = """{"id": "front_1", "in_progress": true, "video_path": ""}"""

    /** How often each path was asked for. */
    private val asked = ConcurrentHashMap<String, AtomicInteger>()

    private fun asked(path: String) = asked[path]?.get() ?: 0

    private fun api(job: (Int) -> MockResponse, export: (Int) -> MockResponse = { notFound }): FrigateApi {
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                val count = asked.getOrPut(path) { AtomicInteger() }.incrementAndGet()
                return when (path) {
                    "/api/jobs/export/front_1" -> job(count)
                    "/api/exports/front_1" -> export(count)
                    else -> notFound
                }
            }
        }
        return FrigateApi(buildHttpClient(null, null), serverRule.server.url("/").toString())
    }

    private fun job(status: String, error: String? = null) =
        MockResponse.Builder().body("""{"id": "front_1", "status": "$status", "error_message": ${error?.let { "\"$it\"" }}}""").build()

    private fun body(json: String) = MockResponse.Builder().body(json).build()

    private val notFound = MockResponse.Builder().code(404).body("""{"success": false, "message": "Job not found"}""").build()

    private suspend fun TestScope.await(api: FrigateApi, timeoutMs: Long = EXPORT_TIMEOUT_MS, resuming: Boolean = false): ExportInfo {
        val start = testScheduler.timeSource.markNow()
        return api.awaitExport("front_1", timeoutMs = timeoutMs, clock = { start.elapsedNow().inWholeMilliseconds }, resuming = resuming)
    }

    private suspend fun TestScope.failure(api: FrigateApi, timeoutMs: Long = EXPORT_TIMEOUT_MS) =
        runCatching { await(api, timeoutMs) }.exceptionOrNull()

    @Test
    fun theJobIsPolledAndTheExportReadOnceWhenItSucceeds() = runTest {
        val start = testScheduler.timeSource.markNow()
        val api = api(job = { if (it < 4) job("running") else job("success") }, export = { body(done) })
        assertEquals("/media/frigate/exports/front_1.mp4", await(api).videoPath)
        assertEquals(4, asked("/api/jobs/export/front_1"))
        assertEquals(1, asked("/api/exports/front_1"))
        assertEquals("the whole list of exports is never downloaded", 0, asked("/api/exports"))
        assertEquals("three polls apart", 3 * EXPORT_POLL_MS, start.elapsedNow().inWholeMilliseconds)
    }

    @Test
    fun aFailedJobEndsTheWaitWithTheServersReason() = runTest {
        val api = api(job = { if (it < 3) job("running") else job("failed", "No recordings found") })
        val error = failure(api)
        assertTrue(error is IOException)
        assertEquals(Failure.Export(ExportIssue.FAILED, "No recordings found"), (error as ExportException).failure)
        assertEquals(0, asked("/api/exports"))
    }

    @Test
    fun aJobThatVanishesWithoutAnExportEndsTheWait() = runTest {
        val api = api(job = { if (it < 3) job("running") else notFound }, export = { body(running) })
        assertEquals(Failure.Export(ExportIssue.STOPPED), (failure(api) as ExportException).failure)
        assertEquals(1, asked("/api/exports/front_1"))
    }

    @Test
    fun aSucceededJobWithoutItsExportEndsTheWait() = runTest {
        val api = api(job = { job("success") })
        assertEquals(Failure.Export(ExportIssue.STOPPED), (failure(api) as ExportException).failure)
    }

    @Test
    fun aFinishedJobsExportIsDownloadedEvenAfterTheJobIsDropped() = runTest {
        val api = api(job = { if (it < 3) job("running") else notFound }, export = { body(done) })
        assertEquals("/media/frigate/exports/front_1.mp4", await(api).videoPath)
        assertEquals(0, asked("/api/exports"))
    }

    @Test
    fun aServerWithoutJobStatusIsPolledByExportId() = runTest {
        val api = api(job = { notFound }, export = { if (it == 1) notFound else body(if (it == 2) running else done) })
        assertEquals("front_1", await(api).id)
        assertEquals(3, asked("/api/exports/front_1"))
        assertEquals(0, asked("/api/exports"))
    }

    @Test
    fun resumingAnExportTheServerNoLongerHasEndsAtOnce() = runTest {
        val api = api(job = { notFound })
        assertTrue(runCatching { await(api, resuming = true) }.exceptionOrNull() is ExportExpired)
        assertEquals("no second poll", 1, asked("/api/jobs/export/front_1"))
        assertEquals(1, asked("/api/exports/front_1"))
        assertEquals(0, asked("/api/exports"))
    }

    @Test
    fun aJobThatNeverFinishesTimesOut() = runTest {
        val api = api(job = { job("running") })
        val error = failure(api, timeoutMs = 5 * EXPORT_POLL_MS)
        assertEquals(Failure.Export(ExportIssue.TIMED_OUT), (error as ExportException).failure)
        assertEquals(5, asked("/api/jobs/export/front_1"))
    }
}
