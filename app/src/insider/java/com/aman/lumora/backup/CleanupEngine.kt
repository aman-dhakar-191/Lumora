// Clearing clutter out of a backup: what it holds that this phone doesn't, for the owner to look through. Nothing is
// ever removed by itself, and what the owner removes waits in the location's bin first.
package com.aman.lumora.backup

import android.content.Context
import com.aman.lumora.PrivateSpaceStore

/** [items] are in the backup and not on the phone; [bin] has been removed and can still be brought back. */
class CleanupList(val items: List<RemoteFile>, val bin: List<RemoteFile>, val binDays: Int)

object CleanupEngine {
    fun load(context: Context, location: BackupLocation, target: BackupTarget, keepGoing: () -> Unit,
             progress: (String, Int, Int) -> Unit): CleanupList {
        // With partial access most of the gallery would look deleted.
        check(PhoneLibrary.hasFullAccess(context)) { "Allow access to all photos and videos first" }
        check(PhoneLibrary.hasLocationAccess(context)) { "Allow photo locations first" }
        progress("Looking for ${location.name}", 0, 0)
        val can = target.connect()
        can.noRestore?.let { throw LocationDown(it) }
        val days = can.binDays ?: throw LocationDown("Update Lumora Backup on your PC to clean up its backup.")
        target.prepareRestore(keepGoing, progress)
        progress("Reading the backup", 0, 0)
        val remote = target.list(keepGoing)

        val phone = PhoneLibrary.load(context)
        val hashes = BackupStore.hashes(context)
        val sizes = remote.mapTo(HashSet()) { it.size }
        val here = HashSet<String>()
        // A file that can't be read might be any file of its size, so none of those is offered for removal.
        val unreadable = HashSet<Long>()
        val candidates = phone.items.filter { it.sizeBytes in sizes }
        try {
            candidates.forEachIndexed { index, photo ->
                keepGoing()
                if (phone.cached(photo, hashes) == null) progress("Comparing with this phone", index, candidates.size)
                val hash = runCatching { phone.hashOf(context, photo, hashes, keepGoing) }.getOrNull()
                keepGoing()
                if (hash == null) unreadable += photo.sizeBytes else here += hash.sha
            }
        } finally {
            BackupStore.saveHashes(context, hashes)
        }

        // Private Space never shows anything outside itself, so its files aren't listed here either. Its copies
        // can differ from the backed-up bytes (location data), so name and size are what count.
        val private = privateFiles(context)
        // Albums from Lumora 1.x don't record sizes: for those the name alone is enough.
        val listed = remote.filter { (name(it) to it.size) !in private && (name(it) to 0L) !in private }
        return CleanupList(
            items = listed.filter { !it.binned && it.sha !in here && it.size !in unreadable },
            bin = listed.filter { it.binned },
            binDays = days
        )
    }

    fun name(file: RemoteFile): String = file.meta.optString("name")

    private fun privateFiles(context: Context): Set<Pair<String, Long>> {
        val store = PrivateSpaceStore(context)
        return store.albums().flatMap { store.items(it.id) }.mapTo(HashSet()) { it.name to it.size }
    }

    /** Moves files to the bin, and forgets that this phone had them backed up. */
    fun remove(context: Context, location: BackupLocation, target: BackupTarget, shas: List<String>) {
        target.remove(shas)
        val record = BackupStore.record(context, location.id)
        shas.forEach { record.remove(it) }
        BackupStore.saveRecord(context, location.id, record)
    }

    fun bringBack(target: BackupTarget, shas: List<String>) = target.bringBack(shas)
}
