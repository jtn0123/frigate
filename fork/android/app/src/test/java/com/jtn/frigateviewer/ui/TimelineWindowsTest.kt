package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.RecordingSpan
import com.jtn.frigateviewer.data.Remote
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM tests for [TimelineWindows] using a fake clock with no Compose runtime. */
class TimelineWindowsTest {
    private val zone = ZoneId.of("UTC")
    private val date = LocalDate.of(2024, 3, 8)
    private val openedAt = date.atTime(8, 38, 9).atZone(zone).toEpochSecond()
    private val initialEnd = openedAt - LIVE_EDGE_SECONDS
    private val windowStart = initialEnd - 30L

    private fun span(start: Double, end: Double, durationMs: Long = ((end - start) * 1000).toLong()) =
        RecordingSpan(start, end, durationMs)

    private fun continuousSpans(from: Long, to: Long): List<RecordingSpan> =
        (from until to step 10L).map { s -> span(s.toDouble(), minOf(s + 10L, to).toDouble()) }

    private fun rollingWindows(
        nowMs: () -> Long,
        backoffClockMs: (() -> Long)? = nowMs,
        start: Long = windowStart,
        landAtEnd: Boolean = true,
        saved: TimelineWindowSaved? = null,
    ): TimelineWindows {
        val day = TimelineDay.rolling(openedAt, zone)
        return TimelineWindows(
            config = TimelineWindowConfig(day, zone, rolling = true),
            start = start,
            landAtEnd = landAtEnd,
            wallClockMs = nowMs,
            backoffClockMs = backoffClockMs,
            saved = saved,
        )
    }

    private fun resolveInitial(windows: TimelineWindows, spans: List<RecordingSpan>) = runBlocking {
        val state = windows.snapshot
        windows.resolveLookup(
            request = LookupRequest(state.windowStart, state.lookup, state.following),
            fetchSpans = { _, _ -> Remote.Ready(spans) },
            fetchEarlier = { _, _ -> Remote.Ready(emptyList()) },
            isFinishedPlaying = { false },
        )
    }

    @Test
    fun prefetchTimingWaitsForMinimumExtensionAndGuardsState() {
        var nowMs = openedAt * 1000L
        val windows = rollingWindows(nowMs = { nowMs })
        resolveInitial(windows, continuousSpans(windowStart, initialEnd))

        // Before MIN_EXTENSION_SECONDS elapses, prefetch does not trigger.
        assertFalse(windows.canContinueAtEnd)
        assertNull(windows.onApproachingEnd())

        nowMs = (openedAt + MIN_EXTENSION_SECONDS - 1) * 1000L
        assertFalse(windows.canContinueAtEnd)
        assertNull(windows.onApproachingEnd())

        // Once MIN_EXTENSION_SECONDS elapses, scrubbing still suppresses prefetch.
        val extendedEnd = initialEnd + MIN_EXTENSION_SECONDS
        nowMs = (extendedEnd + LIVE_EDGE_SECONDS) * 1000L
        assertTrue(windows.canContinueAtEnd)

        windows.onScrub(windowStart + 10)
        assertNull("Scrubbing blocks prefetch", windows.onApproachingEnd())

        // Releasing scrub inside the window re-enables prefetch; stale windowStart is ignored.
        windows.play(windowStart + 10, hasPlaybackError = false)
        assertNull("Stale windowStart is ignored", windows.onApproachingEnd(expectedWindowStart = windowStart - 10))
        assertEquals(extendedEnd, windows.onApproachingEnd())
        assertEquals(extendedEnd, windows.snapshot.prefetchTargetEnd)

        // Second call while prefetch is in flight must not re-trigger.
        assertNull(windows.onApproachingEnd())

        // Historical days never prefetch past midnight even if the fake clock advances hours ahead.
        val pastDate = date.minusDays(2)
        val pastDay = TimelineDay.containing(pastDate.atTime(23, 59).atZone(zone).toEpochSecond(), openedAt, zone)
        var pastClockMs = openedAt * 1000L
        val historical = TimelineWindows(
            config = TimelineWindowConfig(pastDay, zone, rolling = false),
            start = pastDay.end - 30L,
            landAtEnd = false,
            wallClockMs = { pastClockMs },
        )
        pastClockMs += 3_600_000L
        assertFalse(historical.canContinueAtEnd)
        assertNull(historical.onApproachingEnd())
    }

    @Test
    fun prefetchAppendsClippedWindowAndMediaItemTransitionActivatesIt() = runBlocking {
        var nowMs = openedAt * 1000L
        val windows = rollingWindows(nowMs = { nowMs })
        resolveInitial(windows, continuousSpans(windowStart, initialEnd))

        val extendedEnd = initialEnd + MIN_EXTENSION_SECONDS
        nowMs = (extendedEnd + LIVE_EDGE_SECONDS) * 1000L
        val target = checkNotNull(windows.onApproachingEnd())
        assertEquals(extendedEnd, target)

        // First segment has a 4.75 s keyframe lead-in (above 150 ms threshold) so it must be clipped.
        val leadInMs = 4_750L
        val firstWallSpan = (10_000L - leadInMs) / 1000.0
        val nextSpans = listOf(span(initialEnd.toDouble(), initialEnd + firstWallSpan, durationMs = 10_000L)) +
            (0 until 5).map { i -> span(initialEnd + firstWallSpan + i * 10.0, initialEnd + firstWallSpan + (i + 1) * 10.0, 10_000L) }

        val append = windows.prefetchNext(
            PrefetchRequest(windowStart, initialEnd, target),
            fetchSpans = { _, _ -> Remote.Ready(nextSpans) },
            isFinishedPlaying = { false },
            isStillApproachingEnd = { true },
        ) as PrefetchAction.Append
        assertEquals(initialEnd, append.clock.from)
        assertEquals(extendedEnd, append.clock.to)
        assertEquals(leadInMs, append.clock.clipStartMs)
        assertNotNull(windows.snapshot.queuedWindow)
        assertNull(windows.snapshot.prefetchTargetEnd)
        assertTrue(windows.canContinueAtEnd)
        assertNull("Queued window suppresses duplicate prefetch", windows.onApproachingEnd())

        // Non-matching transition leaves queued window untouched; matching activates it and extends end.
        assertFalse(windows.onMediaItemChanged { false })
        assertTrue(windows.onMediaItemChanged { it.from == initialEnd && it.to == extendedEnd })
        assertEquals(extendedEnd, windows.snapshot.end)
        assertEquals(initialEnd, windows.snapshot.windowStart)
        assertEquals(extendedEnd, windows.snapshot.windowEnd)
        assertEquals(leadInMs, windows.snapshot.playClipStartMs)
        assertEquals(initialEnd, windows.at)
        assertNull(windows.snapshot.queuedWindow)
        assertFalse(windows.snapshot.stopAtEnd)

        // Seeking away during a second prefetch drops the result; finishing playback activates directly.
        val thirdEnd = extendedEnd + MIN_EXTENSION_SECONDS
        nowMs = (thirdEnd + LIVE_EDGE_SECONDS) * 1000L
        val secondTarget = checkNotNull(windows.onApproachingEnd())
        val dropped = windows.prefetchNext(
            PrefetchRequest(initialEnd, extendedEnd, secondTarget),
            fetchSpans = { _, _ -> Remote.Ready(continuousSpans(extendedEnd, thirdEnd)) },
            isFinishedPlaying = { false },
            isStillApproachingEnd = { false },
        )
        assertEquals(PrefetchAction.None, dropped)
        assertNull(windows.snapshot.queuedWindow)

        val thirdTarget = checkNotNull(windows.onApproachingEnd())
        val direct = windows.prefetchNext(
            PrefetchRequest(initialEnd, extendedEnd, thirdTarget),
            fetchSpans = { _, _ -> Remote.Ready(continuousSpans(extendedEnd, thirdEnd)) },
            isFinishedPlaying = { true },
            isStillApproachingEnd = { true },
        )
        assertEquals(PrefetchAction.None, direct)
        assertEquals(extendedEnd, windows.snapshot.windowStart)
        assertEquals(thirdEnd, windows.snapshot.windowEnd)
        assertEquals(extendedEnd, windows.at)
    }

    @Test
    fun advanceAcrossGapSkipsEmptySliceAndResolvesGapLookup() = runBlocking {
        val pastDate = date.minusDays(2)
        val dayStart = pastDate.atStartOfDay(zone).toEpochSecond()
        val slice2Start = dayStart + 7_200L
        val slice3Start = dayStart + 14_400L
        val pastDay = TimelineDay.containing(dayStart + 100L, openedAt, zone)
        val windows = TimelineWindows(
            TimelineWindowConfig(pastDay, zone, rolling = false),
            start = dayStart,
            landAtEnd = false,
            wallClockMs = { openedAt * 1000L },
        )
        val slice1Spans = continuousSpans(dayStart, dayStart + 60L)
        val slice3Spans = continuousSpans(slice3Start + 30L, slice3Start + 90L)
        resolveInitial(windows, slice1Spans)
        assertEquals(dayStart, windows.snapshot.windowStart)
        assertEquals(slice2Start, windows.snapshot.windowEnd)

        // Reaching end of slice 1 advances across empty slice 2 into slice 3.
        windows.onEnded()
        assertTrue(windows.snapshot.advance)
        assertEquals(slice2Start, windows.snapshot.lookup)
        val queries = mutableListOf<Pair<Long, Long>>()
        val action = windows.resolveLookup(
            LookupRequest(windows.snapshot.windowStart, windows.snapshot.lookup, following = true),
            fetchSpans = { after, before ->
                queries += after to before
                Remote.Ready(if (after == slice3Start) slice3Spans else emptyList())
            },
            fetchEarlier = { _, _ -> Remote.Ready(emptyList()) },
            isFinishedPlaying = { true },
        )
        assertEquals(AdvanceAction.None, action)
        assertEquals(listOf(slice2Start to slice3Start, slice3Start to slice3Start + 7_200L), queries)
        assertEquals(slice3Start, windows.snapshot.windowStart)
        assertEquals(slice3Start + 30L, windows.at)
        assertFalse(windows.snapshot.advance)

        // Scrubbing past the last recording resolves a Gap with a jump target, and play() jumps out.
        windows.play(slice3Start + 3_600L, hasPlaybackError = false)
        windows.resolveLookup(
            LookupRequest(windows.snapshot.windowStart, windows.snapshot.lookup, following = false),
            fetchSpans = { _, _ -> Remote.Ready(emptyList()) },
            fetchEarlier = { _, _ -> Remote.Ready(slice3Spans) },
            isFinishedPlaying = { false },
        )
        val gap = checkNotNull(windows.snapshot.gap)
        val expectedJump = (slice3Start + 90L - TIMELINE_LEAD_SECONDS).coerceIn(pastDay.from, pastDay.end - 1)
        assertEquals(expectedJump, gap.lastStart)
        assertEquals(PlayAction.None, windows.play(checkNotNull(gap.lastStart), hasPlaybackError = false))
        assertNull(windows.snapshot.gap)
        assertEquals(expectedJump, windows.snapshot.windowStart)

        // Pausing while an advance lookup is in flight cancels the advance without switching windows.
        val beforeWindow = windows.snapshot.windowStart
        resolveInitial(windows, slice3Spans)
        windows.onEnded()
        windows.resolveLookup(
            LookupRequest(beforeWindow, windows.snapshot.lookup, following = true),
            fetchSpans = { _, _ -> Remote.Ready(slice3Spans) },
            fetchEarlier = { _, _ -> Remote.Ready(emptyList()) },
            isFinishedPlaying = { false },
        )
        assertFalse(windows.snapshot.advance)
        assertEquals(beforeWindow, windows.snapshot.windowStart)
    }

    @Test
    fun stopAtEndOfRangeHandlesHistoricalDayAndEmptyLiveEdge() = runBlocking {
        // Historical day stops cleanly at midnight with no advance.
        val pastDate = date.minusDays(2)
        val pastDay = TimelineDay.containing(pastDate.atTime(23, 59).atZone(zone).toEpochSecond(), openedAt, zone)
        val historical = TimelineWindows(
            config = TimelineWindowConfig(pastDay, zone, rolling = false),
            start = pastDay.end - 30L,
            landAtEnd = false,
            wallClockMs = { openedAt * 1000L },
        )
        resolveInitial(historical, continuousSpans(pastDay.end - 30L, pastDay.end))
        historical.onEnded()
        assertTrue(historical.snapshot.stopAtEnd)
        assertFalse(historical.snapshot.advance)
        assertEquals(pastDay.end - 1, historical.at)

        // Steady onPosition updates at without firing state changes, after clearing stopAtEnd once.
        var stateEvents = 0
        var atEvents = 0
        historical.onStateChanged = { stateEvents++ }
        historical.onAtChanged = { atEvents++ }
        historical.onPosition(5_000L)
        assertFalse(historical.snapshot.stopAtEnd)
        assertEquals(1, stateEvents)
        historical.onPosition(10_000L)
        assertEquals("Steady position ticks must not emit window state changes", 1, stateEvents)
        assertEquals(2, atEvents)

        // Live rolling day with no newer footage checks once via prefetch, records checkedNoFootageEnd, and stops.
        var nowMs = openedAt * 1000L
        val live = rollingWindows(nowMs = { nowMs })
        resolveInitial(live, continuousSpans(windowStart, initialEnd))
        val extendedEnd = initialEnd + MIN_EXTENSION_SECONDS
        nowMs = (extendedEnd + LIVE_EDGE_SECONDS) * 1000L
        val target = checkNotNull(live.onApproachingEnd())
        val emptyPrefetch = live.prefetchNext(
            request = PrefetchRequest(windowStart, initialEnd, target),
            fetchSpans = { _, _ -> Remote.Ready(emptyList()) },
            isFinishedPlaying = { false },
            isStillApproachingEnd = { true },
        )
        assertEquals(PrefetchAction.None, emptyPrefetch)
        assertEquals(extendedEnd, live.snapshot.checkedNoFootageEnd)

        // Advancing less than MIN_EXTENSION_SECONDS past checkedNoFootageEnd does not re-check.
        nowMs += (MIN_EXTENSION_SECONDS - 10L) * 1000L
        assertNull(live.nextSearchEnd)
        live.onEnded()
        assertTrue(live.snapshot.stopAtEnd)
        assertFalse(live.snapshot.advance)
    }

    @Test
    fun prefetchFailureBacksOffOnFakeClockAndStopsAfterMaxFailures() = runBlocking {
        var nowMs = openedAt * 1000L
        val windows = rollingWindows(nowMs = { nowMs })
        resolveInitial(windows, continuousSpans(windowStart, initialEnd))

        val extendedEnd = initialEnd + MIN_EXTENSION_SECONDS
        nowMs = (extendedEnd + LIVE_EDGE_SECONDS) * 1000L

        // First prefetch fails with HTTP 502: enters 8 s backoff.
        val firstTarget = checkNotNull(windows.onApproachingEnd())
        windows.prefetchNext(
            request = PrefetchRequest(windowStart, initialEnd, firstTarget),
            fetchSpans = { _, _ -> Remote.Failed(Failure.Http(502, "/coverage")) },
            isFinishedPlaying = { false },
            isStillApproachingEnd = { true },
        )
        assertEquals(1, windows.snapshot.prefetchFailedCount)
        assertFalse(windows.snapshot.prefetchRetryReady)
        assertEquals(PREFETCH_RETRY_BACKOFF_MS, windows.prefetchBackoffDelayMs)

        // Advancing fake clock up to 1 ms before backoff expiry keeps retries suppressed.
        nowMs += PREFETCH_RETRY_BACKOFF_MS - 1L
        assertNull("Suppressed before 8 s backoff elapses", windows.onApproachingEnd())

        // Reaching exact 8 s unlocks exactly one retry.
        nowMs += 1L
        val secondTarget = checkNotNull(windows.onApproachingEnd())
        assertTrue(windows.snapshot.prefetchRetryReady)

        // Second 502 hits MAX_PREFETCH_FAILURES and stops further prefetching.
        windows.prefetchNext(
            request = PrefetchRequest(windowStart, initialEnd, secondTarget),
            fetchSpans = { _, _ -> Remote.Failed(Failure.Http(502, "/coverage")) },
            isFinishedPlaying = { false },
            isStillApproachingEnd = { true },
        )
        assertEquals(MAX_PREFETCH_FAILURES, windows.snapshot.prefetchFailedCount)
        assertNull(windows.prefetchBackoffDelayMs)

        nowMs += PREFETCH_RETRY_BACKOFF_MS * 10L
        assertNull("No retries after hitting MAX_PREFETCH_FAILURES", windows.onApproachingEnd())

        // reload() clears prefetch failure count so prefetching works again.
        windows.reload()
        assertEquals(0, windows.snapshot.prefetchFailedCount)
        assertTrue(windows.snapshot.prefetchRetryReady)
        assertNotNull(windows.onApproachingEnd())

        // Compose-wired mode (backoffClockMs = null) unlocks via onPrefetchBackoffElapsed().
        val composeMode = rollingWindows(nowMs = { nowMs }, backoffClockMs = null)
        resolveInitial(composeMode, continuousSpans(windowStart, initialEnd))
        val target = checkNotNull(composeMode.onApproachingEnd())
        composeMode.prefetchNext(
            request = PrefetchRequest(windowStart, initialEnd, target),
            fetchSpans = { _, _ -> Remote.Failed(Failure.Http(502, "/coverage")) },
            isFinishedPlaying = { false },
            isStillApproachingEnd = { true },
        )
        assertFalse(composeMode.snapshot.prefetchRetryReady)
        nowMs += PREFETCH_RETRY_BACKOFF_MS * 2L
        assertNull("Manual backoff mode waits for onPrefetchBackoffElapsed()", composeMode.onApproachingEnd())
        composeMode.onPrefetchBackoffElapsed()
        assertTrue(composeMode.snapshot.prefetchRetryReady)
        assertNotNull(composeMode.onApproachingEnd())
    }

    @Test
    fun coverageFailurePreservesPreferLatestAndRecoversOnReload() = runBlocking {
        val nowMs = openedAt * 1000L
        val windows = rollingWindows(nowMs = { nowMs }, landAtEnd = true)
        assertTrue(windows.snapshot.resolvingCoverage && windows.snapshot.preferLatest)

        // Coverage lookup fails with 503: falls back to linear clock while keeping preferLatest = true.
        val unavailable = Failure.Http(503, "/coverage")
        windows.resolveLookup(
            LookupRequest(windowStart, windowStart, following = false),
            fetchSpans = { _, _ -> Remote.Failed(unavailable) },
            fetchEarlier = { _, _ -> Remote.Failed(unavailable) },
            isFinishedPlaying = { false },
        )
        assertFalse(windows.snapshot.resolvingCoverage)
        assertTrue(windows.snapshot.lookupFailed)
        assertEquals(unavailable, windows.snapshot.coverageFailure)
        assertTrue("preferLatest must stay armed across coverage retry", windows.snapshot.preferLatest)

        // Manual reload clears linear clock, bumps coverageAttempt, and retried lookup lands via preferLatest.
        windows.reload()
        assertEquals(1, windows.snapshot.coverageAttempt)
        assertNull(windows.snapshot.clock)
        assertNull(windows.snapshot.coverageFailure)
        assertTrue(windows.snapshot.resolvingCoverage)

        val earlierStart = windowStart - 600L
        val earlierEnd = windowStart - 100L
        val landedStart = earlierEnd - TIMELINE_LEAD_SECONDS
        windows.resolveLookup(
            LookupRequest(windowStart, windowStart, following = false),
            fetchSpans = { after, _ ->
                Remote.Ready(if (after == landedStart) continuousSpans(landedStart, earlierEnd) else emptyList())
            },
            fetchEarlier = { _, _ -> Remote.Ready(continuousSpans(earlierStart, earlierEnd)) },
            isFinishedPlaying = { false },
        )
        assertFalse(windows.snapshot.lookupFailed)
        assertNull(windows.snapshot.coverageFailure)
        assertFalse(windows.snapshot.preferLatest)
        assertEquals(landedStart, windows.snapshot.windowStart)

        // Re-running resolveLookup when clock already covers lookup marks resolvedFor with zero fetches.
        var fetchCount = 0
        windows.resolveLookup(
            LookupRequest(landedStart, landedStart, following = false),
            fetchSpans = { _, _ -> Remote.Ready(emptyList<RecordingSpan>()).also { fetchCount++ } },
            fetchEarlier = { _, _ -> Remote.Ready(emptyList()) },
            isFinishedPlaying = { false },
        )
        assertEquals(0, fetchCount)
        assertEquals(landedStart, windows.snapshot.resolvedFor)

        // Restoring a clipped window re-validates playClipStartMs when retention removed the leading clip.
        val saved = TimelineWindowSaved(initialEnd, windowStart + 10L, windowStart, initialEnd, 4_750L, false)
        val restored = rollingWindows(nowMs = { nowMs }, saved = saved)
        val prunedSpans = listOf(span((windowStart + 10L).toDouble(), (windowStart + 13L).toDouble(), 3_000L))
        resolveInitial(restored, prunedSpans)
        assertEquals("Pruned clip with no lead-in clamps saved clipStartMs to 0", 0L, restored.snapshot.playClipStartMs)
        assertEquals(windowStart + 10L, restored.at)
    }

    @Test
    fun playAtEndedWindowRearmsAndContinuesOrRewindsWhenEmpty() = runBlocking {
        // Case A: G34 flow where newer footage arrives after stopping at the live edge.
        var nowMs = openedAt * 1000L
        val windows = rollingWindows(nowMs = { nowMs })
        resolveInitial(windows, continuousSpans(windowStart, initialEnd))

        // Reach live edge while no newer footage exists: stops cleanly.
        windows.onEnded()
        assertTrue(windows.snapshot.stopAtEnd)
        assertFalse(windows.snapshot.advance)
        assertFalse(windows.canContinueAtEnd)

        // Clock advances so newer footage is available, then Play triggers deferred rewind + re-armed onEnded.
        val extendedEnd = initialEnd + MIN_EXTENSION_SECONDS
        nowMs = (extendedEnd + LIVE_EDGE_SECONDS) * 1000L
        assertTrue(windows.canContinueAtEnd)
        windows.onDeferredRewind()
        assertTrue(windows.snapshot.rewindRequested)
        assertFalse(windows.snapshot.stopAtEnd)

        windows.onEnded()
        assertTrue(windows.snapshot.advance)
        assertEquals(extendedEnd, windows.snapshot.advanceTargetEnd)

        val advanceToNew = windows.resolveLookup(
            request = LookupRequest(windowStart, initialEnd, following = true),
            fetchSpans = { _, _ -> Remote.Ready(continuousSpans(initialEnd, extendedEnd)) },
            fetchEarlier = { _, _ -> Remote.Ready(emptyList()) },
            isFinishedPlaying = { true },
        )
        assertEquals(AdvanceAction.None, advanceToNew)
        assertEquals(initialEnd, windows.snapshot.windowStart)
        assertEquals(extendedEnd, windows.snapshot.windowEnd)
        assertFalse(windows.snapshot.rewindRequested)
        assertFalse(windows.snapshot.stopAtEnd)

        // Case B: Play at ended edge when coverage finds no newer footage rewinds the player.
        val thirdEnd = extendedEnd + MIN_EXTENSION_SECONDS
        nowMs = (thirdEnd + LIVE_EDGE_SECONDS) * 1000L
        windows.onDeferredRewind()
        windows.onEnded()
        assertTrue(windows.snapshot.advance)
        val rewindOnEmpty = windows.resolveLookup(
            request = LookupRequest(initialEnd, extendedEnd, following = true),
            fetchSpans = { _, _ -> Remote.Ready(emptyList()) },
            fetchEarlier = { _, _ -> Remote.Ready(emptyList()) },
            isFinishedPlaying = { true },
        )
        assertEquals(AdvanceAction.RewindPlayer, rewindOnEmpty)
        assertEquals(thirdEnd, windows.snapshot.checkedNoFootageEnd)
        assertTrue(windows.snapshot.stopAtEnd)
        assertFalse(windows.snapshot.advance)
        assertFalse(windows.snapshot.rewindRequested)

        // Case C: Play tapped while a prefetch is already in flight and prefetch comes back empty.
        val fourthEnd = thirdEnd + MIN_EXTENSION_SECONDS
        nowMs = (fourthEnd + LIVE_EDGE_SECONDS) * 1000L
        val target = checkNotNull(windows.onApproachingEnd())
        windows.onDeferredRewind()
        val rewindPrefetch = windows.prefetchNext(
            request = PrefetchRequest(initialEnd, extendedEnd, target),
            fetchSpans = { _, _ -> Remote.Ready(emptyList()) },
            isFinishedPlaying = { true },
            isStillApproachingEnd = { true },
        )
        assertEquals(PrefetchAction.RewindPlayer, rewindPrefetch)
        assertEquals(fourthEnd, windows.snapshot.checkedNoFootageEnd)
        assertTrue(windows.snapshot.stopAtEnd)
        assertFalse(windows.snapshot.rewindRequested)
    }

    @Test
    fun playActionsSavedStateAndSourceResetBehaveConsistently() = runBlocking {
        var nowMs = openedAt * 1000L
        val windows = rollingWindows(nowMs = { nowMs })
        resolveInitial(windows, continuousSpans(windowStart, initialEnd))

        // Queue window 2, then seek in-window: keeps queued window intact.
        val extendedEnd = initialEnd + MIN_EXTENSION_SECONDS
        nowMs = (extendedEnd + LIVE_EDGE_SECONDS) * 1000L
        val target = checkNotNull(windows.onApproachingEnd())
        windows.prefetchNext(
            request = PrefetchRequest(windowStart, initialEnd, target),
            fetchSpans = { _, _ -> Remote.Ready(continuousSpans(initialEnd, extendedEnd)) },
            isFinishedPlaying = { false },
            isStillApproachingEnd = { true },
        )
        assertNotNull(windows.snapshot.queuedWindow)

        val seek = windows.play(windowStart + 12L, hasPlaybackError = false)
        assertEquals(PlayAction.Seek(12_000L), seek)
        assertEquals(windowStart + 12L, windows.at)
        assertNotNull("In-window seek must keep queued window", windows.snapshot.queuedWindow)

        // Playing at same start with playback error requests RetryFromStart.
        assertEquals(PlayAction.RetryFromStart, windows.play(windowStart, hasPlaybackError = true))

        // Playing outside current window drops queued window and switches range.
        val earlier = windowStart - 120L
        assertEquals(PlayAction.None, windows.play(earlier, hasPlaybackError = false))
        assertEquals(earlier, windows.snapshot.windowStart)
        assertNull(windows.snapshot.queuedWindow)

        // Same start with linear fallback clock bumps coverageAttempt and seeks to 0.
        windows.resolveLookup(
            request = LookupRequest(earlier, earlier, following = false),
            fetchSpans = { _, _ -> Remote.Failed(Failure.Timeout) },
            fetchEarlier = { _, _ -> Remote.Failed(Failure.Timeout) },
            isFinishedPlaying = { false },
        )
        val attemptBefore = windows.snapshot.coverageAttempt
        assertEquals(PlayAction.Seek(0L), windows.play(earlier, hasPlaybackError = false))
        assertEquals(attemptBefore + 1, windows.snapshot.coverageAttempt)

        // savedState round-trip preserves the 6 saved fields and resets ephemeral fields.
        val saved = windows.savedState
        val restored = rollingWindows(nowMs = { nowMs }, saved = saved)
        assertEquals(saved, restored.savedState)
        assertNull(restored.snapshot.clock)
        assertNull(restored.snapshot.queuedWindow)

        // Source reset clears clock, gap, queued, and failure state.
        windows.reload(resetSource = true)
        assertNull(windows.snapshot.clock)
        assertNull(windows.snapshot.gap)
        assertNull(windows.snapshot.queuedWindow)
        assertNull(windows.snapshot.coverageFailure)

        // isNearLiveEdge boundary check at LIVE_RETRY_SECONDS and +1.
        assertTrue(windows.snapshot.isNearLiveEdge(openedAt, initialEnd + LIVE_RETRY_SECONDS))
        assertFalse(windows.snapshot.isNearLiveEdge(openedAt, initialEnd + LIVE_RETRY_SECONDS + 1L))
    }
}
