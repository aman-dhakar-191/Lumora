package com.aman.lumora.agent

/**
 * Lumora's words for questions and notifications about sending something. Who it goes to comes first, because a
 * pop-up cuts off long text.
 */
object AskWording {
    fun memoryBookAdd(album: String, photos: Int): String = "To “$album” in MemoryBook: add ${count(photos)}"

    /** No album named: the user picks it in the share sheet. */
    fun memoryBookPick(photos: Int): String = "To MemoryBook: share ${count(photos)}, you pick the album"

    /** [number] is digits only, or null when the user picks the chat in WhatsApp. */
    fun whatsApp(number: String?, what: String): String =
        if (number == null) "Send $what on WhatsApp?" else "To +$number on WhatsApp: send $what?"

    private fun count(photos: Int) = if (photos == 1) "1 photo" else "$photos photos"
}
