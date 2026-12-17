package com.aman.lumora

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent

/**
 * Lumora in Android's "Open with" list for videos and photos from other apps (WhatsApp, file managers,
 * Downloads, browsers). Plays or shows the one item in Lumora's own viewer and player, with its gestures,
 * full screen and rotate lock. The item is only read, through the access the other app grants with the
 * request: nothing is added to Lumora's library or albums, and no storage permission is needed.
 */
class ExternalViewerActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val item = itemFrom(intent)
        if (item == null) {
            Toast.makeText(this, "Lumora can't open this file", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        setContent {
            LumoraTheme {
                PhotoViewer(
                    photos = listOf(item),
                    initialKey = item.key,
                    animate = false,
                    onClose = { finish() }
                )
            }
        }
    }

    private fun itemFrom(intent: Intent?): GalleryPhoto? {
        if (intent?.action != Intent.ACTION_VIEW) return null
        val uri = intent.data ?: return null
        if (uri.scheme != "content" && uri.scheme != "file") return null
        // Lumora's own files (Private Space lives in app storage) are never opened from outside.
        if (uri.authority?.startsWith(packageName) == true) return null
        val type = (intent.type ?: runCatching { contentResolver.getType(uri) }.getOrNull())?.lowercase()
            ?: guessType(uri)
        val isVideo = type?.startsWith("video/") == true
        if (!isVideo && type?.startsWith("image/") != true) return null
        return GalleryPhoto(
            key = uri.toString(),
            uri = uri,
            name = displayName(uri) ?: if (isVideo) "Video" else "Photo",
            dateSeconds = 0L,
            albumKey = "",
            albumName = "",
            folderPath = "",
            isVideo = isVideo,
            mimeType = type ?: if (isVideo) "video/*" else "image/*"
        )
    }

    private fun displayName(uri: Uri): String? {
        if (uri.scheme == "content") runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() }?.let { return it }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
    }

    private fun guessType(uri: Uri): String? {
        val ext = uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase().orEmpty()
        if (ext.isEmpty()) return null
        return android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
    }
}
