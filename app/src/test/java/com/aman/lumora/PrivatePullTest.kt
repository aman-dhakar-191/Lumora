package com.aman.lumora

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivatePullTest {
    @Test
    fun styleDefaultsToWaterAndASavedSheetBecomesWater() {
        assertEquals(PrivatePullStyle.Water, PrivatePullStyle.of(null))
        assertEquals(PrivatePullStyle.Water, PrivatePullStyle.of("sheet"))
        assertEquals(PrivatePullStyle.Water, PrivatePullStyle.of("something else"))
        assertEquals(PrivatePullStyle.Fill, PrivatePullStyle.of("fill"))
    }

    @Test
    fun sheetPageGoesFromTheFingerToGone() {
        assertEquals(0f, PrivatePullMath.sheetOffset(0f, 0f, 900f, 2400f), 0.01f)
        val held = PrivatePullMath.sheetOffset(1f, 0f, 900f, 2400f)
        assertTrue(held > 500f && held < 900f)
        assertEquals(2400f, PrivatePullMath.sheetOffset(1f, 1f, 900f, 2400f), 0.01f)
    }

    @Test
    fun lockEndsWhereTheLockedScreenHasIt() {
        assertEquals(150f, PrivatePullMath.sheetLockY(200f, 2400f, 900f, 100f), 6f)
        assertEquals(900f, PrivatePullMath.sheetLockY(2400f, 2400f, 900f, 100f), 0.01f)
    }

    @Test
    fun statusStripIsCutAsThePageLeaves() {
        assertEquals(0f, PrivatePullMath.pageLift(0f, 100f, 80f), 0.01f)
        assertEquals(50f, PrivatePullMath.pageLift(50f, 100f, 80f), 0.01f)
        assertEquals(100f, PrivatePullMath.pageLift(600f, 100f, 80f), 0.01f)
        assertEquals(0f, PrivatePullMath.pageLift(600f, 0f, 80f), 0.01f)
    }

    @Test
    fun wordsWaitUntilNearlyOpen() {
        assertEquals(0f, PrivatePullMath.detail(0.5f), 0.001f)
        assertEquals(1f, PrivatePullMath.detail(1f), 0.001f)
    }
}
