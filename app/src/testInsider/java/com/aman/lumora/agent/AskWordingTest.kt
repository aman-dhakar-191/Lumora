package com.aman.lumora.agent

import org.junit.Assert.assertEquals
import org.junit.Test

class AskWordingTest {
    @Test fun theRecipientComesFirst() {
        assertEquals("To “Goa trip” in MemoryBook: add 12 photos", AskWording.memoryBookAdd("Goa trip", 12))
        assertEquals("To MemoryBook: share 1 photo, you pick the album", AskWording.memoryBookPick(1))
        assertEquals("To +919876543210 on WhatsApp: send 2 photos?", AskWording.whatsApp("919876543210", "2 photos"))
        assertEquals("Send 2 photos on WhatsApp?", AskWording.whatsApp(null, "2 photos"))
    }
}
