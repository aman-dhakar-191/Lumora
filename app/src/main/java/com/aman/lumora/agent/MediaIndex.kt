package com.aman.lumora.agent

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.SystemClock
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Lumora's on-phone cache of facts about photos for agent tools: where a photo was taken (EXIF GPS) and the words in it
 * (ML Kit OCR, on the phone). Only ever fed items from [AgentMedia.all], so it never holds anything from Private Space,
 * Hidden Space or hidden albums. Kept in one file in Lumora's own storage; [clear] deletes it.
 *
 * An entry is keyed by [AgentItem.id] and carries a fingerprint (size + date), so a changed item is read again.
 */
object MediaIndex {
    data class Progress(val done: Int, val total: Int, val permissionMissing: Boolean = false)

    private const val FILE = "agent_index.json"
    private const val MAX_TEXT = 2000
    private const val OCR_MAX_SIDE = 1600
    private const val SAVE_EVERY = 25

    private class Entry(val fp: String) {
        /** Location answered (found or none). */
        var locDone = false
        var lat = 0.0
        var lng = 0.0
        var hasLoc = false
        /** Text read; "" means no words. null means not read yet. */
        var text: String? = null
        /** Search forms of [text], kept in memory only. */
        var norm: String? = null
        var compact: String? = null
    }

    private sealed class LocRead {
        class Found(val lat: Double, val lng: Double) : LocRead()
        object None : LocRead()
        /** Couldn't read now (permission); don't cache an answer. */
        object Failed : LocRead()
    }

    private val lock = Any()
    private var map: HashMap<String, Entry>? = null
    private var dirty = 0
    private var locGen = 0
    private var textGen = 0

    private fun fp(item: AgentItem) = "${item.sizeBytes}:${item.dateSeconds}"

    private fun file(context: Context) = File(context.applicationContext.filesDir, FILE)

    // ---- Public API ----

    /** Reads GPS for photos in [items] (in the given order) until [budgetMs] runs out. */
    suspend fun ensureLocations(context: Context, items: List<AgentItem>, budgetMs: Long): Progress {
        val app = context.applicationContext
        val photos = items.filter { !it.isVideo }
        if (Build.VERSION.SDK_INT >= 29 &&
            app.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            return Progress(countDone(app, photos) { it.locDone }, photos.size, permissionMissing = true)
        }
        val deadline = SystemClock.elapsedRealtime() + budgetMs
        val gen = synchronized(lock) { loaded(app); locGen }
        try {
            for (item in photos) {
                coroutineContext.ensureActive()
                if (synchronized(lock) { cached(app, item)?.locDone == true }) continue
                if (SystemClock.elapsedRealtime() >= deadline) break
                val read = withContext(Dispatchers.IO) { readLocation(app, item) }
                if (read is LocRead.Failed) continue
                val stored = synchronized(lock) {
                    if (locGen != gen) return@synchronized false
                    val e = entryFor(app, item)
                    e.locDone = true
                    if (read is LocRead.Found) {
                        e.hasLoc = true; e.lat = read.lat; e.lng = read.lng
                    } else {
                        e.hasLoc = false
                    }
                    markDirty(app)
                    true
                }
                if (!stored) break
            }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { synchronized(lock) { flush(app) } }
        }
        return Progress(countDone(app, photos) { it.locDone }, photos.size)
    }

    /** Reads the words in photos in [items] (in the given order) with on-phone OCR until [budgetMs] runs out. */
    suspend fun ensureText(context: Context, items: List<AgentItem>, budgetMs: Long): Progress {
        val app = context.applicationContext
        val photos = items.filter { !it.isVideo }
        val deadline = SystemClock.elapsedRealtime() + budgetMs
        val gen = synchronized(lock) { loaded(app); textGen }
        var recognizer: TextRecognizer? = null
        try {
            for (item in photos) {
                coroutineContext.ensureActive()
                if (synchronized(lock) { cached(app, item)?.text != null }) continue
                if (SystemClock.elapsedRealtime() >= deadline) break
                val r = recognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also { recognizer = it }
                val text = readText(app, item, r) ?: continue
                val stored = synchronized(lock) {
                    if (textGen != gen) return@synchronized false
                    val e = entryFor(app, item)
                    e.text = text
                    e.norm = null
                    e.compact = null
                    markDirty(app)
                    true
                }
                if (!stored) break
            }
        } finally {
            try { recognizer?.close() } catch (_: Exception) { }
            withContext(NonCancellable + Dispatchers.IO) { synchronized(lock) { flush(app) } }
        }
        return Progress(countDone(app, photos) { it.text != null }, photos.size)
    }

    /** Cached location of [item], or null when none is known (not read yet, or the photo has none). */
    fun location(context: Context, item: AgentItem): Pair<Double, Double>? = synchronized(lock) {
        val e = cached(context.applicationContext, item) ?: return null
        if (e.locDone && e.hasLoc) e.lat to e.lng else null
    }

    /** Cached text of [item]: "" when it has no words, null when not read yet. */
    fun text(context: Context, item: AgentItem): String? = synchronized(lock) {
        cached(context.applicationContext, item)?.text
    }

    /**
     * Items whose cached text holds every word of [query] (case-insensitive; spaces and punctuation are ignored, so
     * "wifi" finds "Wi-Fi"), each with a short snippet around the first match. Keeps the order of [items].
     */
    fun searchText(context: Context, items: List<AgentItem>, query: String): List<Pair<AgentItem, String>> {
        val words = normalize(query).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        val app = context.applicationContext
        val out = ArrayList<Pair<AgentItem, String>>()
        synchronized(lock) {
            loaded(app)
            for (item in items) {
                val e = cached(app, item) ?: continue
                val text = e.text ?: continue
                if (text.isEmpty()) continue
                val norm = e.norm ?: normalize(text).also { e.norm = it }
                val compact = e.compact ?: norm.replace(" ", "").also { e.compact = it }
                if (words.all { w -> norm.contains(w) || compact.contains(w) }) {
                    out += item to snippet(text, words)
                }
            }
        }
        return out
    }

    /** Deletes the whole cache. */
    fun clear(context: Context) {
        synchronized(lock) {
            locGen++
            textGen++
            map = HashMap()
            dirty = 0
            file(context).delete()
        }
    }

    /** Forgets only locations (for the "places" switch going off). */
    fun clearLocations(context: Context) {
        synchronized(lock) {
            locGen++
            val m = loaded(context.applicationContext)
            m.values.forEach { it.locDone = false; it.hasLoc = false; it.lat = 0.0; it.lng = 0.0 }
            dirty++
            flush(context.applicationContext)
        }
    }

    /** Forgets only text (for the "read text" switch going off). */
    fun clearText(context: Context) {
        synchronized(lock) {
            textGen++
            val m = loaded(context.applicationContext)
            m.values.forEach { it.text = null; it.norm = null; it.compact = null }
            dirty++
            flush(context.applicationContext)
        }
    }

    /** (items with a location answer, items with a text answer), for the settings screen. */
    fun indexedCounts(context: Context): Pair<Int, Int> = synchronized(lock) {
        val m = loaded(context.applicationContext)
        m.values.count { it.locDone } to m.values.count { it.text != null }
    }

    // ---- Cache (call with lock held) ----

    private fun loaded(context: Context): HashMap<String, Entry> {
        map?.let { return it }
        val m = HashMap<String, Entry>()
        try {
            val f = file(context)
            if (f.exists()) {
                val items = JSONObject(f.readText()).optJSONObject("items")
                if (items != null) {
                    val keys = items.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val o = items.optJSONObject(k) ?: continue
                        val e = Entry(o.optString("f"))
                        val l = o.opt("l")
                        if (l is JSONArray && l.length() >= 2) {
                            e.locDone = true; e.hasLoc = true
                            e.lat = l.optDouble(0); e.lng = l.optDouble(1)
                        } else if (l == "none") {
                            e.locDone = true
                        }
                        if (o.has("t")) e.text = o.optString("t")
                        m[k] = e
                    }
                }
            }
        } catch (_: Exception) {
            // A broken cache is just rebuilt.
        }
        map = m
        return m
    }

    private fun cached(context: Context, item: AgentItem): Entry? =
        loaded(context)[item.id]?.takeIf { it.fp == fp(item) }

    /** The entry for [item], replaced by a fresh one when the item changed. */
    private fun entryFor(context: Context, item: AgentItem): Entry {
        val m = loaded(context)
        val f = fp(item)
        val old = m[item.id]
        if (old != null && old.fp == f) return old
        return Entry(f).also { m[item.id] = it }
    }

    private fun countDone(context: Context, photos: List<AgentItem>, test: (Entry) -> Boolean): Int = synchronized(lock) {
        photos.count { item -> cached(context, item)?.let(test) == true }
    }

    private fun markDirty(context: Context) {
        dirty++
        if (dirty >= SAVE_EVERY) flush(context)
    }

    private fun flush(context: Context) {
        if (dirty == 0) return
        val m = map ?: return
        val items = JSONObject()
        for ((k, e) in m) {
            if (!e.locDone && e.text == null) continue
            val o = JSONObject().put("f", e.fp)
            if (e.locDone) o.put("l", if (e.hasLoc) JSONArray().put(e.lat).put(e.lng) else "none")
            e.text?.let { o.put("t", it) }
            items.put(k, o)
        }
        try {
            val f = file(context)
            val tmp = File(f.parentFile, "$FILE.tmp")
            tmp.writeText(JSONObject().put("v", 1).put("items", items).toString())
            if (!tmp.renameTo(f)) {
                f.delete()
                tmp.renameTo(f)
            }
            dirty = 0
        } catch (_: Exception) {
            // Try again on the next save.
        }
    }

    // ---- Reading ----

    private fun readLocation(context: Context, item: AgentItem): LocRead {
        return try {
            val uri = if (Build.VERSION.SDK_INT >= 29) MediaStore.setRequireOriginal(item.uri) else item.uri
            val ll = context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                ExifInterface(pfd.fileDescriptor).latLong
            }
            if (ll != null && ll.size >= 2 &&
                !ll[0].isNaN() && !ll[1].isNaN() &&
                !(ll[0] == 0.0 && ll[1] == 0.0) &&
                ll[0] in -90.0..90.0 && ll[1] in -180.0..180.0
            ) LocRead.Found(ll[0], ll[1]) else LocRead.None
        } catch (_: SecurityException) {
            LocRead.Failed
        } catch (_: UnsupportedOperationException) {
            // setRequireOriginal without ACCESS_MEDIA_LOCATION.
            LocRead.Failed
        } catch (_: Exception) {
            // Unreadable or not an EXIF format: no location.
            LocRead.None
        }
    }

    /** The photo's words, "" when it has none or can't be decoded, null when it couldn't be read now. */
    private suspend fun readText(context: Context, item: AgentItem, recognizer: TextRecognizer): String? {
        val decodedOrNull: Pair<Bitmap, Int>? = try {
            withContext(Dispatchers.IO) { decodeForOcr(context, item) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: SecurityException) {
            return null
        } catch (_: Throwable) {
            return ""
        }
        val decoded = decodedOrNull ?: return ""
        val (bitmap, rotation) = decoded
        return try {
            val result = recognizer.process(InputImage.fromBitmap(bitmap, rotation)).awaitTask()
            result.text.trim().take(MAX_TEXT)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } finally {
            bitmap.recycle()
        }
    }

    private fun decodeForOcr(context: Context, item: AgentItem): Pair<Bitmap, Int>? {
        val cr = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val stream = cr.openInputStream(item.uri) ?: return null
        stream.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= OCR_MAX_SIDE) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = cr.openInputStream(item.uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val longest = maxOf(decoded.width, decoded.height)
        val bitmap = if (longest > OCR_MAX_SIDE) {
            val f = OCR_MAX_SIDE.toFloat() / longest
            val scaled = Bitmap.createScaledBitmap(
                decoded,
                (decoded.width * f).toInt().coerceAtLeast(1),
                (decoded.height * f).toInt().coerceAtLeast(1),
                true,
            )
            if (scaled !== decoded) decoded.recycle()
            scaled
        } else decoded
        val rotation = try {
            cr.openFileDescriptor(item.uri, "r")?.use { pfd -> ExifInterface(pfd.fileDescriptor).rotationDegrees } ?: 0
        } catch (_: Exception) {
            0
        }
        return bitmap to (if (rotation in setOf(0, 90, 180, 270)) rotation else 0)
    }

    private suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { value -> if (cont.isActive) cont.resume(value) }
        addOnFailureListener { e -> if (cont.isActive) cont.resumeWithException(e) }
        addOnCanceledListener { cont.cancel() }
    }

    // ---- Search helpers ----

    private val nonWord = Regex("[^\\p{L}\\p{N}]+")
    private val spaces = Regex("\\s+")

    private fun normalize(s: String): String = s.lowercase().replace(nonWord, " ").trim()

    private fun snippet(text: String, words: List<String>): String {
        val idx = words.map { text.indexOf(it, ignoreCase = true) }.filter { it >= 0 }.minOrNull() ?: 0
        val start = (idx - 40).coerceAtLeast(0)
        val end = (start + 120).coerceAtMost(text.length)
        val body = text.substring(start, end).replace(spaces, " ").trim()
        return (if (start > 0) "…" else "") + body + (if (end < text.length) "…" else "")
    }
}
