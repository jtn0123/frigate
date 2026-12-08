package com.jtn.frigateviewer.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.SkipNext
import androidx.compose.material.icons.outlined.SkipPrevious
import androidx.compose.material.icons.outlined.VideocamOff
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.data.Camera
import com.jtn.frigateviewer.data.Failure
import com.jtn.frigateviewer.data.FrigateApi
import com.jtn.frigateviewer.data.MotionBucket
import com.jtn.frigateviewer.data.RecordingSpan
import com.jtn.frigateviewer.data.Remote
import com.jtn.frigateviewer.data.ReviewItem
import com.jtn.frigateviewer.data.Session
import com.jtn.frigateviewer.data.coverageSpans
import com.jtn.frigateviewer.data.marksCut
import com.jtn.frigateviewer.data.motionActivity
import com.jtn.frigateviewer.data.recordedDays
import com.jtn.frigateviewer.data.recordingSpans
import com.jtn.frigateviewer.data.timelineEvents
import com.jtn.frigateviewer.data.vodUrl
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.delay

internal val LocalRecordingSpans = staticCompositionLocalOf<suspend (FrigateApi, String, Long, Long) -> List<RecordingSpan>> {
    FrigateApi::recordingSpans
}

/** Open on the requested moment, including an event on a day whose footage has expired. */
@Composable
fun TimelineScreen(vm: AppViewModel, session: Session, camera: Camera, entry: Overlay.Timeline) {
    val zone = ZoneId.systemDefault()
    val clock = LocalClock.current
    val now by rememberSaveable { mutableLongStateOf(clock() / 1000) }
    var picked by rememberSaveable { mutableStateOf<Long?>(null) }
    // Remembers how the current day was chosen (tail via Previous vs start via Next or dialog).
    var pickedFromTail by rememberSaveable { mutableStateOf(false) }
    val rolling = entry.rolling && picked == null
    val day = remember(entry, picked, now, zone) {
        when {
            rolling -> TimelineDay.rolling(now, zone)
            picked != null -> TimelineDay.containing(checkNotNull(picked), now, zone)
            else -> TimelineDay.containing(entry.start, now, zone, entry.eventEnd)
        }
    }
    val start = picked ?: if (entry.eventEnd != null) entry.start - EVENT_LEAD_SECONDS else entry.start
    val sessionLost = LocalSessionLost.current
    var attempt by remember { mutableIntStateOf(0) }
    var summary by remember(session.api, camera.name, zone) { mutableStateOf<Remote<List<LocalDate>>>(Remote.Loading) }
    LaunchedEffect(session.api, camera.name, zone, attempt) {
        summary = loadRemote({ sessionLost() }) { session.api.recordedDays(camera.name, zone) }
    }
    val retrySummary: () -> Unit = {
        summary = Remote.Loading
        attempt++
    }
    val days = (summary as? Remote.Ready)?.value
    val picker: @Composable (Boolean) -> Unit = { suppressUnreachable ->
        RecordingDayPicker(day.date, days.orEmpty(), rolling, summary == Remote.Loading) { date, previous ->
            picked = if (previous) {
                date.plusDays(1).atStartOfDay(zone).toEpochSecond() - FIVE_MINUTES
            } else {
                date.atStartOfDay(zone).toEpochSecond()
            }
            pickedFromTail = previous
        }
        val summaryFailed = summary as? Remote.Failed
        if (summaryFailed != null && !(suppressUnreachable && summaryFailed.failure.isUnreachable)) {
            RetryLine(stringResource(R.string.timeline_days_unavailable), RetryGroup, onRetry = retrySummary)
        }
    }
    val missing = remember(day, zone, days) {
        val first = Instant.ofEpochSecond(day.from).atZone(zone).toLocalDate()
        val last = Instant.ofEpochSecond(day.end - 1).atZone(zone).toLocalDate()
        days?.none { it in first..last } == true
    }
    // A server can silently group the summary in UTC for an unfamiliar phone zone.
    // Absolute coverage is authoritative when none of the reported dates match.
    var confirmedEmpty by remember(session.api, camera.name, day, missing) { mutableStateOf(false) }
    LaunchedEffect(session.api, camera.name, day, missing) {
        if (missing && !days.isNullOrEmpty() && day.end > day.from) {
            val spans = loadRemote({ sessionLost() }) { session.api.recordingSpans(camera.name, day.from, day.end) }
            confirmedEmpty = spans is Remote.Ready && spans.value.isEmpty()
        }
    }
    if (day.end <= day.from || days?.isEmpty() == true || confirmedEmpty) {
        Column(Modifier.fillMaxSize().background(Palette.Chrome)) {
            DetailHeader(camera.label, onBack = { vm.nav.back() })
            picker(false)
            TabSheet {
                if (day.end <= day.from) {
                    EmptyState(Icons.Outlined.Schedule, stringResource(R.string.timeline_still_recording))
                } else {
                    val emptyText = if (rolling) R.string.timeline_empty_rolling else R.string.timeline_empty_day
                    EmptyState(Icons.Outlined.VideocamOff, stringResource(emptyText))
                }
            }
        }
    } else {
        TimelinePlayback(
            vm = vm,
            session = session,
            camera = camera,
            start = start,
            day = day,
            zone = zone,
            rolling = rolling,
            eventEnd = entry.eventEnd.takeIf { picked == null },
            landAtEnd = rolling || pickedFromTail,
            now = now,
            summaryFailure = (summary as? Remote.Failed)?.failure,
            summaryIncomplete = summary !is Remote.Ready,
            onRetrySummary = retrySummary,
            picker = picker,
        )
    }
}

/** Keep the player while changing its playlist. Read its moving position only in the controls that display it. */
@Composable
private fun TimelinePlayback(
    vm: AppViewModel,
    session: Session,
    camera: Camera,
    start: Long,
    day: TimelineDay,
    zone: ZoneId,
    rolling: Boolean,
    eventEnd: Long?,
    landAtEnd: Boolean,
    now: Long,
    summaryFailure: Failure?,
    summaryIncomplete: Boolean,
    onRetrySummary: () -> Unit,
    picker: @Composable (Boolean) -> Unit,
) {
    val wallClock = LocalClock.current
    val from = day.from
    var extendedEnd by rememberSaveable(day) { mutableLongStateOf(day.end) }
    val end = maxOf(day.end, extendedEnd)
    val latest = end - 1
    val at = rememberSaveable(day) { mutableLongStateOf(start.coerceIn(from, latest)) }
    var playFrom by rememberSaveable(day) { mutableLongStateOf(at.longValue) }
    var playTo by rememberSaveable(day) { mutableLongStateOf(playlistEnd(playFrom, end)) }
    var playClipStartMs by rememberSaveable(day) { mutableLongStateOf(0L) }
    // Per-day landing intent; kept across failed coverage retries, cleared on success or scrub.
    var preferLatest by rememberSaveable(day) { mutableStateOf(landAtEnd) }
    var scrubbing by remember(day) { mutableStateOf(false) }
    val windowStart = playFrom
    val windowEnd = playTo
    var advance by remember(day, playFrom, playTo) { mutableStateOf(false) }
    var advanceTargetEnd by remember(day, playFrom, playTo) { mutableLongStateOf(end) }
    var queuedWindow by remember(session.api, camera.name, day, windowStart, windowEnd) { mutableStateOf<QueuedWindow?>(null) }
    var prefetchTargetEnd by remember(session.api, camera.name, day, windowStart, windowEnd) { mutableStateOf<Long?>(null) }
    var prefetchFailedCount by remember(session.api, camera.name, day, windowStart, windowEnd) { mutableIntStateOf(0) }
    var prefetchRetryReady by remember(session.api, camera.name, day, windowStart, windowEnd) { mutableStateOf(true) }
    var clock by remember(session.api, camera.name, day) { mutableStateOf<TimelineClock?>(null) }
    var gap by remember(session.api, camera.name, day) { mutableStateOf<CoverageLookup.Gap?>(null) }
    var coverageAttempt by remember(day) { mutableIntStateOf(0) }
    var coverageFailure by remember(session.api, camera.name, day, windowStart, coverageAttempt) { mutableStateOf<Failure?>(null) }
    var resolvedFor by remember(session.api, camera.name, day, windowStart, coverageAttempt) { mutableStateOf<Long?>(null) }
    val following = advance
    val lookup = if (following) windowEnd else windowStart
    val resolvingCoverage = !following && resolvedFor != windowStart && !(clock?.from == windowStart && clock?.isLinear == false)
    val sessionLost = LocalSessionLost.current
    val range = MotionRange(camera.name, from, day.end, MOTION_SCALE_SECONDS)
    LaunchedEffect(session.api, range) { vm.motion.load(session.api, range) }
    val motion = vm.motion[range]
    var extraMotion by remember(session.api, day) { mutableStateOf<List<MotionBucket>>(emptyList()) }
    var motionTailUntil by remember(session.api, day) { mutableLongStateOf(day.end) }
    var motionTailFailure by remember(session.api, day) { mutableStateOf<Failure?>(null) }
    var motionTailAttempt by remember(day) { mutableIntStateOf(0) }
    LaunchedEffect(session.api, camera.name, day, end, motionTailAttempt) {
        if (end <= motionTailUntil) return@LaunchedEffect
        when (
            val reply = loadRemote({ sessionLost() }) {
                session.api.motionActivity(camera.name, motionTailUntil, end, MOTION_SCALE_SECONDS)
            }
        ) {
            is Remote.Ready -> {
                extraMotion = mergeMotionBuckets(extraMotion, reply.value)
                motionTailUntil = end
                motionTailFailure = null
            }
            is Remote.Failed -> motionTailFailure = reply.failure
            Remote.Loading -> Unit
        }
    }
    var eventAttempt by remember(day) { mutableIntStateOf(0) }
    var events by remember(session.api, day) { mutableStateOf<Remote<List<ReviewItem>>>(Remote.Loading) }
    LaunchedEffect(session.api, day, eventAttempt) {
        events = loadRemote({ sessionLost() }) { session.api.timelineEvents(camera.name, from, day.end) }
    }
    var extraEvents by remember(session.api, day) { mutableStateOf<List<ReviewItem>>(emptyList()) }
    var eventsTailUntil by remember(session.api, day) { mutableLongStateOf(day.end) }
    var eventsTailFailure by remember(session.api, day) { mutableStateOf<Failure?>(null) }
    var eventsTailAttempt by remember(day) { mutableIntStateOf(0) }
    LaunchedEffect(session.api, camera.name, day, end, eventsTailAttempt) {
        if (end <= eventsTailUntil) return@LaunchedEffect
        when (val reply = loadRemote({ sessionLost() }) { session.api.timelineEvents(camera.name, eventsTailUntil, end) }) {
            is Remote.Ready -> {
                extraEvents = mergeTimelineEvents(extraEvents, reply.value)
                eventsTailUntil = end
                eventsTailFailure = null
            }
            is Remote.Failed -> eventsTailFailure = reply.failure
            Remote.Loading -> Unit
        }
    }
    val retryMotion: () -> Unit = {
        if (motion !is Remote.Ready) vm.motion.retry(session.api, range)
        if (motionTailFailure != null || motionTailUntil < end) {
            motionTailFailure = null
            motionTailAttempt++
        }
    }
    val retryEvents: () -> Unit = {
        if (events !is Remote.Ready) {
            events = Remote.Loading
            eventAttempt++
        }
        if (eventsTailFailure != null || eventsTailUntil < end) {
            eventsTailFailure = null
            eventsTailAttempt++
        }
    }
    val reloadTimelineData: () -> Unit = {
        prefetchFailedCount = 0
        prefetchRetryReady = true
        if (gap == null && (clock?.from != windowStart || clock?.isLinear == true)) {
            if (clock?.isLinear == true) clock = null
            coverageAttempt++
        }
        if (summaryIncomplete) onRetrySummary()
        if (motion !is Remote.Ready || motionTailFailure != null || motionTailUntil < end) retryMotion()
        if (events !is Remote.Ready || eventsTailFailure != null || eventsTailUntil < end) retryEvents()
    }
    val outage = rememberSharedOutageControl(vm, session, onRetryStart = reloadTimelineData)
    val sharedOutage = outage.active
    val retryTimelineManual = outage.retry
    val activeGap = gap
    val lookupFailed = activeGap == null && !resolvingCoverage && clock?.isLinear == true
    val motionFailure = (motion as? Remote.Failed)?.failure ?: motionTailFailure
    val eventsFailure = (events as? Remote.Failed)?.failure ?: eventsTailFailure
    val lookupFailures = listOf(
        coverageFailure.takeIf { lookupFailed },
        summaryFailure,
        motionFailure,
        eventsFailure,
    )
    val timeoutCount = lookupFailures.count { it == Failure.Timeout }
    val unreachableLookups = lookupFailures.count { it?.isUnreachable == true }
    val confirmedTimeout = sharedOutage || vm.feed.outageConfirmed
    val coverageUnreachable = lookupFailed && isConfirmedTimelineUnreachable(coverageFailure, confirmedTimeout, timeoutCount)
    val summaryUnreachable = isConfirmedTimelineUnreachable(summaryFailure, confirmedTimeout, timeoutCount)
    val motionUnreachable = isConfirmedTimelineUnreachable(motionFailure, confirmedTimeout, timeoutCount)
    val eventsUnreachable = isConfirmedTimelineUnreachable(eventsFailure, confirmedTimeout, timeoutCount)
    val apiUnreachable = coverageUnreachable || summaryUnreachable || motionUnreachable || eventsUnreachable
    val serverUnreachable = apiUnreachable || sharedOutage
    // Stop a buffering player only on a confirmed outage, never on one data endpoint's 502/503/504 while VOD plays.
    val confirmedOutage = sharedOutage || unreachableLookups >= OUTAGE_CONFIRM_TIMEOUTS
    val allMotion = remember(motion, extraMotion) {
        mergeMotionBuckets((motion as? Remote.Ready)?.value.orEmpty(), extraMotion)
    }
    val sorted = remember(events, extraEvents) {
        mergeTimelineEvents((events as? Remote.Ready)?.value.orEmpty(), extraEvents)
    }
    val url = session.api.vodUrl(camera.name, windowStart, windowEnd)
    var mediaAdjustment by remember(session.api, camera.name, day) {
        mutableStateOf<Pair<String, HlsTimelineAdjustment>?>(null)
    }
    val activeAdjustment = mediaAdjustment?.takeIf { it.first == url }?.second
    val displayClock = remember(clock, windowStart, windowEnd, activeAdjustment) {
        val base = clockFor(clock, windowStart, windowEnd)
        activeAdjustment?.let { base.withMediaAdjustment(it.effectiveClipStartMs, it.mediaShiftMs) } ?: base
    }
    val known = displayClock.takeUnless { it.isLinear }
    var checkedNoFootageEnd by remember(day, windowStart, windowEnd) { mutableLongStateOf(0L) }
    var stopAtEnd by remember(day, windowStart, windowEnd) { mutableStateOf(false) }
    var rewindRequested by remember(day, windowStart, windowEnd) { mutableStateOf(false) }
    val nextSearchEnd = {
        nextWindowSearchEnd(
            windowEnd = windowEnd,
            loadedEnd = end,
            availableEnd = day.availableEnd(wallClock() / 1000, zone, rolling, eventEnd),
            checkedNoFootageEnd = checkedNoFootageEnd,
        )
    }
    val playback = rememberVodPlayback(
        session,
        url,
        timelineCamera = camera.name,
        clipStartMs = playClipStartMs,
        continueAtEnd = { queuedWindow != null || nextSearchEnd() != null },
        serverUnreachable = serverUnreachable,
        prefetchLeadMs = PREFETCH_LEAD_MS,
        onApproachingEnd = {
            val idle = queuedWindow == null && prefetchTargetEnd == null && !advance
            val canPrefetch = idle && prefetchRetryReady && prefetchFailedCount < MAX_PREFETCH_FAILURES
            val atLoadedEnd = !scrubbing && windowEnd >= end && activeGap == null
            if (playFrom == windowStart && atLoadedEnd && canPrefetch) {
                nextSearchEnd()?.let { prefetchTargetEnd = it }
            }
        },
        onMediaItemChanged = { uri ->
            val queued = queuedWindow
            if (queued != null && uri == session.api.vodUrl(camera.name, queued.clock.from, queued.clock.to)) {
                val nextEnd = maxOf(end, queued.searchEnd)
                if (nextEnd > extendedEnd) extendedEnd = nextEnd
                val adjustedClock = queued.adjustment?.let {
                    queued.clock.withMediaAdjustment(it.effectiveClipStartMs, it.mediaShiftMs)
                } ?: queued.clock
                clock = queued.clock
                mediaAdjustment = queued.adjustment?.let { uri to it }
                gap = null
                queuedWindow = null
                prefetchTargetEnd = null
                advance = false
                stopAtEnd = false
                rewindRequested = false
                if (!scrubbing) {
                    at.longValue = adjustedClock.wallAt(0).toLong().coerceAtMost(nextEnd - 1)
                }
                playClipStartMs = queued.requestedClipStartMs
                playFrom = queued.clock.from
                playTo = queued.clock.to
            }
        },
        onMediaAdjustment = { uri, adjustment ->
            val queued = queuedWindow
            when {
                uri == url && playFrom == windowStart -> mediaAdjustment = uri to adjustment
                queued != null && uri == session.api.vodUrl(camera.name, queued.clock.from, queued.clock.to) ->
                    queuedWindow = queued.copy(adjustment = adjustment)
            }
        },
        onDeferredRewind = {
            rewindRequested = true
            stopAtEnd = false
        },
        onRetry = retryTimelineManual,
        onEnded = {
            if (!scrubbing && playFrom == windowStart) {
                known?.let { at.longValue = it.wallAt(it.totalMs).toLong().coerceAtMost(latest) }
                val readyToAdvance = !stopAtEnd && !advance
                val noPendingExtension = prefetchTargetEnd == null && queuedWindow == null
                if (readyToAdvance && noPendingExtension) {
                    val target = nextSearchEnd()
                    if (target != null) {
                        advanceTargetEnd = target
                        advance = true
                    } else {
                        stopAtEnd = true
                    }
                }
            }
        },
    ) { ms ->
        if (!scrubbing && playFrom == windowStart) {
            stopAtEnd = false
            at.longValue = displayClock.wallAt(ms).toLong().coerceAtMost(latest)
        }
    }
    LaunchedEffect(playback, gap) {
        val empty = gap != null
        playback.noRecording = empty
        if (empty) {
            playback.error = null
            playback.playerError = null
            playback.outagePaused = false
            playback.player.stop()
        }
    }
    var recoveredThisOutage by remember(playback) { mutableStateOf(false) }
    val playerError = playback.playerError ?: playback.player.playerError
    val missing = playback.error != null && missingPlaylist(playerError)
    val playerUnreachable = playback.error != null &&
        (playback.errorDuringOutage || isUnreachablePlaybackError(playerError, serverUnreachable = serverUnreachable))
    val recoverFromOutageOnce: () -> Unit = {
        if (!recoveredThisOutage) {
            recoveredThisOutage = true
            reloadTimelineData()
            when {
                playback.error != null && (playback.errorDuringOutage || playerUnreachable || (missing && apiUnreachable)) ->
                    playback.recoverFromError()
                playback.outagePaused && activeGap == null && playback.error == null -> playback.resumeFromOutage()
                playback.outagePaused -> playback.outagePaused = false
            }
        }
    }
    val outageActive = confirmedOutage || playback.outagePaused || playback.playerError != null
    val fullyRecovered = !confirmedOutage && !apiUnreachable && !playback.outagePaused && playback.error == null
    LaunchedEffect(playback, outageActive, fullyRecovered) {
        if (outageActive || fullyRecovered) {
            recoveredThisOutage = false
        }
    }
    LaunchedEffect(playback, confirmedOutage, activeGap, playback.playbackState, playback.error) {
        val canPauseBuffering = confirmedOutage && activeGap == null && playback.error == null
        if (canPauseBuffering && playback.playbackState == Player.STATE_BUFFERING) {
            playback.pauseForOutage()
        } else if (!confirmedOutage && playback.outagePaused) {
            recoverFromOutageOnce()
        }
    }
    LaunchedEffect(session.api, camera.name, day, windowStart, windowEnd, prefetchFailedCount) {
        if (prefetchFailedCount in 1 until MAX_PREFETCH_FAILURES) {
            delay(PREFETCH_RETRY_BACKOFF_MS)
            prefetchRetryReady = true
        }
    }
    val readSpans = LocalRecordingSpans.current
    LaunchedEffect(session.api, camera.name, day, windowStart, windowEnd, prefetchTargetEnd) {
        val target = prefetchTargetEnd ?: return@LaunchedEffect
        val searchEnd = maxOf(end, target)
        val fetchSpans: suspend (Long, Long) -> List<RecordingSpan>? = { after, before ->
            when (val reply = loadRemote({ sessionLost() }) { readSpans(session.api, camera.name, after, before) }) {
                is Remote.Ready -> reply.value
                is Remote.Failed -> null
                Remote.Loading -> null
            }
        }
        val next = firstPlayableWindow(windowEnd, searchEnd, fetchSpans)
        if (playFrom != windowStart || playTo != windowEnd || prefetchTargetEnd != target) return@LaunchedEffect
        prefetchTargetEnd = null
        if (next == null) {
            checkedNoFootageEnd = searchEnd
            if (playback.player.finishedPlaying) {
                if (rewindRequested) playback.player.seekToDefaultPosition()
                rewindRequested = false
                stopAtEnd = true
            }
            return@LaunchedEffect
        }
        if (windowEnd >= end && next.isLinear) {
            prefetchRetryReady = false
            prefetchFailedCount++
            if (playback.player.finishedPlaying) stopAtEnd = true
            return@LaunchedEffect
        }
        if (playback.player.finishedPlaying) {
            if (searchEnd > extendedEnd) extendedEnd = searchEnd
            val clipStartMs = next.initialLeadInMs
            val clippedNext = next.withClipStart(clipStartMs)
            clock = clippedNext
            gap = null
            stopAtEnd = false
            rewindRequested = false
            if (!scrubbing) at.longValue = clippedNext.wallAt(0).toLong().coerceAtMost(searchEnd - 1)
            playClipStartMs = clipStartMs
            playFrom = clippedNext.from
            playTo = clippedNext.to
        } else if (!scrubbing && playback.isApproachingEnd(PREFETCH_LEAD_MS, playback.player.currentPosition)) {
            val clipStartMs = next.initialLeadInMs
            val clippedNext = next.withClipStart(clipStartMs)
            val nextUrl = session.api.vodUrl(camera.name, clippedNext.from, clippedNext.to)
            queuedWindow = QueuedWindow(clippedNext, searchEnd)
            playback.appendUrl(nextUrl, clipStartMs)
        }
    }
    LaunchedEffect(session.api, camera.name, day, windowStart, windowEnd, lookup, coverageAttempt) {
        if (clock?.from == lookup && clock?.isLinear == false) {
            if (!following) resolvedFor = windowStart
            return@LaunchedEffect
        }
        var lastFailure: Failure? = null
        val fetchSpans: suspend (Long, Long) -> List<RecordingSpan>? = { after, before ->
            when (val reply = loadRemote({ sessionLost() }) { readSpans(session.api, camera.name, after, before) }) {
                is Remote.Ready -> reply.value
                is Remote.Failed -> {
                    lastFailure = reply.failure
                    null
                }
                Remote.Loading -> null
            }
        }
        if (following) {
            val searchEnd = maxOf(end, advanceTargetEnd)
            val next = firstPlayableWindow(lookup, searchEnd, fetchSpans)
            if (playFrom != windowStart || !advance) return@LaunchedEffect
            if (!playback.player.finishedPlaying || scrubbing) {
                rewindRequested = false
                advance = false
                return@LaunchedEffect
            }
            if (next == null || (windowEnd >= end && next.isLinear)) {
                if (rewindRequested) playback.player.seekToDefaultPosition()
                rewindRequested = false
                if (next == null) checkedNoFootageEnd = searchEnd
                stopAtEnd = true
                advance = false
                return@LaunchedEffect
            }
            if (searchEnd > extendedEnd) extendedEnd = searchEnd
            val clipStartMs = next.initialLeadInMs
            val clippedNext = next.withClipStart(clipStartMs)
            clock = clippedNext
            gap = null
            if (!scrubbing && (clippedNext.from != playFrom || at.longValue == playFrom)) {
                at.longValue = clippedNext.wallAt(0).toLong().coerceAtMost(searchEnd - 1)
            }
            playClipStartMs = clipStartMs
            playFrom = clippedNext.from
            playTo = clippedNext.to
            return@LaunchedEffect
        }
        val fetchEarlier: suspend (Long, Long) -> List<RecordingSpan>? = { after, before ->
            when (val reply = loadRemote({ sessionLost() }) { session.api.coverageSpans(camera.name, after, before) }) {
                is Remote.Ready -> reply.value
                is Remote.Failed -> {
                    lastFailure = reply.failure
                    null
                }
                Remote.Loading -> null
            }
        }
        val result = resolveTimelineWindow(lookup, from, end, preferLatest, FIVE_MINUTES, fetchEarlier, fetchSpans)
        if (playFrom != windowStart || advance) return@LaunchedEffect
        resolvedFor = windowStart
        when (result) {
            is CoverageLookup.Playable -> {
                val keepClip = result.clock.from == playFrom && result.clock.to == playTo
                val validatedClipStartMs = when {
                    !keepClip -> 0L
                    result.clock.isLinear -> playClipStartMs
                    playClipStartMs == 0L -> 0L
                    else -> minOf(playClipStartMs, result.clock.initialLeadInMs)
                }
                val next = if (validatedClipStartMs > 0L && !result.clock.isLinear) {
                    result.clock.withClipStart(validatedClipStartMs)
                } else {
                    result.clock
                }
                if (!next.isLinear) preferLatest = false
                coverageFailure = if (next.isLinear) lastFailure ?: Failure.Other else null
                clock = next
                gap = null
                val clipChanged = validatedClipStartMs != playClipStartMs
                val resetPlayhead = next.from != playFrom || at.longValue == playFrom || clipChanged
                if (!scrubbing && resetPlayhead) at.longValue = next.wallAt(0).toLong()
                if (clipChanged) playClipStartMs = validatedClipStartMs
                playFrom = next.from
                playTo = next.to
            }
            is CoverageLookup.Gap -> {
                preferLatest = false
                coverageFailure = null
                clock = null
                gap = result
            }
        }
    }
    val play: (Long) -> Unit = { time ->
        rewindRequested = false
        stopAtEnd = false
        scrubbing = false
        preferLatest = false
        at.longValue = time.coerceIn(from, latest)
        advance = false
        val offset = known?.positionAt(at.longValue.toDouble())
        when {
            offset != null && playback.error == null && gap == null -> {
                playback.recordPosition(offset)
                playback.player.seekTo(offset)
                at.longValue = known.snap(at.longValue.toDouble())?.toLong() ?: at.longValue
            }
            playFrom == at.longValue -> {
                if (gap == null) {
                    playback.recordPosition(0L)
                    playback.player.seekTo(0)
                    if (playback.error != null) {
                        playback.performRetry()
                    } else if (clock?.isLinear == true) {
                        coverageAttempt++
                    }
                }
            }
            else -> {
                gap = null
                queuedWindow = null
                prefetchTargetEnd = null
                mediaAdjustment = null
                playClipStartMs = 0L
                playFrom = at.longValue
                playTo = playlistEnd(at.longValue, end)
            }
        }
    }
    val position = remember(at) { { at.longValue } }
    // Only a change of whether there is one composes the buttons again, not each move of the playhead.
    val hasPrevious by remember(sorted, at) { derivedStateOf { previousReview(sorted, at.longValue, from) != null } }
    val hasNext by remember(sorted, at) { derivedStateOf { nextReview(sorted, at.longValue) != null } }
    val nearLiveEdge = maxOf(now, wallClock() / 1000) - windowEnd <= LIVE_RETRY_SECONDS
    val retryCoverage: () -> Unit = {
        retryTimelineManual()
        if (playback.error != null) playback.retry()
    }
    val retryUnreachable: () -> Unit = {
        retryTimelineManual()
        when {
            playback.error != null || playback.outagePaused -> playback.retry()
            // Cancel a stuck buffering load immediately instead of waiting for ExoPlayer's retries.
            activeGap == null && playback.player.playbackState != Player.STATE_READY &&
                playback.player.playbackState != Player.STATE_ENDED -> {
                playback.captureRecoveryPosition()
                playback.player.stop()
                playback.resumeFromOutage()
            }
        }
    }
    val videoShowsUnreachable = activeGap == null && (
        playerUnreachable || playback.outagePaused || (missing && (confirmedOutage || coverageUnreachable))
        )
    val videoShowsRetryableError = activeGap == null && (
        playback.outagePaused ||
            (playback.error != null && (!missing || (!resolvingCoverage && (lookupFailed || nearLiveEdge))))
        )
    val showInlineUnreachable = serverUnreachable && !videoShowsUnreachable
    val suppressUnreachableLines = videoShowsUnreachable || showInlineUnreachable
    val showTimesUnavailable = activeGap == null && clock?.isLinear == true && !videoShowsRetryableError && !coverageUnreachable
    var hadSharedOutage by remember(playback) { mutableStateOf(false) }
    LaunchedEffect(playback, sharedOutage, outage.dismissed) {
        if (sharedOutage) {
            hadSharedOutage = true
        } else if (hadSharedOutage && !outage.dismissed) {
            hadSharedOutage = false
            recoverFromOutageOnce()
        }
    }
    ObserveSharedOutage(vm) {
        val sharedCleared = vm.remoteAccess?.unreachable != true && !vm.hasUnreachableCameraLoad
        val needsRecovery = apiUnreachable || playback.outagePaused || playback.errorDuringOutage || playerUnreachable
        if (sharedCleared && needsRecovery) recoverFromOutageOnce()
    }
    val missingVideo: (@Composable () -> Unit)? = when {
        activeGap != null -> {
            {
                val lastTarget = activeGap.lastStart
                TimelineVideoMessage(
                    icon = Icons.Outlined.VideocamOff,
                    iconTint = Color.White.copy(alpha = GAP_ICON_ALPHA),
                    message = stringResource(
                        when {
                            lastTarget != null -> R.string.timeline_no_recording_at_time
                            rolling -> R.string.timeline_empty_rolling
                            else -> R.string.timeline_empty_day
                        },
                    ),
                    actionLabel = if (lastTarget != null) stringResource(R.string.timeline_go_to_last) else null,
                    onAction = lastTarget?.let { target -> { play(target) } },
                )
            }
        }
        confirmedOutage -> {
            {
                TimelineVideoMessage(
                    icon = Icons.Outlined.CloudOff,
                    iconTint = Palette.Alert,
                    message = stringResource(R.string.status_cant_reach),
                    actionLabel = stringResource(R.string.retry),
                    onAction = retryUnreachable,
                )
            }
        }
        resolvingCoverage -> {
            { TimelineCheckingVideo() }
        }
        lookupFailed -> {
            {
                TimelineVideoMessage(
                    icon = if (coverageUnreachable) Icons.Outlined.CloudOff else Icons.Outlined.ErrorOutline,
                    iconTint = Palette.Alert,
                    message = stringResource(
                        if (coverageUnreachable) R.string.status_cant_reach else R.string.timeline_lookup_failed,
                    ),
                    actionLabel = stringResource(R.string.retry),
                    onAction = retryCoverage,
                )
            }
        }
        !nearLiveEdge -> {
            {
                TimelineVideoMessage(
                    icon = Icons.Outlined.ErrorOutline,
                    iconTint = Palette.Alert,
                    message = stringResource(R.string.cam_vod_not_found),
                )
            }
        }
        else -> null
    }

    val compact = isLandscape()
    PlaybackLayout(
        vm = vm,
        url = url,
        session = session,
        aspectRatio = camera.aspectRatio,
        title = camera.label,
        playback = playback,
        actions = {
            TimelineClipAction(vm, session, camera, known != null) {
                checkNotNull(known).wallAt(playback.player.currentPosition).toLong().coerceAtMost(latest)
            }
        },
        detailsKey = camera.name,
        missingVideo = missingVideo,
        fullscreenDetails = true,
        revealDetails = vm.clips.available && (showTimesUnavailable || showInlineUnreachable),
    ) {
        if (showInlineUnreachable) {
            RetryLine(stringResource(R.string.status_cant_reach), RetryGroup, onRetry = retryUnreachable)
        } else if (showTimesUnavailable) {
            RetryLine(stringResource(R.string.timeline_times_unavailable), RetryGroup, onRetry = retryCoverage)
        }
        if (compact) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { picker(suppressUnreachableLines) }
                PlayheadClock(position, day.date.takeUnless { rolling })
            }
        } else {
            picker(suppressUnreachableLines)
            PlayheadClock(position, day.date.takeUnless { rolling })
        }
        val clipKey = timelineClipKey(camera.name)
        vm.clips.states[clipKey]?.let {
            ClipStatus(it, onSavedClips = { vm.nav.push(Overlay.SavedClips()) }) { vm.clips.shareClip(clipKey) }
        }
        TimelineStrip(
            compact = compact,
            from = from,
            to = end,
            at = position,
            motion = allMotion,
            reviews = sorted,
            onScrub = {
                scrubbing = true
                at.longValue = it
            },
            onRelease = play,
        )
        if (motionFailure != null && !(suppressUnreachableLines && motionFailure.isUnreachable)) {
            RetryLine(stringResource(R.string.rev_motion_unavailable), RetryGroup, onRetry = retryMotion)
        }
        if (eventsFailure != null && !(suppressUnreachableLines && eventsFailure.isUnreachable)) {
            RetryLine(stringResource(R.string.timeline_events_unavailable), RetryGroup, onRetry = retryEvents)
        }
        if (marksCut(sorted)) {
            Text(stringResource(R.string.timeline_events_capped), style = MaterialTheme.typography.bodySmall, color = Palette.TextSecondary)
        }
        DayOverview(from, end, position, sorted, compact, onPick = play)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            FilledTonalButton(onClick = {
                previousReview(sorted, at.longValue, from)?.let { play(it.startTime.toLong() - EVENT_LEAD_SECONDS) }
            }, enabled = hasPrevious, modifier = Modifier.weight(1f)) {
                Icon(Icons.Outlined.SkipPrevious, contentDescription = null)
                Text(stringResource(R.string.rev_earlier_event))
            }
            FilledTonalButton(onClick = {
                nextReview(sorted, at.longValue)?.let { play(it.startTime.toLong() - EVENT_LEAD_SECONDS) }
            }, enabled = hasNext, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.rev_later_event))
                Icon(Icons.Outlined.SkipNext, contentDescription = null)
            }
        }
    }
}

/** [known] when it is the playlist from [playFrom], else wall time counted on from [playFrom] while its recordings are fetched. */
internal fun clockFor(known: TimelineClock?, playFrom: Long, end: Long): TimelineClock =
    known?.takeIf { it.from == playFrom && it.to == end } ?: TimelineClock(playFrom, end, emptyList())

/** The time under the playhead; the only text that follows it, so the only part composed again as it moves. */
@Composable
private fun PlayheadClock(at: () -> Long, pickerDate: LocalDate?) {
    val time = at().toDouble()
    Column {
        Text(formatClock(time), style = MaterialTheme.typography.headlineSmall.merge(Tabular))
        val date = localDate(time)
        if (date != pickerDate) Text(dayLabel(date).resolve(), style = MaterialTheme.typography.bodyMedium, color = Palette.TextSecondary)
    }
}

/** The latest item in [sorted] (oldest first) that started before [at], with a moment's leeway so it does not find the one playing. */
internal fun previousReview(sorted: List<ReviewItem>, at: Long, from: Long = Long.MIN_VALUE): ReviewItem? {
    val before = at - EVENT_LEAD_SECONDS - 1.0
    return sorted.getOrNull(firstIndex(sorted) { it.startTime >= before } - 1)?.takeIf { it.startTime >= from }
}

/** The earliest item in [sorted] (oldest first) that starts after [at], skipping one [at] was just moved in front of. */
internal fun nextReview(sorted: List<ReviewItem>, at: Long): ReviewItem? {
    val after = at + EVENT_LEAD_SECONDS + 1.0
    return sorted.getOrNull(firstIndex(sorted) { it.startTime > after })
}

/** The first index in [sorted] where [reached] holds, which once true stays true; the size when it never does. */
private inline fun firstIndex(sorted: List<ReviewItem>, reached: (ReviewItem) -> Boolean): Int {
    var low = 0
    var high = sorted.size
    while (low < high) {
        val middle = (low + high) ushr 1
        if (reached(sorted[middle])) high = middle else low = middle + 1
    }
    return low
}

/** A two-hour window centered on [at], dragged sideways to move through time. */
@Composable
private fun TimelineStrip(
    compact: Boolean,
    from: Long,
    to: Long,
    at: () -> Long,
    motion: List<MotionBucket>,
    reviews: List<ReviewItem>,
    onScrub: (Long) -> Unit,
    onRelease: (Long) -> Unit,
) {
    val release by rememberUpdatedState(onRelease)
    var dragged by remember { mutableStateOf<Double?>(null) }
    val measurer = rememberTextMeasurer()
    val colors = TimelineColors(
        motion = Palette.TextSecondary.copy(alpha = MOTION_ALPHA),
        tick = Palette.TextSecondary,
        alert = Palette.Alert,
        detection = Palette.Detection,
        playhead = Palette.AccentText,
        outside = Palette.Background,
    )
    val labelStyle = MaterialTheme.typography.labelSmall.copy(color = Palette.TextSecondary)
    val maxMotion = motion.maxOfOrNull { it.motion }?.takeIf { it > 0 } ?: 1.0
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(if (compact) 48.dp else STRIP_HEIGHT)
            .clip(RoundedCornerShape(16.dp))
            .background(Palette.Surface)
            .pointerInput(from, to) {
                detectTapGestures { offset ->
                    release(at() + ((offset.x / size.width - 0.5) * WINDOW_SECONDS).toLong())
                }
            }
            .pointerInput(from, to) {
                detectHorizontalDragGestures(
                    onDragStart = { dragged = at().toDouble() },
                    onDragEnd = { dragged?.let { release(it.toLong()) } },
                    onDragCancel = { dragged?.let { release(it.toLong()) } },
                ) { change, dx ->
                    change.consume()
                    val next = ((dragged ?: at().toDouble()) - dx * WINDOW_SECONDS / size.width)
                        .coerceIn(from.toDouble(), (to - 1).toDouble())
                    dragged = next
                    onScrub(next.toLong())
                }
            }
            .timelineActions(stringResource(R.string.rev_timeline), at, onRelease),
    ) {
        val windowStart = at() - WINDOW_SECONDS / 2.0
        val perSecond = (size.width / WINDOW_SECONDS).toFloat()
        fun x(time: Double) = ((time - windowStart) * perSecond).toFloat()

        // Outside the selected day there is nothing to play.
        drawRect(colors.outside, Offset.Zero, Size(x(from.toDouble()).coerceIn(0f, size.width), size.height))
        val toX = x(to.toDouble()).coerceIn(0f, size.width)
        drawRect(colors.outside, Offset(toX, 0f), Size(size.width - toX, size.height))

        val motionTop = size.height * MOTION_TOP
        val barWidth = (MOTION_SCALE_SECONDS * perSecond).coerceAtLeast(1f)
        motion.forEach { bucket ->
            val left = x(bucket.startTime)
            if (left < -barWidth || left > size.width || bucket.motion <= 0) return@forEach
            val height = ((bucket.motion / maxMotion) * (size.height - motionTop)).toFloat()
            drawRect(colors.motion, Offset(left, size.height - height), Size(barWidth, height))
        }

        val laneTop = REVIEW_LANE_TOP.toPx()
        val laneHeight = REVIEW_LANE_HEIGHT.toPx()
        reviews.forEach { item ->
            val left = x(item.startTime)
            val right = x(item.endTime ?: to.toDouble()).coerceAtLeast(left + MIN_REVIEW_WIDTH.toPx())
            if (right < 0 || left > size.width) return@forEach
            drawRoundRect(
                if (item.isAlert) colors.alert else colors.detection,
                Offset(left, laneTop),
                Size(right - left, laneHeight),
                CornerRadius(laneHeight / 2),
            )
        }

        drawTicks(windowStart, perSecond, measurer, labelStyle, colors.tick)

        val center = size.width / 2
        drawLine(colors.playhead, Offset(center, 0f), Offset(center, size.height), strokeWidth = PLAYHEAD_WIDTH.toPx())
    }
}

/** A short tick and a clock label every quarter hour across the window. */
private fun DrawScope.drawTicks(
    windowStart: Double,
    perSecond: Float,
    measurer: TextMeasurer,
    style: androidx.compose.ui.text.TextStyle,
    color: Color,
) {
    val labelTop = TICK_LABEL_TOP.toPx()
    var tick = (windowStart / QUARTER_HOUR).toLong() * QUARTER_HOUR + QUARTER_HOUR
    while (tick < windowStart + WINDOW_SECONDS) {
        val tx = ((tick - windowStart) * perSecond).toFloat()
        drawLine(color.copy(alpha = TICK_ALPHA), Offset(tx, labelTop - 4.dp.toPx()), Offset(tx, size.height), strokeWidth = 1f)
        val label = measurer.measure(formatTick(tick), style)
        if (tx + 4.dp.toPx() + label.size.width < size.width) {
            drawText(label, topLeft = Offset(tx + 4.dp.toPx(), labelTop))
        }
        tick += QUARTER_HOUR
    }
}

@Composable
private fun Modifier.timelineActions(description: String, at: () -> Long, onPick: (Long) -> Unit): Modifier {
    val res = LocalResources.current
    return semantics {
        val now = at()
        contentDescription = description
        stateDescription = res.getString(R.string.timeline_at, formatClock(now.toDouble()), dayLabel(now.toDouble()).resolve(res))
        fun step(label: Int, seconds: Long) = CustomAccessibilityAction(res.getString(label)) {
            onPick(at() + seconds)
            true
        }
        customActions = listOf(
            step(R.string.rev_back_5_minutes, -FIVE_MINUTES),
            step(R.string.rev_forward_5_minutes, FIVE_MINUTES),
            step(R.string.rev_back_1_hour, -HOUR_SECONDS),
            step(R.string.rev_forward_1_hour, HOUR_SECONDS),
        )
    }
}

/** The whole selected day, with the strip's window outlined; a tap plays from there. */
@Composable
private fun DayOverview(from: Long, to: Long, at: () -> Long, reviews: List<ReviewItem>, compact: Boolean, onPick: (Long) -> Unit) {
    val alert = Palette.Alert
    val detection = Palette.Detection
    val window = Palette.AccentText
    val pick by rememberUpdatedState(onPick)
    val description = stringResource(R.string.timeline_day_overview)
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(OVERVIEW_HEIGHT)
            .pointerInput(from, to) {
                detectTapGestures { offset -> pick(from + ((offset.x / size.width) * (to - from)).toLong()) }
            }
            .timelineActions(description, at, onPick)
            .padding(vertical = if (compact) 8.dp else 0.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Palette.Surface),
    ) {
        val span = (to - from).toFloat()
        fun x(time: Double) = ((time - from) / span * size.width).toFloat()
        reviews.forEach { item ->
            val left = x(item.startTime)
            drawLine(
                if (item.isAlert) alert else detection,
                Offset(left, size.height * OVERVIEW_MARK_TOP),
                Offset(left, size.height * (1 - OVERVIEW_MARK_TOP)),
                strokeWidth = 2.dp.toPx(),
            )
        }
        val now = at()
        val left = x(now - WINDOW_SECONDS / 2.0).coerceAtLeast(0f)
        val right = x(now + WINDOW_SECONDS / 2.0).coerceAtMost(size.width)
        drawRoundRect(
            window,
            Offset(left, 1.dp.toPx()),
            Size(right - left, size.height - 2.dp.toPx()),
            CornerRadius(6.dp.toPx()),
            style = Stroke(1.5.dp.toPx()),
        )
    }
}

private data class QueuedWindow(
    val clock: TimelineClock,
    val searchEnd: Long,
    val requestedClipStartMs: Long = clock.clipStartMs,
    val adjustment: HlsTimelineAdjustment? = null,
)

private class TimelineColors(
    val motion: Color,
    val tick: Color,
    val alert: Color,
    val detection: Color,
    val playhead: Color,
    val outside: Color,
)

private const val HOUR_SECONDS = 3_600L
private const val FIVE_MINUTES = 300L
private const val LIVE_RETRY_SECONDS = 120L
private const val PREFETCH_LEAD_MS = 25_000L
private const val PREFETCH_RETRY_BACKOFF_MS = 8_000L
private const val MAX_PREFETCH_FAILURES = 2
private const val QUARTER_HOUR = 900L
private const val WINDOW_SECONDS = 7_200.0
private const val GAP_ICON_ALPHA = 0.72f

/** Playing an event starts a little before it, to see what led up to it. */
private const val EVENT_LEAD_SECONDS = 5L
private const val MOTION_SCALE_SECONDS = 60
private const val MOTION_TOP = 0.45f
private const val MOTION_ALPHA = 0.45f
private const val TICK_ALPHA = 0.3f
private const val OVERVIEW_MARK_TOP = 0.2f

/** Keep each failure beside its own retry action in screen-reader traversal. */
private val RetryGroup = Modifier.semantics { isTraversalGroup = true }

private val STRIP_HEIGHT = 112.dp
private val OVERVIEW_HEIGHT = 48.dp
private val REVIEW_LANE_TOP = 10.dp
private val REVIEW_LANE_HEIGHT = 8.dp
private val MIN_REVIEW_WIDTH = 4.dp
private val TICK_LABEL_TOP = 26.dp
private val PLAYHEAD_WIDTH = 2.dp
