package com.jtn.frigateviewer.ui

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** Pure unit tests for [SessionOutageCollector] without Compose or Robolectric. */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionOutageCollectorTest {
    private class FakeTarget : SessionOutageTarget {
        override var serverUnreachable = false
        override var cameraLoadUnreachable = false
        override var reviewLoadUnreachable = false
        override var unconfirmedCameraTimeout = false
        override var cameraBusy = false
        override var recovering = false
        override var allowRouteChecks = true

        var routeUnreachableCalls = 0
        var routeReachableCalls = 0
        var clearCalls = 0
        var cameraRefreshCalls = 0
        var reviewRecoveryCalls = 0

        var routeUnreachableGate: CompletableDeferred<Unit>? = null
        var routeReachableGate: CompletableDeferred<Unit>? = null
        var cameraRefreshGate: CompletableDeferred<Unit>? = null
        var reviewRefreshGate: CompletableDeferred<Unit>? = null
        var onRouteUnreachableFinish: () -> Unit = {}
        var onClearRouteOutage: () -> Unit = {}
        var onCameraRefresh: () -> Unit = {}

        override fun reportUnreachable(): Job? {
            routeUnreachableCalls++
            val gate = routeUnreachableGate ?: return null
            return gate
        }

        override fun reportReachable(): Job? {
            routeReachableCalls++
            return routeReachableGate
        }

        override fun clearRouteOutage() {
            clearCalls++
            onClearRouteOutage()
        }

        override fun refreshCamerasSilently(): Job? {
            cameraRefreshCalls++
            onCameraRefresh()
            return cameraRefreshGate
        }

        override fun refreshReviewsOnRecovery(): Job? {
            reviewRecoveryCalls++
            return reviewRefreshGate
        }
    }

    @Test
    fun confirmedOutageRunsRouteCheckThenSilentCameraReadIfStillUnconfirmed() = runTest {
        val outage = MutableStateFlow(0)
        val connection = MutableStateFlow(FeedConnection(connected = true, generation = 1))
        val target = FakeTarget()
        val routeGate = CompletableDeferred<Unit>()
        target.routeUnreachableGate = routeGate

        val collector = SessionOutageCollector(outage, connection, { false }, target)
        collector.start(this)

        outage.value = 1
        runCurrent()
        assertEquals(1, target.routeUnreachableCalls)
        assertEquals("Waits for route check before silent camera read", 0, target.cameraRefreshCalls)

        // Route check ends without marking server unreachable (e.g. ORIGIN_ERROR left status Home).
        routeGate.complete(Unit)
        runCurrent()
        assertEquals(1, target.cameraRefreshCalls)

        // Same signal does not re-trigger.
        collector.stop()
        collector.start(this)
        runCurrent()
        assertEquals(1, target.routeUnreachableCalls)
        assertEquals(1, target.cameraRefreshCalls)
        collector.stop()
    }

    @Test
    fun confirmedOutageSkipsSilentCameraReadWhenRouteCheckAlreadyConfirmedUnreachable() = runTest {
        val outage = MutableStateFlow(0)
        val connection = MutableStateFlow(FeedConnection(connected = false, generation = 1))
        val target = FakeTarget()
        val routeGate = CompletableDeferred<Unit>()
        target.routeUnreachableGate = routeGate

        val collector = SessionOutageCollector(outage, connection, { false }, target)
        collector.start(this)

        outage.value = 1
        runCurrent()
        assertEquals(1, target.routeUnreachableCalls)

        target.serverUnreachable = true
        routeGate.complete(Unit)
        runCurrent()
        assertEquals(0, target.cameraRefreshCalls)
        collector.stop()
    }

    @Test
    fun confirmedOutageSkipsRouteChecksOnSettingsAndOnUnconfirmedTimeout() = runTest {
        val outage = MutableStateFlow(0)
        val connection = MutableStateFlow(FeedConnection(connected = false, generation = 1))
        val target = FakeTarget().apply {
            allowRouteChecks = false
            routeUnreachableGate = CompletableDeferred<Unit>().apply { complete(Unit) }
        }
        val collector = SessionOutageCollector(outage, connection, { false }, target)
        collector.start(this)

        outage.value = 1
        runCurrent()
        assertEquals(0, target.routeUnreachableCalls)
        assertEquals(1, target.cameraRefreshCalls)

        target.allowRouteChecks = true
        target.unconfirmedCameraTimeout = true
        outage.value = 2
        runCurrent()
        assertEquals(0, target.routeUnreachableCalls)
        assertEquals(2, target.cameraRefreshCalls)
        collector.stop()
    }

    @Test
    fun briefBlipWithNoOutageSignalOrRecoveryStateRunsNoRouteCheckOrCameraRead() = runTest {
        val outage = MutableStateFlow(0)
        val connection = MutableStateFlow(FeedConnection(connected = true, generation = 1))
        val target = FakeTarget()
        val collector = SessionOutageCollector(outage, connection, { false }, target)
        collector.start(this)
        runCurrent()
        val initialRecovery = collector.recoveryGeneration
        val initialClears = target.clearCalls

        // Single drop with no confirmed outage signal, followed by reconnect.
        connection.value = FeedConnection(connected = false, generation = 1)
        runCurrent()
        connection.value = FeedConnection(connected = true, generation = 2)
        runCurrent()

        assertEquals(0, target.routeUnreachableCalls)
        assertEquals(0, target.routeReachableCalls)
        assertEquals(0, target.cameraRefreshCalls)
        assertEquals(initialClears + 1, target.clearCalls)
        assertEquals(initialRecovery + 1, collector.recoveryGeneration)
        collector.stop()
    }

    @Test
    fun reconnectDuringOutageWaitsForRecoveryJobNotifiesScreensAndRefreshesUnreachableReviews() = runTest {
        val outage = MutableStateFlow(0)
        val connection = MutableStateFlow(FeedConnection(connected = false, generation = 1))
        val target = FakeTarget().apply {
            recovering = true
            cameraLoadUnreachable = true
            reviewLoadUnreachable = true
        }
        val reachableGate = CompletableDeferred<Unit>()
        target.routeReachableGate = reachableGate

        val collector = SessionOutageCollector(outage, connection, { true }, target)
        collector.start(this)
        runCurrent()

        connection.value = FeedConnection(connected = true, generation = 2)
        runCurrent()
        assertEquals(1, target.routeReachableCalls)
        assertEquals("Must not clear outage guard while camera load is unreachable", 0, target.clearCalls)
        assertEquals("Screen recovery fires after recoveryJob joins", 0, collector.recoveryGeneration)
        assertEquals(0, target.reviewRecoveryCalls)

        reachableGate.complete(Unit)
        runCurrent()
        assertEquals(1, collector.recoveryGeneration)
        assertEquals(1, target.reviewRecoveryCalls)
        assertEquals(0, target.cameraRefreshCalls)
        collector.stop()
    }

    @Test
    fun reconnectOnSettingsSkipsRouteCheckAndUsesSilentCameraReadWhenNotBusy() = runTest {
        val outage = MutableStateFlow(0)
        val connection = MutableStateFlow(FeedConnection(connected = false, generation = 1))
        val target = FakeTarget().apply {
            recovering = true
            allowRouteChecks = false
            routeReachableGate = CompletableDeferred<Unit>().apply { complete(Unit) }
        }
        val collector = SessionOutageCollector(outage, connection, { true }, target)
        collector.start(this)
        runCurrent()

        connection.value = FeedConnection(connected = true, generation = 2)
        runCurrent()
        assertEquals(0, target.routeReachableCalls)
        assertEquals(1, target.cameraRefreshCalls)
        assertEquals(1, collector.recoveryGeneration)

        // When already busy on Settings, reconnect does not stack a duplicate camera read.
        target.cameraBusy = true
        connection.value = FeedConnection(connected = false, generation = 2)
        runCurrent()
        connection.value = FeedConnection(connected = true, generation = 3)
        runCurrent()
        assertEquals(1, target.cameraRefreshCalls)
        assertEquals(2, collector.recoveryGeneration)
        collector.stop()
    }

    @Test
    fun stopHaltsReactionsWhileBackgroundedAndResetStartsNewSessionCleanly() = runTest {
        val outage = MutableStateFlow(0)
        val connection = MutableStateFlow(FeedConnection(connected = false, generation = 0))
        val target = FakeTarget()
        val collector = SessionOutageCollector(outage, connection, { false }, target)

        collector.start(this)
        runCurrent()
        collector.stop()

        // Events while backgrounded must not trigger reads.
        outage.value = 1
        connection.value = FeedConnection(connected = true, generation = 1)
        runCurrent()
        assertEquals(0, target.cameraRefreshCalls)
        assertEquals(0, collector.recoveryGeneration)

        // Reset adopts current signal as handled so a new session ignores an ended session's outage.
        collector.reset()
        collector.start(this)
        runCurrent()
        assertEquals(0, target.cameraRefreshCalls)

        // A fresh signal in the new session triggers normally.
        outage.value = 2
        runCurrent()
        assertEquals(1, target.cameraRefreshCalls)
        collector.stop()
    }

    @Test
    fun confirmOutageIgnoresBusyOrAlreadyUnreachableState() = runTest {
        val outage = MutableStateFlow(0)
        val connection = MutableStateFlow(FeedConnection(connected = false, generation = 0))
        val target = FakeTarget()
        val collector = SessionOutageCollector(outage, connection, { false }, target)

        target.serverUnreachable = true
        launch { collector.confirmOutage() }.join()
        assertEquals(0, target.routeUnreachableCalls)
        assertEquals(0, target.cameraRefreshCalls)

        target.serverUnreachable = false
        target.cameraBusy = true
        launch { collector.confirmOutage() }.join()
        assertEquals(0, target.routeUnreachableCalls)
        assertEquals(0, target.cameraRefreshCalls)
    }

    @Test
    fun resetWhileConnectedIgnoresOldSessionConnectionAndCatchesNewSessionFirstConnect() = runTest {
        val outage = MutableStateFlow(0)
        val connection = MutableStateFlow(FeedConnection(connected = true, generation = 1))
        val target = FakeTarget().apply {
            recovering = true
            allowRouteChecks = false
            cameraRefreshGate = CompletableDeferred<Unit>().apply { complete(Unit) }
        }
        // Real feed still reports reconnectedSinceOutage = true while the old session's socket is open.
        val collector = SessionOutageCollector(outage, connection, { true }, target)

        // Session replaced in place while old feed's StateFlow still holds connected = true, generation = 1.
        collector.onSessionStarted(foreground = true, scope = this)
        runCurrent()
        advanceTimeBy(SessionOutageCollector.RECOVERY_RETRY_MAX_MS * 2)
        runCurrent()
        assertEquals("Old session's connected state must not count as a reconnect", 0, target.clearCalls)
        assertEquals("Old session's connected state must not trigger route checks", 0, target.routeReachableCalls)
        assertEquals("Old session's connected state must not trigger camera reads or retries", 0, target.cameraRefreshCalls)
        assertEquals(0, collector.recoveryGeneration)

        // New session's first connect uses a higher monotonic generation (even if false in between was conflated).
        connection.value = FeedConnection(connected = true, generation = 2)
        runCurrent()
        assertEquals(1, target.cameraRefreshCalls)
        assertEquals(1, collector.recoveryGeneration)

        // Once a new connection has been seen, stop/start while still recovering honors reconnectedSinceOutage again.
        collector.stop()
        collector.start(this)
        runCurrent()
        assertEquals(2, target.cameraRefreshCalls)
        assertEquals(2, collector.recoveryGeneration)
        collector.stop()
    }

    @Test
    fun failedPostReconnectRecoveryRetriesWhileConnectedAndStopsOnSuccessOrDisconnect() = runTest {
        val outage = MutableStateFlow(0)
        val connection = MutableStateFlow(FeedConnection(connected = false, generation = 1))
        val target = FakeTarget().apply {
            recovering = true
            allowRouteChecks = false
            cameraRefreshGate = CompletableDeferred<Unit>().apply { complete(Unit) }
        }
        val collector = SessionOutageCollector(outage, connection, { true }, target)
        collector.start(this)
        runCurrent()

        // First post-reconnect read fails (recovering stays true while feed stays connected).
        connection.value = FeedConnection(connected = true, generation = 2)
        runCurrent()
        assertEquals(1, target.cameraRefreshCalls)
        assertEquals(1, collector.recoveryGeneration)

        // First bounded retry after RECOVERY_RETRY_MIN_MS also fails, second succeeds.
        advanceTimeBy(SessionOutageCollector.RECOVERY_RETRY_MIN_MS)
        runCurrent()
        assertEquals(2, target.cameraRefreshCalls)
        assertEquals(2, collector.recoveryGeneration)

        target.onCameraRefresh = { target.recovering = false }
        advanceTimeBy(SessionOutageCollector.RECOVERY_RETRY_MIN_MS * 2)
        runCurrent()
        assertEquals(3, target.cameraRefreshCalls)
        assertEquals(3, collector.recoveryGeneration)

        // Once recovered, no more retries fire.
        advanceTimeBy(SessionOutageCollector.RECOVERY_RETRY_MAX_MS * 2)
        runCurrent()
        assertEquals(3, target.cameraRefreshCalls)

        // Disconnecting during a pending retry cancels it cleanly.
        target.onCameraRefresh = {}
        target.recovering = true
        connection.value = FeedConnection(connected = false, generation = 2)
        runCurrent()
        connection.value = FeedConnection(connected = true, generation = 3)
        runCurrent()
        assertEquals(4, target.cameraRefreshCalls)

        connection.value = FeedConnection(connected = false, generation = 3)
        runCurrent()
        advanceTimeBy(SessionOutageCollector.RECOVERY_RETRY_MAX_MS * 2)
        runCurrent()
        assertEquals("Disconnect must cancel pending recovery retry", 4, target.cameraRefreshCalls)
        collector.stop()
    }

    @Test
    fun synchronousStopDuringInitialCollectionCancelsCollector() = runTest {
        val outage = MutableStateFlow(0)
        val connection = MutableStateFlow(FeedConnection(connected = true, generation = 1))
        val target = FakeTarget()
        val collector = SessionOutageCollector(outage, connection, { false }, target)
        target.onClearRouteOutage = { collector.stop() }

        collector.start(this)
        runCurrent()
        assertEquals(1, target.clearCalls)

        outage.value = 1
        runCurrent()
        assertEquals("Collector stopped during initial collection must ignore later outages", 0, target.cameraRefreshCalls)
    }
}
