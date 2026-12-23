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
        assertEquals("Copied 3 to Camera. 1 was already in Camera.",
            PhoneAlbums.summary(PhoneAlbums.Result(done = 3, skipped = 1), target, move = false))
        assertEquals("Moved 2 to Camera. 1 couldn't be moved. It's still selected.",
            PhoneAlbums.summary(PhoneAlbums.Result(done = 2, failedKeys = listOf("ms:1")), target, move = true))
        assertEquals("Nothing was added to Camera.", PhoneAlbums.summary(PhoneAlbums.Result(), target, move = false))
    }

    @Test
    fun lumoraAlbumGetsItsOwnFolderInPicturesLumora() {
        assertEquals("Pictures/Lumora/Goa trip", PhoneAlbums.lumoraAlbumFolder("Goa/trip") { false })
        val taken = setOf("Pictures/Lumora/Trips", "Pictures/Lumora/Trips 2")
        assertEquals("Pictures/Lumora/Trips 3", PhoneAlbums.lumoraAlbumFolder("Trips") { it in taken })
        assertEquals("Pictures/Lumora/Album", PhoneAlbums.lumoraAlbumFolder(" / ") { false })
    }

    @Test
    fun movedItemsLeaveTheirOldAlbumsButNotTheNewOne() {
        val lib = Library(albums = listOf(
            Library.LumoraAlbum("a", "Old", 0, listOf("ms:1", "ms:2")),
            Library.LumoraAlbum("b", "New", 0, listOf("ms:1"))
        )).removeEverywhere(listOf("ms:1"), exceptId = "b")
        assertEquals(listOf("ms:2"), lib.albums.first { it.id == "a" }.items)
        assertEquals(listOf("ms:1"), lib.albums.first { it.id == "b" }.items)
    }
}
