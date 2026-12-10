package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.RecordingSpan
import com.jtn.frigateviewer.data.Remote
import java.time.ZoneId

internal const val TIMELINE_LEAD_SECONDS = 300L
internal const val LIVE_RETRY_SECONDS = 120L
internal const val PREFETCH_LEAD_MS = 25_000L
internal const val PREFETCH_RETRY_BACKOFF_MS = 8_000L
internal const val MAX_PREFETCH_FAILURES = 2

internal data class QueuedWindow(val clock: TimelineClock, val searchEnd: Long)

internal data class TimelineWindowConfig(
    val day: TimelineDay,
    val zone: ZoneId,
    val rolling: Boolean,
    val eventEnd: Long? = null,
)

internal data class TimelineWindowSaved(
    val extendedEnd: Long,
    val at: Long,
    val playFrom: Long,
    val playTo: Long,
    val playClipStartMs: Long,
    val preferLatest: Boolean,
)

internal data class PrefetchRequest(val from: Long, val to: Long, val target: Long)

internal data class LookupRequest(val from: Long, val lookup: Long, val following: Boolean)

internal sealed interface PrefetchAction {
    data object None : PrefetchAction
    data object RewindPlayer : PrefetchAction
    data class Append(val clock: TimelineClock) : PrefetchAction
}

internal sealed interface AdvanceAction {
    data object None : AdvanceAction
    data object RewindPlayer : AdvanceAction
}

internal sealed interface PlayAction {
    data object None : PlayAction
    data class Seek(val positionMs: Long) : PlayAction
    data object RetryFromStart : PlayAction
}

internal data class TimelineWindowState(
    val dayFrom: Long,
    val dayEnd: Long,
    val extendedEnd: Long,
    val playFrom: Long,
    val playTo: Long,
    val playClipStartMs: Long = 0L,
    val preferLatest: Boolean = false,
    val scrubbing: Boolean = false,
    val advance: Boolean = false,
    val advanceTargetEnd: Long = maxOf(dayEnd, extendedEnd),
    val queuedWindow: QueuedWindow? = null,
    val prefetchTargetEnd: Long? = null,
    val prefetchFailedCount: Int = 0,
    val prefetchRetryReady: Boolean = true,
    val prefetchRetryAtMs: Long? = null,
    val clock: TimelineClock? = null,
    val gap: CoverageLookup.Gap? = null,
    val coverageAttempt: Int = 0,
    val coverageFailure: Failure? = null,
    val resolvedFor: Long? = null,
    val checkedNoFootageEnd: Long = 0L,
    val stopAtEnd: Boolean = false,
    val rewindRequested: Boolean = false,
) {
    val end: Long get() = maxOf(dayEnd, extendedEnd)
    val latest: Long get() = end - 1
    val windowStart: Long get() = playFrom
    val windowEnd: Long get() = playTo
    val following: Boolean get() = advance
    val lookup: Long get() = if (following) windowEnd else windowStart
    val resolvingCoverage: Boolean
        get() {
            val active = clock
            val hasKnownClock = active != null && active.from == windowStart && !active.isLinear
            return !following && resolvedFor != windowStart && !hasKnownClock
        }
    val lookupFailed: Boolean get() = gap == null && !resolvingCoverage && clock?.isLinear == true
    val displayClock: TimelineClock get() = clockFor(clock, windowStart, windowEnd)
    val knownClock: TimelineClock? get() = displayClock.takeUnless { it.isLinear }

    fun isNearLiveEdge(openedNow: Long, nowSeconds: Long): Boolean = maxOf(openedNow, nowSeconds) - windowEnd <= LIVE_RETRY_SECONDS

    fun canStartPrefetch(expectedWindowStart: Long): Boolean {
        val idle = queuedWindow == null && prefetchTargetEnd == null && !advance
        val retryAllowed = prefetchRetryReady && prefetchFailedCount < MAX_PREFETCH_FAILURES
        val atLoadedEnd = playFrom == expectedWindowStart && !scrubbing && playTo >= end
        val canPrefetch = idle && retryAllowed && gap == null
        return atLoadedEnd && canPrefetch
    }
}

/**
 * Plain state holder for Timeline window stitching: active window bounds, coverage lookup,
 * prefetching, playlist append, gap and failure handling, backoff, and live-edge extension.
 * Holds no Compose state so every transition can be driven with a fake clock on the JVM.
 */
internal class TimelineWindows(
    private val config: TimelineWindowConfig,
    start: Long,
    landAtEnd: Boolean,
    private val wallClockMs: () -> Long,
    private val backoffClockMs: (() -> Long)? = wallClockMs,
    saved: TimelineWindowSaved? = null,
) {
    private val day: TimelineDay get() = config.day
    private val initialExtendedEnd: Long = saved?.extendedEnd ?: day.end
    private val initialEnd: Long = maxOf(day.end, initialExtendedEnd)

    internal var onStateChanged: ((TimelineWindowState) -> Unit)? = null
    internal var onAtChanged: ((Long) -> Unit)? = null

    var at: Long = saved?.at ?: start.coerceIn(day.from, initialEnd - 1)
        private set(value) {
            if (field != value) {
                field = value
                onAtChanged?.invoke(value)
            }
        }

    var snapshot: TimelineWindowState = run {
        val initialFrom = saved?.playFrom ?: at
        TimelineWindowState(
            dayFrom = day.from,
            dayEnd = day.end,
            extendedEnd = initialExtendedEnd,
            playFrom = initialFrom,
            playTo = saved?.playTo ?: playlistEnd(initialFrom, initialEnd),
            playClipStartMs = saved?.playClipStartMs ?: 0L,
            preferLatest = saved?.preferLatest ?: landAtEnd,
        )
    }
        private set(value) {
            if (field != value) {
                field = value
                onStateChanged?.invoke(value)
            }
        }

    val savedState: TimelineWindowSaved
        get() = TimelineWindowSaved(
            extendedEnd = snapshot.extendedEnd,
            at = at,
            playFrom = snapshot.playFrom,
            playTo = snapshot.playTo,
            playClipStartMs = snapshot.playClipStartMs,
            preferLatest = snapshot.preferLatest,
        )

    val nextSearchEnd: Long?
        get() = nextWindowSearchEnd(
            windowEnd = snapshot.playTo,
            loadedEnd = snapshot.end,
            availableEnd = day.availableEnd(wallClockMs() / 1000, config.zone, config.rolling, config.eventEnd),
            checkedNoFootageEnd = snapshot.checkedNoFootageEnd,
        )

    val canContinueAtEnd: Boolean get() = snapshot.queuedWindow != null || nextSearchEnd != null

    val prefetchBackoffDelayMs: Long?
        get() = if (snapshot.prefetchFailedCount in 1 until MAX_PREFETCH_FAILURES) PREFETCH_RETRY_BACKOFF_MS else null

    fun onPrefetchBackoffElapsed() {
        if (snapshot.prefetchFailedCount in 1 until MAX_PREFETCH_FAILURES) {
            snapshot = snapshot.copy(prefetchRetryReady = true, prefetchRetryAtMs = null)
        }
    }

    fun onApproachingEnd(expectedWindowStart: Long = snapshot.playFrom): Long? {
        val retryClock = backoffClockMs
        val retryAt = snapshot.prefetchRetryAtMs
        val backoffElapsed = retryClock != null && retryAt != null && retryClock() >= retryAt
        if (!snapshot.prefetchRetryReady && backoffElapsed) {
            snapshot = snapshot.copy(prefetchRetryReady = true, prefetchRetryAtMs = null)
        }
        val current = snapshot
        val target = if (current.canStartPrefetch(expectedWindowStart)) nextSearchEnd else null
        if (target != null) {
            snapshot = current.copy(prefetchTargetEnd = target)
        }
        return target
    }

    fun onMediaItemChanged(matchesQueued: (TimelineClock) -> Boolean): Boolean {
        val current = snapshot
        val queued = current.queuedWindow ?: return false
        if (!matchesQueued(queued.clock)) return false
        val nextEnd = maxOf(current.end, queued.searchEnd)
        val nextExtended = maxOf(current.extendedEnd, nextEnd)
        if (!current.scrubbing) {
            at = queued.clock.wallAt(0).toLong().coerceAtMost(nextEnd - 1)
        }
        val fromChanged = queued.clock.from != current.playFrom
        var updated = current.copy(
            extendedEnd = nextExtended,
            clock = queued.clock,
            gap = null,
            playClipStartMs = queued.clock.clipStartMs,
            playFrom = queued.clock.from,
            playTo = queued.clock.to,
        ).resetPerWindow()
        if (fromChanged) {
            updated = updated.copy(coverageFailure = null, resolvedFor = null)
        }
        snapshot = updated
        return true
    }

    fun onDeferredRewind() {
        snapshot = snapshot.copy(rewindRequested = true, stopAtEnd = false)
    }

    fun onEnded(expectedWindowStart: Long = snapshot.playFrom) {
        val current = snapshot
        if (current.scrubbing || current.playFrom != expectedWindowStart) return
        current.knownClock?.let { at = it.wallAt(it.totalMs).toLong().coerceAtMost(current.latest) }
        val readyToAdvance = !current.stopAtEnd && !current.advance
        val noPendingExtension = current.prefetchTargetEnd == null && current.queuedWindow == null
        if (readyToAdvance && noPendingExtension) {
            val target = nextSearchEnd
            snapshot = if (target != null) {
                current.copy(advanceTargetEnd = target, advance = true)
            } else {
                current.copy(stopAtEnd = true)
            }
        }
    }

    fun onPosition(positionMs: Long, expectedWindowStart: Long = snapshot.playFrom) {
        val current = snapshot
        if (current.scrubbing || current.playFrom != expectedWindowStart) return
        if (current.stopAtEnd) snapshot = current.copy(stopAtEnd = false)
        at = current.displayClock.wallAt(positionMs).toLong().coerceAtMost(current.latest)
    }

    fun onScrub(time: Long) {
        at = time
        snapshot = snapshot.copy(scrubbing = true)
    }

    fun play(time: Long, hasPlaybackError: Boolean): PlayAction {
        val current = snapshot
        val clamped = time.coerceIn(day.from, current.latest)
        val outcome = current.applyPlay(clamped, hasPlaybackError)
        at = outcome.nextAt
        snapshot = outcome.state
        return outcome.action
    }

    fun reload(resetSource: Boolean = false) {
        val current = snapshot
        snapshot = if (resetSource) {
            current.copy(
                clock = null,
                gap = null,
                queuedWindow = null,
                prefetchTargetEnd = null,
                prefetchFailedCount = 0,
                prefetchRetryReady = true,
                prefetchRetryAtMs = null,
                coverageFailure = null,
                resolvedFor = null,
            )
        } else {
            val base = current.copy(prefetchFailedCount = 0, prefetchRetryReady = true, prefetchRetryAtMs = null)
            val active = base.clock
            val needsCoverage = base.gap == null && (active == null || active.from != base.playFrom || active.isLinear)
            if (needsCoverage) {
                base.copy(
                    clock = if (active?.isLinear == true) null else active,
                    coverageAttempt = base.coverageAttempt + 1,
                    coverageFailure = null,
                    resolvedFor = null,
                )
            } else {
                base
            }
        }
    }

    suspend fun prefetchNext(
        request: PrefetchRequest,
        fetchSpans: suspend (Long, Long) -> Remote<List<RecordingSpan>>,
        isFinishedPlaying: () -> Boolean,
        isStillApproachingEnd: () -> Boolean,
    ): PrefetchAction {
        val searchEnd = maxOf(snapshot.end, request.target)
        val next = firstPlayableWindow(request.to, searchEnd) { after, before ->
            (fetchSpans(after, before) as? Remote.Ready)?.value
        }
        val current = snapshot
        val stale = current.playFrom != request.from || current.playTo != request.to || current.prefetchTargetEnd != request.target
        if (stale) return PrefetchAction.None
        val outcome = current.applyPrefetchResult(
            next = next,
            searchEnd = searchEnd,
            finishedPlaying = isFinishedPlaying(),
            isStillApproachingEnd = isStillApproachingEnd,
            nextBackoffAtMs = { backoffClockMs?.invoke()?.plus(PREFETCH_RETRY_BACKOFF_MS) },
        )
        outcome.nextAt?.let { at = it }
        snapshot = outcome.state
        return outcome.action
    }

    suspend fun resolveLookup(
        request: LookupRequest,
        fetchSpans: suspend (Long, Long) -> Remote<List<RecordingSpan>>,
        fetchEarlier: suspend (Long, Long) -> Remote<List<RecordingSpan>>,
        isFinishedPlaying: () -> Boolean,
    ): AdvanceAction {
        val active = snapshot.clock
        if (active != null && active.from == request.lookup && !active.isLinear) {
            if (!request.following) snapshot = snapshot.copy(resolvedFor = snapshot.playFrom)
            return AdvanceAction.None
        }
        var lastFailure: Failure? = null
        val spans = recordSpans(fetchSpans) { lastFailure = it }
        return if (request.following) {
            val searchEnd = maxOf(snapshot.end, snapshot.advanceTargetEnd)
            val next = firstPlayableWindow(request.lookup, searchEnd, spans)
            val current = snapshot
            if (current.playFrom != request.from || !current.advance) {
                AdvanceAction.None
            } else {
                val outcome = current.applyAdvanceResult(next, searchEnd, at, isFinishedPlaying())
                outcome.nextAt?.let { at = it }
                snapshot = outcome.state
                outcome.action
            }
        } else {
            val earlier = recordSpans(fetchEarlier) { lastFailure = it }
            val result = resolveTimelineWindow(
                request.lookup,
                day.from,
                snapshot.end,
                snapshot.preferLatest,
                TIMELINE_LEAD_SECONDS,
                earlier,
                spans,
            )
            val current = snapshot
            if (current.playFrom == request.from && !current.advance) {
                val outcome = current.applyCoverageLookup(result, at, lastFailure)
                outcome.nextAt?.let { at = it }
                snapshot = outcome.state
            }
            AdvanceAction.None
        }
    }
}

private fun recordSpans(
    fetch: suspend (Long, Long) -> Remote<List<RecordingSpan>>,
    onFailure: (Failure) -> Unit,
): suspend (Long, Long) -> List<RecordingSpan>? = { after, before ->
    when (val reply = fetch(after, before)) {
        is Remote.Ready -> reply.value
        is Remote.Failed -> {
            onFailure(reply.failure)
            null
        }
        Remote.Loading -> null
    }
}

private data class PlayOutcome(val state: TimelineWindowState, val nextAt: Long, val action: PlayAction)

private data class PrefetchOutcome(val state: TimelineWindowState, val nextAt: Long?, val action: PrefetchAction)

private data class AdvanceOutcome(val state: TimelineWindowState, val nextAt: Long?, val action: AdvanceAction)

private data class CoverageOutcome(val state: TimelineWindowState, val nextAt: Long?)

private fun TimelineWindowState.resetPerWindow(): TimelineWindowState = copy(
    advance = false,
    advanceTargetEnd = end,
    checkedNoFootageEnd = 0L,
    stopAtEnd = false,
    rewindRequested = false,
    queuedWindow = null,
    prefetchTargetEnd = null,
    prefetchFailedCount = 0,
    prefetchRetryReady = true,
    prefetchRetryAtMs = null,
)

private fun TimelineWindowState.switchWindow(newFrom: Long, newTo: Long, clipStartMs: Long): TimelineWindowState {
    val fromChanged = newFrom != playFrom
    val windowChanged = fromChanged || newTo != playTo
    var updated = copy(playClipStartMs = clipStartMs, playFrom = newFrom, playTo = newTo)
    if (windowChanged) {
        updated = updated.resetPerWindow()
        if (fromChanged) {
            updated = updated.copy(coverageFailure = null, resolvedFor = null)
        }
    }
    return updated
}

private fun TimelineWindowState.applyPlay(clamped: Long, hasPlaybackError: Boolean): PlayOutcome {
    val base = copy(rewindRequested = false, stopAtEnd = false, scrubbing = false, preferLatest = false, advance = false)
    val known = knownClock
    val offset = known?.positionAt(clamped.toDouble())
    return when {
        offset != null && !hasPlaybackError && gap == null ->
            PlayOutcome(base, known.wallAt(offset).toLong(), PlayAction.Seek(offset))
        playFrom == clamped -> when {
            gap != null -> PlayOutcome(base, clamped, PlayAction.None)
            hasPlaybackError -> PlayOutcome(base, clamped, PlayAction.RetryFromStart)
            clock?.isLinear == true -> PlayOutcome(
                base.copy(coverageAttempt = coverageAttempt + 1, coverageFailure = null, resolvedFor = null),
                clamped,
                PlayAction.Seek(0L),
            )
            else -> PlayOutcome(base, clamped, PlayAction.Seek(0L))
        }
        else -> PlayOutcome(
            base.copy(gap = null).switchWindow(clamped, playlistEnd(clamped, end), clipStartMs = 0L),
            clamped,
            PlayAction.None,
        )
    }
}

private fun TimelineWindowState.applyPrefetchResult(
    next: TimelineClock?,
    searchEnd: Long,
    finishedPlaying: Boolean,
    isStillApproachingEnd: () -> Boolean,
    nextBackoffAtMs: () -> Long?,
): PrefetchOutcome {
    val cleared = copy(prefetchTargetEnd = null)
    return when {
        next == null -> {
            val checked = cleared.copy(checkedNoFootageEnd = searchEnd)
            if (!finishedPlaying) {
                PrefetchOutcome(checked, null, PrefetchAction.None)
            } else {
                val action = if (rewindRequested) PrefetchAction.RewindPlayer else PrefetchAction.None
                PrefetchOutcome(checked.copy(rewindRequested = false, stopAtEnd = true), null, action)
            }
        }
        playTo >= end && next.isLinear -> {
            val failures = prefetchFailedCount + 1
            val retryAt = if (failures < MAX_PREFETCH_FAILURES) nextBackoffAtMs() else null
            val failed = cleared.copy(
                prefetchRetryReady = false,
                prefetchFailedCount = failures,
                prefetchRetryAtMs = retryAt,
                stopAtEnd = stopAtEnd || finishedPlaying,
            )
            PrefetchOutcome(failed, null, PrefetchAction.None)
        }
        finishedPlaying -> {
            val clipStartMs = next.initialLeadInMs
            val clipped = next.withClipStart(clipStartMs)
            val updated = cleared.copy(
                extendedEnd = maxOf(extendedEnd, searchEnd),
                clock = clipped,
                gap = null,
                stopAtEnd = false,
                rewindRequested = false,
            ).switchWindow(clipped.from, clipped.to, clipStartMs)
            val nextAt = if (!scrubbing) clipped.wallAt(0).toLong().coerceAtMost(searchEnd - 1) else null
            PrefetchOutcome(updated, nextAt, PrefetchAction.None)
        }
        !scrubbing && isStillApproachingEnd() -> {
            val clipStartMs = next.initialLeadInMs
            val clipped = next.withClipStart(clipStartMs)
            PrefetchOutcome(cleared.copy(queuedWindow = QueuedWindow(clipped, searchEnd)), null, PrefetchAction.Append(clipped))
        }
        else -> PrefetchOutcome(cleared, null, PrefetchAction.None)
    }
}

private fun TimelineWindowState.applyAdvanceResult(
    next: TimelineClock?,
    searchEnd: Long,
    at: Long,
    finishedPlaying: Boolean,
): AdvanceOutcome = when {
    !finishedPlaying || scrubbing -> AdvanceOutcome(copy(rewindRequested = false, advance = false), null, AdvanceAction.None)
    next == null || (playTo >= end && next.isLinear) -> {
        val action = if (rewindRequested) AdvanceAction.RewindPlayer else AdvanceAction.None
        val stopped = copy(
            rewindRequested = false,
            checkedNoFootageEnd = if (next == null) searchEnd else checkedNoFootageEnd,
            stopAtEnd = true,
            advance = false,
        )
        AdvanceOutcome(stopped, null, action)
    }
    else -> {
        val clipStartMs = next.initialLeadInMs
        val clipped = next.withClipStart(clipStartMs)
        val updated = copy(
            extendedEnd = maxOf(extendedEnd, searchEnd),
            clock = clipped,
            gap = null,
        ).switchWindow(clipped.from, clipped.to, clipStartMs)
        val shouldResetAt = !scrubbing && (clipped.from != playFrom || at == playFrom)
        val nextAt = if (shouldResetAt) clipped.wallAt(0).toLong().coerceAtMost(searchEnd - 1) else null
        AdvanceOutcome(updated, nextAt, AdvanceAction.None)
    }
}

private fun validatedClipStart(resolved: TimelineClock, state: TimelineWindowState): Long {
    val keepClip = resolved.from == state.playFrom && resolved.to == state.playTo
    return when {
        !keepClip -> 0L
        resolved.isLinear -> state.playClipStartMs
        state.playClipStartMs == 0L -> 0L
        else -> minOf(state.playClipStartMs, resolved.initialLeadInMs)
    }
}

private fun TimelineWindowState.applyCoverageLookup(
    result: CoverageLookup,
    at: Long,
    lastFailure: Failure?,
): CoverageOutcome = when (result) {
    is CoverageLookup.Gap -> CoverageOutcome(
        copy(resolvedFor = playFrom, preferLatest = false, coverageFailure = null, clock = null, gap = result),
        null,
    )
    is CoverageLookup.Playable -> {
        val validatedClip = validatedClipStart(result.clock, this)
        val next = if (validatedClip > 0L && !result.clock.isLinear) result.clock.withClipStart(validatedClip) else result.clock
        val nextFailure = if (next.isLinear) lastFailure ?: Failure.Other else null
        val clipChanged = validatedClip != playClipStartMs
        val resetPlayhead = next.from != playFrom || at == playFrom || clipChanged
        val nextAt = if (!scrubbing && resetPlayhead) next.wallAt(0).toLong() else null
        val fromChanged = next.from != playFrom
        val switched = copy(
            resolvedFor = playFrom,
            preferLatest = if (!next.isLinear) false else preferLatest,
            clock = next,
            gap = null,
        ).switchWindow(next.from, next.to, validatedClip)
        CoverageOutcome(if (fromChanged) switched else switched.copy(coverageFailure = nextFailure), nextAt)
    }
}
