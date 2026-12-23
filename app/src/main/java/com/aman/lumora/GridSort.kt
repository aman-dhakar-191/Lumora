package com.aman.lumora

import android.content.Context
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** What a photo grid can be sorted by, in the order the sort menu lists them. */
enum class SortField(val label: String, val isDate: Boolean, val defaultDescending: Boolean) {
    Added("Date added", true, true),
    Captured("Capture date", true, true),
    Name("Filename", false, false),
    Size("File size", false, true);

    /** What a direction means for this field, as the sort sheet names it. */
    fun orderLabel(descending: Boolean): String = when (this) {
        Added, Captured -> if (descending) "Newest first" else "Oldest first"
        Name -> if (descending) "Z to A" else "A to Z"
        Size -> if (descending) "Largest first" else "Smallest first"
    }
}

/**
 * How every photo grid is sorted: one choice for the whole app, remembered between launches.
 * Photos and videos always sort together.
 */
data class GridSort(val field: SortField = SortField.Captured, val descending: Boolean = true) {

    /** Tapping the current choice flips its direction; tapping another starts it the usual way round. */
    fun pick(next: SortField): GridSort =
        if (next == field) copy(descending = !descending) else GridSort(next, next.defaultDescending)

    /**
     * Sorts [items]. Ties fall back to the file name, then to the date, so the order never
     * jumps around between launches.
     */
    fun <T> sort(items: List<T>, accessors: Accessors<T>): List<T> {
        val primary: Comparator<T> = when (field) {
            SortField.Added -> compareBy { accessors.added(it) }
            SortField.Captured -> compareBy { accessors.captured(it) }
            SortField.Name -> Comparator { a, b -> NaturalOrder.compare(accessors.name(a), accessors.name(b)) }
            SortField.Size -> compareBy { accessors.size(it) }
        }
        val ordered = if (descending) primary.reversed() else primary
        val byName = Comparator<T> { a, b -> NaturalOrder.compare(accessors.name(a), accessors.name(b)) }
        return items.sortedWith(ordered.then(byName).then(compareByDescending { accessors.captured(it) }))
    }

    /** The date a grid groups by, in seconds, or null for a sort that has no day headers. */
    fun <T> dayOf(item: T, accessors: Accessors<T>): Long? = when (field) {
        SortField.Added -> accessors.added(item)
        SortField.Captured -> accessors.captured(item)
        else -> null
    }

    class Accessors<T>(
        val added: (T) -> Long,
        val captured: (T) -> Long,
        val name: (T) -> String,
        val size: (T) -> Long
    )

    companion object {
        val gallery = Accessors<GalleryPhoto>(
            added = { it.addedSeconds.takeIf { s -> s > 0 } ?: it.dateSeconds },
            captured = { it.takenSeconds.takeIf { s -> s > 0 } ?: it.dateSeconds },
            name = { it.name },
            size = { it.sizeBytes }
        )
    }
}

/** The app-wide sort choice. Every grid reads this one state, so a change shows everywhere at once. */
object GridSortSetting {
    private const val PREFS = "lumora_settings"
    private const val FIELD = "grid_sort_field"
    private const val DESCENDING = "grid_sort_descending"
    @Volatile private var state: MutableState<GridSort>? = null

    fun current(context: Context): GridSort = holder(context).value

    private fun holder(context: Context): MutableState<GridSort> = state ?: synchronized(this) {
        state ?: run {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val field = prefs.getString(FIELD, null)?.let { name -> SortField.entries.firstOrNull { it.name == name } } ?: SortField.Captured
            mutableStateOf(GridSort(field, prefs.getBoolean(DESCENDING, field.defaultDescending))).also { state = it }
        }
    }

    fun set(context: Context, sort: GridSort) {
        holder(context).value = sort
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(FIELD, sort.field.name).putBoolean(DESCENDING, sort.descending).apply()
    }
}

/** Splits a date-sorted list into runs of the same day, with "Today", "Yesterday" or the date as each title. */
object DayGroups {
    data class Day<T>(val epochDay: Long, val title: String, val items: List<T>)

    private const val UNKNOWN = Long.MIN_VALUE

    fun <T> group(
        items: List<T>,
        secondsOf: (T) -> Long,
        zone: ZoneId = ZoneId.systemDefault(),
        today: LocalDate = LocalDate.now(zone),
        locale: Locale = Locale.getDefault()
    ): List<Day<T>> {
        val days = mutableListOf<Day<T>>()
        var currentDay = 0L
        var current = mutableListOf<T>()
        items.forEach { item ->
            val day = epochDay(secondsOf(item), zone)
            if (current.isNotEmpty() && day != currentDay) {
                days += Day(currentDay, title(currentDay, today, locale), current)
                current = mutableListOf()
            }
            currentDay = day
            current += item
        }
        if (current.isNotEmpty()) days += Day(currentDay, title(currentDay, today, locale), current)
        return days
    }

    fun epochDay(seconds: Long, zone: ZoneId = ZoneId.systemDefault()): Long =
        if (seconds <= 0L) UNKNOWN else Instant.ofEpochSecond(seconds).atZone(zone).toLocalDate().toEpochDay()

    fun title(epochDay: Long, today: LocalDate, locale: Locale = Locale.getDefault()): String {
        if (epochDay == UNKNOWN) return "Date unknown"
        val date = LocalDate.ofEpochDay(epochDay)
        return when {
            date == today -> "Today"
            date == today.minusDays(1) -> "Yesterday"
            date.year == today.year -> date.format(DateTimeFormatter.ofPattern("EEE, d MMM", locale))
            else -> date.format(DateTimeFormatter.ofPattern("d MMM yyyy", locale))
        }
    }
}

/** File names the way people read them: case ignored and IMG_2 before IMG_10. */
object NaturalOrder : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                val startA = i
                val startB = j
                while (i < a.length && a[i].isDigit()) i++
                while (j < b.length && b[j].isDigit()) j++
                val numA = a.substring(startA, i).trimStart('0')
                val numB = b.substring(startB, j).trimStart('0')
                if (numA.length != numB.length) return numA.length - numB.length
                val cmp = numA.compareTo(numB)
                if (cmp != 0) return cmp
            } else {
                val cmp = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (cmp != 0) return cmp
                i++
                j++
            }
        }
        return (a.length - i) - (b.length - j)
    }
}

/** The place shown beside a day's title, e.g. "Hyderabad, Telangana", from the places that day's photos were taken. */
object PlaceNames {
    data class Parts(val city: String?, val state: String?, val country: String?)

    fun label(places: List<Parts>): String? {
        val clean = places.map { p -> Parts(p.city.clean(), p.state.clean(), p.country.clean()) }
            .filter { it.city != null || it.state != null || it.country != null }
        if (clean.isEmpty()) return null
        val names = clean.map { it.city ?: it.state ?: it.country!! }.distinctBy { it.lowercase() }
        if (names.size > 1) return names.take(2).joinToString(", ")
        val one = clean.first()
        val parts = if (one.city != null) listOfNotNull(one.city, one.state ?: one.country) else listOfNotNull(one.state, one.country)
        return parts.distinctBy { it.lowercase() }.joinToString(", ")
    }

    private fun String?.clean() = this?.trim()?.takeIf { it.isNotEmpty() }
}
