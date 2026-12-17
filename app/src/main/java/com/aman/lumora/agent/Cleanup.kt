package com.aman.lumora.agent

import android.content.Context
import android.os.ParcelFileDescriptor
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

/** Finds things worth tidying among what agents may see. Only ever reads; never changes anything. */
object Cleanup {
    private const val CHUNK = 64 * 1024
    private const val MAX_CANDIDATES = 4000

    /**
     * Groups of exact duplicate photos. Candidates share size and dimensions; a group is confirmed by a
     * SHA-256 of the first and last 64 KB. Each group is oldest first (keep the first), and groups with the
     * most space to save come first.
     */
    fun duplicateGroups(context: Context, items: List<AgentItem>, maxGroups: Int): List<List<AgentItem>> {
        if (maxGroups <= 0) return emptyList()
        val buckets = items.asSequence()
            .filter { !it.isVideo && it.sizeBytes > 0 }
            .groupBy { Triple(it.sizeBytes, it.width, it.height) }
            .values
            .filter { it.size > 1 }
            // Bigger files first, so the cap keeps the candidates that save the most space.
            .sortedByDescending { it.first().sizeBytes }

        val groups = ArrayList<List<AgentItem>>()
        var checked = 0
        for (bucket in buckets) {
            if (checked >= MAX_CANDIDATES) break
            checked += bucket.size
            val byHash = HashMap<String, MutableList<AgentItem>>()
            for (item in bucket) {
                val hash = fingerprint(context, item) ?: continue
                byHash.getOrPut(hash) { ArrayList() } += item
            }
            byHash.values.filter { it.size > 1 }.forEach { group -> groups += group.sortedBy { it.dateSeconds } }
        }
        return groups
            .sortedByDescending { group -> group.first().sizeBytes * (group.size - 1) }
            .take(maxGroups)
    }

    /** Videos of at least [minBytes], biggest first. */
    fun largeVideos(items: List<AgentItem>, minBytes: Long, limit: Int): List<AgentItem> =
        items.asSequence()
            .filter { it.isVideo && it.sizeBytes >= minBytes }
            .sortedByDescending { it.sizeBytes }
            .take(limit.coerceAtLeast(0))
            .toList()

    /** Screenshots older than [olderThanDays] days, oldest first. */
    fun oldScreenshots(items: List<AgentItem>, olderThanDays: Int, limit: Int): List<AgentItem> {
        val cutoff = System.currentTimeMillis() / 1000 - olderThanDays.coerceAtLeast(0).toLong() * 86_400L
        return items.asSequence()
            .filter { it.isScreenshot && it.dateSeconds < cutoff }
            .sortedBy { it.dateSeconds }
            .take(limit.coerceAtLeast(0))
            .toList()
    }

    /** SHA-256 of the size, the first 64 KB and the last 64 KB, or null when the file can't be read. */
    private fun fingerprint(context: Context, item: AgentItem): String? {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(ByteBuffer.allocate(8).putLong(item.sizeBytes).array())
        val ok = try {
            val pfd = context.contentResolver.openFileDescriptor(item.uri, "r")
            if (pfd == null) {
                false
            } else {
                // Closing the stream closes the descriptor too.
                ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                    readInto(digest, input, CHUNK)
                    val tailStart = maxOf(CHUNK.toLong(), item.sizeBytes - CHUNK)
                    if (tailStart < item.sizeBytes) {
                        input.channel.position(tailStart)
                        readInto(digest, input, (item.sizeBytes - tailStart).toInt())
                    }
                }
                true
            }
        } catch (_: Exception) {
            false
        }
        if (!ok) return null
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun readInto(digest: MessageDigest, input: InputStream, max: Int) {
        val buffer = ByteArray(8192)
        var left = max
        while (left > 0) {
            val n = input.read(buffer, 0, minOf(buffer.size, left))
            if (n <= 0) break
            digest.update(buffer, 0, n)
            left -= n
        }
    }
}
