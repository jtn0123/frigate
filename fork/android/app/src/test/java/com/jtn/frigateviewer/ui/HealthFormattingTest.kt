package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.CameraHealth
import com.jtn.frigateviewer.data.CameraHealthStatus
import com.jtn.frigateviewer.data.CameraRecordingHealth
import com.jtn.frigateviewer.data.DayCellState
import com.jtn.frigateviewer.data.DetectorHealth
import com.jtn.frigateviewer.data.DetectorStatus
import com.jtn.frigateviewer.data.HealthIssue
import com.jtn.frigateviewer.data.HealthService
import com.jtn.frigateviewer.data.IssueSeverity
import com.jtn.frigateviewer.data.ServiceUpdate
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class HealthFormattingTest {
    private val zone = ZoneId.systemDefault()
    private val now = LocalDateTime.of(2026, 12, 10, 15, 0).atZone(zone).toInstant().toEpochMilli()
    private val earlierToday = LocalDateTime.of(2026, 12, 10, 14, 14).atZone(zone).toEpochSecond()
    private val yesterday = LocalDateTime.of(2026, 12, 9, 23, 20).atZone(zone).toEpochSecond()
    private val label: (String) -> String = { name ->
        when (name) {
            "front_porch" -> "Front porch"
            "side_gate" -> "Side gate"
            else -> name
        }
    }

    private fun sentence(issue: HealthIssue): String = issueSentence(issue, label, now, zone).english()

    @Test
    fun mapsCameraIssueCodesAndSinceTimestamps() {
        val offline = sentence(HealthIssue("offline", IssueSeverity.PROBLEM, "camera", "front_porch", since = earlierToday))
        assertTrue(offline, offline.startsWith("Front porch is offline, since "))

        val yesterdayOffline = sentence(HealthIssue("offline", IssueSeverity.PROBLEM, "camera", "front_porch", since = yesterday))
        assertTrue(yesterdayOffline, "Yesterday at" in yesterdayOffline)

        assertEquals(
            "Side gate is running at 1.5 fps",
            sentence(HealthIssue("low_fps", IssueSeverity.WARNING, "camera", "side_gate", value = 1.5)),
        )
        assertEquals(
            "Side gate is skipping 60% of frames",
            sentence(HealthIssue("skipping", IssueSeverity.WARNING, "camera", "side_gate", value = 60.0)),
        )
        assertEquals(
            "Side gate has an unstable connection",
            sentence(HealthIssue("unstable", IssueSeverity.WARNING, "camera", "side_gate")),
        )
        assertEquals(
            "Side gate restarted 6 times in 24 hours",
            sentence(HealthIssue("restarting", IssueSeverity.WARNING, "camera", "side_gate", value = 6.0)),
        )
        assertEquals(
            "Side gate has recording gaps (82% saved)",
            sentence(HealthIssue("recording_gaps", IssueSeverity.PROBLEM, "camera", "side_gate", value = 82.0)),
        )
        assertEquals(
            "Side gate live stream is disconnected",
            sentence(HealthIssue("live_stream_down", IssueSeverity.WARNING, "camera", "side_gate")),
        )
        assertEquals(
            "Side gate is not reporting stats yet",
            sentence(HealthIssue("camera_no_stats", IssueSeverity.WARNING, "camera", "side_gate")),
        )
        assertEquals(
            "A camera is not reporting stats yet",
            sentence(HealthIssue("camera_no_stats", IssueSeverity.WARNING, "camera")),
        )
    }

    @Test
    fun mapsDetectorSystemStorageAndUnknownIssueCodes() {
        assertEquals(
            "Coral detector is slow (62.4 ms per frame)",
            sentence(HealthIssue("detector_slow", IssueSeverity.WARNING, "detector", "coral", value = 62.4)),
        )
        assertEquals(
            "Coral detector stopped responding",
            sentence(HealthIssue("detector_stuck", IssueSeverity.PROBLEM, "detector", "coral")),
        )
        assertEquals(
            "Coral detector is overloaded (88% busy)",
            sentence(HealthIssue("detector_load", IssueSeverity.WARNING, "detector", "coral", value = 88.0)),
        )
        assertEquals("CPU usage is high (96%)", sentence(HealthIssue("cpu_high", IssueSeverity.PROBLEM, "system", value = 96.0)))
        assertEquals("Memory usage is high (89%)", sentence(HealthIssue("memory_high", IssueSeverity.WARNING, "system", value = 89.0)))
        assertEquals(
            "Not enough space to keep your configured recording days",
            sentence(HealthIssue("retention_unmet", IssueSeverity.PROBLEM, "storage")),
        )
        assertEquals(
            "Less than a day of recording space is available",
            sentence(HealthIssue("storage_critical", IssueSeverity.PROBLEM, "storage")),
        )
        assertEquals(
            "Recording space holds less than your configured days",
            sentence(HealthIssue("storage_low", IssueSeverity.WARNING, "storage")),
        )
        val shm = sentence(HealthIssue("shm_too_low", IssueSeverity.WARNING, "storage"))
        assertEquals("Shared video memory is too small", shm)
        assertFalse("No raw mount jargon", "/dev/shm" in shm)
        assertEquals("go2rtc is not answering", sentence(HealthIssue("go2rtc_unavailable", IssueSeverity.PROBLEM, "system")))
        assertEquals("Recording is not running", sentence(HealthIssue("process_down", IssueSeverity.PROBLEM, "system", "recording")))
        assertEquals("Server stats have stopped updating", sentence(HealthIssue("stats_stale", IssueSeverity.WARNING, "service")))
        assertEquals("Something needs attention", sentence(HealthIssue("future_unknown_code", IssueSeverity.WARNING)))
        assertEquals(
            "Front porch has a problem",
            sentence(HealthIssue("future_unknown_code", IssueSeverity.PROBLEM, "camera", "front_porch")),
        )
    }

    @Test
    fun formatsUptimeSpokenUptimeAndFreshness() {
        assertEquals("8m", formatUptime(500).english())
        assertEquals("5h 12m", formatUptime(5 * 3600 + 12 * 60).english())
        assertEquals("3d 4h", formatUptime(3 * 86_400 + 4 * 3600).english())

        assertEquals("8 minutes", formatSpokenUptime(500).english())
        assertEquals("1 hour", formatSpokenUptime(3600).english())
        assertEquals("5 hours 12 minutes", formatSpokenUptime(5 * 3600 + 12 * 60).english())
        assertEquals("1 day", formatSpokenUptime(86_400).english())
        assertEquals("3 days 4 hours", formatSpokenUptime(3 * 86_400 + 4 * 3600).english())

        assertEquals("Updated just now", formatFreshness(now - 2_000, now).english())
        assertEquals("Updated 12 s ago", formatFreshness(now - 12_000, now).english())
        assertEquals("Updated 12 seconds ago", formatFreshness(now - 12_000, now, spoken = true).english())
        assertEquals("Updated 3 m ago", formatFreshness(now - 180_000, now).english())
        assertEquals("Updated 3 minutes ago", formatFreshness(now - 180_000, now, spoken = true).english())
        assertEquals("Updated 2 h ago", formatFreshness(now - 7_200_000, now).english())
        assertEquals("Updated 2 hours ago", formatFreshness(now - 7_200_000, now, spoken = true).english())
    }

    @Test
    fun formatsDayStripDetectorVersionAndCameraSummaries() {
        assertNull(dayStripDescription(listOf(DayCellState.NONE, DayCellState.NONE)))
        assertEquals("Healthy all day", dayStripDescription(List(24) { DayCellState.OK })!!.english())
        assertEquals("Offline 1 hour in the last day", dayStripDescription(listOf(DayCellState.OK, DayCellState.OFFLINE))!!.english())
        assertEquals(
            "Degraded 2 hours in the last day",
            dayStripDescription(listOf(DayCellState.DEGRADED, DayCellState.DEGRADED))!!.english(),
        )
        assertEquals(
            "Offline 1 hour in the last day, Degraded 2 hours in the last day",
            dayStripDescription(listOf(DayCellState.OFFLINE, DayCellState.DEGRADED, DayCellState.DEGRADED))!!.english(),
        )

        val fastCoral = DetectorHealth(
            name = "coral",
            status = DetectorStatus.OK,
            inferenceMs = 8.4,
            baselineMs = 8.0,
            loadPercent = 35.0,
            temperature = 48.0,
        )
        assertEquals("Fast, 8.4 ms per frame (usual 8 ms) · 35% busy · 48°C", detectorDetailLine(fastCoral).english())
        val slowCoral = DetectorHealth("coral", DetectorStatus.WARNING, inferenceMs = 62.0, baselineMs = 9.0)
        assertEquals("Slower than usual: 62 ms (usual 9 ms)", detectorDetailLine(slowCoral).english())
        val verySlow = DetectorHealth("cpu1", DetectorStatus.PROBLEM, inferenceMs = 120.0)
        assertEquals("Very slow: 120 ms per frame", detectorDetailLine(verySlow).english())
        assertEquals("Speed not available", detectorDetailLine(DetectorHealth("coral")).english())

        assertEquals(
            "Frigate 0.18.4 · Update available (0.18.5)",
            serviceVersionLine(HealthService(version = "0.18.4", update = ServiceUpdate("available", "fork/0.18.5", 1)))!!.english(),
        )
        assertEquals(
            "Frigate 0.18.4 · 2 updates available",
            serviceVersionLine(HealthService(version = "0.18.4", update = ServiceUpdate("available", null, 2)))!!.english(),
        )
        assertEquals(
            "Frigate 0.18.4",
            serviceVersionLine(HealthService(version = "0.18.4", update = ServiceUpdate("up-to-date", "fork/0.18.4", 0)))!!.english(),
        )

        val healthy = CameraHealth("back_yard", CameraHealthStatus.OK, cameraFps = 5.0, expectedFps = 5.0, recordEnabled = true)
        assertEquals("Working · 5 of 5 fps · recording", cameraSummaryLine(healthy, now, zone).english())
        val unstable = CameraHealth("side_gate", CameraHealthStatus.WARNING, reasons = listOf("unstable"), stallsLastHour = 7)
        assertEquals("Unstable connection · 7 stalls in the last hour", cameraSummaryLine(unstable, now, zone).english())
        val gaps = CameraHealth(
            "front_porch",
            CameraHealthStatus.PROBLEM,
            reasons = listOf("recording_gaps"),
            recording = CameraRecordingHealth("gaps", coveragePercent = 82.0),
        )
        assertEquals("Recording gaps (82% saved)", cameraSummaryLine(gaps, now, zone).english())
        val disabled = CameraHealth("shed", CameraHealthStatus.DISABLED, enabled = false)
        assertEquals("Turned off", cameraSummaryLine(disabled, now, zone).english())
        assertEquals("Starting up", cameraSummaryLine(CameraHealth("a", CameraHealthStatus.STARTING), now, zone).english())
        assertEquals("Status unknown", cameraSummaryLine(CameraHealth("a", CameraHealthStatus.UNKNOWN), now, zone).english())
        assertEquals(
            "Not reporting stats yet",
            cameraSummaryLine(CameraHealth("a", CameraHealthStatus.WARNING, reasons = listOf("camera_no_stats")), now, zone).english(),
        )
    }

    @Test
    fun sortsCamerasProblemsFirstWarningsNextHealthyThenDisabled() {
        val cameras = listOf(
            CameraHealth("disabled_a", CameraHealthStatus.DISABLED, enabled = false),
            CameraHealth("ok_b", CameraHealthStatus.OK),
            CameraHealth("warn_a", CameraHealthStatus.WARNING),
            CameraHealth("problem_b", CameraHealthStatus.PROBLEM),
            CameraHealth("ok_a", CameraHealthStatus.OK),
            CameraHealth("problem_a", CameraHealthStatus.PROBLEM),
        )
        val sorted = sortCamerasForHealth(cameras) { it }
        assertEquals(
            listOf("problem_a", "problem_b", "warn_a", "ok_a", "ok_b", "disabled_a"),
            sorted.map { it.name },
        )
    }
}
