package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.AuthException
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.RequestCancelled
import com.jtn.frigateviewer.data.buildHttpClient
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The view model's holders for a screen's own data, in virtual time. */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteHoldersTest {
    /** Never called: each fetch here answers from the test instead. */
    private val api = FrigateApi(buildHttpClient(null, pin = null), "http://frigate.invalid/")

    private val sessionLost = mutableListOf<UiText?>()

    /** Answers in order; an exception is thrown as the request failing. */
    private class Answers(vararg answers: Any) {
        private val left = answers.toMutableList()
        var calls = 0
            private set

        fun next(): String {
            calls++
            val answer = left.removeAt(0)
            if (answer is Exception) throw answer
            return answer.toString()
        }
    }

    private fun TestScope.polled(answers: Answers) = Polled(backgroundScope, { sessionLost += it }) { answers.next() }

    @Test
    fun followingFetchesEachIntervalAndKeepsTheLastGoodValueThroughAFailure() = runTest {
        val answers = Answers("one", IOException("down"), "two", "three")
        val health = polled(answers)
        val following = launch { health.follow(api, intervalMs = 1_000) }
        runCurrent()
        assertEquals(Remote.Ready("one"), health.value)

        advanceTimeBy(1_001)
        assertEquals("A failed refresh keeps the figures", Remote.Ready("one"), health.value)
        advanceTimeBy(1_000)
        assertEquals(Remote.Ready("two"), health.value)

        following.cancelAndJoin()
        advanceTimeBy(10_000)
        assertEquals("Leaving the screen stops it", 3, answers.calls)
    }

    @Test
    fun aFirstFailureShowsAndRetryFetchesAgainAtOnce() = runTest {
        val answers = Answers(IOException("down"), "back")
        val health = polled(answers)
        val following = launch { health.follow(api, intervalMs = 60_000) }
        runCurrent()
        assertEquals(Remote.Failed(Failure.Other), health.value)

        health.retry(api)
        assertEquals(Remote.Loading, health.value)
        runCurrent()

        assertEquals(Remote.Ready("back"), health.value)
        following.cancel()
    }

    @Test
    fun anObsoleteRouteRefusalEndsLoadingAndTheNextPollSucceeds() = runTest {
        val health = polled(Answers(RequestCancelled(), "back"))
        val following = launch { health.follow(api, intervalMs = 1_000) }
        runCurrent()
        assertEquals(Remote.Failed(Failure.Cancelled), health.value)
        assertFalse(health.status.refreshing)
        advanceTimeBy(1_001)
        assertEquals(Remote.Ready("back"), health.value)
        assertFalse(health.status.refreshing)
        assertTrue(sessionLost.isEmpty())
        following.cancelAndJoin()
    }

    @Test
    fun aRefusedSessionSignsOut() = runTest {
        val health = polled(Answers(AuthException("401")))
        health.retry(api)
        runCurrent()
        assertEquals(listOf<UiText?>(null), sessionLost)
        assertTrue(health.value is Remote.Failed)
    }

    @Test
    fun resetForgetsTheValue() = runTest {
        val health = polled(Answers("one"))
        health.retry(api)
        runCurrent()
        health.reset()
        assertEquals(Remote.Loading, health.value)
        assertNull(health.status.updatedAt)
        assertFalse(health.manualRefreshing)
    }

    @Test
    fun refreshNowUpdatesInPlaceWithoutBlankingReadyValue() = runTest {
        val answers = Answers("one", "two")
        val health = polled(answers)
        health.retry(api)
        runCurrent()
        assertEquals(Remote.Ready("one"), health.value)
        assertTrue(health.status.updatedAt != null)

        val job = health.refreshNow(api)
        assertEquals("Current value stays visible during pull to refresh", Remote.Ready("one"), health.value)
        job.join()
        assertEquals(Remote.Ready("two"), health.value)
        assertFalse(health.manualRefreshing)
    }

    @Test
    fun refreshNowJoinsInFlightPollAndKeepsIndicatorUntilItCompletes() = runTest {
        val gate = CompletableDeferred<String>()
        var calls = 0
        val health = Polled(backgroundScope, { sessionLost += it }) {
            calls++
            if (calls == 1) "initial" else gate.await()
        }
        val following = launch { health.follow(api, intervalMs = 1_000) }
        runCurrent()
        assertEquals(Remote.Ready("initial"), health.value)

        // Advance to trigger the next background poll, which suspends on gate.
        advanceTimeBy(1_001)
        runCurrent()
        assertEquals(2, calls)
        assertTrue(health.status.refreshing)
        assertFalse(health.manualRefreshing)

        // User pulls to refresh while that poll is still in flight.
        val pull = health.refreshNow(api)
        runCurrent()
        assertEquals("Joins in-flight poll without a duplicate request", 2, calls)
        assertTrue("Indicator stays up until the in-flight poll completes", health.manualRefreshing)

        gate.complete("updated")
        pull.join()
        assertEquals(Remote.Ready("updated"), health.value)
        assertFalse(health.manualRefreshing)
        following.cancelAndJoin()
    }

    @Test
    fun manualRefreshAndRetryInvokeCallbackWhilePeriodicPollsDoNot() = runTest {
        var manualTriggers = 0
        val answers = Answers("one", "two", "three", "four")
        val health = Polled(
            backgroundScope,
            { sessionLost += it },
            onManualRefresh = { manualTriggers++ },
        ) { answers.next() }
        val following = launch { health.follow(api, intervalMs = 1_000) }
        runCurrent()
        assertEquals(0, manualTriggers)
        advanceTimeBy(1_001)
        assertEquals("Periodic polls do not trigger manual refresh hook", 0, manualTriggers)

        health.refreshNow(api).join()
        assertEquals(1, manualTriggers)
        health.retry(api).join()
        assertEquals(2, manualTriggers)
        following.cancelAndJoin()
    }

    @Test
    fun cancelledFirstRefreshCannotClearSecondRefreshStatusOrStoreStaleResult() = runTest {
        var sessionJob = SupervisorJob(backgroundScope.coroutineContext.job)
        val sessionScope = sessionCoroutineScope(backgroundScope) { sessionJob }
        val firstStarted = CompletableDeferred<Unit>()
        val firstUnwind = CompletableDeferred<Unit>()
        val secondReply = CompletableDeferred<String>()
        var calls = 0
        var firstReturned = false
        val health = Polled(sessionScope, { sessionLost += it }) {
            when (++calls) {
                1 -> {
                    withContext(NonCancellable) {
                        firstStarted.complete(Unit)
                        firstUnwind.await()
                    }
                    firstReturned = true
                    "stale"
                }
                else -> secondReply.await()
            }
        }

        val first = health.retry(api)
        runCurrent()
        firstStarted.await()
        assertTrue(health.status.refreshing)

        // Cancel the first refresh's session job mid-flight without calling reset().
        val previousSession = sessionJob
        sessionJob = SupervisorJob(backgroundScope.coroutineContext.job)
        previousSession.cancel()
        runCurrent()

        // Start a second refresh while the first is still unwinding.
        val second = health.retry(api)
        runCurrent()
        assertEquals(2, calls)
        assertTrue(health.status.refreshing)

        // Let the cancelled first refresh return "stale" and verify it neither stores the
        // stale value nor clears the second refresh's status.
        firstUnwind.complete(Unit)
        first.join()
        runCurrent()
        assertTrue("First load returned its stale value after cancellation", firstReturned)
        assertTrue("Cancelled first refresh must not clear second refresh's status", health.status.refreshing)
        assertNotEquals("Cancelled first refresh must not store Ready(\"stale\")", Remote.Ready("stale"), health.value)
        assertEquals(Remote.Loading, health.value)

        secondReply.complete("fresh")
        second.join()
        runCurrent()
        assertEquals(Remote.Ready("fresh"), health.value)
        assertFalse(health.status.refreshing)
    }

    private fun TestScope.cache(answers: Answers, capacity: Int = 16) =
        RemoteCache<String, String>(backgroundScope, { sessionLost += it }, capacity) { _, key -> "$key:${answers.next()}" }

    @Test
    fun aCachedValueIsNotFetchedAgain() = runTest {
        val answers = Answers("a")
        val ptz = cache(answers)
        assertEquals(Remote.Loading, ptz["porch"])

        ptz.load(api, "porch")
        runCurrent()
        assertNull("Turning the phone asks again for what is here", ptz.load(api, "porch"))

        assertEquals(Remote.Ready("porch:a"), ptz["porch"])
        assertEquals(1, answers.calls)
    }

    @Test
    fun oneOnItsWayIsNotAskedForTwice() = runTest {
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val ptz = RemoteCache<String, String>(backgroundScope, {}) { _, key ->
            calls++
            gate.await()
            key
        }
        ptz.load(api, "porch")
        runCurrent()
        assertNull(ptz.load(api, "porch"))
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, calls)
        assertEquals(Remote.Ready("porch"), ptz["porch"])
    }

    @Test
    fun aFailureIsKeptUntilRetriedOrAskedForAgain() = runTest {
        val answers = Answers(IOException("down"), "a", "b")
        val motion = cache(answers)
        motion.load(api, "yard")
        runCurrent()
        assertEquals(Remote.Failed(Failure.Other), motion["yard"])

        motion.retry(api, "yard")
        assertEquals(Remote.Loading, motion["yard"])
        runCurrent()
        assertEquals(Remote.Ready("yard:a"), motion["yard"])
        assertEquals(sessionLost, emptyList<String?>())
    }

    @Test
    fun aFailedOneIsTriedAgainWhenTheScreenOpensAgain() = runTest {
        val answers = Answers(IOException("down"), "a")
        val motion = cache(answers)
        motion.load(api, "yard")
        runCurrent()
        motion.load(api, "yard")
        runCurrent()
        assertEquals(Remote.Ready("yard:a"), motion["yard"])
    }

    @Test
    fun onlyTheNewestKeysAreKept() = runTest {
        val motion = cache(Answers("1", "2", "3"), capacity = 2)
        listOf("a", "b", "c").forEach { motion.load(api, it) }
        runCurrent()
        assertEquals(Remote.Loading, motion["a"])
        // The oldest was dropped before it asked, so the others had the first answers.
        assertEquals(Remote.Ready("b:1"), motion["b"])
        assertEquals(Remote.Ready("c:2"), motion["c"])
    }

    @Test
    fun resetDropsWhatIsOnItsWay() = runTest {
        val gate = CompletableDeferred<Unit>()
        val ptz = RemoteCache<String, String>(backgroundScope, {}) { _, key ->
            gate.await()
            key
        }
        val job: Job = ptz.load(api, "porch")!!
        runCurrent()
        ptz.reset()
        gate.complete(Unit)
        runCurrent()
        assertTrue(job.isCancelled)
        assertEquals("A new session starts afresh", Remote.Loading, ptz["porch"])
    }
}
