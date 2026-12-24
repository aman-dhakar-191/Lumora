package com.aman.lumora.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class DateRangeTest {
    private data class Item(val name: String, val taken: Long, val added: Long)

    // A recording made long ago and downloaded in the range, a clip shot and saved in it, an old one.
    private val items = listOf(Item("clip", 220, 220), Item("meeting", 50, 210), Item("old", 40, 40))

    private fun range(start: Long?, end: Long?, byAdded: Boolean) =
        inDateRange(items, { it.taken }, { it.added }, start, end, byAdded)

    @Test fun byTakenCountsWhatOnlyArrivedThen() {
        val found = range(200, 300, byAdded = false)
        assertEquals(listOf("clip"), found.items.map { it.name })
        assertEquals(1, found.arrivedOnly)
    }

    @Test fun byAddedFindsItNewestArrivalFirst() {
        val found = range(200, 300, byAdded = true)
        assertEquals(listOf("clip", "meeting"), found.items.map { it.name })
        assertEquals(0, found.arrivedOnly)
    }

    @Test fun noRangeKeepsEverything() {
        val found = range(null, null, byAdded = false)
        assertEquals(3, found.items.size)
        assertEquals(0, found.arrivedOnly)
    }

    @Test fun unknownArrivalFallsBackToTaken() {
        val found = inDateRange(listOf(Item("x", 250, 0)), { it.taken }, { it.added }, 200, 300, byAdded = true)
        assertEquals(1, found.items.size)
    }
}
