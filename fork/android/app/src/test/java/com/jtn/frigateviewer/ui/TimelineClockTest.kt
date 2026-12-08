package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.RecordingSpan
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Telling a recording playlist's position in wall time, through the gaps the playlist leaves out. */
class TimelineClockTest {
    private fun span(start: Double, end: Double, durationMs: Long = ((end - start) * 1000).toLong()) =
        RecordingSpan(start, end, durationMs)

    private fun assertWall(expected: Double, actual: Double, message: String = "") = assertEquals(message, expected, actual, 0.001)

    @Test
    fun aSparseDaySkipsEmptyWindowsAndTrimsTheLastOne() = runBlocking {
        val requests = mutableListOf<Pair<Long, Long>>()
        val found = firstPlayableWindow(10, 15000) { from, to ->
            requests += from to to
            if (to == 15000L) listOf(span(14900.0, 15000.0)) else emptyList()
        }
        assertEquals(listOf(10L to 7210L, 7210L to 14410L, 14410L to 15000L), requests)
        assertEquals(14900.0, checkNotNull(found).wallAt(0), 0.0)
        assertNull(firstPlayableWindow(10, 15000) { _, _ -> emptyList() })
        assertEquals(10L, firstPlayableWindow(10, 15000) { _, _ -> null }?.from)
    }

    @Test
    fun withoutGapsPlaylistTimeIsWallTime() {
        val clock = TimelineClock(1000, 1030, listOf(span(1000.0, 1010.0), span(1010.0, 1020.0), span(1020.0, 1030.0)))

        assertFalse(clock.isLinear)
        assertEquals(30_000, clock.totalMs)
        assertWall(1000.0, clock.wallAt(0))
        assertWall(1015.5, clock.wallAt(15_500))
        assertEquals(15_500L, clock.positionAt(1015.5))
        assertWall(1022.0, clock.snap(1022.0)!!)
    }

    @Test
    fun aGapInTheMiddleTakesNoPlaylistTime() {
        // Recorded 1000 to 1010 and 1100 to 1110: the playlist is 20 seconds long.
        val clock = TimelineClock(1000, 1200, listOf(span(1000.0, 1010.0), span(1100.0, 1110.0)))

        assertEquals(20_000, clock.totalMs)
        assertWall(1009.0, clock.wallAt(9_000))
        assertWall(1100.0, clock.wallAt(10_000), "Playing on past the gap jumps the clock to the next recording")
        assertWall(1105.0, clock.wallAt(15_000))
        assertEquals(15_000L, clock.positionAt(1105.0))
    }

    @Test
    fun spansAreReadInTimeOrder() {
        val clock = TimelineClock(1000, 1200, listOf(span(1100.0, 1110.0), span(1000.0, 1010.0)))

        assertWall(1105.0, clock.wallAt(15_000))
    }

    @Test
    fun aSeekIntoAGapPlaysFromTheNextRecording() {
        val clock = TimelineClock(1000, 1200, listOf(span(1000.0, 1010.0), span(1100.0, 1110.0)))

        assertEquals(10_000L, clock.positionAt(1050.0))
        assertWall(1100.0, clock.snap(1050.0)!!)
        assertWall(1100.0, clock.wallAt(clock.positionAt(1050.0)!!), "Snapping lands where the position does")
    }

    @Test
    fun aRangeStartingInAGapStartsAtTheFirstRecording() {
        val clock = TimelineClock(1000, 1200, listOf(span(1060.0, 1070.0)))

        assertWall(1060.0, clock.wallAt(0))
        assertWall(1060.0, clock.snap(1000.0)!!)
        assertEquals(0L, clock.positionAt(1000.0))
    }

    @Test
    fun aFirstRecordingStartingBeforeTheRangeIsTrimmedToIt() {
        // A raw recording from 990 to 1010 in a playlist from 1000: the server starts it 10 seconds in.
        val clock = TimelineClock(1000, 1200, listOf(span(990.0, 1010.0), span(1100.0, 1110.0)))

        assertEquals(20_000, clock.totalMs)
        assertWall(1000.0, clock.wallAt(0))
        assertWall(1005.0, clock.wallAt(5_000))
        assertWall(1100.0, clock.wallAt(10_000))
        assertWall(1000.0, clock.snap(1000.0)!!)
    }

    @Test
    fun aLastRecordingEndingAfterTheRangeIsTrimmedToIt() {
        val clock = TimelineClock(1000, 1005, listOf(span(1000.0, 1010.0)))

        assertEquals(5_000, clock.totalMs)
        assertWall(1005.0, clock.wallAt(9_000))
    }

    @Test
    fun keyframeLeadInPlaysAsTheSpansStart() {
        // The server snapped the clip back 1.5 seconds to a keyframe: 11.5 seconds of media for 10 seconds of time.
        val clock = TimelineClock(1000, 1200, listOf(span(1000.0, 1010.0, 11_500), span(1100.0, 1110.0)))

        assertWall(1000.0, clock.wallAt(0))
        assertWall(1000.0, clock.wallAt(1_500))
        assertWall(1004.0, clock.wallAt(5_500))
        assertWall(1100.0, clock.wallAt(11_500))
        assertEquals(5_500L, clock.positionAt(1004.0))
        assertEquals(11_500L, clock.positionAt(1050.0))
        assertEquals(1_500L, clock.initialLeadInMs)
    }

    @Test
    fun clippedLeadInStartsMonotonicallyAtSpanStartAndMapsInverse() {
        // First clip has 4.75 s of keyframe lead-in (10 s media for 5.25 s wall span), followed by a normal 10 s clip.
        val raw = TimelineClock(1004, 1020, listOf(span(1004.0, 1009.25, 10_000), span(1009.25, 1019.25, 10_000)))
        assertEquals(4_750L, raw.initialLeadInMs)
        assertEquals(20_000L, raw.totalMs)

        val clipped = raw.withClipStart(raw.initialLeadInMs)
        assertEquals(4_750L, clipped.clipStartMs)
        assertEquals(0L, clipped.initialLeadInMs)
        assertEquals(15_250L, clipped.totalMs)
        assertTrue(clipped.matchesDuration(15_250L))
        assertFalse(clipped.matchesDuration(20_000L))

        // Wall clock advances immediately from 0 ms without holding at 1004.0.
        assertWall(1004.0, clipped.wallAt(0))
        assertWall(1005.0, clipped.wallAt(1_000))
        assertWall(1009.25, clipped.wallAt(5_250))
        assertWall(1015.0, clipped.wallAt(11_000))
        assertWall(1019.25, clipped.wallAt(15_250))

        // Frame timestamps and seek positions stay aligned after clipping.
        assertEquals(1004.0, clipped.frameTimeAt(0)!!, 0.001)
        assertEquals(1015.0, clipped.frameTimeAt(11_000)!!, 0.001)
        assertNull(clipped.frameTimeAt(15_250))
        assertEquals(0L, clipped.positionAt(1004.0))
        assertEquals(1_000L, clipped.positionAt(1005.0))
        assertEquals(5_250L, clipped.positionAt(1009.25))
        assertEquals(11_000L, clipped.positionAt(1015.0))

        // No-op when already at that clip start or when linear, and never clips away the whole playlist.
        assertTrue(clipped.withClipStart(4_750L) === clipped)
        val linear = TimelineClock(1004, 1020, emptyList())
        assertEquals(0L, linear.initialLeadInMs)
        assertEquals(0L, linear.withClipStart(4_750L).clipStartMs)
        val allLeadIn = TimelineClock(1004, 1005, listOf(span(1004.0, 1004.05, 5_000)))
        assertEquals(0L, allLeadIn.initialLeadInMs)

        // Lead-in threshold (150 ms): tiny rounding/frame jitter stays unclipped; >= 150 ms clips.
        val zeroLeadIn = TimelineClock(1004, 1020, listOf(span(1004.0, 1014.0, 10_000)))
        assertEquals(0L, zeroLeadIn.initialLeadInMs)
        val belowThreshold = TimelineClock(1004, 1020, listOf(span(1004.0, 1013.851, 10_000)))
        assertEquals(0L, belowThreshold.initialLeadInMs)
        val atThreshold = TimelineClock(1004, 1020, listOf(span(1004.0, 1013.85, 10_000)))
        assertEquals(150L, atThreshold.initialLeadInMs)
    }

    @Test
    fun mediaAdjustmentShiftsWallTimeAndFrameTimeWhileKeepingSeekPositionsInPlaylistSpace() {
        // First clip has 3.95 s lead-in (dur 5 s, wall 1.05 s), followed by two 10 s clips (raw total 25 s).
        val base = TimelineClock(
            1000,
            1022,
            listOf(span(1000.0, 1001.05, 5_000), span(1001.05, 1011.05, 10_000), span(1011.05, 1021.05, 10_000)),
            clipStartMs = 3_950L,
        )
        // Missing 5 s head reduces clipStartMs to 0 and shifts playback by +5 s.
        val adjusted = base.withMediaAdjustment(effectiveClipStartMs = 0L, shiftMs = 5_000L)
        assertEquals(0L, adjusted.clipStartMs)
        assertEquals(5_000L, adjusted.mediaShiftMs)
        assertEquals(20_000L, adjusted.totalMs)
        assertWall(1001.05, adjusted.wallAt(0))
        assertWall(1006.05, adjusted.wallAt(5_000))
        assertWall(1021.05, adjusted.wallAt(20_000))
        assertEquals(1006.05, adjusted.frameTimeAt(5_000)!!, 0.001)
        // Seek positions shift symmetrically so wallAt(positionAt(t)) == t and late taps stay inside totalMs.
        assertEquals(5_000L, adjusted.positionAt(1006.05))
        assertEquals(18_000L, adjusted.positionAt(1019.05))
        assertTrue(adjusted.withMediaAdjustment(0L, 5_000L) === adjusted)

        val linear = TimelineClock(1000, 1030, emptyList()).withMediaAdjustment(1_000L, 5_000L)
        assertEquals(0L, linear.clipStartMs)
        assertEquals(5_000L, linear.mediaShiftMs)
        assertWall(1005.0, linear.wallAt(0))
        assertWall(1015.0, linear.wallAt(10_000))
        assertEquals(10_000L, linear.positionAt(1015.0))
    }

    @Test
    fun aSegmentCutShortRunsOutBeforeItsEnd() {
        // Ten seconds of time but 8 seconds of media: the next clip starts 8 seconds in.
        val clock = TimelineClock(1000, 1200, listOf(span(1000.0, 1010.0, 8_000), span(1010.0, 1020.0)))

        assertWall(1007.0, clock.wallAt(7_000))
        assertWall(1010.0, clock.wallAt(8_000))
        assertWall(1010.0, clock.snap(1009.0)!!, "No media is left for the moment, so the next clip plays")
        assertEquals(8_000L, clock.positionAt(1009.0))
    }

    @Test
    fun clipsTheServerLeavesOutTakeNoTime() {
        // A zero duration is a clip skipped, as one that starts after its audio ended.
        val skipped = TimelineClock(1000, 1200, listOf(span(1000.0, 1010.0), span(1010.0, 1020.0, 0), span(1020.0, 1030.0)))
        assertEquals(20_000, skipped.totalMs)
        assertWall(1020.0, skipped.wallAt(10_000))
        assertWall(1020.0, skipped.snap(1015.0)!!)

        // Trimmed to under a tenth of a second, it is too short for a frame.
        val tooShort = TimelineClock(1000, 1200, listOf(span(990.0, 1000.05), span(1100.0, 1110.0)))
        assertEquals(10_000, tooShort.totalMs)
        assertWall(1100.0, tooShort.wallAt(0))
    }

    @Test
    fun aPositionBeyondTheEndIsTheLastRecordingsEnd() {
        val clock = TimelineClock(1000, 1200, listOf(span(1000.0, 1010.0), span(1100.0, 1110.0)))

        assertWall(1110.0, clock.wallAt(20_000))
        assertWall(1110.0, clock.wallAt(90_000))
        assertWall(1000.0, clock.wallAt(-1), "Before the start is the start")
    }

    @Test
    fun timesWithNothingToPlayHaveNoPosition() {
        val clock = TimelineClock(1000, 1200, listOf(span(1000.0, 1010.0), span(1100.0, 1110.0)))

        assertNull("After the last recording", clock.positionAt(1150.0))
        assertNull(clock.snap(1150.0))
        assertNull("Before the range", clock.positionAt(999.0))
        assertNull(clock.snap(999.0))
        assertNull("After the range", clock.snap(1201.0))
    }

    @Test
    fun withNoSpansTimeIsLinear() {
        val clock = TimelineClock(1000, 1200, emptyList())

        assertTrue(clock.isLinear)
        assertEquals(0, clock.totalMs)
        assertWall(1015.0, clock.wallAt(15_000))
        assertWall(1200.0, clock.wallAt(500_000), "Never past the range's end")
        assertWall(1000.0, clock.wallAt(-5))
        assertEquals(15_000L, clock.positionAt(1015.0))
        assertWall(1015.0, clock.snap(1015.0)!!)
        assertNull(clock.snap(1300.0))
    }

    @Test
    fun spansAllTrimmedAwayAreLinearToo() {
        assertTrue(TimelineClock(1000, 1200, listOf(span(900.0, 950.0))).isLinear)
    }

    @Test
    fun aDayOfSpansIsWalkedBySearchNotOneByOne() {
        // 8,640 ten-second recordings, every other one missing.
        val spans = (0 until 8_640).map { span(it * 20.0, it * 20.0 + 10) }
        val clock = TimelineClock(0, 172_800, spans)

        assertWall(43_205.0, clock.wallAt(21_605_000))
        assertEquals(21_605_000L, clock.positionAt(43_205.0))
        assertWall(43_220.0, clock.snap(43_212.0)!!)
    }

    @Test
    fun theScreensClockIsLinearUntilTheRightPlaylistIsKnown() {
        val known = TimelineClock(1000, 1200, listOf(span(1100.0, 1110.0)))

        assertWall(1100.0, clockFor(known, 1000, 1200).wallAt(0))
        assertWall(1500.0, clockFor(known, 1500, 1800).wallAt(0), "A clock for another start is not used")
        assertWall(1000.0, clockFor(null, 1000, 1200).wallAt(0))
    }

    @Test
    fun resolveTimelineWindowLandsOnEveningFootageWhenSteppingToPastDay() = runBlocking {
        val dayStart = 0L
        val dayEnd = 86_400L
        val eveningStart = 19 * 3_600.0
        val eveningEnd = 19 * 3_600.0 + 48 * 60.0
        val requests = mutableListOf<Pair<Long, Long>>()
        val result = resolveTimelineWindow(dayEnd - 300, dayStart, dayEnd, preferLatest = true, leadSeconds = 300) { from, to ->
            requests += from to to
            if (eveningEnd > from && eveningStart < to) listOf(span(eveningStart, eveningEnd)) else emptyList()
        }
        val playable = result as CoverageLookup.Playable
        assertFalse(playable.clock.isLinear)
        assertEquals(eveningEnd.toLong() - 300, playable.clock.from)
        assertWall(eveningEnd - 300, playable.clock.wallAt(0))
        val target = eveningEnd.toLong() - 300
        assertEquals(
            listOf((dayEnd - 300) to dayEnd, dayStart to (dayEnd - 300), target to (target + 7_200)),
            requests,
        )
    }

    @Test
    fun resolveTimelineWindowStartsAtClipWhenLastRecordingIsShorterThanLead() = runBlocking {
        val dayStart = 0L
        val dayEnd = 86_400L
        val clipStart = 19 * 3_600.0 + 47 * 60.0
        val clipEnd = clipStart + 30.0
        val result = resolveTimelineWindow(dayEnd - 300, dayStart, dayEnd, preferLatest = true, leadSeconds = 300) { from, to ->
            if (clipEnd > from && clipStart < to) listOf(span(clipStart, clipEnd)) else emptyList()
        }
        val playable = result as CoverageLookup.Playable
        assertWall(clipStart, playable.clock.wallAt(0))
    }

    @Test
    fun resolveTimelineWindowLandsOnNewestRecordingWhenLiveEdgeHasNoFootageYet() = runBlocking {
        val dayStart = 10_000L
        val dayEnd = dayStart + 86_400L - 30
        val latestStart = dayEnd - 3_600.0
        val latestEnd = dayEnd - 1_200.0
        val result = resolveTimelineWindow(dayEnd - 270, dayStart, dayEnd, preferLatest = true, leadSeconds = 300) { from, to ->
            if (latestEnd > from && latestStart < to) listOf(span(latestStart, latestEnd)) else emptyList()
        }
        val playable = result as CoverageLookup.Playable
        assertEquals(latestEnd.toLong() - 300, playable.clock.from)
        assertWall(latestEnd - 300, playable.clock.wallAt(0))
    }

    @Test
    fun resolveTimelineWindowReportsGapWithNearestTargetWhenScrubbingPastLastFootage() = runBlocking {
        val dayStart = 0L
        val dayEnd = 86_400L
        val eveningStart = 19 * 3_600.0
        val eveningEnd = 19 * 3_600.0 + 48 * 60.0
        val scrubAt = eveningEnd.toLong() + 60
        val requests = mutableListOf<Pair<Long, Long>>()
        val result = resolveTimelineWindow(
            scrubAt,
            dayStart,
            dayEnd,
            preferLatest = false,
            leadSeconds = 300,
        ) { from, to ->
            requests += from to to
            if (eveningEnd > from && eveningStart < to) listOf(span(eveningStart, eveningEnd)) else emptyList()
        }
        assertEquals(CoverageLookup.Gap(eveningEnd.toLong() - 300), result)
        assertEquals("One request covers the whole earlier part of the day", 1, requests.count { it.first == dayStart })
        assertEquals(dayStart to scrubAt, requests.last())
    }

    @Test
    fun resolveTimelineWindowReportsEmptyDayWhenNoFootageExists() = runBlocking {
        val tailRequests = mutableListOf<Pair<Long, Long>>()
        assertEquals(
            CoverageLookup.Gap(null),
            resolveTimelineWindow(86_100, 0, 86_400, preferLatest = true, leadSeconds = 300) { from, to ->
                tailRequests += from to to
                emptyList()
            },
        )
        assertEquals(listOf(86_100L to 86_400L, 0L to 86_100L), tailRequests)

        val startRequests = mutableListOf<Pair<Long, Long>>()
        assertEquals(
            CoverageLookup.Gap(null),
            resolveTimelineWindow(0, 0, 7_200, preferLatest = false, leadSeconds = 300) { from, to ->
                startRequests += from to to
                emptyList()
            },
        )
        assertEquals(listOf(0L to 7_200L), startRequests)
    }

    @Test
    fun resolveTimelineWindowFallsBackToLinearWhenBackwardCoverageFails() = runBlocking {
        val result = resolveTimelineWindow(86_100, 0, 86_400, preferLatest = true, leadSeconds = 300) { from, _ ->
            if (from >= 86_100) emptyList() else null
        }
        val playable = result as CoverageLookup.Playable
        assertTrue(playable.clock.isLinear)
        assertEquals(86_100L, playable.clock.from)
    }

    @Test
    fun resolveTimelineWindowReusesChunkWhenTargetMatchesChunkOrFollowUpFails() = runBlocking {
        // Exact match with the fetched backward chunk avoids an extra lookup.
        var calls = 0
        val reused = resolveTimelineWindow(7_200, 0, 10_000, preferLatest = true, leadSeconds = 300) { from, to ->
            calls++
            if (from == 0L && to == 7_200L) listOf(span(0.0, 300.0)) else emptyList()
        } as CoverageLookup.Playable
        assertWall(0.0, reused.clock.wallAt(0))
        assertEquals(2, calls)

        // If the follow-up exact lookup fails or comes back empty, playback still starts in the last five minutes.
        val eveningStart = 19 * 3_600.0
        val eveningEnd = 19 * 3_600.0 + 48 * 60.0
        val target = eveningEnd.toLong() - 300
        for (followUp in listOf<List<RecordingSpan>?>(null, emptyList())) {
            val fallback = resolveTimelineWindow(86_100, 0, 86_400, preferLatest = true, leadSeconds = 300) { from, to ->
                when {
                    from == target -> followUp
                    eveningEnd > from && eveningStart < to -> listOf(span(eveningStart, eveningEnd))
                    else -> emptyList()
                }
            } as CoverageLookup.Playable
            assertFalse(fallback.clock.isLinear)
            assertEquals(target, fallback.clock.from)
            assertWall(eveningEnd - 300, fallback.clock.wallAt(0))
        }
    }
}
