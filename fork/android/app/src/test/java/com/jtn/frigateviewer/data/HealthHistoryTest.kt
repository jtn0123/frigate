package com.jtn.frigateviewer.data

import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.junit4.MockWebServerRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test

class HealthHistoryTest {
    @get:Rule val serverRule = MockWebServerRule()

    private val fixture = javaClass.classLoader!!.getResource("health_history.json")!!.readText()

    @Test
    fun parsesFullFixtureWithNullGaps() {
        val history = parseHealthHistory(fixture)
        assertEquals(HealthHistoryStatus.OK, history.status)
        assertTrue(history.isAvailable)
        assertEquals(HealthHistoryRange.TWENTY_FOUR_HOURS, history.range)
        assertEquals(1765400000L, history.start)
        assertEquals(1800, history.cellSeconds)
        assertEquals(48, history.cpu.size)
        assertNull("Null cells stay null rather than becoming zero", history.cpu[13])
        assertNull(history.cpu[14])
        assertEquals(18.2, history.cpu.first()!!, 0.0)
        assertEquals(24.3, history.cpu.last()!!, 0.0)
        assertEquals(48, history.mem.size)
        val coral = history.detectorInferenceMs["coral"]!!
        assertEquals(48, coral.size)
        assertNull(coral[13])
        assertEquals(8.1, coral.first()!!, 0.0)
        assertEquals(48, history.storageFreeMb.size)
        assertEquals(102400.0, history.storageFreeMb.last()!!, 0.0)
        assertTrue(history.hasAnySparkline(listOf("coral")))
    }

    @Test
    fun parsesMissingBlocksNullsUnknownKeysAndCappedLength() {
        val empty = parseHealthHistory("{}", fallbackRange = HealthHistoryRange.ONE_HOUR)
        assertEquals(HealthHistoryStatus.UNAVAILABLE, empty.status)
        assertEquals(HealthHistoryRange.ONE_HOUR, empty.range)
        assertFalse(empty.isAvailable)
        assertTrue(empty.cpu.isEmpty())
        assertTrue(empty.detectorInferenceMs.isEmpty())

        val partial = parseHealthHistory(
            """
            {
              "status": "ok",
              "range": "7d",
              "future_key": {"nested": true},
              "series": {
                "system": {"cpu": [10.0, null, "bad", 20.5, 30.0]},
                "detectors": {"coral": "not_an_object", "cpu1": {"inference_ms": [12.0, null, 15.0, 18.0]}}
              }
            }
            """.trimIndent(),
        )
        assertEquals(HealthHistoryStatus.OK, partial.status)
        assertEquals(HealthHistoryRange.SEVEN_DAYS, partial.range)
        assertEquals(listOf(10.0, null, null, 20.5, 30.0), partial.cpu)
        assertTrue(partial.mem.isEmpty())
        assertTrue(partial.storageFreeMb.isEmpty())
        assertEquals(setOf("cpu1"), partial.detectorInferenceMs.keys)

        val oversizedValues = (1..60).joinToString(",") { "$it.0" }
        val capped = parseHealthHistory("""{"status":"ok","series":{"system":{"cpu":[$oversizedValues]}}}""")
        assertEquals(HealthHistory.MAX_POINTS, capped.cpu.size)
        assertEquals(13.0, capped.cpu.first()!!, 0.0)
        assertEquals(60.0, capped.cpu.last()!!, 0.0)
    }

    @Test
    fun parsesDisabledAndUnavailableStatuses() {
        val disabled = parseHealthHistory(
            """{"status":"disabled","range":"1h","series":{"system":{"cpu":[],"mem":[]},"detectors":{},"storage":{"free_mb":[]}}}""",
        )
        assertEquals(HealthHistoryStatus.DISABLED, disabled.status)
        assertFalse(disabled.isAvailable)
        assertFalse(disabled.hasAnySparkline(listOf("coral")))

        val unavailable = parseHealthHistory("""{"status":"unavailable","range":"24h"}""")
        assertEquals(HealthHistoryStatus.UNAVAILABLE, unavailable.status)
        assertFalse(unavailable.isAvailable)

        val notAnObject = parseHealthHistory("[]", fallbackRange = HealthHistoryRange.SEVEN_DAYS)
        assertEquals(HealthHistoryStatus.UNAVAILABLE, notAnObject.status)
        assertEquals(HealthHistoryRange.SEVEN_DAYS, notAnObject.range)

        // Preserves 30-cell (1h) and 42-cell (7d) server cell counts without padding.
        val cells1h = (1..30).joinToString(",") { "$it.0" }
        val oneHour = parseHealthHistory("""{"status":"ok","range":"1h","cell_seconds":120,"series":{"system":{"cpu":[$cells1h]}}}""")
        assertEquals(30, oneHour.cpu.size)
        assertEquals(120, oneHour.cellSeconds)

        val cells7d = (1..42).joinToString(",") { "$it.0" }
        val sevenDays = parseHealthHistory("""{"status":"ok","range":"7d","cell_seconds":14400,"series":{"system":{"cpu":[$cells7d]}}}""")
        assertEquals(42, sevenDays.cpu.size)
        assertEquals(14400, sevenDays.cellSeconds)
    }

    @Test
    fun apiHealthHistoryReturnsUnavailableOn404AndThrowsOn500() = runTest {
        val api = FrigateApi(buildHttpClient(null, null), serverRule.server.url("/").toString())

        serverRule.server.enqueue(MockResponse.Builder().code(200).body(fixture).build())
        val ok = api.healthHistory(HealthHistoryRange.TWENTY_FOUR_HOURS)
        assertEquals(HealthHistoryStatus.OK, ok.status)
        assertEquals("/api/fork/app/health/history?range=24h", serverRule.server.takeRequest().target)

        serverRule.server.enqueue(MockResponse.Builder().code(404).body("{}").build())
        val missing = api.healthHistory(HealthHistoryRange.ONE_HOUR)
        assertEquals(HealthHistoryStatus.UNAVAILABLE, missing.status)
        assertEquals(HealthHistoryRange.ONE_HOUR, missing.range)
        assertEquals("/api/fork/app/health/history?range=1h", serverRule.server.takeRequest().target)

        serverRule.server.enqueue(MockResponse.Builder().code(500).body("{}").build())
        try {
            api.healthHistory(HealthHistoryRange.SEVEN_DAYS)
            fail("Expected HTTP 500")
        } catch (e: HttpException) {
            assertEquals(500, e.code)
        }
        assertEquals("/api/fork/app/health/history?range=7d", serverRule.server.takeRequest().target)
    }

    @Test
    fun apiRestartSendsSinglePostWithCsrfHeaderAndPropagatesErrors() = runTest {
        val api = FrigateApi(buildHttpClient(null, null), serverRule.server.url("/").toString())

        serverRule.server.enqueue(MockResponse.Builder().code(200).body("""{"success":true}""").build())
        api.restart()
        val request = serverRule.server.takeRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/restart", request.target)
        assertEquals("1", request.headers["X-CSRF-TOKEN"])

        serverRule.server.enqueue(MockResponse.Builder().code(403).body("{}").build())
        try {
            api.restart()
            fail("Expected HTTP 403")
        } catch (e: HttpException) {
            assertEquals(403, e.code)
        }
        assertEquals(2, serverRule.server.requestCount)
    }
}
