package com.aman.lumora.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderTest {
    @Test
    fun aDismissedReminderStaysAwayUntilSomethingElseWaits() {
        assertTrue(BackupReminder.worthShowing(setOf("a"), emptySet(), showing = false))
        assertFalse(BackupReminder.worthShowing(setOf("a"), setOf("a", "b"), showing = false))
        assertTrue(BackupReminder.worthShowing(setOf("a", "c"), setOf("a", "b"), showing = false))
        // One that is showing is kept up to date.
        assertTrue(BackupReminder.worthShowing(setOf("a"), setOf("a", "b"), showing = true))
        assertFalse(BackupReminder.worthShowing(emptySet(), setOf("a"), showing = true))
        assertEquals("1 photo or video to back up", BackupReminder.title(1))
        assertEquals("12 photos and videos to back up", BackupReminder.title(12))
    }
}
