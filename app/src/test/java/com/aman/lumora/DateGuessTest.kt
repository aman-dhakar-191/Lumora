package com.aman.lumora

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.TimeZone

class DateGuessTest {
    private val utc = TimeZone.getTimeZone("UTC")

    @Test fun readsCameraNames() {
        assertEquals(1701434096L, DateGuess.fromName("IMG_20231201_123456.jpg", utc))
        assertEquals(1701434096L, DateGuess.fromName("VID_20231201_123456.mp4", utc))
        assertEquals(1701434096L, DateGuess.fromName("PXL_20231201_123456789.jpg", utc))
        assertEquals(1701434096L, DateGuess.fromName("Screenshot_2023-12-01-12-34-56-773_com.app.jpg".replace("-", ""), utc))
    }

    @Test fun ignoresNamesWithoutADate() {
        assertNull(DateGuess.fromName("photo.jpg", utc))
        assertNull(DateGuess.fromName("IMG-20231399-WA0001.jpg", utc))
    }

    @Test fun readsExifAndVideoDates() {
        assertEquals(1701434096L, DateGuess.fromExif("2023:12:01 12:34:56", utc))
        assertEquals(1701434096L, DateGuess.fromVideo("20231201T123456.000Z"))
        assertNull(DateGuess.fromVideo("19040101T000000.000Z"))
        assertNull(DateGuess.fromExif("0000:00:00 00:00:00", utc))
    }
}
