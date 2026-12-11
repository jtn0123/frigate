package com.jtn.frigateviewer.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthFallbackTest {
    private fun healthyStats() = ServerStats(
        uptimeSeconds = 86_400L,
        version = "0.18.4",
        latestVersion = "0.19.0",
        cpuPercent = 30.0,
        memoryPercent = 45.0,
        gpus = listOf(GpuStats("intel-qsv", 12.0, 20.0)),
        detectors = listOf(DetectorStats("coral", 10.0)),
        cameras = listOf(
            CameraStats("porch", cameraFps = 5.0, processFps = 5.0, skippedFps = 0.0, detectionFps = 1.0, detectionEnabled = true),
        ),
        storage = listOf(
            StorageStats("/media/frigate/recordings", totalMb = 1_048_576.0, usedMb = 995_000.0),
            StorageStats("/dev/shm", totalMb = 512.0, usedMb = 100.0),
        ),
        lastUpdated = 1_700_000_000L,
        retentionUnmet = false,
    )

    @Test
    fun healthyStatsProduceOkVerdictEvenWhenRecordingsDiskIsNearlyFull() {
        val health = healthFromStats(healthyStats(), nowSeconds = 1_700_000_010L)
        assertTrue(health.isFallback)
        assertEquals(VerdictStatus.OK, health.verdict.status)
        assertEquals(0, health.verdict.problemCount)
        assertEquals(0, health.verdict.warningCount)
        assertTrue(health.verdict.issues.isEmpty())
        assertNull("Fallback never surfaces upstream update checks", health.service.update)
        val storage = health.storage!!
        assertEquals(1_048_576.0, storage.recordings!!.totalMb!!, 0.0)
        assertEquals(512.0, storage.shm!!.totalMb!!, 0.0)
    }

    @Test
    fun disabledCameraNeverShowsAsOfflineOrProblem() {
        val stats = healthyStats().copy(
            cameras = listOf(
                CameraStats("porch", 5.0, 5.0, 0.0, 1.0, true),
                CameraStats("shed", 0.0, 0.0, 0.0, 0.0, false),
            ),
        )
        val health = healthFromStats(stats, cameraEnabled = mapOf("porch" to true, "shed" to false), nowSeconds = 1_700_000_010L)
        assertEquals(VerdictStatus.OK, health.verdict.status)
        val shed = health.cameras.first { it.name == "shed" }
        assertEquals(CameraHealthStatus.DISABLED, shed.status)
        assertFalse(shed.enabled)
        assertTrue(health.verdict.issues.isEmpty())
    }

    @Test
    fun enabledCameraWithZeroFpsIsOfflineProblem() {
        val stats = healthyStats().copy(
            cameras = listOf(CameraStats("porch", 0.0, 0.0, 0.0, 0.0, true)),
        )
        val health = healthFromStats(stats, nowSeconds = 1_700_000_010L)
        assertEquals(VerdictStatus.PROBLEM, health.verdict.status)
        assertEquals(1, health.verdict.problemCount)
        assertEquals("offline", health.verdict.issues.single().code)
        assertEquals(CameraHealthStatus.PROBLEM, health.cameras.single().status)
    }

    @Test
    fun startupGraceSuppressesCameraSystemAndDetectorFaultsUnderTwoMinutes() {
        val stats = healthyStats().copy(
            uptimeSeconds = 45L,
            cpuPercent = 98.0,
            memoryPercent = 96.0,
            detectors = listOf(DetectorStats("coral", 150.0)),
            cameras = listOf(CameraStats("porch", 0.0, 0.0, 0.0, 0.0, true)),
        )
        val health = healthFromStats(stats, nowSeconds = 1_700_000_010L)
        assertEquals(VerdictStatus.STARTING, health.verdict.status)
        assertTrue(health.verdict.issues.isEmpty())
        assertEquals(CameraHealthStatus.STARTING, health.cameras.single().status)
        assertEquals(DetectorStatus.UNKNOWN, health.detectors.single().status)
    }

    @Test
    fun staleStatsProduceUnknownVerdict() {
        val health = healthFromStats(healthyStats(), nowSeconds = 1_700_000_125L)
        assertEquals(VerdictStatus.UNKNOWN, health.verdict.status)
        assertEquals(125L, health.statsAgeSeconds)
        assertEquals("stats_stale", health.verdict.issues.single().code)
    }

    @Test
    fun skippingAtHalfOfFramesRaisesWarning() {
        val stats = healthyStats().copy(
            cameras = listOf(
                CameraStats("ok_cam", 10.0, 6.0, 4.9, 1.0, true),
                CameraStats("skip_cam", 10.0, 5.0, 5.0, 1.0, true),
            ),
        )
        val health = healthFromStats(stats, nowSeconds = 1_700_000_010L)
        assertEquals(VerdictStatus.WARNING, health.verdict.status)
        assertEquals(CameraHealthStatus.OK, health.cameras.first { it.name == "ok_cam" }.status)
        assertEquals(CameraHealthStatus.WARNING, health.cameras.first { it.name == "skip_cam" }.status)
        assertEquals("skipping", health.verdict.issues.single().code)
    }

    @Test
    fun systemCpuMemoryDetectorAndRetentionBoundariesMatchSpec() {
        val warnStats = healthyStats().copy(
            cpuPercent = 85.0,
            memoryPercent = 85.0,
            detectors = listOf(DetectorStats("coral", 55.0)),
        )
        val warnHealth = healthFromStats(warnStats, nowSeconds = 1_700_000_010L)
        assertEquals(VerdictStatus.WARNING, warnHealth.verdict.status)
        assertEquals(3, warnHealth.verdict.warningCount)
        assertEquals(DetectorStatus.WARNING, warnHealth.detectors.single().status)

        val problemStats = healthyStats().copy(
            cpuPercent = 95.0,
            memoryPercent = 96.0,
            detectors = listOf(DetectorStats("coral", 110.0)),
            retentionUnmet = true,
        )
        val problemHealth = healthFromStats(problemStats, nowSeconds = 1_700_000_010L)
        assertEquals(VerdictStatus.PROBLEM, problemHealth.verdict.status)
        assertEquals(4, problemHealth.verdict.problemCount)
        assertEquals(DetectorStatus.PROBLEM, problemHealth.detectors.single().status)
        assertTrue(problemHealth.storage!!.recordings!!.retentionUnmet)
        assertTrue(problemHealth.verdict.issues.any { it.code == "retention_unmet" })
    }

    @Test
    fun detectorHighLoadRaisesWarningAndProblemsSortFirst() {
        val stats = healthyStats().copy(
            cpuPercent = 96.0,
            detectors = listOf(DetectorStats("coral", 45.0)),
            cameras = listOf(CameraStats("porch", 20.0, 20.0, 0.0, 20.0, true)),
        )
        val health = healthFromStats(stats, nowSeconds = 1_700_000_010L)
        assertEquals(VerdictStatus.PROBLEM, health.verdict.status)
        assertEquals(DetectorStatus.WARNING, health.detectors.single().status)
        assertEquals(listOf(IssueSeverity.PROBLEM, IssueSeverity.WARNING), health.verdict.issues.map { it.severity })
        assertEquals(listOf("cpu_high", "detector_load"), health.verdict.issues.map { it.code })
    }
}
