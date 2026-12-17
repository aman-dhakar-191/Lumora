package com.aman.lumora

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneAlbumsTest {
    @Test
    fun newPhoneAlbumGoesInPicturesWithASafeName() {
        val target = PhoneAlbums.newAlbumTarget("  Goa: trip/2026  ")!!
        assertEquals("Goa trip 2026", target.name)
        assertEquals("Pictures/Goa trip 2026", target.relativePath)
        assertNull(PhoneAlbums.newAlbumTarget(" / : "))
        assertNull(PhoneAlbums.newAlbumTarget("..."))
    }

    @Test
    fun summarySaysWhatHappened() {
        val target = PhoneAlbums.Target("Camera", "DCIM/Camera")
        assertEquals("Copied 3 to Camera. 1 were already in Camera.",
            PhoneAlbums.summary(PhoneAlbums.Result(done = 3, skipped = 1), target, move = false))
        assertEquals("Moved 2 to Camera. 1 couldn't be moved and are still selected.",
            PhoneAlbums.summary(PhoneAlbums.Result(done = 2, failedKeys = listOf("ms:1")), target, move = true))
        assertEquals("Nothing was added to Camera.", PhoneAlbums.summary(PhoneAlbums.Result(), target, move = false))
    }
}
