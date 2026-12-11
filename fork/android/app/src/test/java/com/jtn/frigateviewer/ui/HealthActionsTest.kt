package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.CameraHealth
import com.jtn.frigateviewer.data.CameraHealthStatus
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.HealthHistoryRange
import com.jtn.frigateviewer.data.HealthHistoryStatus
import com.jtn.frigateviewer.data.HealthService
import com.jtn.frigateviewer.data.HealthVerdict
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ServerHealth
import com.jtn.frigateviewer.data.VerdictStatus
import com.jtn.frigateviewer.data.buildHttpClient
import com.jtn.frigateviewer.data.parseHealth
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.RecordedRequest
import mockwebserver3.junit4.MockWebServerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class HealthActionsTest {
    @get:Rule val serverRule = MockWebServerRule()

    private val healthJson = javaClass.classLoader!!.getResource("health.json")!!.readText()
    private val historyJson = javaClass.classLoader!!.getResource("health_history.json")!!.readText()
    private val zone = ZoneId.systemDefault()
    private val fixedNow = 1730140805_000L

    private fun labels(name: String): String = when (name) {
        "front_porch" -> "Front porch"
        "back_yard" -> "Back yard"
        "side_gate" -> "Side gate"
        "shed_cam" -> "Shed cam"
        else -> name
    }

    @Test
    fun buildsPlainTextReportForAdminAndViewerWithoutUrlsIpsOrTokens() {
        val adminHealth = parseHealth(healthJson)
        val adminReport = buildHealthReport(adminHealth, ::labels, { it.english() }, fixedNow, zone)
        assertTrue(adminReport.contains("Frigate Server health"))
        assertTrue(adminReport.contains("Frigate 0.18.4-abc123"))
        assertTrue(adminReport.contains("Status: 1 problem, 2 things need attention"))
        assertTrue(adminReport.contains("Issues:"))
        assertTrue(adminReport.contains("- Front porch is offline"))
        assertTrue(adminReport.contains("- Side gate has an unstable connection"))
        assertTrue(adminReport.contains("- Coral detector is slow (62.4 ms per frame)"))
        assertTrue(adminReport.contains("Cameras:"))
        assertTrue(adminReport.contains("- Back yard: Working · 5 of 5 fps · recording"))
        assertTrue(adminReport.contains("- Shed cam: Turned off"))
        assertNoSensitiveData(adminReport)

        val viewerHealth = adminHealth.copy(
            role = "viewer",
            limited = true,
            verdict = HealthVerdict(VerdictStatus.OK, 0, 0, emptyList()),
            cameras = listOf(adminHealth.cameras.first { it.name == "back_yard" }.copy(cpuPercent = null, storage = null)),
        )
        val viewerReport = buildHealthReport(viewerHealth, ::labels, { it.english() }, fixedNow, zone)
        assertTrue(viewerReport.contains("Status: Everything is working"))
        assertFalse(viewerReport.contains("Issues:"))
        assertTrue(viewerReport.contains("- Back yard: Working"))
        assertFalse(viewerReport.contains("Front porch"))
        assertNoSensitiveData(viewerReport)
    }

    private fun assertNoSensitiveData(report: String) {
        assertFalse("Must not contain http URLs", "http://" in report || "https://" in report || "rtsp://" in report)
        assertFalse("Must not contain IPv4 addresses", Regex("\\b\\d{1,3}(?:\\.\\d{1,3}){3}\\b").containsMatchIn(report))
        assertFalse("Must not contain tokens or cookies", "frigate_token" in report || "Bearer " in report)
        assertFalse("Must not contain ffmpeg command lines", "ffmpeg" in report)
    }

    @Test
    fun serverDisplayHostAndSystemPageUrlStripCredentialsAndQueries() {
        assertEquals("nvr.lan", serverDisplayHost("https://admin:secret@nvr.lan:8971/frigate?token=123#top"))
        assertEquals("192.168.1.5", serverDisplayHost("192.168.1.5:5000"))
        assertEquals("", serverDisplayHost("   "))

        assertEquals(
            "https://nvr.lan:8971/system",
            systemPageUrl("https://admin:secret@nvr.lan:8971/?token=abc#frag"),
        )
        assertEquals(
            "https://example.com/frigate/system",
            systemPageUrl("https://user:pw@example.com/frigate/"),
        )
        assertEquals("http://nvr.lan:5000/system", systemPageUrl("nvr.lan:5000"))
        assertNull(systemPageUrl(""))
    }

    @Test
    fun settingsHealthSummaryTextCoversEveryVerdictAndUncachedStates() {
        val base = parseHealth(healthJson)
        assertEquals("Uptime, load, detectors and cameras", settingsHealthSummaryText(Remote.Loading).english())
        assertEquals("Uptime, load, detectors and cameras", settingsHealthSummaryText(Remote.Failed(Failure.Offline)).english())
        assertEquals("1 problem, 2 warnings", settingsHealthSummaryText(Remote.Ready(base)).english())
        assertEquals(
            "Everything is working",
            settingsHealthSummaryText(
                Remote.Ready(base.copy(verdict = HealthVerdict(VerdictStatus.OK, 0, 0, emptyList()))),
            ).english(),
        )
        assertEquals(
            "Some details are missing",
            settingsHealthSummaryText(
                Remote.Ready(
                    base.copy(
                        verdict = HealthVerdict(VerdictStatus.OK, 0, 0, emptyList()),
                        unavailable = listOf("storage_usages"),
                    ),
                ),
            ).english(),
        )
        assertEquals(
            "1 problem",
            settingsHealthSummaryText(
                Remote.Ready(base.copy(verdict = HealthVerdict(VerdictStatus.PROBLEM, 1, 0, emptyList()))),
            ).english(),
        )
        assertEquals(
            "2 warnings",
            settingsHealthSummaryText(
                Remote.Ready(base.copy(verdict = HealthVerdict(VerdictStatus.WARNING, 0, 2, emptyList()))),
            ).english(),
        )
        assertEquals(
            "Frigate is starting up",
            settingsHealthSummaryText(
                Remote.Ready(base.copy(verdict = HealthVerdict(VerdictStatus.STARTING, 0, 0, emptyList()))),
            ).english(),
        )
        assertEquals(
            "Cannot tell right now",
            settingsHealthSummaryText(
                Remote.Ready(base.copy(verdict = HealthVerdict(VerdictStatus.UNKNOWN, 0, 0, emptyList()))),
            ).english(),
        )
    }

    @Test
    fun cameraHealthNoticeShowsOnlyForProblemAndWarningCameras() {
        val base = parseHealth(healthJson)
        val extra = base.copy(
            cameras = base.cameras + listOf(
                CameraHealth("starting_cam", CameraHealthStatus.STARTING),
                CameraHealth("unknown_cam", CameraHealthStatus.UNKNOWN),
            ),
        )
        assertNull(cameraHealthNotice(Remote.Loading, "front_porch", fixedNow, zone))
        assertNull(cameraHealthNotice(Remote.Ready(extra), "back_yard", fixedNow, zone))
        assertNull(cameraHealthNotice(Remote.Ready(extra), "shed_cam", fixedNow, zone))
        assertNull(cameraHealthNotice(Remote.Ready(extra), "starting_cam", fixedNow, zone))
        assertNull(cameraHealthNotice(Remote.Ready(extra), "unknown_cam", fixedNow, zone))
        assertNull(cameraHealthNotice(Remote.Ready(extra), "missing_cam", fixedNow, zone))

        val problem = cameraHealthNotice(Remote.Ready(extra), "front_porch", fixedNow, zone)
        assertNotNull(problem)
        assertEquals(CameraHealthStatus.PROBLEM, problem!!.status)
        assertTrue(problem.text.english().startsWith("Offline"))

        val warning = cameraHealthNotice(Remote.Ready(extra), "side_gate", fixedNow, zone)
        assertNotNull(warning)
        assertEquals(CameraHealthStatus.WARNING, warning!!.status)
        assertEquals("Unstable connection · 7 freezes in the last hour", warning.text.english())
    }

    @Test
    fun historyHolderFetchesAtFiveMinuteCadenceOnRangeChangeAndRefresh() = runTest {
        val requests = AtomicInteger(0)
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.incrementAndGet()
                val range = request.url.queryParameter("range") ?: "24h"
                return MockResponse.Builder().body(historyJson.replace("\"24h\"", "\"$range\"")).build()
            }
        }
        val api = FrigateApi(buildHttpClient(null, null), serverRule.server.url("/").toString())
        val clock = AtomicLong(1_000L)
        val holder = HealthHistoryHolder(backgroundScope, clock::get)

        val job = launch { holder.follow(api) }
        runCurrent()
        // Wait for IO fetch to complete
        while (holder.history == null) {
            Thread.sleep(10)
            runCurrent()
        }
        assertEquals(1, requests.get())
        assertEquals(HealthHistoryStatus.OK, holder.history!!.status)
        assertTrue(holder.hasUsableHistory)

        // Switching to 1h fetches once; switching back to cached 24h within 5 minutes does not fetch.
        holder.selectRange(HealthHistoryRange.ONE_HOUR, api)!!.join()
        assertEquals(2, requests.get())
        assertEquals(HealthHistoryRange.ONE_HOUR, holder.history!!.range)
        assertNull(holder.selectRange(HealthHistoryRange.TWENTY_FOUR_HOURS, api))
        assertEquals(2, requests.get())

        // Pull to refresh forces an immediate fetch.
        holder.refreshNow(api).join()
        assertEquals(3, requests.get())

        // Advancing virtual time past 5 minutes triggers the next periodic fetch.
        clock.addAndGet(HealthHistoryHolder.HISTORY_REFRESH_MS)
        advanceTimeBy(HealthHistoryHolder.HISTORY_REFRESH_MS + 100)
        runCurrent()
        while (requests.get() < 4) {
            Thread.sleep(10)
            runCurrent()
        }
        assertEquals(4, requests.get())

        job.cancel()
        holder.reset()
        assertNull(holder.history)
        assertFalse(holder.hasUsableHistory)
        assertEquals(HealthHistoryRange.TWENTY_FOUR_HOURS, holder.range)
    }

    @Test
    fun restartHolderSendsOnceClearsOnStartingAndReportsErrorsWithoutRetry() = runTest {
        val postCalls = AtomicInteger(0)
        var statusCode = 200
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "POST" && request.url.encodedPath == "/api/restart") {
                    postCalls.incrementAndGet()
                    return MockResponse.Builder().code(statusCode).body("{}").build()
                }
                return MockResponse.Builder().code(404).build()
            }
        }
        val api = FrigateApi(buildHttpClient(null, null), serverRule.server.url("/").toString())
        val clock = AtomicLong(10_000L)
        val holder = HealthRestartHolder(backgroundScope, onSessionLost = {}, nowMillis = clock::get)

        holder.restart(api, currentUptimeSeconds = 5_000L)!!.join()
        assertEquals(1, postCalls.get())
        assertEquals(RestartState.Restarting, holder.state)
        assertNull("Duplicate restart ignored while restarting", holder.restart(api, currentUptimeSeconds = 5_000L))
        assertEquals(1, postCalls.get())

        // Same uptime does not clear Restarting; STARTING verdict clears it.
        val base = parseHealth(healthJson)
        holder.onHealthUpdated(base.copy(service = HealthService(uptimeSeconds = 5_015L)))
        assertEquals(RestartState.Restarting, holder.state)
        holder.onHealthUpdated(
            base.copy(
                verdict = HealthVerdict(VerdictStatus.STARTING, 0, 0, emptyList()),
                service = HealthService(uptimeSeconds = 12L),
            ),
        )
        assertEquals(RestartState.Idle, holder.state)

        // Failure shows error without auto-retry.
        statusCode = 500
        holder.restart(api, currentUptimeSeconds = 12L)!!.join()
        assertEquals(2, postCalls.get())
        assertTrue(holder.state is RestartState.Failed)

        // Lower uptime clears Restarting even if verdict already transitioned past STARTING.
        statusCode = 200
        holder.restart(api, currentUptimeSeconds = 3_000L)!!.join()
        assertEquals(RestartState.Restarting, holder.state)
        holder.onHealthUpdated(
            base.copy(
                verdict = HealthVerdict(VerdictStatus.OK, 0, 0, emptyList()),
                service = HealthService(uptimeSeconds = 180L),
            ),
        )
        assertEquals(RestartState.Idle, holder.state)

        holder.reset()
        assertEquals(RestartState.Idle, holder.state)
    }

    @Test
    fun historyHolderIgnoresErrorsAndPreservesCachedSeries() = runTest {
        var mode = "ok"
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (mode) {
                "ok" -> MockResponse.Builder().code(200).body(historyJson).build()
                "500" -> MockResponse.Builder().code(500).body("{}").build()
                "bad_json" -> MockResponse.Builder().code(200).body("{not json").build()
                else -> MockResponse.Builder().code(404).body("{}").build()
            }
        }
        val api = FrigateApi(buildHttpClient(null, null), serverRule.server.url("/").toString())
        val clock = AtomicLong(1_000L)
        val holder = HealthHistoryHolder(backgroundScope, clock::get)

        holder.refreshNow(api).join()
        assertEquals(HealthHistoryStatus.OK, holder.history!!.status)

        // Server 500 and invalid JSON degrade silently and keep the previously cached series.
        mode = "500"
        holder.refreshNow(api).join()
        assertEquals(HealthHistoryStatus.OK, holder.history!!.status)

        mode = "bad_json"
        holder.refreshNow(api).join()
        assertEquals(HealthHistoryStatus.OK, holder.history!!.status)

        // 404 yields unavailable status cleanly.
        mode = "404"
        holder.refreshNow(api).join()
        assertEquals(HealthHistoryStatus.UNAVAILABLE, holder.history!!.status)
    }
}
