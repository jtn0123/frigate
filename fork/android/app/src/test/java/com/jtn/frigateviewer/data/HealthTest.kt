package com.jtn.frigateviewer.data

import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.SocketEffect
import mockwebserver3.junit4.MockWebServerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test

class HealthTest {
    @get:Rule val serverRule = MockWebServerRule()

    private val fixture = javaClass.classLoader!!.getResource("health.json")!!.readText()

    @Test
    fun parsesVerdictServiceAndCamerasFromFullFixture() {
        val health = parseHealth(fixture)
        assertEquals(1730140800L, health.generated)
        assertEquals(5L, health.statsAgeSeconds)
        assertEquals("admin", health.role)
        assertFalse(health.limited)
        assertFalse(health.isFallback)
        assertTrue(health.unavailable.isEmpty())

        assertEquals(VerdictStatus.PROBLEM, health.verdict.status)
        assertEquals(1, health.verdict.problemCount)
        assertEquals(2, health.verdict.warningCount)
        assertEquals(3, health.verdict.issues.size)
        assertEquals("offline", health.verdict.issues.first().code)
        assertEquals(IssueSeverity.PROBLEM, health.verdict.issues.first().severity)
        assertEquals("front_porch", health.verdict.issues.first().scope)
        assertEquals(1730137200L, health.verdict.issues.first().since)

        assertEquals(273600L, health.service.uptimeSeconds)
        assertEquals("0.18.4-abc123", health.service.version)
        assertEquals(0, health.service.restarts24h)
        val update = health.service.update!!
        assertTrue(update.hasUpdate)
        assertEquals("fork/0.18.5-20261210", update.latestTag)
        assertEquals(1, update.newerCount)

        val porch = health.cameras.first { it.name == "front_porch" }
        assertEquals(CameraHealthStatus.PROBLEM, porch.status)
        assertEquals(listOf("offline"), porch.reasons)
        assertEquals(88.5, porch.recording!!.coveragePercent!!, 0.0)
        assertFalse(porch.stream!!.connected!!)
        val porchPing = porch.ping!!
        assertFalse(porchPing.reachable!!)
        assertEquals(1.0, porchPing.loss!!, 0.0)
        assertEquals(24, porch.states24h.size)
        assertEquals(DayCellState.OFFLINE, porch.states24h.last())

        val yard = health.cameras.first { it.name == "back_yard" }
        assertEquals(CameraHealthStatus.OK, yard.status)
        assertEquals(listOf("h264", "aac"), yard.stream!!.codecs)
        assertEquals(-42.5, yard.audioDbfs!!, 0.0)
        assertEquals(317440.0, yard.storage!!.usedMb!!, 0.0)

        val gate = health.cameras.first { it.name == "side_gate" }
        assertEquals(CameraHealthStatus.WARNING, gate.status)
        assertTrue(gate.softwareDecoding)
        assertEquals(7, gate.stallsLastHour)
        assertEquals(0.05, gate.ping!!.loss!!, 0.0)
        assertEquals(DayCellState.DEGRADED, gate.states24h.last())

        val shed = health.cameras.first { it.name == "shed_cam" }
        assertEquals(CameraHealthStatus.DISABLED, shed.status)
        assertFalse(shed.enabled)
    }

    @Test
    fun parsesDetectorsSystemAndStorageFromFullFixture() {
        val health = parseHealth(fixture)
        val detector = health.detectors.single()
        assertEquals("coral", detector.name)
        assertEquals(DetectorStatus.WARNING, detector.status)
        assertEquals("edgetpu", detector.type)
        assertEquals(62.4, detector.inferenceMs!!, 0.0)
        assertEquals(9.1, detector.baselineMs!!, 0.0)
        assertEquals(35.0, detector.loadPercent!!, 0.0)
        assertEquals(54.0, detector.temperature!!, 0.0)

        val system = health.system!!
        assertEquals(24.3, system.cpuPercent!!, 0.0)
        assertEquals(41.2, system.memPercent!!, 0.0)
        assertEquals("intel-qsv", system.gpus.single().name)
        assertEquals(3, system.processes.size)
        assertTrue(system.go2rtc!!.available!!)

        val storage = health.storage!!
        val recordings = storage.recordings!!
        assertEquals(9.2, recordings.daysCapacity!!, 0.0)
        assertEquals(7.0, recordings.daysConfigured!!, 0.0)
        assertFalse(recordings.retentionUnmet)
        assertEquals(0.9023f, recordings.usedFraction, 0.001f)
        assertTrue(storage.shm!!.ok!!)
    }

    @Test
    fun parsesMinimalAndNullBlocksWithoutCrashing() {
        val minimal = parseHealth("{}")
        assertNull(minimal.generated)
        assertEquals(VerdictStatus.UNKNOWN, minimal.verdict.status)
        assertTrue(minimal.verdict.issues.isEmpty())
        assertTrue(minimal.cameras.isEmpty())
        assertTrue(minimal.detectors.isEmpty())
        assertNull(minimal.system)
        assertNull(minimal.storage)

        val withNulls = parseHealth(
            """
            {
              "generated": null,
              "stats_age_seconds": null,
              "role": "viewer",
              "limited": true,
              "verdict": null,
              "service": {"uptime_seconds": null, "version": null, "update": null, "restarts_24h": null},
              "cameras": null,
              "detectors": null,
              "system": null,
              "storage": {"recordings": null, "shm": null},
              "unavailable": ["go2rtc", "storage"]
            }
            """.trimIndent(),
        )
        assertTrue(withNulls.limited)
        assertEquals("viewer", withNulls.role)
        assertEquals(VerdictStatus.UNKNOWN, withNulls.verdict.status)
        assertNull(withNulls.service.update)
        val nullStorage = withNulls.storage!!
        assertNull(nullStorage.recordings)
        assertNull(nullStorage.shm)
        assertEquals(listOf("go2rtc", "storage"), withNulls.unavailable)
    }

    @Test
    fun viewerRedactedFieldsTreatNullAndAbsentIdentically() {
        val withNulls = parseHealth(
            """
            {
              "role": "viewer",
              "limited": true,
              "verdict": {"status": "ok", "counts": {"problem": 0, "warning": 0}, "issues": []},
              "cameras": {
                "porch": {
                  "status": "ok",
                  "enabled": true,
                  "ping": {"reachable": true, "ms": null, "loss": 0.0},
                  "cpu_percent": null,
                  "storage": null
                }
              },
              "system": {"cpu_percent": 15.0, "mem_percent": 30.0, "processes": null}
            }
            """.trimIndent(),
        )
        val withAbsent = parseHealth(
            """
            {
              "role": "viewer",
              "limited": true,
              "verdict": {"status": "ok", "counts": {"problem": 0, "warning": 0}, "issues": []},
              "cameras": {
                "porch": {
                  "status": "ok",
                  "enabled": true,
                  "ping": {"reachable": true, "loss": 0.0}
                }
              },
              "system": {"cpu_percent": 15.0, "mem_percent": 30.0}
            }
            """.trimIndent(),
        )
        assertEquals(withAbsent, withNulls)
    }

    @Test
    fun toleratesUnknownStatusStringsUnknownIssueCodesAndStartingDetector() {
        val health = parseHealth(
            """
            {
              "verdict": {
                "status": "future_mode",
                "issues": [
                  {"code": "future_warning", "severity": "novel_level", "kind": "system"},
                  {"code": "future_problem", "severity": "problem", "kind": "camera", "scope": "porch"},
                  {"code": ""}
                ]
              },
              "cameras": {
                "porch": {
                  "status": "alien_status",
                  "enabled": true,
                  "states_24h": ["ok", "mystery", "offline", "degraded", "none"]
                },
                "disabled_cam": {
                  "status": "problem",
                  "reasons": ["offline"],
                  "enabled": false
                }
              },
              "detectors": {
                "npu": {"status": "starting", "inference_ms": "0.0"},
                "tpu": {"status": "warming_up", "inference_ms": "12.5"}
              }
            }
            """.trimIndent(),
        )

        assertEquals(VerdictStatus.UNKNOWN, health.verdict.status)
        assertEquals(1, health.verdict.problemCount)
        assertEquals(1, health.verdict.warningCount)
        assertEquals(listOf("future_problem", "future_warning"), health.verdict.issues.map { it.code })

        val porch = health.cameras.first { it.name == "porch" }
        assertEquals(CameraHealthStatus.UNKNOWN, porch.status)
        assertEquals(
            listOf(DayCellState.OK, DayCellState.NONE, DayCellState.OFFLINE, DayCellState.DEGRADED, DayCellState.NONE),
            porch.states24h,
        )

        val disabled = health.cameras.first { it.name == "disabled_cam" }
        assertEquals(CameraHealthStatus.DISABLED, disabled.status)
        assertTrue("Disabled camera clears reasons", disabled.reasons.isEmpty())

        assertEquals(DetectorStatus.STARTING, health.detectors.first { it.name == "npu" }.status)
        assertEquals(DetectorStatus.UNKNOWN, health.detectors.first { it.name == "tpu" }.status)
    }

    @Test
    fun apiHealthCaches404ForTenMinutesThenReprobes() = runTest {
        val api = FrigateApi(buildHttpClient(null, null), serverRule.server.url("/").toString())
        val statsJson = javaClass.classLoader!!.getResource("stats.json")!!.readText()
        var now = 1_000L
        val fallback = HealthFallback { now }

        serverRule.server.enqueue(MockResponse.Builder().code(404).build())
        serverRule.server.enqueue(MockResponse.Builder().body(statsJson).build())
        val first = api.health(cameraEnabled = mapOf("driveway" to true, "garage" to false), endpointFallback = fallback)
        assertTrue(first.isFallback)
        assertEquals("/api/fork/app/health", serverRule.server.takeRequest().target)
        assertEquals("/api/stats", serverRule.server.takeRequest().target)

        // Second call within 10 minutes goes straight to /api/stats without probing 404 again.
        now += 60_000L
        serverRule.server.enqueue(MockResponse.Builder().body(statsJson).build())
        val second = api.health(cameraEnabled = mapOf("driveway" to true, "garage" to false), endpointFallback = fallback)
        assertTrue(second.isFallback)
        assertEquals("/api/stats", serverRule.server.takeRequest().target)

        // After 10 minutes, re-probes /api/fork/app/health and switches back once available.
        now += 10 * 60_000L
        serverRule.server.enqueue(MockResponse.Builder().body(fixture).build())
        val third = api.health(endpointFallback = fallback)
        assertFalse(third.isFallback)
        assertEquals("/api/fork/app/health", serverRule.server.takeRequest().target)
    }

    @Test
    fun non404ErrorsAndTimeoutsDoNotFallBackToStats() = runTest {
        val fastClient = buildHttpClient(null, null).newBuilder()
            .readTimeout(200, TimeUnit.MILLISECONDS)
            .build()
        val api = FrigateApi(fastClient, serverRule.server.url("/").toString())

        for (code in listOf(500, 403)) {
            serverRule.server.enqueue(MockResponse.Builder().code(code).body("{}").build())
            try {
                api.health()
                fail("Expected HTTP $code")
            } catch (e: HttpException) {
                assertEquals(code, e.code)
            }
            assertEquals("/api/fork/app/health", serverRule.server.takeRequest().target)
        }

        serverRule.server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.Stall).build())
        try {
            api.health()
            fail("Expected timeout")
        } catch (_: SocketTimeoutException) {
            // Expected without falling back to /api/stats.
        }
        assertEquals("/api/fork/app/health", serverRule.server.takeRequest().target)
        assertEquals("No /api/stats requests were sent", 3, serverRule.server.requestCount)
    }
}
