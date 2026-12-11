package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.CameraHealth
import com.jtn.frigateviewer.data.CameraHealthStatus
import com.jtn.frigateviewer.data.CameraPingHealth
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
    fun everyServerIssueCodeMapsToASpecificNonFallbackSentence() {
        // Source: frigate/fork/app_health.py (_CODE_PRIORITY and _SURFACED_NOTICES,
        // minus removed live_stream_down and camera_no_stats).
        val serverIssues = listOf(
            HealthIssue("stats_unavailable", IssueSeverity.PROBLEM, "system"),
            HealthIssue("stats_stale", IssueSeverity.PROBLEM, "system"),
            HealthIssue("go2rtc_unavailable", IssueSeverity.PROBLEM, "system", "go2rtc"),
            HealthIssue("retention_unmet", IssueSeverity.PROBLEM, "storage", "recordings"),
            HealthIssue("storage_low", IssueSeverity.PROBLEM, "storage", "recordings", value = 0.6),
            HealthIssue("storage_below_retention", IssueSeverity.WARNING, "storage", "recordings", value = 5.0, limit = 7.0),
            HealthIssue("shm_too_low", IssueSeverity.WARNING, "storage", "shm"),
            HealthIssue("detector_stuck", IssueSeverity.PROBLEM, "detector", "coral"),
            HealthIssue("detector_slow", IssueSeverity.WARNING, "detector", "coral", value = 62.4),
            HealthIssue("detector_high_load", IssueSeverity.WARNING, "detector", "coral", value = 88.0),
            HealthIssue("offline", IssueSeverity.PROBLEM, "camera", "front_porch", since = earlierToday),
            HealthIssue("recording_gaps", IssueSeverity.PROBLEM, "camera", "side_gate", value = 82.0),
            HealthIssue("system_cpu_high", IssueSeverity.PROBLEM, "system", value = 96.0),
            HealthIssue("system_mem_high", IssueSeverity.PROBLEM, "system", value = 97.0),
            HealthIssue("low_fps", IssueSeverity.WARNING, "camera", "side_gate", value = 1.5),
            HealthIssue("skipping", IssueSeverity.WARNING, "camera", "side_gate", value = 60.0),
            HealthIssue("unstable", IssueSeverity.WARNING, "camera", "side_gate"),
            HealthIssue("restarting", IssueSeverity.WARNING, "camera", "side_gate", value = 6.0),
            HealthIssue("model_download_failed", IssueSeverity.PROBLEM, "system", "jinaai/jina-clip-v1/vision_model.onnx"),
            HealthIssue("object_processing_behind", IssueSeverity.WARNING, "system"),
            HealthIssue("recording_video_integrity", IssueSeverity.WARNING, "camera", "side_gate"),
            HealthIssue("recording_audio_integrity", IssueSeverity.WARNING, "camera", "side_gate"),
            HealthIssue("failed_login", IssueSeverity.WARNING, "login", "auth", value = 4.0),
        )
        assertEquals(23, serverIssues.size)
        val genericFragments = listOf("Something needs attention", "Something has a problem", " needs attention", " has a problem")
        for (issue in serverIssues) {
            val text = sentence(issue)
            assertFalse("${issue.code} hit generic fallback: $text", genericFragments.any { it in text })
            assertFalse("${issue.code} leaks /dev/shm: $text", "/dev/shm" in text)
        }
    }

    @Test
    fun mapsSpecificServerIssuesNoticesSinceAndUnknownFallback() {
        val offline = sentence(HealthIssue("offline", IssueSeverity.PROBLEM, "camera", "front_porch", since = earlierToday))
        assertTrue(offline, offline.startsWith("Front porch is offline, since "))
        val yesterdayOffline = sentence(HealthIssue("offline", IssueSeverity.PROBLEM, "camera", "front_porch", since = yesterday))
        assertTrue(yesterdayOffline, "Yesterday at" in yesterdayOffline)

        assertEquals("Server stats are unavailable", sentence(HealthIssue("stats_unavailable", IssueSeverity.PROBLEM, "system")))
        assertEquals("Live streaming is not answering", sentence(HealthIssue("go2rtc_unavailable", IssueSeverity.PROBLEM, "system")))
        assertEquals("Memory usage is high (96%)", sentence(HealthIssue("system_mem_high", IssueSeverity.PROBLEM, "system", value = 96.0)))
        assertEquals(
            "Less than a day of recording space is available",
            sentence(HealthIssue("storage_low", IssueSeverity.PROBLEM, "storage", "recordings")),
        )
        assertEquals(
            "Recording space holds less than your configured days",
            sentence(HealthIssue("storage_below_retention", IssueSeverity.WARNING, "storage", "recordings")),
        )
        assertEquals("Frigate's working memory is too small", sentence(HealthIssue("shm_too_low", IssueSeverity.WARNING, "storage")))
        assertEquals(
            "A model file failed to download (yolov9)",
            sentence(HealthIssue("model_download_failed", IssueSeverity.PROBLEM, "system", "yolov9/yolov9.onnx")),
        )
        assertEquals(
            "A model file failed to download (jinaai/jina-clip-v1)",
            sentence(HealthIssue("model_download_failed", IssueSeverity.PROBLEM, "system", "jinaai/jina-clip-v1/vision_model.onnx")),
        )
        assertEquals(
            "A model file failed to download (yolov9)",
            sentence(HealthIssue("model_download_failed", IssueSeverity.PROBLEM, "system", "yolov9")),
        )
        assertEquals(
            "A model file failed to download",
            sentence(HealthIssue("model_download_failed", IssueSeverity.PROBLEM, "system", null)),
        )
        assertEquals(
            "A model file failed to download",
            sentence(HealthIssue("model_download_failed", IssueSeverity.PROBLEM, "system", "/vision_model.onnx")),
        )
        assertEquals(
            "Object detection is falling behind",
            sentence(HealthIssue("object_processing_behind", IssueSeverity.WARNING, "system")),
        )
        assertEquals(
            "Side gate has a video recording issue",
            sentence(HealthIssue("recording_video_integrity", IssueSeverity.WARNING, "camera", "side_gate")),
        )
        assertEquals(
            "Side gate has an audio recording issue",
            sentence(HealthIssue("recording_audio_integrity", IssueSeverity.WARNING, "camera", "side_gate")),
        )
        assertEquals(
            "4 failed sign-in attempts",
            sentence(HealthIssue("failed_login", IssueSeverity.WARNING, "login", "auth", value = 4.0)),
        )
        assertEquals("Something needs attention", sentence(HealthIssue("future_unknown_code", IssueSeverity.WARNING)))
        assertEquals(
            "Front porch has a problem",
            sentence(HealthIssue("future_unknown_code", IssueSeverity.PROBLEM, "camera", "front_porch")),
        )
    }

    @Test
    fun formatsUptimeSpokenUptimeFreshnessAndStorageUnits() {
        assertEquals("Just started", formatUptime(45).english())
        assertEquals("8m", formatUptime(500).english())
        assertEquals("5h 12m", formatUptime(5 * 3600 + 12 * 60).english())
        assertEquals("3d 4h", formatUptime(3 * 86_400 + 4 * 3600).english())

        assertEquals("Just started", formatSpokenUptime(45).english())
        assertEquals("8 minutes", formatSpokenUptime(500).english())
        assertEquals("1 hour", formatSpokenUptime(3600).english())
        assertEquals("5 hours 12 minutes", formatSpokenUptime(5 * 3600 + 12 * 60).english())
        assertEquals("1 day", formatSpokenUptime(86_400).english())
        assertEquals("3 days 4 hours", formatSpokenUptime(3 * 86_400 + 4 * 3600).english())

        assertEquals("Updated just now", formatFreshness(now - 2_000, now).english())
        assertEquals("Updated 12 s ago", formatFreshness(now - 12_000, now).english())
        assertEquals("Updated 12 seconds ago", formatFreshness(now - 12_000, now, spoken = true).english())
        assertEquals("Updated 3 m ago", formatFreshness(now - 180_000, now).english())
        assertEquals("Updated 2 h ago", formatFreshness(now - 7_200_000, now).english())

        assertEquals("924 GB of 1 TB used.", formatStorageUsedOf(946_176.0, 1_048_576.0).english())
        assertEquals("1.0 TB of 1.0 TB used.", formatStorageUsedOf(1_024_000.0, 1_048_576.0).english())
    }

    @Test
    fun formatsPingLossDetectorStatesAndVersionLines() {
        assertEquals("Network ping: 12 ms (50% loss)", pingDetailLine(CameraPingHealth(true, 12.0, 0.5))!!.english())
        assertEquals("Network ping: 38.2 ms (5% loss)", pingDetailLine(CameraPingHealth(true, 38.2, 0.05))!!.english())
        assertEquals("Network ping: 2.4 ms", pingDetailLine(CameraPingHealth(true, 2.4, 0.0))!!.english())
        assertEquals("Camera unreachable on network", pingDetailLine(CameraPingHealth(false, null, 1.0))!!.english())

        val stuckIssue = listOf(HealthIssue("detector_stuck", IssueSeverity.PROBLEM, "detector", "coral"))
        val stuckCoral = DetectorHealth("coral", DetectorStatus.PROBLEM, inferenceMs = 8.0)
        assertEquals("Stopped responding", detectorDetailLine(stuckCoral, stuckIssue).english())

        assertEquals("Starting up", detectorDetailLine(DetectorHealth("coral", DetectorStatus.STARTING, inferenceMs = 0.0)).english())
        val zeroOk = DetectorHealth("cpu", DetectorStatus.OK, inferenceMs = 0.0)
        assertEquals("Speed not available", detectorDetailLine(zeroOk).english())
        assertEquals("Speed not available", detectorDetailLine(DetectorHealth("cpu", DetectorStatus.OK, inferenceMs = null)).english())
        val zeroUnknown = DetectorHealth("coral", DetectorStatus.UNKNOWN, inferenceMs = 0.0)
        assertEquals("Speed not available", detectorDetailLine(zeroUnknown).english())
        assertEquals("12 ms per frame", detectorDetailLine(DetectorHealth("coral", DetectorStatus.UNKNOWN, inferenceMs = 12.0)).english())

        val highLoadIssue = listOf(HealthIssue("detector_high_load", IssueSeverity.WARNING, "detector", "coral", value = 88.0))
        val busyCoral = DetectorHealth("coral", DetectorStatus.WARNING, inferenceMs = 8.4, loadPercent = 88.0)
        assertEquals("Fast, 8.4 ms per frame · 88% busy", detectorDetailLine(busyCoral, highLoadIssue).english())

        val slowIssue = listOf(HealthIssue("detector_slow", IssueSeverity.WARNING, "detector", "coral", value = 62.0))
        val slowCoral = DetectorHealth("coral", DetectorStatus.WARNING, inferenceMs = 62.0, baselineMs = 9.0)
        assertEquals("Slower than usual: 62 ms (usual 9 ms)", detectorDetailLine(slowCoral, slowIssue).english())

        assertEquals(
            "Frigate 0.18.4 · Update available (0.18.5)",
            serviceVersionLine(HealthService(version = "0.18.4", update = ServiceUpdate("available", "fork/0.18.5", 1)))!!.english(),
        )
        assertEquals("Recording", friendlyHealthName("recording").english())
        assertEquals("Embeddings", friendlyHealthName("embeddings").english())
        assertEquals("Audio detector", friendlyHealthName("audio_detector").english())
        assertEquals("CPU", friendlyHealthName("cpu").english())
        assertEquals("CPU 1", friendlyHealthName("cpu1").english())
        assertEquals("CPU 2", friendlyHealthName("cpu_2").english())
        assertEquals("CPU 3", friendlyHealthName("CPU-3").english())
        assertEquals("CPU fallback", friendlyHealthName("cpu_fallback").english())
        assertEquals("CPU a", friendlyHealthName("cpu-a").english())
        assertEquals("CPU detector 1", friendlyHealthName("cpu_detector_1").english())
        assertEquals("CPU", friendlyHealthName("cpu_").english())
        assertEquals(
            "CPU 1 detector is slow",
            sentence(HealthIssue("detector_slow", IssueSeverity.WARNING, "detector", "cpu1")),
        )
    }

    @Test
    fun formatsDayStripCameraSummariesAndServerAlignedSortOrder() {
        assertNull(dayStripDescription(listOf(DayCellState.NONE, DayCellState.NONE)))
        assertEquals("Healthy all day", dayStripDescription(List(24) { DayCellState.OK })!!.english())
        assertEquals(
            "Offline 1 hour in the last day, Unstable for 2 hours in the last day",
            dayStripDescription(listOf(DayCellState.OFFLINE, DayCellState.DEGRADED, DayCellState.DEGRADED))!!.english(),
        )

        val healthy = CameraHealth("back_yard", CameraHealthStatus.OK, cameraFps = 5.0, expectedFps = 5.0, recordEnabled = true)
        assertEquals("Working · 5 of 5 fps · recording", cameraSummaryLine(healthy, now, zone).english())
        val unstable = CameraHealth("side_gate", CameraHealthStatus.WARNING, reasons = listOf("unstable"), stallsLastHour = 7)
        assertEquals("Unstable connection · 7 freezes in the last hour", cameraSummaryLine(unstable, now, zone).english())
        val noStats = CameraHealth("porch", CameraHealthStatus.UNKNOWN, reasons = listOf("no_stats"))
        assertEquals("Not reporting stats yet", cameraSummaryLine(noStats, now, zone).english())
        val gaps = CameraHealth(
            "front_porch",
            CameraHealthStatus.PROBLEM,
            reasons = listOf("recording_gaps"),
            recording = CameraRecordingHealth("gaps", coveragePercent = 82.0),
        )
        assertEquals("Recording gaps (82% saved)", cameraSummaryLine(gaps, now, zone).english())

        val cameras = listOf(
            CameraHealth("disabled_a", CameraHealthStatus.DISABLED, enabled = false),
            CameraHealth("ok_a", CameraHealthStatus.OK),
            CameraHealth("unknown_a", CameraHealthStatus.UNKNOWN),
            CameraHealth("starting_a", CameraHealthStatus.STARTING),
            CameraHealth("warn_a", CameraHealthStatus.WARNING),
            CameraHealth("problem_a", CameraHealthStatus.PROBLEM),
        )
        assertEquals(
            listOf("problem_a", "warn_a", "starting_a", "unknown_a", "ok_a", "disabled_a"),
            sortCamerasForHealth(cameras) { it }.map { it.name },
        )
    }
}
