// Sends a location what it doesn't have yet.
package com.aman.lumora.backup

import android.content.Context
import com.aman.lumora.GalleryPhoto
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream

internal fun jsonArray(values: Collection<String>) = JSONArray(values.toList())

internal fun JSONArray?.stringList(): List<String> = if (this == null) emptyList() else (0 until length()).map { getString(it) }

private fun InputStream.skipExactly(bytes: Long) {
    var left = bytes
    val scratch = ByteArray(64 * 1024)
    while (left > 0) {
        val count = read(scratch, 0, minOf(left, scratch.size.toLong()).toInt())
        if (count < 0) throw IOException("The file got shorter while it was being sent")
        left -= count
    }
}

object BackupEngine {
    private const val BATCH = 200

    /** Returns one line saying what happened. [keepGoing] throws when the run was stopped. */
    fun run(context: Context, location: BackupLocation, phone: PhoneLibrary, hashes: MutableMap<String, CachedHash>,
            keepGoing: () -> Unit, progress: (String, Int, Int) -> Unit): String {
        progress("Looking for ${location.name}", 0, 0)
        val target = BackupTargets.open(context, location)
        val can = target.connect()
        can.noBackup?.let { throw LocationDown(it) }

        val record = BackupStore.record(context, location.id)
        // Deletions first, so that "have" below can take back any that turn out to still be here.
        reportDeleted(context, target, location, phone, record)

        val selected = phone.selected(location)
        var failed = 0
        val bySha = LinkedHashMap<String, MutableList<GalleryPhoto>>()
        val length = HashMap<String, Long>()
        var read = 0
        try {
            selected.forEachIndexed { index, photo ->
                keepGoing()
                if (phone.cached(photo, hashes) == null) {
                    progress("Reading new files for ${location.name}", index, selected.size)
                    if (++read % 50 == 0) BackupStore.saveHashes(context, hashes)
                }
                try {
                    val hash = phone.hashOf(context, photo, hashes, keepGoing)
                    bySha.getOrPut(hash.sha) { mutableListOf() } += photo
                    length[hash.sha] = hash.length
                } catch (e: IOException) {
                    failed++
                } catch (e: SecurityException) {
                    failed++
                } catch (e: IllegalStateException) {
                    failed++
                }
            }
        } finally {
            if (read > 0) BackupStore.saveHashes(context, hashes)
        }

        var sent = 0
        var there = 0
        var noRoom = 0
        var done = 0
        val total = bySha.size
        try {
            bySha.keys.toList().chunked(BATCH).forEach { batch ->
                keepGoing()
                val have = target.have(batch)
                val changedMeta = mutableMapOf<String, JSONObject>()
                val changedRecords = mutableMapOf<String, Stored>()
                batch.forEach { sha ->
                    keepGoing()
                    val same = bySha.getValue(sha)
                    val photo = same.first()
                    val meta = phone.meta(same)
                    val metaHash = Wire.hex(Wire.sha256(meta.toString().toByteArray()))
                    val stored = Stored(photo.key, photo.name, photo.sizeBytes, metaHash)
                    progress("Backing up to ${location.name}", done++, total)
                    if (sha in have) {
                        there++
                        if (record[sha]?.metaHash != metaHash) {
                            changedMeta[sha] = meta
                            changedRecords[sha] = stored
                        } else record[sha] = stored
                    } else {
                        record.remove(sha)
                        try {
                            target.send(sha, length.getValue(sha), meta, { offset -> openAt(context, photo, offset) }, keepGoing)
                            record[sha] = stored
                            sent++
                        } catch (e: NoRoom) {
                            noRoom++
                        } catch (e: DamagedUpload) {
                            hashes.remove(photo.key) // read it again next time
                            failed++
                        } catch (e: UnreadableFile) {
                            failed++
                        }
                        if (sent % 20 == 0) BackupStore.saveRecord(context, location.id, record)
                    }
                }
                if (changedMeta.isNotEmpty()) {
                    target.updateMeta(changedMeta)
                    record.putAll(changedRecords)
                }
                BackupStore.saveRecord(context, location.id, record)
            }
        } finally {
            BackupStore.saveRecord(context, location.id, record)
        }

        return buildString {
            append(if (sent == 0 && failed == 0 && noRoom == 0) "Everything is backed up ($there)" else "Backed up $sent new, $there already there")
            if (failed > 0) append(", $failed couldn't be sent")
            if (noRoom > 0) append(", $noRoom left out because Google Drive is nearly full")
        }
    }

    /**
     * Tells the location which backed-up files were deleted on the phone, so a restore leaves them
     * out unless asked. Nothing is removed from the backup. Only when Lumora can see everything: with
     * partial access most files would look deleted.
     */
    fun reportDeleted(context: Context, target: BackupTarget, location: BackupLocation, phone: PhoneLibrary,
                      record: MutableMap<String, Stored>) {
        if (!PhoneLibrary.hasFullAccess(context) || phone.items.isEmpty()) return
        val keys = phone.items.mapTo(HashSet()) { it.key }
        // Android can give a file a new id (a rescan); the same name and size means it is still here.
        val files = phone.items.mapTo(HashSet()) { it.name to it.sizeBytes }
        val gone = record.filterValues { !it.gone && it.itemKey !in keys && (it.name to it.size) !in files }.keys.toList()
        gone.chunked(500).forEach { batch ->
            target.markGone(batch)
            batch.forEach { sha -> record[sha] = record.getValue(sha).copy(gone = true) }
            BackupStore.saveRecord(context, location.id, record)
        }
    }

    private fun openAt(context: Context, photo: GalleryPhoto, offset: Long): InputStream = try {
        PhoneLibrary.openOriginal(context, photo).also { it.skipExactly(offset) }
    } catch (e: Exception) {
        throw UnreadableFile()
    }
}
