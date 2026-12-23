package com.aman.lumora

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BinRulesTest {
    private val day = 86_400L

    @Test
    fun hiddenBinNameRoundTrips() {
        val name = BinRules.hiddenBinName("IMG-2024-01-05.jpg", 1_700_000_000_123L)
        assertTrue(name.startsWith("."))
        assertEquals(1_700_000_000_123L to "IMG-2024-01-05.jpg", BinRules.parseHiddenBinName(name))
    }

    @Test
    fun otherFilesAreNotBinItems() {
        assertNull(BinRules.parseHiddenBinName("IMG_1.jpg"))
        assertNull(BinRules.parseHiddenBinName(".nomedia"))
        assertNull(BinRules.parseHiddenBinName(".lumora-deleted-abc-x.jpg"))
        assertNull(BinRules.parseHiddenBinName(".lumora-deleted-123-"))
    }

    @Test
    fun androidTrashPrefixIsStripped() {
        assertEquals("IMG_1.jpg", BinRules.cleanTrashedName(".trashed-1735000000-IMG_1.jpg"))
        assertEquals("IMG_1.jpg", BinRules.cleanTrashedName("IMG_1.jpg"))
    }

    @Test
    fun deletedTimeComesFromAndroidsThirtyDayExpiry() {
        val now = 10_000 * day
        assertEquals(now - 2 * day, BinRules.deletedAtFromExpiry(now + 28 * day, now))
        assertEquals(now, BinRules.deletedAtFromExpiry(0, now))
    }

    @Test
    fun keepPeriodDecidesDaysLeftAndExpiry() {
        val deleted = 1_000 * day
        assertEquals(7, BinRules.daysLeft(deleted, 7, deleted))
        assertEquals(1, BinRules.daysLeft(deleted, 7, deleted + 6 * day + 1))
        assertEquals(0, BinRules.daysLeft(deleted, 7, deleted + 7 * day))
        assertFalse(BinRules.isExpired(deleted, 7, deleted + 7 * day - 1))
        assertTrue(BinRules.isExpired(deleted, 7, deleted + 7 * day))
        assertTrue(BinRules.isExpired(deleted, 1, deleted + 2 * day))
    }

    @Test
    fun unknownKeepPeriodFallsBackToThirtyDays() {
        assertEquals(30, BinRules.clampKeepDays(60))
        assertEquals(15, BinRules.clampKeepDays(15))
    }

    @Test
    fun restoredNameAvoidsTakenNames() {
        val taken = setOf("a.jpg", "a (2).jpg")
        assertEquals("a (3).jpg", BinRules.freeName("a.jpg") { it in taken })
        assertEquals("b.jpg", BinRules.freeName("b.jpg") { it in taken })
        assertEquals("c (2)", BinRules.freeName("c") { it == "c" })
    }

    @Test
    fun exactlyOneSideAsksBeforeAChange() {
        fun android(items: Boolean = true, bin: Boolean = true, allFiles: Boolean = false, purge: Boolean = false) =
            BinRules.androidAsks(items, bin, allFiles, purge)
        assertTrue(android())
        assertFalse(android(allFiles = true))
        assertTrue(android(allFiles = true, purge = true))
        assertFalse(android(items = false))
        assertFalse(android(bin = false))
    }
}
