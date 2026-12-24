package com.aman.lumora

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

class TimelineMathTest {
    // Two sections of 5 and 2 photos, 4 across: header, 2 rows, header, 1 row.
    private val grid = GridTimeline(intArrayOf(5, 2), headers = true, columns = 4, rowPitch = 100f, headerPitch = 40f)

    @Test fun gridHeightCountsHeadersAndPartRows() {
        assertEquals(380f, grid.height, 0f)
        assertEquals(0f, grid.offsetOfIndex(0), 0f)
        assertEquals(40f, grid.offsetOfIndex(1), 0f)
        assertEquals(140f, grid.offsetOfIndex(5), 0f)
        assertEquals(240f, grid.offsetOfIndex(6), 0f)
        assertEquals(280f, grid.offsetOfIndex(7), 0f)
    }

    @Test fun gridFindsTheItemAtAnOffset() {
        assertEquals(0 to 10, grid.at(10f))
        assertEquals(1 to 0, grid.at(40f))
        assertEquals(5 to 20, grid.at(160f))
        assertEquals(6 to 5, grid.at(245f))
        assertEquals(7 to 0, grid.at(280f))
    }

    @Test fun gridConvertsBetweenIndexesAndPhotos() {
        assertEquals(0, grid.itemAtIndex(0))
        assertEquals(4, grid.itemAtIndex(5))
        assertEquals(5, grid.itemAtIndex(6))
        assertEquals(240f, grid.offsetOfItem(5), 0f)
    }

    @Test fun gridWithoutHeaders() {
        val plain = GridTimeline(intArrayOf(9), headers = false, columns = 3, rowPitch = 100f, headerPitch = 40f)
        assertEquals(300f, plain.height, 0f)
        assertEquals(3 to 50, plain.at(150f))
    }

    @Test fun measuredListGuessesUnseenRows() {
        val list = MeasuredScroll()
        list.observe(0, 100f)
        list.observe(1, 300f)
        assertEquals(800f, list.height(4), 0f)
        assertEquals(1 to 50, list.at(150f, 4))
        assertEquals(2 to 0, list.at(400f, 4))
    }

    private fun day(year: Int, month: Int) = LocalDate.of(year, month, 15).atStartOfDay().toEpochSecond(ZoneOffset.UTC)

    @Test fun marksNameYearsAndDotMonths() {
        val dates = listOf(day(2026, 3), day(2026, 3), day(2026, 1), day(2025, 12), 0L)
        val marks = TimelineMarks.dates(dates.size, { dates[it] }, ZoneOffset.UTC, Locale.US)
        assertEquals(listOf(TimelineMark(0, "2026", true), TimelineMark(2, "", false), TimelineMark(3, "2025", true)), marks)
    }

    @Test fun marksNameMonthsInsideOneYear() {
        val dates = listOf(day(2026, 3), day(2026, 1))
        val marks = TimelineMarks.dates(dates.size, { dates[it] }, ZoneOffset.UTC, Locale.US)
        assertEquals(listOf("Mar", "Jan"), marks.map { it.label })
        assertEquals("March 2026", TimelineMarks.monthLabel(dates[0], ZoneOffset.UTC, Locale.US))
    }

    @Test fun stopsStartEachDayOrYear() {
        val dates = listOf(day(2026, 3), day(2026, 3), day(2026, 1), day(2025, 12))
        assertEquals(listOf(0, 2, 3), TimelineMarks.stops(dates.size, { dates[it] }, byYear = false, ZoneOffset.UTC))
        assertEquals(listOf(0, 3), TimelineMarks.stops(dates.size, { dates[it] }, byYear = true, ZoneOffset.UTC))
        assertEquals("15 March 2026", TimelineMarks.dayLabel(dates[0], ZoneOffset.UTC, Locale.US))
        assertEquals("2025", TimelineMarks.yearLabel(dates[3], ZoneOffset.UTC))
    }

    @Test fun aDragCanMoveThroughAHugeDay() {
        // Two photos on one day, then 2,000 on the next, three across.
        val stops = TimelineMarks.reachable(listOf(0, 2), 2002, columns = 3, split = true, aligned = true)
        assertEquals(listOf(0, 2, 71), stops.take(3))
        assertEquals(2000, stops.last())
        assertEquals(31, stops.size)
    }

    @Test fun shortDaysKeepOneStopAndTheListEndIsReachable() {
        assertEquals(listOf(0, 3, 9), TimelineMarks.reachable(listOf(0, 3), 12, columns = 3, split = true, aligned = true))
        assertEquals(listOf(0, 5, 96), TimelineMarks.reachable(listOf(0, 5), 100, columns = 3, split = false, aligned = false))
    }

    @Test fun letterMarks() {
        val names = listOf("2024.jpg", "apple", "Avocado", "banana")
        assertEquals(listOf("#", "A", "B"), TimelineMarks.letters(names.size) { names[it] }.map { it.label })
    }
}
