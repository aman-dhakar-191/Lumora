package com.aman.lumora

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.File

/** Rules for Recently deleted that need nothing from Android, so they can be unit tested. */
object BinRules {
    /** Android empties its own bin 30 days after an item goes in, so Lumora can't keep items longer. */
    const val ANDROID_KEEP_DAYS = 30
    val KEEP_CHOICES = listOf(1, 7, 15, 30)
    const val DEFAULT_KEEP_DAYS = 30
    private const val DAY = 86_400L
    private const val HIDDEN_PREFIX = ".lumora-deleted-"

    fun clampKeepDays(days: Int) = if (days in KEEP_CHOICES) days else DEFAULT_KEEP_DAYS

    /**
     * A hidden album's deleted file stays in its folder under a dot name, so other apps (which
     * already skip the folder) still never see it and Lumora's album leaves it out.
     */
    fun hiddenBinName(originalName: String, deletedAtMillis: Long) = "$HIDDEN_PREFIX$deletedAtMillis-$originalName"

    fun isHiddenBinName(name: String) = name.startsWith(HIDDEN_PREFIX)

    /** When it was deleted (milliseconds) and its original name, or null for any other file. */
    fun parseHiddenBinName(name: String): Pair<Long, String>? {
        if (!isHiddenBinName(name)) return null
        val rest = name.removePrefix(HIDDEN_PREFIX)
        val dash = rest.indexOf('-')
        if (dash <= 0) return null
        val millis = rest.substring(0, dash).toLongOrNull() ?: return null
        val original = rest.substring(dash + 1)
        return if (original.isBlank()) null else millis to original
    }

    /** Android's own bin renames files to `.trashed-<expiry>-name`; show the name the owner knows. */
    fun cleanTrashedName(name: String) = name.replace(Regex("^\\.trashed-\\d+-"), "")

    /**
     * True when Android's own prompt is the one question for a change, so Lumora adds none. With All
     * files access Lumora changes phone items itself, and Android's prompt can't be relied on to show.
     * A purge is only for items Lumora already couldn't delete itself.
     */
    fun androidAsks(hasPhoneItems: Boolean, androidBin: Boolean, allFilesAccess: Boolean, purge: Boolean) =
        hasPhoneItems && androidBin && (purge || !allFilesAccess)

    /** Android sets a binned item to expire 30 days after it went in, so that is when it was deleted. */
    fun deletedAtFromExpiry(expiresSeconds: Long, nowSeconds: Long) =
        if (expiresSeconds > 0) minOf(expiresSeconds - ANDROID_KEEP_DAYS * DAY, nowSeconds) else nowSeconds

    fun removeAt(deletedAtSeconds: Long, keepDays: Int) = deletedAtSeconds + keepDays * DAY

    fun isExpired(deletedAtSeconds: Long, keepDays: Int, nowSeconds: Long) = nowSeconds >= removeAt(deletedAtSeconds, keepDays)

    /** Whole days left, rounded up; 0 means it is due to go now. */
    fun daysLeft(deletedAtSeconds: Long, keepDays: Int, nowSeconds: Long): Int {
        val left = removeAt(deletedAtSeconds, keepDays) - nowSeconds
        return if (left <= 0) 0 else ((left + DAY - 1) / DAY).toInt()
    }

    fun daysLeftLabel(days: Int) = when (days) { 0 -> "Today"; 1 -> "1 day"; else -> "$days days" }

    /** [name], or `name (2).ext`, `name (3).ext`… when it is taken. */
    fun freeName(name: String, taken: (String) -> Boolean): String {
        if (!taken(name)) return name
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var n = 2
        while (true) {
            val candidate = if (ext.isEmpty()) "$base ($n)" else "$base ($n).$ext"
            if (!taken(candidate)) return candidate
            n++
        }
    }
}

/**
 * Recently deleted. Phone photos and videos go to Android's own bin (Android 11+), which hides
 * them from every app and keeps them as the same item, so a restore puts them back in their
 * folder and in Lumora's albums. Android empties that bin after 30 days; a shorter keep period
 * from Settings is applied by Lumora. Hidden albums' files never enter the media library, so
 * they are renamed to a dot name inside their own hidden folder instead. Private Space never
 * uses this: its files are encrypted and stay in Private Space.
 */
object RecentlyDeleted {
    data class Item(
        val key: String,
        val uri: Uri,
        val name: String,
        val mimeType: String,
        val isVideo: Boolean,
        val deletedAtSeconds: Long,
        val folderPath: String,
        /** For a hidden album's file: its current (dot) name and the folder access it lives under. */
        val binName: String = "",
        val treeUri: String? = null
    ) {
        val hidden: Boolean get() = binName.isNotEmpty()
        fun asPhoto() = GalleryPhoto(key, uri, name, deletedAtSeconds, "bin", "Recently deleted", folderPath, isVideo, mimeType)
    }

    /** Android's own bin needs Android 11. Older phones only bin hidden albums' files. */
    val androidBin: Boolean get() = Build.VERSION.SDK_INT >= 30

    private const val KEEP_DAYS = "trash_keep_days"
    private const val PURGE_ASKED = "trash_purge_asked_at"

    private fun prefs(context: Context) = context.getSharedPreferences("lumora_settings", Context.MODE_PRIVATE)
    fun keepDays(context: Context) = BinRules.clampKeepDays(prefs(context).getInt(KEEP_DAYS, BinRules.DEFAULT_KEEP_DAYS))
    fun setKeepDays(context: Context, days: Int) = prefs(context).edit().putInt(KEEP_DAYS, BinRules.clampKeepDays(days)).apply()

    /** Lumora asks Android to remove expired items at most once a day, so the prompt never nags. */
    fun mayAskToPurge(context: Context): Boolean =
        System.currentTimeMillis() - prefs(context).getLong(PURGE_ASKED, 0L) > 20 * 60 * 60 * 1000L
    fun markAskedToPurge(context: Context) = prefs(context).edit().putLong(PURGE_ASKED, System.currentTimeMillis()).apply()

    fun isMediaStore(uri: Uri) = uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY
    fun isHiddenFile(photo: GalleryPhoto) = photo.key.startsWith("file:") || photo.key.startsWith("doc:")
    fun isPicked(photo: GalleryPhoto) = photo.key.startsWith("picked:")

    fun list(context: Context, hiddenFolders: List<Library.LumoraOnlyFolder>): List<Item> {
        val hiddenPaths = hiddenFolders.map { it.folderPath.trim('/').lowercase() }.toSet()
        return (mediaStoreBin(context, hiddenPaths) + hiddenFolders.flatMap { hiddenBin(context, it) })
            .distinctBy { it.key }.sortedByDescending { it.deletedAtSeconds }
    }

    private fun mediaStoreBin(context: Context, hiddenPaths: Set<String>): List<Item> {
        if (!androidBin) return emptyList()
        val now = System.currentTimeMillis() / 1000
        val result = mutableListOf<Item>()
        for (video in listOf(false, true)) {
            val collection = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.DATE_EXPIRES, MediaStore.MediaColumns.MIME_TYPE, MediaStore.MediaColumns.RELATIVE_PATH)
            val args = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY) }
            try {
                context.contentResolver.query(collection, projection, args, null)?.use { c ->
                    while (c.moveToNext()) {
                        val relative = c.getString(4).orEmpty().trim('/')
                        if (relative.lowercase() in hiddenPaths) continue
                        val id = c.getLong(0)
                        result += Item(
                            key = if (video) "bin:ms:video:$id" else "bin:ms:$id",
                            uri = android.content.ContentUris.withAppendedId(collection, id),
                            name = BinRules.cleanTrashedName(c.getString(1) ?: if (video) "Video" else "Photo"),
                            mimeType = c.getString(3) ?: if (video) "video/*" else "image/*",
                            isVideo = video,
                            deletedAtSeconds = BinRules.deletedAtFromExpiry(c.getLong(2), now),
                            folderPath = relative.lowercase()
                        )
                    }
                }
            } catch (_: Exception) {
                // No access to that kind of media; the bin shows what it can read.
            }
        }
        return result
    }

    private fun mimeOf(name: String): String? =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?.takeIf { it.startsWith("image/") || it.startsWith("video/") }

    private fun hiddenBin(context: Context, folder: Library.LumoraOnlyFolder): List<Item> {
        val treeUri = Uri.parse(folder.treeUri)
        val folderPath = folder.folderPath.trim('/').lowercase()
        if (treeUri.scheme == "file") {
            val files = File(treeUri.path ?: return emptyList()).listFiles() ?: return emptyList()
            return files.filter { it.isFile }.mapNotNull { file ->
                val (millis, original) = BinRules.parseHiddenBinName(file.name) ?: return@mapNotNull null
                val mime = mimeOf(original) ?: return@mapNotNull null
                Item("bin:file:${file.absolutePath}", Uri.fromFile(file), original, mime, mime.startsWith("video/"),
                    millis / 1000, folderPath, binName = file.name)
            }
        }
        val result = mutableListOf<Item>()
        try {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
            context.contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    val (millis, original) = BinRules.parseHiddenBinName(name) ?: continue
                    val mime = mimeOf(original) ?: continue
                    val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, c.getString(0))
                    result += Item("bin:doc:$uri", uri, original, mime, mime.startsWith("video/"), millis / 1000, folderPath,
                        binName = name, treeUri = folder.treeUri)
                }
            }
        } catch (_: Exception) {
            // Access was revoked or the folder is gone.
        }
        return result
    }

    // ---- Hidden albums' files: renamed inside their own folder, no Android prompt needed ----------

    fun moveHiddenToBin(context: Context, photo: GalleryPhoto): Boolean {
        val binName = BinRules.hiddenBinName(photo.name, System.currentTimeMillis())
        return runCatching {
            if (photo.uri.scheme == "file") {
                val file = File(photo.uri.path ?: return false)
                file.isFile && file.renameTo(File(file.parentFile, binName))
            } else DocumentsContract.renameDocument(context.contentResolver, photo.uri, binName) != null
        }.getOrDefault(false)
    }

    fun restoreHidden(context: Context, item: Item): Boolean {
        val original = BinRules.parseHiddenBinName(item.binName)?.second ?: return false
        return runCatching {
            if (item.uri.scheme == "file") {
                val file = File(item.uri.path ?: return false)
                val parent = file.parentFile ?: return false
                val target = BinRules.freeName(original) { File(parent, it).exists() }
                file.renameTo(File(parent, target))
            } else {
                val tree = Uri.parse(item.treeUri ?: return false)
                val taken = mutableSetOf<String>()
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                context.contentResolver.query(children, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                    ?.use { c -> while (c.moveToNext()) c.getString(0)?.let { taken += it.lowercase() } }
                val target = BinRules.freeName(original) { it.lowercase() in taken }
                DocumentsContract.renameDocument(context.contentResolver, item.uri, target) != null
            }
        }.getOrDefault(false)
    }

    fun deleteHidden(context: Context, item: Item): Boolean {
        return runCatching {
            if (item.uri.scheme == "file") File(item.uri.path ?: return false).delete()
            else DocumentsContract.deleteDocument(context.contentResolver, item.uri)
        }.getOrDefault(false)
    }

    // ---- Phone media ------------------------------------------------------------------------------

    /** Android asks once, then moves the items to its bin. */
    fun trashRequest(context: Context, uris: List<Uri>) =
        if (Build.VERSION.SDK_INT >= 30) MediaStore.createTrashRequest(context.contentResolver, uris, true) else null

    fun restoreRequest(context: Context, uris: List<Uri>) =
        if (Build.VERSION.SDK_INT >= 30) MediaStore.createTrashRequest(context.contentResolver, uris, false) else null

    fun deleteRequest(context: Context, uris: List<Uri>) =
        if (Build.VERSION.SDK_INT >= 30) MediaStore.createDeleteRequest(context.contentResolver, uris) else null

    /**
     * Moves items into or out of Android's bin without a prompt. This works only with All files
     * access; returns the items Android didn't let Lumora change.
     */
    fun setTrashedDirect(context: Context, uris: List<Uri>, trashed: Boolean): List<Uri> {
        if (Build.VERSION.SDK_INT < 30 || !LumoraOnlyFolders.hasAllFilesAccess()) return uris
        val args = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE) }
        val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, if (trashed) 1 else 0) }
        return uris.filterNot { uri -> runCatching { context.contentResolver.update(uri, values, args) > 0 }.getOrDefault(false) }
    }

    /**
     * Deletes binned items without a prompt. This works only with All files access; returns the
     * items Android didn't let go, which then need the owner's OK.
     */
    fun deleteDirect(context: Context, uris: List<Uri>): List<Uri> {
        if (Build.VERSION.SDK_INT < 30 || !LumoraOnlyFolders.hasAllFilesAccess()) return uris
        val args = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE) }
        return uris.filterNot { uri -> runCatching { context.contentResolver.delete(uri, args) > 0 }.getOrDefault(false) }
    }

    /** Android 10 and older have no bin: phone items are deleted for good. Returns how many went. */
    fun deleteLegacy(context: Context, uris: List<Uri>): Int =
        uris.count { uri -> runCatching { context.contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false) }

    data class Purge(val removed: Int, val needsApproval: List<Uri>)

    /** Removes items kept longer than [keepDays]. Phone items Android won't let Lumora remove are returned. */
    fun purgeExpired(context: Context, items: List<Item>, keepDays: Int): Purge {
        val now = System.currentTimeMillis() / 1000
        val expired = items.filter { BinRules.isExpired(it.deletedAtSeconds, keepDays, now) }
        if (expired.isEmpty()) return Purge(0, emptyList())
        val hiddenRemoved = expired.filter { it.hidden }.count { deleteHidden(context, it) }
        val media = expired.filter { !it.hidden }.map { it.uri }
        val left = deleteDirect(context, media)
        return Purge(hiddenRemoved + media.size - left.size, left)
    }
}
