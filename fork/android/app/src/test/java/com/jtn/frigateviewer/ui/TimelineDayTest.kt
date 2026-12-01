package com.jtn.frigateviewer.ui

import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class TimelineDayTest {
    private val zone = ZoneId.of("America/Los_Angeles")
    private val now = LocalDate.of(2026, 12, 1).atTime(9, 15).atZone(zone).toEpochSecond()

    @Test
    fun historicalDaysRunBetweenTheirRealLocalMidnights() {
        for ((date, hours) in listOf("2025-03-09" to 23, "2025-11-02" to 25, "2025-07-11" to 24)) {
            val start = LocalDate.parse(date).atStartOfDay(zone).toEpochSecond()
            val end = start + hours * 3600
            val day = TimelineDay.containing(end - 1, now, zone)
            assertEquals(TimelineDay(LocalDate.parse(date), start, end), day)
            assertEquals(end, TimelineDay.containing(end, now, zone).from)
        }
    }

    @Test
    fun todayStopsAtTheOpeningTimeEvenWhenTheEventIsAheadOfThePhone() {
        val date = LocalDate.of(2026, 12, 1)
        val expected = TimelineDay(date, date.atStartOfDay(zone).toEpochSecond(), now - 30)
        assertEquals(expected, TimelineDay.containing(now - 10, now, zone))
        assertEquals(expected, TimelineDay.containing(now + 86400, now, zone))
    }

    @Test
    fun eventsAtEitherMidnightKeepAnHourOnBothSidesOfTheEvent() {
        val midnight = LocalDate.of(2025, 3, 9).atStartOfDay(zone).toEpochSecond()
        val next = LocalDate.of(2025, 3, 10).atStartOfDay(zone).toEpochSecond()
        val early = TimelineDay.containing(midnight + 3, now, zone, eventEnd = midnight + 20)
        assertEquals(midnight + 3 - 3600, early.from)
        assertEquals(next, early.end)
        val late = TimelineDay.containing(next - 10, now, zone, eventEnd = next + 12)
        assertEquals(midnight, late.from)
        assertEquals(next + 12 + 3600, late.end)
    }
}
