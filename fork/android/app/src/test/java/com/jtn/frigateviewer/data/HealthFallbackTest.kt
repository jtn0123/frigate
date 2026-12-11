package com.jtn.frigateviewer.data

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HealthFallbackTest {
    private val allEnabled = mapOf("porch" to true, "ok_cam" to true, "skip_cam" to true)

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
    fun healthyStatsProduceOkVerdictEvenWhenRecordingsDiskIsNearlyFullOrClockDiffers() {
        // Old lastUpdated does not falsely flag stale due to phone/server clock skew.
        val health = healthFromStats(healthyStats().copy(lastUpdated = 1_600_000_000L), cameraEnabled = allEnabled)
        assertTrue(health.isFallback)
        assertEquals(VerdictStatus.OK, health.verdict.status)
        assertNull(health.statsAgeSeconds)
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
        val health = healthFromStats(stats, cameraEnabled = mapOf("porch" to true, "shed" to false))
        assertEquals(VerdictStatus.OK, health.verdict.status)
        val shed = health.cameras.first { it.name == "shed" }
        assertEquals(CameraHealthStatus.DISABLED, shed.status)
        assertFalse(shed.enabled)
        assertTrue(health.verdict.issues.isEmpty())
    }

    @Test
    fun dashboardHiddenOfflineCameraRaisesProblemAndAllowedCamerasExcludesOthers() {
        // Full config includes a ui.dashboard=false camera that the dashboard roster drops.
        val parsedConfig = FrigateApi.parseConfig(
            """
            {
              "cameras": {
                "porch": {"enabled": true},
                "hidden_rec": {"enabled": true, "ui": {"dashboard": false}}
              }
            }
            """.trimIndent(),
        )
        assertEquals(listOf("porch"), parsedConfig.cameras.map { it.name })
        assertEquals(mapOf("porch" to true, "hidden_rec" to true), parsedConfig.cameraEnabled)

        val statsWithDashboardHidden = healthyStats().copy(
            cameras = listOf(
                CameraStats("porch", 5.0, 5.0, 0.0, 1.0, true),
                CameraStats("hidden_rec", 0.0, 0.0, 0.0, 0.0, true),
            ),
        )
        // Dashboard-hidden camera at 0 fps stays in the fallback verdict and raises offline.
        val dashboardHidden = healthFromStats(
            statsWithDashboardHidden,
            cameraEnabled = parsedConfig.cameraEnabled,
            allowedCameras = null,
        )
        assertEquals(VerdictStatus.PROBLEM, dashboardHidden.verdict.status)
        assertEquals(listOf("offline"), dashboardHidden.verdict.issues.map { it.code })
        assertEquals("hidden_rec", dashboardHidden.verdict.issues.single().scope)
        assertEquals(CameraHealthStatus.PROBLEM, dashboardHidden.cameras.first { it.name == "hidden_rec" }.status)

        // Restricted viewer: cameras excluded by allowedCameras are left out of cameras and verdict.
        val restrictedStats = healthyStats().copy(
            cameras = listOf(
                CameraStats("porch", 5.0, 5.0, 0.0, 1.0, true),
                CameraStats("secret_zero", 0.0, 0.0, 0.0, 0.0, false),
                CameraStats("secret_skipping", 10.0, 4.0, 6.0, 1.0, true),
            ),
        )
        val restricted = healthFromStats(
            restrictedStats,
            cameraEnabled = mapOf("porch" to true, "secret_zero" to true, "secret_skipping" to true),
            allowedCameras = setOf("porch"),
        )
        assertEquals(VerdictStatus.OK, restricted.verdict.status)
        assertTrue(restricted.verdict.issues.isEmpty())
        assertEquals(listOf("porch"), restricted.cameras.map { it.name })
    }

    @Test
    fun missingOrStaleConfigGivesUnknownVerdictUnlessHigherSeverityWins() {
        val stats = healthyStats().copy(
            cameras = listOf(
                CameraStats("porch", 5.0, 5.0, 0.0, 1.0, true),
                CameraStats("hidden_rec", 0.0, 0.0, 0.0, 0.0, true),
            ),
        )
        val missingConfig = healthFromStats(stats, cameraEnabled = null, allowedCameras = null)
        assertEquals(VerdictStatus.UNKNOWN, missingConfig.verdict.status)
        assertTrue(missingConfig.verdict.issues.isEmpty())
        assertEquals(CameraHealthStatus.UNKNOWN, missingConfig.cameras.first { it.name == "hidden_rec" }.status)

        val staleConfig = healthFromStats(
            stats,
            cameraEnabled = mapOf("porch" to true),
            allowedCameras = null,
        )
        assertEquals(VerdictStatus.UNKNOWN, staleConfig.verdict.status)
        assertEquals(CameraHealthStatus.UNKNOWN, staleConfig.cameras.first { it.name == "hidden_rec" }.status)

        val withWarning = healthFromStats(stats.copy(cpuPercent = 88.0), cameraEnabled = null)
        assertEquals(VerdictStatus.WARNING, withWarning.verdict.status)

        val withProblem = healthFromStats(stats.copy(cpuPercent = 96.0), cameraEnabled = null)
        assertEquals(VerdictStatus.PROBLEM, withProblem.verdict.status)
    }

    @Test
    fun startupGraceTakesPrecedenceOverUnknownCameraStatus() {
        val stats = healthyStats().copy(
            uptimeSeconds = 45L,
            cameras = listOf(
                CameraStats("unconfigured_cam", 0.0, 0.0, 0.0, 0.0, false),
                CameraStats("disabled_cam", 0.0, 0.0, 0.0, 0.0, false),
            ),
        )
        val health = healthFromStats(stats, cameraEnabled = mapOf("disabled_cam" to false), allowedCameras = null)
        assertEquals(VerdictStatus.STARTING, health.verdict.status)
        assertEquals(CameraHealthStatus.STARTING, health.cameras.first { it.name == "unconfigured_cam" }.status)
        assertEquals(CameraHealthStatus.DISABLED, health.cameras.first { it.name == "disabled_cam" }.status)
    }

    @Test
    fun enabledCameraWithZeroFpsIsOfflineProblem() {
        val stats = healthyStats().copy(
            cameras = listOf(CameraStats("porch", 0.0, 0.0, 0.0, 0.0, true)),
        )
        val health = healthFromStats(stats, cameraEnabled = allEnabled)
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
        val health = healthFromStats(stats, cameraEnabled = allEnabled)
        assertEquals(VerdictStatus.STARTING, health.verdict.status)
        assertTrue(health.verdict.issues.isEmpty())
        assertEquals(CameraHealthStatus.STARTING, health.cameras.single().status)
        assertEquals(DetectorStatus.STARTING, health.detectors.single().status)
    }

    @Test
    fun skippingAtHalfOfFramesRaisesWarning() {
        val stats = healthyStats().copy(
            cameras = listOf(
                CameraStats("ok_cam", 10.0, 6.0, 4.9, 1.0, true),
                CameraStats("skip_cam", 10.0, 5.0, 5.0, 1.0, true),
            ),
        )
        val health = healthFromStats(stats, cameraEnabled = allEnabled)
        assertEquals(VerdictStatus.WARNING, health.verdict.status)
        assertEquals(CameraHealthStatus.OK, health.cameras.first { it.name == "ok_cam" }.status)
        assertEquals(CameraHealthStatus.WARNING, health.cameras.first { it.name == "skip_cam" }.status)
        assertEquals("skipping", health.verdict.issues.single().code)
    }

    @Test
    fun systemCpuMemoryDetectorAndRetentionBoundariesEmitExactServerCodes() {
        val warnStats = healthyStats().copy(
            cpuPercent = 85.0,
            memoryPercent = 85.0,
            detectors = listOf(DetectorStats("coral", 55.0)),
        )
        val warnHealth = healthFromStats(warnStats, cameraEnabled = allEnabled)
        assertEquals(VerdictStatus.WARNING, warnHealth.verdict.status)
        assertEquals(3, warnHealth.verdict.warningCount)
        assertEquals(setOf("detector_slow", "system_cpu_high", "system_mem_high"), warnHealth.verdict.issues.map { it.code }.toSet())
        assertEquals(DetectorStatus.WARNING, warnHealth.detectors.single().status)

        val problemStats = healthyStats().copy(
            cpuPercent = 95.0,
            memoryPercent = 96.0,
            detectors = listOf(DetectorStats("coral", 110.0)),
            retentionUnmet = true,
        )
        val problemHealth = healthFromStats(problemStats, cameraEnabled = allEnabled)
        assertEquals(VerdictStatus.PROBLEM, problemHealth.verdict.status)
        assertEquals(4, problemHealth.verdict.problemCount)
        assertEquals(DetectorStatus.PROBLEM, problemHealth.detectors.single().status)
        assertTrue(problemHealth.storage!!.recordings!!.retentionUnmet)
        assertEquals(
            setOf("detector_slow", "system_cpu_high", "system_mem_high", "retention_unmet"),
            problemHealth.verdict.issues.map { it.code }.toSet(),
        )
    }

    @Test
    fun detectorHighLoadRaisesWarningAndProblemsSortFirst() {
        val stats = healthyStats().copy(
            cpuPercent = 96.0,
            detectors = listOf(DetectorStats("coral", 45.0)),
            cameras = listOf(CameraStats("porch", 20.0, 20.0, 0.0, 20.0, true)),
        )
        val health = healthFromStats(stats, cameraEnabled = allEnabled)
        assertEquals(VerdictStatus.PROBLEM, health.verdict.status)
        assertEquals(DetectorStatus.WARNING, health.detectors.single().status)
        assertEquals(listOf(IssueSeverity.PROBLEM, IssueSeverity.WARNING), health.verdict.issues.map { it.severity })
        assertEquals(listOf("system_cpu_high", "detector_high_load"), health.verdict.issues.map { it.code })
    }

    @Test
    fun endpoint404CacheSkipsWithinTenMinutesReprobesAfterAndResets() = runBlocking {
        val healthJson = javaClass.classLoader!!.getResource("health.json")!!.readText()
        val statsJson = javaClass.classLoader!!.getResource("stats.json")!!.readText()
        val healthProbes = AtomicInteger(0)
        val statsCalls = AtomicInteger(0)
        var endpointAvailable = false
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/api/fork/app/health" -> {
                    healthProbes.incrementAndGet()
                    if (endpointAvailable) {
                        MockResponse.Builder().code(200).body(healthJson).build()
                    } else {
                        MockResponse.Builder().code(404).body("{}").build()
                    }
                }
                "/api/stats" -> {
                    statsCalls.incrementAndGet()
                    MockResponse.Builder().code(200).body(statsJson).build()
                }
                else -> MockResponse.Builder().code(404).body("{}").build()
            }
        }
        server.start()
        try {
            val now = AtomicLong(1_000L)
            val fallback = HealthFallback(now::get)
            val api = FrigateApi(buildHttpClient(null, pin = null), server.url("/").toString())

            // Initial 404 falls back to /api/stats and arms the 10-minute skip.
            val first = api.health(endpointFallback = fallback)
            assertTrue(first.isFallback)
            assertEquals(1, healthProbes.get())
            assertEquals(1, statsCalls.get())
            assertTrue(fallback.shouldSkipEndpoint())

            // Within 10 minutes, /api/fork/app/health is skipped and /api/stats is used directly.
            now.addAndGet(9 * 60 * 1_000L)
            val second = api.health(endpointFallback = fallback)
            assertTrue(second.isFallback)
            assertEquals(1, healthProbes.get())
            assertEquals(2, statsCalls.get())

            // After 10 minutes, the endpoint is re-probed and adopts the full response if upgraded.
            now.addAndGet(60 * 1_000L)
            endpointAvailable = true
            val upgraded = api.health(endpointFallback = fallback)
            assertFalse(upgraded.isFallback)
            assertEquals(2, healthProbes.get())
            assertFalse(fallback.shouldSkipEndpoint())

            // Another 404 re-arms the cache; reset() clears it immediately even within 10 minutes.
            endpointAvailable = false
            assertTrue(api.health(endpointFallback = fallback).isFallback)
            assertEquals(3, healthProbes.get())
            assertTrue(fallback.shouldSkipEndpoint())

            now.addAndGet(30 * 1_000L)
            assertTrue(api.health(endpointFallback = fallback).isFallback)
            assertEquals(3, healthProbes.get())

            fallback.reset()
            assertFalse(fallback.shouldSkipEndpoint())
            endpointAvailable = true
            val afterReset = api.health(endpointFallback = fallback)
            assertFalse(afterReset.isFallback)
            assertEquals(4, healthProbes.get())
        } finally {
            server.close()
        }
    }
}
