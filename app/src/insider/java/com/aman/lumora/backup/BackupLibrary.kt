// What on this phone can be backed up. Private Space is never part of it: its files aren't in
// Android's media library or in any folder read here.
package com.aman.lumora.backup

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.aman.lumora.AlbumCovers
import com.aman.lumora.AlbumSummary
import com.aman.lumora.GalleryPhoto
import com.aman.lumora.LibraryStore
import com.aman.lumora.loadPhotos
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.security.MessageDigest

/** One album the owner can choose for a location: [album] is what its card shows, [folder] where a phone album is. */
data class BackupAlbum(val key: String, val album: AlbumSummary, val folder: String = "")

class PhoneLibrary(
    val items: List<GalleryPhoto>,
    /** Lumora album names by item key. */
    private val lumoraAlbums: Map<String, List<Pair<String, String>>>,
    private val modified: Map<String, Long>,
    val albums: List<BackupAlbum>
) {
    fun isHidden(photo: GalleryPhoto) = photo.albumKey.startsWith("folder:")
    private fun pathKey(photo: GalleryPhoto) = "path:" + photo.folderPath

    fun selected(location: BackupLocation): List<GalleryPhoto> = items.filter { photo ->
        if (location.everything) !isHidden(photo)
        else pathKey(photo) in location.chosen || lumoraAlbums[photo.key].orEmpty().any { "lumora:" + it.first in location.chosen }
    }

    fun modifiedMillis(photo: GalleryPhoto): Long = (modified[photo.key] ?: photo.addedSeconds) * 1000

    /** The cached hash if the file hasn't changed since it was read. */
    fun cached(photo: GalleryPhoto, hashes: Map<String, CachedHash>): CachedHash? =
        hashes[photo.key]?.takeIf { it.size == photo.sizeBytes && it.modified == modifiedMillis(photo) }

    /** Like [cached], reading the file when needed. */
    fun hashOf(context: Context, photo: GalleryPhoto, hashes: MutableMap<String, CachedHash>, keepGoing: () -> Unit): CachedHash =
        cached(photo, hashes) ?: hash(context, photo, keepGoing).let { (sha, length) ->
            CachedHash(photo.sizeBytes, modifiedMillis(photo), sha, length).also { hashes[photo.key] = it }
        }

    /** What the PC keeps beside a file so a restore can put it back. [same] are all items with these bytes. */
    fun meta(same: List<GalleryPhoto>): JSONObject {
        val main = same.firstOrNull { !isHidden(it) } ?: same.first()
        return JSONObject()
            .put("name", main.name)
            .put("path", main.relativePath.trim('/'))
            .put("mime", main.mimeType)
            .put("taken", main.takenSeconds * 1000)
            .put("modified", modifiedMillis(main))
            .put("albums", JSONArray(same.flatMap { lumoraAlbums[it.key].orEmpty().map { a -> a.second } }.distinct().sorted()))
            .put("hidden", same.all(::isHidden))
    }

    companion object {
        /** True when Lumora sees every photo and video, not only some the owner picked. */
        fun hasFullAccess(context: Context): Boolean {
            fun granted(p: String) = context.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
            return if (Build.VERSION.SDK_INT >= 33) granted(Manifest.permission.READ_MEDIA_IMAGES) && granted(Manifest.permission.READ_MEDIA_VIDEO)
            else granted(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

        /** Without this Android hands over photos with their location removed. */
        fun hasLocationAccess(context: Context): Boolean = Build.VERSION.SDK_INT < 29 ||
            context.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED

        fun load(context: Context): PhoneLibrary {
            val library = LibraryStore(context).load()
            // Photo Picker items are left out: Lumora only borrows them.
            val items = loadPhotos(context, library.lumoraOnly, emptyList())
            val byItem = mutableMapOf<String, MutableList<Pair<String, String>>>()
            library.albums.forEach { album ->
                album.items.forEach { byItem.getOrPut(it) { mutableListOf() } += album.id to album.name }
            }
            val byKey = items.associateBy { it.key }
            // The cover the gallery shows: the one the owner picked, else the album's first.
            val covers = AlbumCovers.all(context)
            val folders = items.groupBy { it.folderPath }.map { (folder, list) ->
                val albumKey = list.first().albumKey
                val kind = if (list.all { it.albumKey.startsWith("folder:") }) AlbumSummary.Kind.LumoraOnly else AlbumSummary.Kind.Device
                BackupAlbum("path:$folder", AlbumSummary(albumKey, list.first().albumName, list, kind, coverKey = covers[albumKey]),
                    list.first().relativePath)
            }.sortedBy { it.album.name.lowercase() }
            val own = library.albums.map { a ->
                BackupAlbum("lumora:${a.id}", AlbumSummary(a.key, a.name, a.items.mapNotNull { byKey[it] },
                    AlbumSummary.Kind.Lumora, coverKey = covers[a.key]))
            }.sortedBy { it.album.name.lowercase() }
            return PhoneLibrary(items, byItem, modifiedTimes(context), own + folders)
        }

        private fun modifiedTimes(context: Context): Map<String, Long> {
            val out = HashMap<String, Long>()
            fun query(collection: Uri, prefix: String) = runCatching {
                context.contentResolver.query(collection, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_MODIFIED),
                    null, null, null)?.use { c ->
                    while (c.moveToNext()) out[prefix + c.getLong(0)] = c.getLong(1)
                }
            }
            query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "ms:")
            query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "ms:video:")
            return out
        }

        /** The file's own bytes, location data included. */
        fun openOriginal(context: Context, photo: GalleryPhoto): InputStream {
            val resolver = context.contentResolver
            if (Build.VERSION.SDK_INT >= 29 && photo.uri.authority == MediaStore.AUTHORITY) {
                val original = MediaStore.setRequireOriginal(photo.uri)
                try {
                    return resolver.openInputStream(original) ?: error("Couldn't open ${photo.name}")
                } catch (_: UnsupportedOperationException) {
                    // Nothing is held back for this kind of item.
                }
            }
            return resolver.openInputStream(photo.uri) ?: error("Couldn't open ${photo.name}")
        }

        /** Hash and length of the file as it is now. */
        fun hash(context: Context, photo: GalleryPhoto, keepGoing: () -> Unit = {}): Pair<String, Long> {
            val digest = MessageDigest.getInstance("SHA-256")
            var length = 0L
            openOriginal(context, photo).use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    keepGoing()
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                    length += count
                }
            }
            return Wire.hex(digest.digest()) to length
        }
    }
}
