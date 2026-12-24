package com.aman.lumora

import java.time.Instant
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

/*
 * The arithmetic behind the scroll timeline, kept free of Android so it can be tested.
 */

/**
 * Where everything sits in a photo grid: [counts] photos in each section, each section under a
 * full-width header when [headers] is set. Pitches include the spacing that follows.
 * "index" counts grid items, headers included; "item" counts photos only.
 */
class GridTimeline(
    private val counts: IntArray,
    private val headers: Boolean,
    val columns: Int,
    private val rowPitch: Float,
    private val headerPitch: Float
) {
    private val head = if (headers) 1 else 0
    private val headHeight = if (headers) headerPitch else 0f
    private val firstIndex = IntArray(counts.size)
    private val firstItem = IntArray(counts.size)
    private val top = FloatArray(counts.size)
    val height: Float

    init {
        var index = 0
        var item = 0
        var y = 0f
        for (s in counts.indices) {
            firstIndex[s] = index
            firstItem[s] = item
            top[s] = y
            index += counts[s] + head
            item += counts[s]
            y += headHeight + rows(s) * rowPitch
        }
        height = y
    }

    private fun rows(section: Int) = (counts[section] + columns - 1) / columns

    /** The last section starting at or before [value]. */
    private fun lastAtOrBefore(size: Int, startsAtOrBefore: (Int) -> Boolean): Int {
        var low = 0
        var high = size - 1
        while (low < high) {
            val mid = (low + high + 1) / 2
            if (startsAtOrBefore(mid)) low = mid else high = mid - 1
        }
        return low
    }

    fun offsetOfIndex(index: Int): Float {
        if (counts.isEmpty()) return 0f
        val s = lastAtOrBefore(counts.size) { firstIndex[it] <= index }
        val inside = index - firstIndex[s] - head
        return if (inside < 0) top[s] else top[s] + headHeight + (inside / columns) * rowPitch
    }

    fun offsetOfItem(item: Int): Float {
        if (counts.isEmpty()) return 0f
        val s = lastAtOrBefore(counts.size) { firstItem[it] <= item }
        val inside = item - firstItem[s]
        // A section's first row is reached at its header, so the header stays in view.
        return if (inside < columns) top[s] else top[s] + headHeight + (inside / columns) * rowPitch
    }

    /** The first photo at or after grid item [index]. */
    fun itemAtIndex(index: Int): Int {
        if (counts.isEmpty()) return 0
        val s = lastAtOrBefore(counts.size) { firstIndex[it] <= index }
        return firstItem[s] + (index - firstIndex[s] - head).coerceIn(0, (counts[s] - 1).coerceAtLeast(0))
    }

    /** The grid item and the offset into it that put [y] at the top of the grid. */
    fun at(y: Float): Pair<Int, Int> {
        if (counts.isEmpty()) return 0 to 0
        val s = lastAtOrBefore(counts.size) { top[it] <= y }
        val inside = (y - top[s]).coerceAtLeast(0f)
        if (inside < headHeight) return firstIndex[s] to inside.toInt()
        val row = ((inside - headHeight) / rowPitch).toInt().coerceIn(0, (rows(s) - 1).coerceAtLeast(0))
        return (firstIndex[s] + head + row * columns) to (inside - headHeight - row * rowPitch).toInt().coerceAtLeast(0)
    }
}

/**
 * Where everything sits in a list whose rows differ in height, learned as they come on screen.
 * Each item holds its share of its row's height; unseen items count as the average of the seen.
 */
class MeasuredScroll {
    private val shares = HashMap<Int, Float>()
    private var sum = 0f

    fun observe(index: Int, share: Float) {
        sum += share - (shares.put(index, share) ?: 0f)
    }

    private val average get() = if (shares.isEmpty()) 0f else sum / shares.size

    fun offsetOf(index: Int): Float {
        val guess = average
        var y = 0f
        for (i in 0 until index) y += shares[i] ?: guess
        return y
    }

    fun height(count: Int): Float = offsetOf(count)

    /** The item and the offset into it that put [y] at the top. */
    fun at(y: Float, count: Int): Pair<Int, Int> {
        val guess = average
        var start = 0f
        for (i in 0 until count) {
            val share = shares[i] ?: guess
            if (start + share > y) return i to (y - start).toInt().coerceAtLeast(0)
            start += share
        }
        return (count - 1).coerceAtLeast(0) to 0
    }
}

/** What the scroll dot moves by when dragged along a date-sorted grid. */
enum class ScrollStep(val label: String, val detail: String) {
    Date("Date", "One day at a time, the slowest"),
    Month("Month", "Across the whole list"),
    Year("Year", "Jumps a year at a time")
}

/** A point on the timeline: the photo it starts at. Major ones are written out, the rest are dots. */
data class TimelineMark(val item: Int, val label: String, val major: Boolean)

object TimelineMarks {
    private const val UNKNOWN = Int.MIN_VALUE

    private fun monthOf(seconds: Long, zone: ZoneId): Int =
        if (seconds <= 0L) UNKNOWN
        else Instant.ofEpochSecond(seconds).atZone(zone).let { it.year * 12 + it.monthValue - 1 }

    /** "March 2025", as shown beside the finger. */
    fun monthLabel(seconds: Long, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault()): String {
        if (seconds <= 0L) return "Date unknown"
        val date = Instant.ofEpochSecond(seconds).atZone(zone)
        return date.month.getDisplayName(TextStyle.FULL, locale) + " " + date.year
    }

    /** Years with a dot per month; inside a single year, the months themselves. */
    fun dates(count: Int, secondsOf: (Int) -> Long, zone: ZoneId = ZoneId.systemDefault(),
              locale: Locale = Locale.getDefault()): List<TimelineMark> {
        val months = ArrayList<Pair<Int, Int>>()
        var last: Int? = null
        for (i in 0 until count) {
            val month = monthOf(secondsOf(i), zone)
            if (month != last) { months += i to month; last = month }
        }
        val known = months.filter { it.second != UNKNOWN }
        val severalYears = known.map { Math.floorDiv(it.second, 12) }.distinct().size > 1
        var lastYear: Int? = null
        return known.map { (item, month) ->
            val year = Math.floorDiv(month, 12)
            if (!severalYears) {
                val name = java.time.Month.of(Math.floorMod(month, 12) + 1).getDisplayName(TextStyle.SHORT, locale)
                TimelineMark(item, name, major = true)
            } else {
                val firstOfYear = year != lastYear
                lastYear = year
                TimelineMark(item, if (firstOfYear) year.toString() else "", major = firstOfYear)
            }
        }
    }

    /** "12 December 2026". */
    fun dayLabel(seconds: Long, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault()): String {
        if (seconds <= 0L) return "Date unknown"
        return Instant.ofEpochSecond(seconds).atZone(zone).format(java.time.format.DateTimeFormatter.ofPattern("d MMMM yyyy", locale))
    }

    fun yearLabel(seconds: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        if (seconds <= 0L) "Date unknown" else Instant.ofEpochSecond(seconds).atZone(zone).year.toString()

    /** The photos that start each new day, or each new year. */
    fun stops(count: Int, secondsOf: (Int) -> Long, byYear: Boolean, zone: ZoneId = ZoneId.systemDefault()): List<Int> {
        val stops = ArrayList<Int>()
        var last: Long? = null
        for (i in 0 until count) {
            val seconds = secondsOf(i)
            val part = if (seconds <= 0L) Long.MIN_VALUE else Instant.ofEpochSecond(seconds).atZone(zone).let {
                if (byYear) it.year.toLong() else it.toLocalDate().toEpochDay()
            }
            if (part != last) { stops += i; last = part }
        }
        return stops
    }

    /**
     * The places a drag can stop: the [starts] of each day or year, and the end of the list.
     * With [split], a long day also gets stops inside it, at most about [MOST_PER_DAY], so the dot
     * can't get stuck on a day holding thousands of photos. [aligned] says each start begins a
     * new row of [columns]; otherwise rows count from the top of the list.
     */
    fun reachable(starts: List<Int>, count: Int, columns: Int, split: Boolean, aligned: Boolean): List<Int> {
        if (starts.isEmpty() || count <= 0) return starts
        val stops = ArrayList<Int>(starts.size)
        fun add(item: Int) {
            val atRow = if (aligned) item else item - item % columns
            if (stops.isEmpty() || atRow > stops.last()) stops += atRow
        }
        for (s in starts.indices) {
            val start = starts[s]
            val end = starts.getOrNull(s + 1) ?: count
            // Starts are kept exactly, so their own date or year is the one shown.
            if (stops.isEmpty() || start > stops.last()) stops += start
            val rows = (end - start + columns - 1) / columns
            if (split) {
                val apart = maxOf(ROWS_APART, (rows + MOST_PER_DAY - 1) / MOST_PER_DAY)
                var row = apart
                while (row < rows) { add(start + row * columns); row += apart }
            }
            if (s == starts.lastIndex) add(start + (rows - 1).coerceAtLeast(0) * columns)
        }
        return stops
    }

    private const val ROWS_APART = 4
    private const val MOST_PER_DAY = 30

    fun letter(name: String): String =
        name.firstOrNull()?.let { if (it.isDigit()) "#" else it.uppercase() } ?: "#"

    /** A mark wherever the first letter changes. */
    fun letters(count: Int, nameOf: (Int) -> String): List<TimelineMark> {
        val marks = ArrayList<TimelineMark>()
        var last: String? = null
        for (i in 0 until count) {
            val letter = letter(nameOf(i))
            if (letter != last) { marks += TimelineMark(i, letter, major = true); last = letter }
        }
        return marks
    }
}
