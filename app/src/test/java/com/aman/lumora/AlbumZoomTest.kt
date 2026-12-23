package com.aman.lumora

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Test

class AlbumZoomTest {
    private val screen = Rect(0f, 0f, 400f, 800f)

    @Test fun coverIsSolidOnTheCardAndGoneBeforeHalfWay() {
        assertEquals(1f, coverAlpha(0f), 0f)
        assertEquals(0f, coverAlpha(0.45f), 0.001f)
        assertEquals(0f, coverAlpha(1f), 0f)
    }

    @Test fun atTheCardTheWholeCoverShows() {
        val card = Rect(20f, 40f, 220f, 214f)
        val (source, target) = cardCrop(card, card)
        assertEquals(card.left, source.left, 0.01f)
        assertEquals(card.bottom, source.bottom, 0.01f)
        assertEquals(card, target)
    }

    @Test fun aTallerFrameCropsTheCoverFromItsMiddleWithoutStretching() {
        val card = Rect(20f, 40f, 220f, 214f)
        val (source, target) = cardCrop(card, screen)
        assertEquals(screen, target)
        assertEquals(card.center.x, source.center.x, 0.01f)
        assertEquals(card.height, source.height, 0.01f)
        assertEquals(screen.width / screen.height, source.width / source.height, 0.001f)
    }

    @Test fun aWideRowKeepsItsShapeAcrossTheTop() {
        val row = Rect(10f, 100f, 170f, 204f)
        val (source, target) = cardCrop(row, screen)
        assertEquals(row, source)
        assertEquals(Rect(0f, 0f, 400f, 260f), target)
    }
}
