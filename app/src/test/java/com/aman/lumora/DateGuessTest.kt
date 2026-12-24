package com.aman.lumora

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class DateGuessTest {
    private val utc = TimeZone.getTimeZone("UTC")

    // 2023-12-01 12:34:56 UTC, and noon that day.
    private val taken = 1701434096L
    private val noon = 1701432000L
    // 2026-09-09 10:00 UTC, the day a backup was copied back.
    private val copied = 1788948000L

    @Test fun readsCameraNames() {
        assertEquals(taken, DateGuess.fromName("IMG_20231201_123456.jpg", utc))
        assertEquals(taken, DateGuess.fromName("VID_20231201_123456.mp4", utc))
        assertEquals(taken, DateGuess.fromName("PXL_20231201_123456789.jpg", utc))
        assertEquals(taken, DateGuess.fromName("Screenshot_20231201-123456.jpg", utc))
    }

    @Test fun readsAppNames() {
        assertEquals(taken, DateGuess.fromName("Screenshot_2023-12-01-12-34-56-773_com.app.jpg", utc))
        assertEquals(taken, DateGuess.fromName("photo_2023-12-01_12-34-56.jpg", utc))
        assertEquals(taken, DateGuess.fromName("signal-2023-12-01-123456.jpg", utc))
        assertEquals(taken, DateGuess.fromName("WhatsApp Image 2023-12-01 at 12.34.56.jpeg", utc))
        assertEquals(taken, DateGuess.fromName("WhatsApp Image 2023-12-01 at 12.34.56 PM.jpeg", utc))
        assertEquals(taken - 12 * 3600, DateGuess.fromName("WhatsApp Image 2023-12-01 at 12.34.56 AM (1).jpeg", utc))
        assertEquals(1701434096L, DateGuess.fromName("FB_IMG_1701434096000.jpg", utc))
        assertEquals(1701434096L, DateGuess.fromName("mmexport1701434096123.jpg", utc))
        assertEquals(1701434096L, DateGuess.fromName("1701434096000.jpg", utc))
    }

    @Test fun whatsAppNamesGiveTheDayOnly() {
        assertEquals(DateGuess.FromName(noon + 7, false), DateGuess.readName("IMG-20231201-WA0007.jpg", utc))
        assertEquals(DateGuess.FromName(noon + 12, false), DateGuess.readName("VID-20231201-WA0012.mp4", utc))
    }

    @Test fun ignoresNamesWithoutADate() {
        assertNull(DateGuess.fromName("photo.jpg", utc))
        assertNull(DateGuess.fromName("DSC_0001.jpg", utc))
        assertNull(DateGuess.fromName("IMG-20231399-WA0001.jpg", utc))
        assertNull(DateGuess.fromName("9876543210123.jpg", utc))
        assertNull(DateGuess.fromName("IMG_20991201_123456.jpg", utc))
    }

    @Test fun nameDatesAFileThatHasNoCaptureDate() {
        assertEquals(DateGuess.Dated(taken), DateGuess.resolve(0L, "IMG_20231201_123456.jpg", copied, utc))
        assertEquals(DateGuess.Dated(noon + 1, true), DateGuess.resolve(0L, "IMG-20231201-WA0001.jpg", copied, utc))
        assertEquals(DateGuess.Dated(copied), DateGuess.resolve(0L, "photo.jpg", copied, utc))
    }

    @Test fun captureDateAndArrivalTimeWinOverTheName() {
        assertEquals(DateGuess.Dated(taken), DateGuess.resolve(taken, "IMG_20200101_000000.jpg", copied, utc))
        // Received on WhatsApp the day its name says: the time it arrived is the better one.
        assertEquals(DateGuess.Dated(noon + 9000), DateGuess.resolve(0L, "IMG-20231201-WA0001.jpg", noon + 9000, utc))
        // A name later than the arrival isn't when it was taken.
        assertEquals(DateGuess.Dated(taken), DateGuess.resolve(0L, "IMG_20250101_000000.jpg", taken, utc))
    }

    @Test fun spotsSavedCopyDates() {
        assertTrue(DateGuess.looksLikeCopyDate(copied, "IMG-20231201-WA0001.jpg", utc))
        assertFalse(DateGuess.looksLikeCopyDate(taken, "IMG_20231201_123456.jpg", utc))
        assertFalse(DateGuess.looksLikeCopyDate(copied, "photo.jpg", utc))
    }

    @Test fun readsExifAndVideoDates() {
        assertEquals(taken, DateGuess.fromExif("2023:12:01 12:34:56", utc))
        assertEquals(taken, DateGuess.fromVideo("20231201T123456.000Z"))
        assertNull(DateGuess.fromVideo("19040101T000000.000Z"))
        assertNull(DateGuess.fromExif("0000:00:00 00:00:00", utc))
    }
}
