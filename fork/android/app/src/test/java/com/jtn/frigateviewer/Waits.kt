package com.jtn.frigateviewer

import android.os.Looper
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.robolectric.Shadows.shadowOf

// How the tests wait for work on real threads: OkHttp and MockWebServer,
// Dispatchers.IO, an ExoPlayer's playback thread. A wait checks its condition
// every few milliseconds and fails once its time is up; none sleeps for a fixed
// time. Work on a test dispatcher moves on virtual time instead (advanceUntil in
// tunnel/TunnelFakes.kt). When a test mixes the two, awaitIo waits for the real
// work while running what is due on the test dispatcher, so virtual time stands
// still until the test moves it.

/** How long a wait gives its condition unless it says otherwise. */
const val WAIT_MS = 5_000L

/** How often a wait checks again. */
private const val POLL_MS = 10L

/**
 * Waits in real time until [condition] holds, running [between] after each
 * check that fails, and fails once [timeoutMs] have passed.
 */
fun waitUntil(what: String = "the condition", timeoutMs: Long = WAIT_MS, between: () -> Unit = {}, condition: () -> Boolean) {
    val deadline = System.nanoTime() + Duration.ofMillis(timeoutMs).toNanos()
    while (!condition()) {
        if (System.nanoTime() - deadline > 0) throw AssertionError("Timed out after $timeoutMs ms waiting for $what")
        Thread.sleep(POLL_MS)
        between()
    }
}

/**
 * [waitUntil] for work on real threads, running what is due on this scheduler
 * before each check; its clock never moves, so a virtual timeout cannot fire
 * while a real request is still under way.
 */
fun TestCoroutineScheduler.awaitIo(what: String, timeoutMs: Long = WAIT_MS, condition: () -> Boolean) = waitUntil(what, timeoutMs) {
    runCurrent()
    condition()
}

/**
 * Runs what is due on Robolectric's main looper, after moving its clock on
 * [ms], so a `delay` on the main thread can finish; with 0 its time stands still.
 */
fun runMainLooper(ms: Long = 0) {
    val looper = shadowOf(Looper.getMainLooper())
    if (ms > 0) looper.idleFor(Duration.ofMillis(ms)) else looper.idle()
}

/**
 * [waitUntil], running the main looper between checks: work resumes there
 * after each request, and the test thread is the main thread, so nothing else
 * runs it. Its clock moves on [stepMs] each time; with 0 it stands still.
 */
fun waitOnMain(what: String = "the condition", timeoutMs: Long = WAIT_MS, stepMs: Long = POLL_MS, condition: () -> Boolean) =
    waitUntil(what, timeoutMs, between = { runMainLooper(stepMs) }, condition = condition)

/** Collect once on IO while the test remains free to drive its main dispatcher. */
fun <T> Flow<T>.awaitValue(what: String, timeoutMs: Long = WAIT_MS, between: () -> Unit = {}, predicate: (T) -> Boolean = { true }): T {
    val scope = CoroutineScope(Dispatchers.IO)
    val result = scope.async { first(predicate) }
    try {
        waitUntil(what, timeoutMs, between) { result.isCompleted }
        return runBlocking { result.await() }
    } finally {
        scope.cancel()
    }
}

/** A real-time bound for suspending test work that does not need Android's looper. */
fun <T> runWithDeadline(what: String, block: suspend CoroutineScope.() -> T): T = runBlocking { withinDeadline(what, block) }

suspend fun <T> withinDeadline(what: String, block: suspend CoroutineScope.() -> T): T =
    try {
        withTimeout(WAIT_MS) { block() }
    } catch (error: TimeoutCancellationException) {
        throw AssertionError("Timed out after $WAIT_MS ms waiting for $what", error)
    }

/** A missing request names the fixture and fails on a real-time deadline. */
fun MockWebServer.nextRequest(): RecordedRequest = checkNotNull(takeRequest(WAIT_MS, TimeUnit.MILLISECONDS)) {
    "No request reached MockWebServer on port $port within $WAIT_MS ms"
}
