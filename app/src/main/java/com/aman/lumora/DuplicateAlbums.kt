package com.aman.lumora

import android.content.Context
import android.net.Uri
import java.io.File
import java.security.MessageDigest

/**
 * Finds albums that are copies of another album: every photo and video in one has a file with
 * the same name and size in the other (for example a second copy left after moving an album out
 * of Private Space). Only phone and hidden folders are compared; Lumora's own albums point at
 * the same files, and Private Space is never looked at. Nothing is deleted here.
 */
object DuplicateAlbums {
    data class Match(val extra: AlbumSummary, val kept: AlbumSummary, val pairs: List<Pair<GalleryPhoto, GalleryPhoto>>)

    fun find(context: Context, albums: List<AlbumSummary>): List<Match> {
        val folders = albums.filter { it.kind != AlbumSummary.Kind.Lumora && it.photos.isNotEmpty() }
        val byName = mutableMapOf<String, MutableSet<Int>>()
        folders.forEachIndexed { i, album -> album.photos.forEach { byName.getOrPut(it.name.lowercase()) { mutableSetOf() } += i } }
        val sizes = mutableMapOf<Uri, Long?>()
        fun size(photo: GalleryPhoto) = sizes.getOrPut(photo.uri) { sizeOf(context, photo.uri) }
        val matches = mutableListOf<Match>()
        val seen = mutableSetOf<Pair<String, String>>()
        folders.forEachIndexed { i, album ->
            val first = album.photos.first().name.lowercase()
            for (j in byName[first].orEmpty()) {
                if (j == i) continue
                val other = folders[j]
                if (other.photos.size < album.photos.size) continue
                val pairKey = listOf(album.key, other.key).sorted().let { it[0] to it[1] }
                if (pairKey in seen) continue
                val pairs = pairUp(album, other, ::size) ?: continue
                seen += pairKey
                // Both hold the same files: keep the original and call the newer copy the extra.
                val sameSize = other.photos.size == album.photos.size
                val (extra, kept) = if (sameSize && keepFirst(other, album)) album to other
                    else if (sameSize) other to album else album to other
                val ordered = if (extra.key == album.key) pairs else pairs.map { it.second to it.first }
                matches += Match(extra, kept, ordered)
            }
        }
        return matches
    }

    /** Pairs each of [small]'s items with a same-name, same-size item in [big], or null if any is missing. */
    private fun pairUp(small: AlbumSummary, big: AlbumSummary, size: (GalleryPhoto) -> Long?): List<Pair<GalleryPhoto, GalleryPhoto>>? {
        val pool = big.photos.groupBy { it.name.lowercase() }.mapValues { it.value.toMutableList() }
        val result = mutableListOf<Pair<GalleryPhoto, GalleryPhoto>>()
        for (photo in small.photos) {
            val wanted = size(photo) ?: return null
            val candidates = pool[photo.name.lowercase()] ?: return null
            val partner = candidates.firstOrNull { it.uri != photo.uri && size(it) == wanted } ?: return null
            candidates.remove(partner)
            result += photo to partner
        }
        return result
    }

    /** True when [a] looks like the original of the two. */
    private fun keepFirst(a: AlbumSummary, b: AlbumSummary): Boolean {
        val aCopy = isRestoredCopy(a); val bCopy = isRestoredCopy(b)
        if (aCopy != bCopy) return bCopy
        if (a.kind != b.kind) return a.kind == AlbumSummary.Kind.LumoraOnly
        return a.folderPath.length <= b.folderPath.length
    }

    /** Folders Lumora writes into when moving things out of Private Space. */
    private fun isRestoredCopy(album: AlbumSummary) = album.folderPath.trim('/').lowercase().startsWith("pictures/lumora/")

    /** The copies in [match] whose bytes really are the same as their partner's. */
    fun verified(context: Context, match: Match, onProgress: (Int, Int) -> Unit = { _, _ -> }): List<GalleryPhoto> =
        match.pairs.filterIndexed { i, (extra, kept) ->
            onProgress(i, match.pairs.size)
            val a = hashOf(context, extra.uri)
            a != null && a == hashOf(context, kept.uri)
        }.map { it.first }

    private fun sizeOf(context: Context, uri: Uri): Long? = runCatching {
        if (uri.scheme == "file") File(uri.path!!).takeIf { it.isFile }?.length()
        else context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }?.takeIf { it >= 0 }
    }.getOrNull()

    private fun hashOf(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
    }.getOrNull()
}
