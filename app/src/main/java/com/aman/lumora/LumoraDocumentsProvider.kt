package com.aman.lumora

import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import java.util.Base64

/**
 * Read-only SAF entry point for Lumora's ordinary gallery.
 *
 * Private Space is intentionally never loaded or represented here. Documents are virtual
 * references to existing media; this provider does not copy, move, or decrypt media.
 */
class LumoraDocumentsProvider : DocumentsProvider() {
    companion object {
        private const val ROOT_ID = "lumora-root"
        private const val ROOT_DOC = "root"
        private const val ALL_DOC = "all-media"
        private const val ALBUMS_DOC = "albums"
        private const val DEVICE_PREFIX = "device:"
        private const val LUMORA_PREFIX = "lumora:"
        private const val MEDIA_PREFIX = "media:"
        private val ROOT_PROJECTION = arrayOf(
            DocumentsContract.Root.COLUMN_ROOT_ID,
            DocumentsContract.Root.COLUMN_FLAGS,
            DocumentsContract.Root.COLUMN_TITLE,
            DocumentsContract.Root.COLUMN_DOCUMENT_ID,
            DocumentsContract.Root.COLUMN_MIME_TYPES,
            DocumentsContract.Root.COLUMN_ICON,
            DocumentsContract.Root.COLUMN_SUMMARY
        )
        private val DOC_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_FLAGS,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_SIZE
        )

        private fun encode(value: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray(Charsets.UTF_8))

        private fun decode(value: String): String =
            String(Base64.getUrlDecoder().decode(value), Charsets.UTF_8)
    }

    private data class AlbumEntry(val id: String, val name: String, val mediaKeys: List<String>)

    override fun onCreate(): Boolean = true

    override fun queryRoots(projection: Array<out String>?): Cursor {
        val columns = projection ?: ROOT_PROJECTION
        return MatrixCursor(columns).apply {
            newRow().apply {
                add(DocumentsContract.Root.COLUMN_ROOT_ID, ROOT_ID)
                add(DocumentsContract.Root.COLUMN_FLAGS, DocumentsContract.Root.FLAG_LOCAL_ONLY)
                add(DocumentsContract.Root.COLUMN_TITLE, "Lumora")
                add(DocumentsContract.Root.COLUMN_DOCUMENT_ID, ROOT_DOC)
                add(DocumentsContract.Root.COLUMN_MIME_TYPES, arrayOf("image/*", "video/*"))
                add(DocumentsContract.Root.COLUMN_ICON, R.mipmap.ic_launcher)
                add(DocumentsContract.Root.COLUMN_SUMMARY, "Photos and videos from your Lumora gallery")
            }
        }
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val columns = projection ?: DOC_PROJECTION
        val library = loadLibrary()
        val media = loadGallery(library)
        val albums = buildAlbums(library, media)
        val row = when {
            documentId == ROOT_DOC -> directory(ROOT_DOC, "Lumora")
            documentId == ALL_DOC -> directory(ALL_DOC, "All photos and videos")
            documentId == ALBUMS_DOC -> directory(ALBUMS_DOC, "Albums")
            documentId.startsWith(DEVICE_PREFIX) || documentId.startsWith(LUMORA_PREFIX) -> {
                val album = albums.firstOrNull { it.id == documentId }
                    ?: throw java.io.FileNotFoundException("Album not found")
                directory(album.id, album.name)
            }
            documentId.startsWith(MEDIA_PREFIX) -> {
                val key = decode(documentId.removePrefix(MEDIA_PREFIX))
                val photo = media.firstOrNull { it.key == key }
                    ?: throw java.io.FileNotFoundException("Media not found")
                mediaRow(documentId, photo.name, photo.mimeType, photo.dateSeconds)
            }
            else -> throw java.io.FileNotFoundException("Unknown document")
        }
        return MatrixCursor(columns).apply { addDocumentRow(this, row, columns) }
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val columns = projection ?: DOC_PROJECTION
        val library = loadLibrary()
        val media = loadGallery(library)
        val albums = buildAlbums(library, media)
        val rows = when {
            parentDocumentId == ROOT_DOC -> listOf(
                directory(ALL_DOC, "All photos and videos"),
                directory(ALBUMS_DOC, "Albums")
            )
            parentDocumentId == ALL_DOC -> media.map { mediaRow(mediaId(it.key), it.name, it.mimeType, it.dateSeconds) }
            parentDocumentId == ALBUMS_DOC -> albums.map { directory(it.id, it.name) }
            parentDocumentId.startsWith(DEVICE_PREFIX) || parentDocumentId.startsWith(LUMORA_PREFIX) -> {
                val album = albums.firstOrNull { it.id == parentDocumentId }
                    ?: throw java.io.FileNotFoundException("Album not found")
                val keys = album.mediaKeys.toSet()
                media.filter { it.key in keys }
                    .map { mediaRow(mediaId(it.key), it.name, it.mimeType, it.dateSeconds) }
            }
            else -> throw java.io.FileNotFoundException("Not a directory")
        }
        return MatrixCursor(columns).apply { rows.forEach { addDocumentRow(this, it, columns) } }
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?
    ): ParcelFileDescriptor {
        if (mode != "r") throw java.io.FileNotFoundException("Lumora documents are read-only")
        if (!documentId.startsWith(MEDIA_PREFIX)) throw java.io.FileNotFoundException("Not a media document")
        val key = decode(documentId.removePrefix(MEDIA_PREFIX))
        val photo = loadGallery(loadLibrary()).firstOrNull { it.key == key }
            ?: throw java.io.FileNotFoundException("Media not found")
        return requireNotNull(context?.contentResolver?.openFileDescriptor(photo.uri, "r", signal)) {
            "Unable to open media"
        }
    }

    private data class DocRow(
        val id: String,
        val name: String,
        val mime: String,
        val flags: Int = 0,
        val modified: Long = 0L,
        val size: Long? = null
    )

    private fun directory(id: String, name: String) =
        DocRow(id, name, DocumentsContract.Document.MIME_TYPE_DIR)

    private fun mediaRow(id: String, name: String, mime: String, dateSeconds: Long): DocRow =
        DocRow(id, name, mime.ifBlank { "application/octet-stream" }, modified = dateSeconds * 1000L)

    private fun addDocumentRow(cursor: MatrixCursor, row: DocRow, columns: Array<out String>) {
        cursor.newRow().apply {
            columns.forEach { column ->
                add(when (column) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> row.id
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> row.name
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> row.mime
                    DocumentsContract.Document.COLUMN_FLAGS -> row.flags
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED -> row.modified
                    DocumentsContract.Document.COLUMN_SIZE -> row.size
                    else -> null
                })
            }
        }
    }

    private fun mediaId(key: String) = MEDIA_PREFIX + encode(key)

    private fun loadLibrary(): Library {
        val appContext = context ?: return Library()
        return try { LibraryStore(appContext).load() } catch (_: Exception) { Library() }
    }

    private fun loadGallery(library: Library): List<GalleryPhoto> {
        val appContext = context ?: return emptyList()
        return try {
            // Lumora-only folders are intentionally excluded: their contract is that they
            // stay out of other gallery apps and external media browsing.
            // Also drop any stale MediaStore rows from a hidden folder, so a hidden album never
            // reaches a media picker through Lumora.
            val hiddenFolders = library.lumoraOnly.map { it.folderPath.trim('/').lowercase() }.toSet()
            loadPhotos(appContext, emptyList(), library.pickedMedia)
                .filterNot { it.folderPath in hiddenFolders }
                .distinctBy { it.key }
        } catch (_: SecurityException) {
            // No media permission: keep the Lumora provider visible, but don't expose inaccessible media.
            emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun buildAlbums(library: Library, media: List<GalleryPhoto>): List<AlbumEntry> {
        val deviceAlbums = media.groupBy { it.albumKey }.map { (key, items) ->
            AlbumEntry(DEVICE_PREFIX + encode(key), items.firstOrNull()?.albumName ?: "Album", items.map { it.key })
        }
        val byKey = media.associateBy { it.key }
        val lumoraAlbums = library.albums
            .map { album ->
                AlbumEntry(LUMORA_PREFIX + encode(album.id), album.name, album.items.filter { it in byKey })
            }
        return (lumoraAlbums + deviceAlbums).sortedBy { it.name.lowercase() }
    }
}
