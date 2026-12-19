package com.aman.lumora

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StorageLabelTest {
    @Test fun mainStorageHasNoLabel() {
        assertNull(storageLabel("/storage/emulated/0/Download/a.jpg"))
        assertEquals("Download", withStorageLabel("Download", "/storage/emulated/0/Download/a.jpg"))
    }

    @Test fun dualAppsSpaceIsLabelled() {
        val path = "/storage/emulated/999/Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Images/IMG-1.jpg"
        assertEquals("WhatsApp Images (Dual apps)", withStorageLabel("WhatsApp Images", path))
    }

    @Test fun sdCardIsLabelled() {
        assertEquals("Camera (SD card)", withStorageLabel("Camera", "/storage/1A2B-3C4D/DCIM/Camera/x.jpg"))
    }

    @Test fun unknownOrRelativePathsKeepTheName() {
        assertEquals("Pictures", withStorageLabel("Pictures", null))
        assertEquals("Pictures", withStorageLabel("Pictures", "Pictures/"))
        assertNull(storageLabel("/storage/self/primary/Pictures/x.jpg"))
    }
}
