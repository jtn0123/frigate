package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.HealthHistoryRange
import com.jtn.frigateviewer.data.HealthHistoryStatus
import com.jtn.frigateviewer.data.HealthService
import com.jtn.frigateviewer.data.HealthVerdict
import com.jtn.frigateviewer.data.VerdictStatus
import com.jtn.frigateviewer.data.buildHttpClient
import com.jtn.frigateviewer.data.parseHealth
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
import mockwebserver3.SocketEffect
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
class HealthHoldersTest {
    @get:Rule val serverRule = MockWebServerRule()

    private val healthJson = javaClass.classLoader!!.getResource("health.json")!!.readText()
    private val historyJson = javaClass.classLoader!!.getResource("health_history.json")!!.readText()

    @Test
    fun historyHolderKeepsOldSeriesWhileRangeLoadsAndPollsEveryFiveMinutes() = runTest {
        val requests = AtomicInteger(0)
        val allow1hReply = CountDownLatch(1)
        val entered1h = CountDownLatch(1)
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests.incrementAndGet()
                val range = request.url.queryParameter("range") ?: "24h"
                if (range == "1h") {
                    entered1h.countDown()
                    allow1hReply.await(5, TimeUnit.SECONDS)
                }
                return MockResponse.Builder().body(historyJson.replace("\"24h\"", "\"$range\"")).build()
            }
        }
        val api = FrigateApi(buildHttpClient(null, null), serverRule.server.url("/").toString())
        val clock = AtomicLong(1_000L)
        val holder = HealthHistoryHolder(backgroundScope, clock::get)

        val job = launch { holder.follow(api) }
        runCurrent()
        while (holder.history == null) {
            Thread.sleep(10)
            runCurrent()
        }
        assertEquals(1, requests.get())

        // Switching to uncached 1h keeps previous 24h series visible (dimmed) while loading.
        val switchJob = holder.selectRange(HealthHistoryRange.ONE_HOUR, api)!!
        runCurrent()
        assertTrue(entered1h.await(5, TimeUnit.SECONDS))
        assertTrue(holder.loadingRange)
        assertNotNull("Old series stays visible while loading", holder.history)
        assertEquals(HealthHistoryRange.TWENTY_FOUR_HOURS, holder.history!!.range)
        allow1hReply.countDown()
        switchJob.join()
        assertFalse(holder.loadingRange)
        assertEquals(HealthHistoryRange.ONE_HOUR, holder.history!!.range)

        // Switching back to fresh 24h uses cache immediately without a request.
        assertNull(holder.selectRange(HealthHistoryRange.TWENTY_FOUR_HOURS, api))
        assertEquals(2, requests.get())

        // Pull to refresh forces an immediate fetch; 5m advance triggers periodic fetch.
        holder.refreshNow(api).join()
        assertEquals(3, requests.get())
        clock.addAndGet(HealthHistoryHolder.HISTORY_REFRESH_MS)
        advanceTimeBy(HealthHistoryHolder.HISTORY_REFRESH_MS + 100)
        runCurrent()
        while (requests.get() < 4) {
            Thread.sleep(10)
            runCurrent()
        }
        assertEquals(4, requests.get())
        job.cancel()
    }

    @Test
    fun historyHolderResetDuringInFlightFetchDropsStaleReplyAndErrorsPreserveCache() = runTest {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var mode = "stall"
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when (mode) {
                "stall" -> {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    MockResponse.Builder().code(200).body(historyJson).build()
                }
                "ok" -> MockResponse.Builder().code(200).body(historyJson).build()
                "500" -> MockResponse.Builder().code(500).body("{}").build()
                "bad_json" -> MockResponse.Builder().code(200).body("{bad").build()
                else -> MockResponse.Builder().code(404).body("{}").build()
            }
        }
        val api = FrigateApi(buildHttpClient(null, null), serverRule.server.url("/").toString())
        val holder = HealthHistoryHolder(backgroundScope)

        val inflight = holder.refreshNow(api)
        runCurrent()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        holder.reset()
        release.countDown()
        inflight.join()
        assertNull("Reset drops in-flight reply", holder.history)
        assertFalse(holder.loadingRange)

        mode = "ok"
        holder.refreshNow(api).join()
        assertEquals(HealthHistoryStatus.OK, holder.history!!.status)
        mode = "500"
        holder.refreshNow(api).join()
        assertEquals(HealthHistoryStatus.OK, holder.history!!.status)

        // Failed fetch for a new range reverts selection so old range lines are never shown under the new pill.
        holder.selectRange(HealthHistoryRange.ONE_HOUR, api)!!.join()
        assertEquals(HealthHistoryRange.TWENTY_FOUR_HOURS, holder.range)
        assertEquals(HealthHistoryRange.TWENTY_FOUR_HOURS, holder.history!!.range)
        assertFalse(holder.loadingRange)

        mode = "bad_json"
        holder.refreshNow(api).join()
        assertEquals(HealthHistoryStatus.OK, holder.history!!.status)
        mode = "404"
        holder.refreshNow(api).join()
        assertEquals(HealthHistoryStatus.UNAVAILABLE, holder.history!!.status)
    }

    @Test
    fun restartTappedWhileSendingPostsOnceAndTransportDropEntersRestarting() = runTest {
        val postCalls = AtomicInteger(0)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var dropSocket = false
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                postCalls.incrementAndGet()
                if (dropSocket) {
                    return MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build()
                }
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                return MockResponse.Builder().code(200).body("{}").build()
            }
        }
        val api = FrigateApi(buildHttpClient(null, null), serverRule.server.url("/").toString())
        val clock = AtomicLong(10_000L)
        val holder = HealthRestartHolder(backgroundScope, onSessionLost = {}, nowMillis = clock::get)

        val first = holder.restart(api, currentUptimeSeconds = 5_000L)!!
        runCurrent()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertEquals(RestartState.Sending, holder.state)
        assertNull("Second tap while Sending must not post", holder.restart(api, currentUptimeSeconds = 5_000L))
        release.countDown()
        first.join()
        assertEquals(1, postCalls.get())
        assertEquals(RestartState.Restarting(uncertainReply = false), holder.state)

        // Reset and test a lost reply during shutdown (transport drop enters uncertain Restarting).
        holder.reset()
        dropSocket = true
        holder.restart(api, currentUptimeSeconds = 5_000L)!!.join()
        assertEquals(2, postCalls.get())
        assertEquals(RestartState.Restarting(uncertainReply = true), holder.state)
        holder.reset()
    }

    @Test
    fun restartRequiresNewProcessEvidenceAndHandlesTimeoutDidNotRestartAndErrorClear() = runTest {
        var code = 200
        serverRule.server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse.Builder().code(code).body("{}").build()
        }
        val api = FrigateApi(buildHttpClient(null, null), serverRule.server.url("/").toString())
        val clock = AtomicLong(100_000L)
        val holder = HealthRestartHolder(backgroundScope, onSessionLost = {}, nowMillis = clock::get)
        val base = parseHealth(healthJson)

        // 1. Old STARTING verdict during grace period or growing uptime must NOT clear Restarting.
        holder.restart(api, currentUptimeSeconds = 30L)!!.join()
        clock.addAndGet(2_000L)
        holder.onHealthUpdated(
            base.copy(verdict = HealthVerdict(VerdictStatus.STARTING, 0, 0, emptyList()), service = HealthService(uptimeSeconds = 32L)),
        )
        assertTrue("Stale STARTING during grace ignored", holder.state is RestartState.Restarting)

        clock.addAndGet(15_000L)
        holder.onHealthUpdated(
            base.copy(verdict = HealthVerdict(VerdictStatus.STARTING, 0, 0, emptyList()), service = HealthService(uptimeSeconds = 47L)),
        )
        assertTrue("Growing uptime of old process ignored", holder.state is RestartState.Restarting)

        // Past 45s grace with same growing process transitions to DidNotRestart.
        clock.addAndGet(HealthRestartHolder.DID_NOT_RESTART_GRACE_MS)
        holder.onHealthUpdated(base.copy(service = HealthService(uptimeSeconds = 95L)))
        assertEquals(RestartState.DidNotRestart, holder.state)

        // 2. Even after an unrelated failed poll, a growing same-process uptime still reports DidNotRestart (N2).
        holder.restart(api, currentUptimeSeconds = 500L)!!.join()
        clock.addAndGet(15_000L)
        holder.onHealthPollFailed()
        clock.addAndGet(15_000L)
        holder.onHealthUpdated(
            base.copy(verdict = HealthVerdict(VerdictStatus.STARTING, 0, 0, emptyList()), service = HealthService(uptimeSeconds = 530L)),
        )
        assertTrue("Same process after failed poll must not clear early", holder.state is RestartState.Restarting)
        clock.addAndGet(HealthRestartHolder.DID_NOT_RESTART_GRACE_MS)
        holder.onHealthUpdated(base.copy(service = HealthService(uptimeSeconds = 575L)))
        assertEquals(RestartState.DidNotRestart, holder.state)

        // 3. Confirmed new process after failed poll clears Restarting.
        holder.restart(api, currentUptimeSeconds = 40L)!!.join()
        clock.addAndGet(15_000L)
        holder.onHealthPollFailed()
        clock.addAndGet(15_000L)
        holder.onHealthUpdated(
            base.copy(verdict = HealthVerdict(VerdictStatus.STARTING, 0, 0, emptyList()), service = HealthService(uptimeSeconds = 12L)),
        )
        assertEquals(RestartState.Idle, holder.state)

        // 4. 3-minute timeout transitions to TimedOut, and a later good poll clears it back to Idle (N1).
        holder.restart(api, currentUptimeSeconds = 5_000L)!!.join()
        advanceTimeBy(HealthRestartHolder.RESTART_TIMEOUT_MS + 100L)
        runCurrent()
        assertEquals(RestartState.TimedOut, holder.state)
        holder.onHealthUpdated(base.copy(service = HealthService(uptimeSeconds = 200L)))
        assertEquals("Good poll after TimedOut clears back to Idle", RestartState.Idle, holder.state)

        // 5. Gateway 502 during shutdown enters Restarting(uncertainReply = true); 500 sets Failed and clears on good poll.
        code = 502
        holder.restart(api, currentUptimeSeconds = 5_000L)!!.join()
        assertEquals(RestartState.Restarting(uncertainReply = true), holder.state)
        holder.reset()

        code = 500
        holder.restart(api, currentUptimeSeconds = 5_000L)!!.join()
        assertTrue(holder.state is RestartState.Failed)
        holder.onHealthUpdated(base)
        assertEquals(RestartState.Idle, holder.state)
    }
}
