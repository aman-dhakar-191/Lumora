package com.aman.lumora

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CopyRulesTest {
    private data class Copy(val name: String, val content: String, val folder: String = "Pictures", val added: Long = 0L)

    private fun group(items: List<Copy>, quick: (Copy) -> String? = { it.content.take(2) }, full: (Copy) -> String? = { it.content }) =
        CopyRules.groupExact(items, { it.content.length.toLong() }, quick, full).map { set -> set.map { it.name } }

    @Test
    fun onlySameContentsAreCopiesWhateverTheNames() {
        val items = listOf(Copy("a", "abcdef"), Copy("b", "abcdef"), Copy("same start", "abXXXX"), Copy("same size", "zzzzzz"), Copy("alone", "a"))
        assertEquals(listOf(listOf("a", "b")), group(items))
    }

    @Test
    fun filesAloneInTheirSizeAreNeverRead() {
        val read = mutableListOf<String>()
        group(listOf(Copy("a", "1"), Copy("b", "22"), Copy("empty", ""), Copy("empty too", "")), quick = { read += it.name; it.content })
        assertTrue(read.isEmpty())
    }

    @Test
    fun unreadableFilesAreLeftOut() {
        val items = listOf(Copy("a", "abcd"), Copy("b", "abcd"), Copy("c", "abcd"))
        assertEquals(listOf(listOf("a", "c")), group(items, full = { if (it.name == "b") null else it.content }))
        assertTrue(group(items, quick = { null }).isEmpty())
    }

    @Test
    fun cameraThenOldestThenPlainNameIsKept() {
        val order = CopyRules.keepOrder<Copy>({ it.folder }, { it.name }, { it.added })
        val camera = Copy("x.jpg", "", "DCIM/Camera", 900)
        val old = Copy("y.jpg", "", "Pictures/WhatsApp", 100)
        val new = Copy("z.jpg", "", "Download", 500)
        val unknown = Copy("h.jpg", "", "Pictures", 0)
        assertEquals(listOf(camera, old, new, unknown), listOf(unknown, new, camera, old).sortedWith(order))
        val plain = Copy("trip.jpg", "", "Pictures/Lumora/Trips", 100)
        val numbered = Copy("trip (2).jpg", "", "Pictures", 100)
        assertEquals(listOf(plain, numbered), listOf(numbered, plain).sortedWith(order))
    }

    @Test
    fun aSetNeverLosesEveryCopy() {
        val groups = listOf(listOf("a", "b"), listOf("c", "d", "e"))
        assertEquals(listOf("b", "d"), CopyRules.safeDeletions(groups, setOf("b", "d")))
        assertEquals(listOf("b", "d", "e"), CopyRules.safeDeletions(groups, setOf("a", "b", "c", "d", "e")))
        assertTrue(CopyRules.safeDeletions(groups, emptySet()).isEmpty())
    }

    @Test
    fun albumsKeepThePhotoThroughTheCopyThatStays() {
        val (one, trips) = Library().createAlbum("Trips", listOf("gone", "other"))
        val (two, goa) = one.createAlbum("Goa", listOf("kept", "gone"))
        val next = two.withStandIns(mapOf("gone" to "kept"))
        assertEquals(listOf("gone", "other", "kept"), next.albums.first { it.id == trips.id }.items)
        assertEquals(listOf("kept", "gone"), next.albums.first { it.id == goa.id }.items)
    }
}
