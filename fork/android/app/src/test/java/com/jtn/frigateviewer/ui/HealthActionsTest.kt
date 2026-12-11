package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.CameraHealth
import com.jtn.frigateviewer.data.CameraHealthStatus
import com.jtn.frigateviewer.data.DetectorHealth
import com.jtn.frigateviewer.data.DetectorStatus
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.HealthIssue
import com.jtn.frigateviewer.data.HealthService
import com.jtn.frigateviewer.data.HealthVerdict
import com.jtn.frigateviewer.data.IssueSeverity
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.VerdictStatus
import com.jtn.frigateviewer.data.parseHealth
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class HealthActionsTest {
    private val healthJson = javaClass.classLoader!!.getResource("health.json")!!.readText()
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
    fun buildsRichReportWithMetadataOverviewRestartsViewerAndCachedMarkers() {
        val adminHealth = parseHealth(healthJson).let {
            it.copy(service = it.service.copy(restarts24h = 2))
        }
        val adminReport = buildHealthReport(
            health = adminHealth,
            cameraLabel = ::labels,
            resolve = { it.english() },
            nowMillis = fixedNow,
            cachedAtMillis = fixedNow - 120_000L,
            zone = zone,
            locale = Locale.US,
        )
        assertTrue(adminReport.contains("Frigate Server health"))
        assertTrue(adminReport.contains("Generated: "))
        assertTrue(adminReport.contains("Frigate 0.18.4-abc123"))
        assertTrue(adminReport.contains("Cached data (last updated "))
        assertTrue(adminReport.contains("Status: 1 problem, 2 things need attention"))
        assertTrue(adminReport.contains("Restarted 2 times in the last day"))
        assertTrue(adminReport.contains("Storage: Holds about 9.2 days of video. 924 GB of 1 TB used."))
        assertTrue(adminReport.contains("Detectors: Coral (Slower than usual: 62.4 ms (usual 9.1 ms) · 35% busy · 54°C)"))
        assertTrue(adminReport.contains("System: CPU 24% · Memory 41% · Up 3d 4h"))
        assertTrue(adminReport.contains("Issues:"))
        assertTrue(adminReport.contains("- Front porch is offline"))
        assertTrue(adminReport.contains("Cameras:"))
        assertTrue(adminReport.contains("- Back yard: Working · 5 of 5 fps · recording"))

        val viewerHealth = adminHealth.copy(
            role = "viewer",
            limited = true,
            verdict = HealthVerdict(VerdictStatus.OK, 0, 0, emptyList()),
            service = adminHealth.service.copy(restarts24h = 0),
            cameras = listOf(adminHealth.cameras.first { it.name == "back_yard" }.copy(cpuPercent = null, storage = null)),
        )
        val viewerReport = buildHealthReport(
            health = viewerHealth,
            cameraLabel = ::labels,
            resolve = { it.english() },
            nowMillis = fixedNow,
            zone = zone,
            locale = Locale.US,
        )
        assertTrue(viewerReport.contains("Showing the cameras you can see."))
        assertFalse(viewerReport.contains("Cached data"))
        assertFalse(viewerReport.contains("Restarted"))
        assertTrue(viewerReport.contains("Status: Everything is working"))
        assertFalse(viewerReport.contains("Front porch"))
    }

    @Test
    fun sanitizeReportTextRedactsSensitiveValuesAndPreservesNormalText() {
        val jwt = listOf("eyJhbGciOiJIUzI1NiJ9", "eyJzdWIiOiJhZG1pbiJ9", "sig123456789").joinToString(".")
        val mustRedact = listOf(
            "2001:db8::42",
            "2001:db8:0:1::42",
            "::1",
            "fe80::1%wlan0",
            "2001:0db8:85a3:0000:0000:8a2e:0370:7334",
            "192.168.1.50",
            "https://admin:hunter2@nvr.lan:8971/api",
            "rtsp://camuser:campass@10.0.0.42:554/stream1",
            "Bearer supersecrettoken99",
            "frigate_token=rawcookieval",
            jwt,
        )
        for (secret in mustRedact) {
            val cleaned = sanitizeReportText("prefix $secret suffix")
            assertFalse("Expected '$secret' to be redacted in '$cleaned'", secret in cleaned)
            assertTrue("Expected [redacted] marker in '$cleaned'", "[redacted]" in cleaned)
        }

        val mustKeep = listOf(
            "Frigate 0.18.4-abc123",
            "12:30",
            "12:30:45",
            "10:40 AM",
            "Dec 11, 2026",
            "9.2 days",
            "62.4 ms",
        )
        for (safe in mustKeep) {
            assertEquals("Expected '$safe' to stay intact", safe, sanitizeReportText(safe))
        }
    }

    @Test
    fun shareReportRedactsUrlsWithCredentialsIpsAndTokensFromEveryInputField() {
        val secretUrl = "https://admin:hunter2@192.168.1.50:8971/api"
        val rtspUrl = "rtsp://camuser:campass@10.0.0.42:554/stream1"
        val jwt = listOf("eyJhbGciOiJIUzI1NiJ9", "eyJzdWIiOiJhZG1pbiJ9", "sig123456789").joinToString(".")
        val ipv4 = "192.168.1.50"
        val ipv6 = "2001:db8::42"
        val scopedIpv6 = "fe80::1%wlan0"
        val bearer = "Bearer supersecrettoken99"
        val cookie = "frigate_token=rawcookieval"

        val base = parseHealth(healthJson)
        val tainted = base.copy(
            service = HealthService(version = "0.18.4 $secretUrl $jwt $ipv6", uptimeSeconds = 3_600L),
            verdict = HealthVerdict(
                status = VerdictStatus.PROBLEM,
                problemCount = 2,
                warningCount = 0,
                issues = listOf(
                    HealthIssue("offline", IssueSeverity.PROBLEM, "camera", "tainted_cam"),
                    // Put secrets before the final '/' so model_download_failed passes them to the sanitizer.
                    HealthIssue("model_download_failed", IssueSeverity.PROBLEM, "system", "$bearer $scopedIpv6 ::1/model.onnx"),
                ),
            ),
            detectors = listOf(DetectorHealth("det $rtspUrl $ipv4 $cookie", DetectorStatus.OK, inferenceMs = 8.0)),
            cameras = listOf(
                CameraHealth("tainted_cam", CameraHealthStatus.PROBLEM, reasons = listOf("offline")),
            ),
        )
        val report = buildHealthReport(
            health = tainted,
            cameraLabel = { "Cam $secretUrl $ipv4 $ipv6 $bearer $jwt" },
            resolve = { it.english() },
            nowMillis = fixedNow,
            zone = zone,
            locale = Locale.US,
        )
        val forbiddenTokens = listOf(
            "hunter2",
            "campass",
            "http://",
            "https://",
            "rtsp://",
            ipv4,
            "10.0.0.42",
            ipv6,
            scopedIpv6,
            "::1",
            jwt,
            "supersecrettoken99",
            "rawcookieval",
        )
        for (forbidden in forbiddenTokens) {
            assertFalse("Report leaked '$forbidden':\n$report", forbidden in report)
        }
        assertTrue("Semantic version stays intact", "0.18.4" in report)
    }

    @Test
    fun serverDisplayHostAndSystemPageUrlStripCredentialsAndSelectHealthTab() {
        assertEquals("nvr.lan", serverDisplayHost("https://admin:secret@nvr.lan:8971/frigate?token=123#top"))
        assertEquals("192.168.1.5", serverDisplayHost("192.168.1.5:5000"))
        assertEquals("", serverDisplayHost("   "))

        assertEquals(
            "https://nvr.lan:8971/system#health",
            systemPageUrl("https://admin:secret@nvr.lan:8971/?token=abc#general"),
        )
        assertEquals(
            "https://example.com/frigate/system#health",
            systemPageUrl("https://user:pw@example.com/frigate/"),
        )
        assertEquals("http://nvr.lan:5000/system#health", systemPageUrl("nvr.lan:5000"))
        assertNull(systemPageUrl(""))
    }

    @Test
    fun settingsHealthSummaryTextRejectsFailedCachedOrStaleVerdicts() {
        val base = parseHealth(healthJson)
        val ok = base.copy(verdict = HealthVerdict(VerdictStatus.OK, 0, 0, emptyList()))
        assertEquals("Uptime, load, detectors and cameras", settingsHealthSummaryText(Remote.Loading).english())
        assertEquals("Uptime, load, detectors and cameras", settingsHealthSummaryText(Remote.Failed(Failure.Offline)).english())
        assertEquals(
            "1 problem, 2 warnings",
            settingsHealthSummaryText(Remote.Ready(base), cachedAt = null, updatedAt = fixedNow - 10_000L, nowMillis = fixedNow).english(),
        )
        assertEquals(
            "Everything is working",
            settingsHealthSummaryText(Remote.Ready(ok), cachedAt = null, updatedAt = fixedNow - 10_000L, nowMillis = fixedNow).english(),
        )
        assertEquals(
            "Failed refresh must not show old OK verdict",
            "Uptime, load, detectors and cameras",
            settingsHealthSummaryText(Remote.Ready(ok), cachedAt = fixedNow - 60_000L, updatedAt = fixedNow - 60_000L, nowMillis = fixedNow)
                .english(),
        )
        assertEquals(
            "Stale summary from earlier visit must not show old OK verdict",
            "Uptime, load, detectors and cameras",
            settingsHealthSummaryText(
                Remote.Ready(ok),
                cachedAt = null,
                updatedAt = fixedNow - HEALTH_FRESH_MAX_AGE_MS - 1_000L,
                nowMillis = fixedNow,
            ).english(),
        )
        assertEquals(
            "Some details are missing",
            settingsHealthSummaryText(Remote.Ready(ok.copy(unavailable = listOf("storage_usages")))).english(),
        )
        assertEquals(
            "1 problem",
            settingsHealthSummaryText(Remote.Ready(base.copy(verdict = HealthVerdict(VerdictStatus.PROBLEM, 1, 0, emptyList())))).english(),
        )
        assertEquals(
            "2 warnings",
            settingsHealthSummaryText(Remote.Ready(base.copy(verdict = HealthVerdict(VerdictStatus.WARNING, 0, 2, emptyList())))).english(),
        )
        assertEquals(
            "Frigate is starting up",
            settingsHealthSummaryText(Remote.Ready(base.copy(verdict = HealthVerdict(VerdictStatus.STARTING, 0, 0, emptyList()))))
                .english(),
        )
        assertEquals(
            "Cannot tell right now",
            settingsHealthSummaryText(Remote.Ready(base.copy(verdict = HealthVerdict(VerdictStatus.UNKNOWN, 0, 0, emptyList()))))
                .english(),
        )
    }

    @Test
    fun cameraHealthNoticeRequiresFreshSummaryAndProblemOrWarningStatus() {
        val base = parseHealth(healthJson)
        val extra = base.copy(
            cameras = base.cameras + listOf(
                CameraHealth("starting_cam", CameraHealthStatus.STARTING),
                CameraHealth("unknown_cam", CameraHealthStatus.UNKNOWN),
            ),
        )
        val freshTime = fixedNow - 10_000L
        assertNull(cameraHealthNotice(Remote.Loading, "front_porch", updatedAt = freshTime, nowMillis = fixedNow, zone = zone))
        assertNull(cameraHealthNotice(Remote.Ready(extra), "back_yard", updatedAt = freshTime, nowMillis = fixedNow, zone = zone))
        assertNull(cameraHealthNotice(Remote.Ready(extra), "shed_cam", updatedAt = freshTime, nowMillis = fixedNow, zone = zone))
        assertNull(cameraHealthNotice(Remote.Ready(extra), "starting_cam", updatedAt = freshTime, nowMillis = fixedNow, zone = zone))
        assertNull(cameraHealthNotice(Remote.Ready(extra), "unknown_cam", updatedAt = freshTime, nowMillis = fixedNow, zone = zone))
        assertNull(cameraHealthNotice(Remote.Ready(extra), "missing_cam", updatedAt = freshTime, nowMillis = fixedNow, zone = zone))

        // Cached after failed refresh, missing timestamp, or older than max age all return null.
        assertNull(
            cameraHealthNotice(
                Remote.Ready(extra),
                "side_gate",
                cachedAt = freshTime,
                updatedAt = freshTime,
                nowMillis = fixedNow,
                zone = zone,
            ),
        )
        assertNull(cameraHealthNotice(Remote.Ready(extra), "side_gate", updatedAt = null, nowMillis = fixedNow, zone = zone))
        assertNull(
            cameraHealthNotice(
                Remote.Ready(extra),
                "side_gate",
                updatedAt = fixedNow - HEALTH_FRESH_MAX_AGE_MS - 1_000L,
                nowMillis = fixedNow,
                zone = zone,
            ),
        )

        val problem = cameraHealthNotice(Remote.Ready(extra), "front_porch", updatedAt = freshTime, nowMillis = fixedNow, zone = zone)
        assertNotNull(problem)
        assertEquals(CameraHealthStatus.PROBLEM, problem!!.status)
        assertTrue(problem.text.english().startsWith("Offline"))

        val warning = cameraHealthNotice(Remote.Ready(extra), "side_gate", updatedAt = freshTime, nowMillis = fixedNow, zone = zone)
        assertNotNull(warning)
        assertEquals(CameraHealthStatus.WARNING, warning!!.status)
        assertEquals("Unstable connection · 7 freezes in the last hour", warning.text.english())

        val status = RefreshStatus { fixedNow - 30_000L }
        assertEquals(0L, healthRefreshWaitMs(status, fixedNow))
        status.finish(Remote.Loading, Remote.Ready("ok"))
        assertEquals(HEALTH_FRESH_MAX_AGE_MS - 30_000L, healthRefreshWaitMs(status, fixedNow))
        status.finish(Remote.Ready("ok"), Remote.Failed(Failure.Offline))
        assertEquals(0L, healthRefreshWaitMs(status, fixedNow))
    }
}
