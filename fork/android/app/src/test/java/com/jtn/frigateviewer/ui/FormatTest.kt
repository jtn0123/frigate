package com.jtn.frigateviewer.ui

import com.jtn.frigateviewer.data.ReviewData
import com.jtn.frigateviewer.data.ReviewItem
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FormatTest {
    @Test
    fun aFingerprintIsShortenedToItsEnds() {
        val pin = (0 until 32).joinToString(":") { "%02X".format(it) }

        assertEquals("00:01:02 … 1D:1E:1F", shortFingerprint(pin))
    }

    @Test
    fun aShortValueIsLeftAlone() {
        assertEquals("AA:BB", shortFingerprint("AA:BB"))
    }

    @Test
    fun recentItemsShowMinutesAndOlderOnesTheClock() {
        val nowMs = FIXED_TEST_NOW_MS
        val now = FIXED_TEST_NOW_SEC.toDouble()

        assertEquals("now", shortTime(now - 5, nowMs).english())
        assertEquals("12m", shortTime(now - 12 * 60 - 5, nowMs).english())
        assertEquals(formatTime(now - 2 * 3600), shortTime(now - 2 * 3600, nowMs).english())
    }

    @Test
    fun durationsCarryIntoHoursAndSpokenAgesUseWholeUnits() {
        assertEquals("59:59", formatDuration(0.0, 3599.0).english())
        assertEquals("1:00:00", formatDuration(0.0, 3600.0).english())
        assertEquals("1:15:12", formatDuration(0.0, 4512.0).english())
        assertEquals("1 minute ago", spokenAge(0.0, 60_000).english())
        assertEquals("2 hours ago", spokenAge(0.0, 7_200_000).english())
        assertEquals("3 days ago", spokenAge(0.0, 259_200_000).english())
        assertEquals("3d", timeSince(0.0, 259_200_000).english())
    }

    @Test
    fun daysNameTheYearOnlyWhenItIsNotThisOne() {
        val today = LocalDate.of(2026, 10, 31)

        assertEquals("Today", dayLabel(today, today).english())
        assertEquals("Yesterday", dayLabel(today.minusDays(1), today).english())
        assertEquals("Tuesday, Oct 27", dayLabel(LocalDate.of(2026, 10, 27), today).english())
        assertEquals("Monday, Oct 27, 2025", dayLabel(LocalDate.of(2025, 10, 27), today).english())
    }

    @Test
    fun theLivePillNamesTheFirstThingAndCountsTheRest() {
        assertEquals("MOTION", pillLabel("Motion"))
        assertEquals("PERSON +2", pillLabel("Person, Car, Dog"))
    }

    @Test
    fun theSecondLineNamesWhereAndNeverRepeatsTheTime() {
        val item = ReviewItem(id = "1", camera = "driveway", startTime = 1.0, endTime = 2.0, severity = "alert", thumbPath = "/t.webp")
        val person = item.copy(data = ReviewData(objects = listOf("person")))

        assertEquals(
            "Driveway · front yard",
            whereLine(person.copy(data = person.data.copy(zones = listOf("front_yard"))), "Driveway", true).english(),
        )
        assertEquals("Driveway", whereLine(person, "Driveway", showCamera = true).english())
        assertEquals("Alert", whereLine(person, "Driveway", showCamera = false).english())
        assertEquals("The title already says alert", "", whereLine(item, "Driveway", showCamera = false).english())
    }

    @Test
    fun anItemSaysWhenAndHowLongOnOneLine() {
        val start = FIXED_TEST_NOW_SEC.toDouble() - 600
        val item =
            ReviewItem(id = "1", camera = "driveway", startTime = start, endTime = start + 42, severity = "alert", thumbPath = "/t.webp")
        // The item's own day, so a run in the first ten minutes after midnight still calls it today.
        val today = localDate(start)

        assertEquals("Today · ${formatClock(start)} · 0:42 long", eventWhen(item, today).english())
        assertEquals("Today · ${formatClock(start)} · in progress", eventWhen(item.copy(endTime = null), today).english())
    }
}
