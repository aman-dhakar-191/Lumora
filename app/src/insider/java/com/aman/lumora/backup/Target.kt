// What a backup location can do, whatever it is: a program on a PC, or a folder in Google Drive.
package com.aman.lumora.backup

import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** One backed-up file as a location describes it. [meta] is what [PhoneLibrary.meta] wrote. */
class RemoteFile(val sha: String, val size: Long, val gone: Boolean, val meta: JSONObject, val removed: Long = 0L) {
    /** True while it waits in the location's bin, having been removed from the backup by the owner. */
    val binned: Boolean get() = removed > 0
}

/** What a location can do right now. The two messages say why not, for the owner. */
class Abilities(
    /** Null when it can take a backup now. */
    val noBackup: String? = null,
    /** Null when it can give files back now. */
    val noRestore: String? = null,
    /** True when it can be told about files that were deleted on the phone. */
    val takesChanges: Boolean = true,
    /** How long a removed file waits in the bin, or null when this location can't remove files yet. */
    val binDays: Int? = null
)

/** The location itself is unavailable, so there is no point trying the next file. */
open class LocationDown(message: String) : IOException(message)

/** One file didn't arrive as it left. */
class DamagedUpload : IOException()

/** One file couldn't be read on the phone. */
class UnreadableFile : IOException()

/** One file is too big for the space left on the location. */
class NoRoom : IOException()

/** Fills [buffer] with up to [want] bytes; fewer only at the end of the file. */
internal fun InputStream.readUpTo(buffer: ByteArray, want: Int): Int {
    var total = 0
    while (total < want) {
        val count = read(buffer, total, want - total)
        if (count < 0) break
        total += count
    }
    return total
}

interface BackupTarget {
    /** Reaches the location. Throws when it can't be reached at all. */
    fun connect(): Abilities

    /** Which of these files the location already has. Any marked deleted or waiting in the bin are taken back. */
    fun have(shas: List<String>): Set<String>

    /** Sends one file. [open] gives the file's own bytes from the start. */
    fun send(sha: String, length: Long, meta: JSONObject, open: (Long) -> InputStream, keepGoing: () -> Unit)

    fun updateMeta(metas: Map<String, JSONObject>)

    /** These files were deleted on the phone. */
    fun markGone(shas: List<String>)

    /** Moves files to the bin, where they wait before they are deleted for good. Only the owner asks for this. */
    fun remove(shas: List<String>)

    /** Takes files out of the bin. */
    fun bringBack(shas: List<String>)

    /** Anything that has to happen before files can be downloaded, such as approval on the PC. */
    fun prepareRestore(keepGoing: () -> Unit, progress: (String, Int, Int) -> Unit) {}

    /** Every file in the backup, those in the bin included. */
    fun list(keepGoing: () -> Unit): List<RemoteFile>

    /** Writes the file into [out]. The caller checks the bytes against [RemoteFile.sha]. */
    fun download(file: RemoteFile, out: OutputStream, keepGoing: () -> Unit)
}
