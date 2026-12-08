package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.RecordingSpan
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Wall-clock time for a position in a recording playlist of [from] to [to]
 * (epoch seconds), and back. Frigate's playlist strings the recordings that
 * exist end to end, so time with no recording (motion-only recording, an
 * outage) takes up no playlist time: playing on through it jumps the clock
 * ahead. It mirrors how the server builds the playlist: a clip starting before
 * [from] or ending after [to] is trimmed to it, and one left with less than a
 * playable moment, or none, is left out. Media longer than its span (a clip
 * snapped back to a keyframe) plays its lead-in at the span's start.
 *
 * With no spans known, playlist time is taken as wall time from [from], as
 * when the spans could not be fetched.
 */
internal class TimelineClock private constructor(
    val from: Long,
    val to: Long,
    private val clips: List<Clip>,
    private val rawTotalMs: Long,
    clipStartMs: Long,
    mediaShiftMs: Long = 0L,
) {
    constructor(from: Long, to: Long, spans: List<RecordingSpan>, clipStartMs: Long = 0L, mediaShiftMs: Long = 0L) : this(
        from = from,
        to = to,
        built = buildClips(from, to, spans),
        clipStartMs = clipStartMs,
        mediaShiftMs = mediaShiftMs,
    )

    private constructor(from: Long, to: Long, built: BuiltClips, clipStartMs: Long, mediaShiftMs: Long) : this(
        from = from,
        to = to,
        clips = built.clips,
        rawTotalMs = built.totalMs,
        clipStartMs = clipStartMs,
        mediaShiftMs = mediaShiftMs,
    )

    /** Leading media clipped off the start of this playlist (such as a keyframe lead-in), in ms. */
    val clipStartMs: Long = if (clips.isEmpty()) 0L else clipStartMs.coerceIn(0L, (rawTotalMs - 1L).coerceAtLeast(0L))

    /**
     * Missing leading media shifted earlier by HLS timestamp adjustment, in ms. Shifts playback
     * positions relative to the unshifted playlist so wall-clock mapping, total playable duration,
     * and in-buffer seek targets stay aligned with the frames ExoPlayer actually plays.
     */
    val mediaShiftMs: Long = if (clips.isEmpty()) {
        mediaShiftMs.coerceAtLeast(0L)
    } else {
        mediaShiftMs.coerceIn(0L, (rawTotalMs - this.clipStartMs - 1L).coerceAtLeast(0L))
    }

    /** Milliseconds of playable media in the playlist after any [clipStartMs] and [mediaShiftMs] trim. */
    val totalMs: Long = (rawTotalMs - this.clipStartMs - this.mediaShiftMs).coerceAtLeast(0L)

    /** Unclipped keyframe lead-in before the first clip's wall start, or 0 below the clip threshold or if too little media remains. */
    val initialLeadInMs: Long
        get() {
            val lead = (clips.firstOrNull()?.leadInMs?.minus(clipStartMs) ?: 0L).coerceAtLeast(0L)
            return if (lead >= MIN_CLIP_LEAD_IN_MS && totalMs - lead >= MIN_CLIP_MS) lead else 0L
        }

    /** The same playlist with its first [startMs] milliseconds clipped off. */
    fun withClipStart(startMs: Long): TimelineClock {
        val target = startMs.coerceAtLeast(0L)
        return if (target == clipStartMs || clips.isEmpty()) {
            this
        } else {
            TimelineClock(from, to, clips, rawTotalMs, target, mediaShiftMs)
        }
    }

    /** The same playlist with an effective [effectiveClipStartMs] and HLS [shiftMs] offset applied. */
    fun withMediaAdjustment(effectiveClipStartMs: Long, shiftMs: Long): TimelineClock {
        val targetClip = if (clips.isEmpty()) 0L else effectiveClipStartMs.coerceAtLeast(0L)
        val targetShift = shiftMs.coerceAtLeast(0L)
        return if (targetClip == clipStartMs && targetShift == mediaShiftMs) {
            this
        } else {
            TimelineClock(from, to, clips, rawTotalMs, targetClip, targetShift)
        }
    }

    /** Allow small segment rounding differences, bounded so a missing segment cannot masquerade as rounding. */
    fun matchesDuration(playlistMs: Long): Boolean {
        val tolerance = (clips.size * 50L).coerceAtMost(250L)
        return playlistMs in (totalMs - tolerance)..(totalMs + tolerance)
    }

    /** Whether no spans are known, so time is linear. */
    val isLinear: Boolean get() = clips.isEmpty()

    /** The wall time [positionMs] into the playlist; past its end, the end of the last recording. */
    fun wallAt(positionMs: Long): Double {
        val position = max(positionMs, 0L)
        return when {
            isLinear -> min(from + (position + mediaShiftMs) / MS, to.toDouble())
            position >= totalMs -> clips.last().mediaEnd
            else -> {
                val rawPosition = position + clipStartMs + mediaShiftMs
                clips[lastIndex { it.offsetMs <= rawPosition }].let { clip ->
                    clip.start + (rawPosition - clip.offsetMs - clip.leadInMs).coerceAtLeast(0) / MS
                }
            }
        }
    }

    /** Only a known recorded frame has a server timestamp. A snapped keyframe lead-in
     * or the end of playback is captured directly from the paused video surface.
     */
    fun frameTimeAt(positionMs: Long): Double? {
        if (positionMs !in 0 until totalMs) return null
        val rawPosition = positionMs + clipStartMs + mediaShiftMs
        val clip = clips[lastIndex { it.offsetMs <= rawPosition }]
        return wallAt(positionMs).takeIf { rawPosition - clip.offsetMs >= clip.leadInMs }
    }

    /**
     * Where [wall] is in the playlist, in milliseconds. A time with no
     * recording is where the next recording starts, as the playlist goes
     * straight on to it; null outside [from] to [to] or after the last recording.
     */
    fun positionAt(wall: Double): Long? = when {
        wall < from || wall > to -> null
        isLinear -> (((wall - from) * MS).roundToLong() - mediaShiftMs).coerceAtLeast(0L)
        else -> clipFor(wall)?.let { clip ->
            val rawPosition = clip.offsetMs + clip.leadInMs +
                ((wall - clip.start) * MS).roundToLong().coerceIn(0, clip.durationMs - clip.leadInMs)
            (rawPosition - clipStartMs - mediaShiftMs).coerceAtLeast(0L)
        }
    }

    /**
     * Where playing from [wall] really starts: [wall] itself when it was
     * recorded, else the start of the next recording, the same moment
     * [positionAt] finds. Null where [positionAt] is.
     */
    fun snap(wall: Double): Double? {
        if (wall < from || wall > to) return null
        if (isLinear) return wall
        return clipFor(wall)?.let { max(wall, it.start) }
    }

    /** The first clip whose media ends after [wall]. */
    private fun clipFor(wall: Double): Clip? = clips.getOrNull(lastIndex { it.mediaEnd <= wall } + 1)

    /** The last index whose clip satisfies [before], which holds for a leading run of clips; -1 when none does. */
    private inline fun lastIndex(before: (Clip) -> Boolean): Int {
        var low = 0
        var high = clips.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (before(clips[middle])) low = middle + 1 else high = middle
        }
        return low - 1
    }

    private class BuiltClips(val clips: List<Clip>, val totalMs: Long)

    private class Clip(val start: Double, end: Double, val offsetMs: Long, val durationMs: Long) {
        /** Media from before [start], from snapping back to a keyframe; it plays as [start]. */
        val leadInMs = (durationMs - ((end - start) * MS).roundToLong()).coerceAtLeast(0)

        /** Where this clip's media runs out: its end, or sooner for a segment cut short. */
        val mediaEnd = min(end, start + (durationMs - leadInMs) / MS)
    }

    private companion object {
        const val MS = 1000.0

        /** The server leaves out a clip shorter than this, too short for a frame. */
        const val MIN_CLIP_MS = 100L

        /** Tiny lead-ins (rounding drift or a couple of frames) stay unclipped so crossings remain gapless. */
        const val MIN_CLIP_LEAD_IN_MS = 150L

        fun buildClips(from: Long, to: Long, spans: List<RecordingSpan>): BuiltClips {
            var offset = 0L
            val built = spans.sortedBy { it.startTime }.mapNotNull { trim(from, to, it) }.map { span ->
                Clip(span.startTime, span.endTime, offset, span.durationMs).also { offset += span.durationMs }
            }
            return BuiltClips(built, offset)
        }

        /** [span] cut to the range as the server cuts it, or null when it leaves the clip out. */
        fun trim(from: Long, to: Long, span: RecordingSpan): RecordingSpan? {
            var start = span.startTime
            var end = span.endTime
            var duration = span.durationMs
            if (start < from) {
                duration -= ((from - start) * MS).toLong()
                start = from.toDouble()
            }
            if (end > to) {
                duration -= ((end - to) * MS).toLong()
                end = to.toDouble()
            }
            return if (duration >= MIN_CLIP_MS && end > start) RecordingSpan(start, end, duration) else null
        }
    }
}

private const val WINDOW_SPAN_SECONDS = 2 * 3600L

/** Result of locating playable footage for a timeline position. */
internal sealed interface CoverageLookup {
    /** Playable footage, or a linear fallback when coverage could not be read. */
    data class Playable(val clock: TimelineClock) : CoverageLookup

    /** No footage at or after the requested time; [lastStart] jumps to the day's last footage when any exists. */
    data class Gap(val lastStart: Long?) : CoverageLookup
}

// At the recorder's usual ten-second segment length this requests 720 of nginx-vod's 1080 allowed clips.
internal fun playlistEnd(start: Long, dayEnd: Long): Long = minOf(start + WINDOW_SPAN_SECONDS, dayEnd)

/** Look past empty windows on sparse days. Never mistake an unavailable coverage reply for a gap. */
internal suspend fun firstPlayableWindow(
    start: Long,
    end: Long,
    recordings: suspend (Long, Long) -> List<RecordingSpan>?,
): TimelineClock? {
    var from = start
    while (from < end) {
        val to = playlistEnd(from, end)
        val spans = recordings(from, to)
        val clock = TimelineClock(from, to, spans.orEmpty())
        if (spans == null || !clock.isLinear) return clock
        from = to
    }
    return null
}

/**
 * Find the window to play from [start] inside [[dayFrom], [dayEnd]).
 * When nothing exists at or after [start], checks [[dayFrom], [start]) in one request:
 * lands on the day's last footage when [preferLatest] is true (live edge or stepping to a past day),
 * or reports a [CoverageLookup.Gap] with a jump target otherwise.
 */
internal suspend fun resolveTimelineWindow(
    start: Long,
    dayFrom: Long,
    dayEnd: Long,
    preferLatest: Boolean,
    leadSeconds: Long,
    earlierSpans: (suspend (Long, Long) -> List<RecordingSpan>?)? = null,
    recordings: suspend (Long, Long) -> List<RecordingSpan>?,
): CoverageLookup {
    val forward = firstPlayableWindow(start, dayEnd, recordings)
    if (forward != null) return CoverageLookup.Playable(forward)
    return resolveEarlierFootage(start, dayFrom, dayEnd, preferLatest, leadSeconds, recordings, earlierSpans ?: recordings)
}

private suspend fun resolveEarlierFootage(
    start: Long,
    dayFrom: Long,
    dayEnd: Long,
    preferLatest: Boolean,
    leadSeconds: Long,
    recordings: suspend (Long, Long) -> List<RecordingSpan>?,
    earlierSpans: suspend (Long, Long) -> List<RecordingSpan>?,
): CoverageLookup {
    val before = start.coerceAtMost(dayEnd)
    if (before <= dayFrom) return CoverageLookup.Gap(null)
    val spans = earlierSpans(dayFrom, before)
        ?: return CoverageLookup.Playable(TimelineClock(start, playlistEnd(start, dayEnd), emptyList()))
    val earlier = TimelineClock(dayFrom, before, spans)
    val target = if (earlier.isLinear) {
        null
    } else {
        (earlier.wallAt(earlier.totalMs).toLong() - leadSeconds).coerceIn(dayFrom, dayEnd - 1)
    }
    return when {
        target == null -> CoverageLookup.Gap(null)
        preferLatest -> CoverageLookup.Playable(windowAtTarget(target, dayEnd, earlier, spans, recordings))
        else -> CoverageLookup.Gap(target)
    }
}

private suspend fun windowAtTarget(
    target: Long,
    dayEnd: Long,
    earlier: TimelineClock,
    earlierSpans: List<RecordingSpan>,
    recordings: suspend (Long, Long) -> List<RecordingSpan>?,
): TimelineClock {
    val targetEnd = playlistEnd(target, dayEnd)
    if (target == earlier.from && targetEnd == earlier.to) return earlier
    val exact = recordings(target, targetEnd)
    val exactClock = exact?.let { TimelineClock(target, targetEnd, it) }?.takeUnless { it.isLinear }
    return exactClock ?: TimelineClock(target, targetEnd, earlierSpans)
}
