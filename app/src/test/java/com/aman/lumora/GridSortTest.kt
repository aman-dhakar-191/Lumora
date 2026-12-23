package com.aman.lumora

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

class GridSortTest {
    private data class Item(val name: String, val added: Long, val taken: Long, val size: Long)
    private val accessors = GridSort.Accessors<Item>({ it.added }, { it.taken }, { it.name }, { it.size })
    private val items = listOf(
        Item("IMG_10.jpg", added = 300, taken = 100, size = 5),
        Item("img_2.jpg", added = 100, taken = 300, size = 50),
        Item("VID_1.mp4", added = 200, taken = 200, size = 500)
    )

    @Test fun sortsByEachField() {
        assertEquals(listOf("IMG_10.jpg", "VID_1.mp4", "img_2.jpg"), GridSort(SortField.Added, true).sort(items, accessors).map { it.name })
        assertEquals(listOf("img_2.jpg", "VID_1.mp4", "IMG_10.jpg"), GridSort(SortField.Captured, true).sort(items, accessors).map { it.name })
        assertEquals(listOf("img_2.jpg", "IMG_10.jpg", "VID_1.mp4"), GridSort(SortField.Name, false).sort(items, accessors).map { it.name })
        assertEquals(listOf("VID_1.mp4", "img_2.jpg", "IMG_10.jpg"), GridSort(SortField.Size, true).sort(items, accessors).map { it.name })
        assertEquals(listOf("IMG_10.jpg", "img_2.jpg", "VID_1.mp4"), GridSort(SortField.Size, false).sort(items, accessors).map { it.name })
    }

    @Test fun pickingTheCurrentChoiceFlipsIt() {
        val start = GridSort(SortField.Captured, true)
        assertEquals(GridSort(SortField.Captured, false), start.pick(SortField.Captured))
        assertEquals(GridSort(SortField.Name, false), start.pick(SortField.Name))
        assertEquals(GridSort(SortField.Added, true), start.pick(SortField.Name).pick(SortField.Added))
    }

    @Test fun naturalOrder() {
        val names = listOf("IMG_10", "img_2", "IMG_1", "a", "IMG_002x")
        assertEquals(listOf("a", "IMG_1", "img_2", "IMG_002x", "IMG_10"), names.sortedWith(NaturalOrder))
    }

    @Test fun groupsByDayWithTodayAndYesterday() {
        val today = LocalDate.of(2026, 12, 18)
        fun at(date: LocalDate, hour: Int) = date.atTime(hour, 0).toEpochSecond(ZoneOffset.UTC)
        val seconds = listOf(at(today, 20), at(today, 9), at(today.minusDays(1), 23), at(LocalDate.of(2026, 3, 5), 10),
            at(LocalDate.of(2024, 7, 1), 10), 0L)
        val days = DayGroups.group(seconds, { it }, ZoneOffset.UTC, today, Locale.UK)
        assertEquals(listOf("Today", "Yesterday", "Thu, 5 Mar", "1 Jul 2024", "Date unknown"), days.map { it.title })
        assertEquals(listOf(2, 1, 1, 1, 1), days.map { it.items.size })
    }

    @Test fun orderLabelsNameTheDirection() {
        assertEquals("Newest first", SortField.Captured.orderLabel(true))
        assertEquals("Oldest first", SortField.Added.orderLabel(false))
        assertEquals("A to Z", SortField.Name.orderLabel(false))
        assertEquals("Largest first", SortField.Size.orderLabel(true))
    }

    @Test fun placeLabels() {
        val hyd = PlaceNames.Parts("Hyderabad", "Telangana", "India")
        assertEquals("Hyderabad, Telangana", PlaceNames.label(listOf(hyd, hyd)))
        assertEquals("Hyderabad, Panaji", PlaceNames.label(listOf(hyd, PlaceNames.Parts("Panaji", "Goa", "India"))))
        assertEquals("Telangana, India", PlaceNames.label(listOf(PlaceNames.Parts(null, "Telangana", "India"))))
        assertEquals(null, PlaceNames.label(listOf(PlaceNames.Parts(" ", null, null))))
    }
}
