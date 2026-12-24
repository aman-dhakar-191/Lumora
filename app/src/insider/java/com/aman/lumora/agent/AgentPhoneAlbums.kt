package com.aman.lumora.agent

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.MediaStore
import com.aman.lumora.GalleryPhoto
import com.aman.lumora.LumoraOnlyFolders
import com.aman.lumora.PhoneAlbums

/**
 * Phone albums (real folders such as `Pictures/Reel edit`) for agents, so Android's own photo picker and other apps
 * list them. Uses the same copy and move code as Lumora's Add to album screen. Never touches Private Space, hidden
 * albums or dot folders.
 */
object AgentPhoneAlbums {
    /** Parents a new phone album may go in: Android's media library takes photos and videos in both. */
    private val roots = listOf("Pictures", "DCIM")

    /**
     * The folder for a new phone album called [name] inside [parent] ("Pictures" by default, "DCIM", or a folder in
     * one of them such as "Pictures/Edits"). Throws with a message the agent can act on.
     */
    fun newTarget(parent: String, name: String, hidden: Set<String>): PhoneAlbums.Target {
        val base = PhoneAlbums.newAlbumTarget(name) ?: throw IllegalArgumentException("name has no usable characters for a folder")
        val parts = parent.trim().trim('/').ifEmpty { "Pictures" }.split('/').map { it.trim() }.filter { it.isNotEmpty() }
        val root = roots.firstOrNull { it.equals(parts.firstOrNull(), ignoreCase = true) }
            ?: throw IllegalArgumentException("parent must be Pictures, DCIM or a folder inside one of them (like Pictures/Edits)")
        val rest = parts.drop(1).map { seg ->
            require(seg != "." && seg != ".." && !seg.startsWith(".")) { "parent can't use . or .. or hidden (dot) folders" }
            seg.replace(Regex("[\\\\:*?\"<>|]"), " ").trim().also { require(it.isNotEmpty()) { "parent has an empty folder name" } }
        }
        val relative = (listOf(root) + rest + base.name).joinToString("/")
        val lower = relative.lowercase()
        require(hidden.none { lower == it || lower.startsWith("$it/") || it.startsWith("$lower/") }) {
            "That folder is one of Lumora's hidden albums, so agents can't use it. Pick another name or parent."
        }
        return PhoneAlbums.Target(base.name, relative)
    }

    /** A phone album agents can see, by its list_albums id (device:...), or null. */
    fun existingTarget(albumId: String, items: List<AgentItem>): PhoneAlbums.Target? {
        val first = items.firstOrNull { it.albumKey == albumId } ?: return null
        if (first.relativePath.isBlank()) return null
        return PhoneAlbums.Target(first.albumName, first.relativePath)
    }

    /** The phone album id (device:...) of [relativePath] now, once it holds something agents can see. */
    fun idOf(context: Context, relativePath: String): String? =
        AgentMedia.all(context).firstOrNull { it.relativePath.equals(relativePath.trim('/'), ignoreCase = true) }?.albumKey

    private fun gallery(item: AgentItem) = GalleryPhoto(
        key = item.id,
        uri = item.uri,
        name = item.name,
        dateSeconds = item.dateSeconds,
        albumKey = item.albumKey,
        albumName = item.albumName,
        folderPath = item.relativePath,
        isVideo = item.isVideo,
        mimeType = item.mimeType,
        durationMs = item.durationMs,
        relativePath = item.relativePath,
    )

    sealed interface Outcome {
        data class Done(val result: PhoneAlbums.Result, val summary: String) : Outcome
        data class AskedOnPhone(val count: Int, val note: String) : Outcome
        data class Failed(val message: String) : Outcome
    }

    /**
     * Copies (default) or moves [items] into [target]. A move of photos other apps own needs the user's OK in
     * Android's dialog, so Lumora asks from a notification and moves them once the user confirms.
     */
    fun put(context: Context, items: List<AgentItem>, target: PhoneAlbums.Target, move: Boolean): Outcome {
        if (items.isEmpty()) return Outcome.Failed("No photos or videos to add")
        if (PhoneAlbums.needsLegacyWritePermission(context)) {
            return Outcome.Failed("Lumora needs storage write access on this Android version. Open Lumora and add to a phone album once by hand to allow it.")
        }
        val photos = items.map(::gallery)
        if (move && Build.VERSION.SDK_INT >= 30 && !LumoraOnlyFolders.hasAllFilesAccess()) {
            val uris = PhoneAlbums.movableUris(photos, target)
            if (uris.isNotEmpty()) {
                AgentActions.notificationsBlocked(context)?.let {
                    return Outcome.Failed("Moving needs the user's OK on the phone, but $it Nothing was moved. Copy works without asking.")
                }
                val pending = try {
                    MediaStore.createWriteRequest(context.contentResolver, uris)
                } catch (e: Exception) {
                    return Outcome.Failed("Android refused the move request (${e.message ?: "unknown error"}). Nothing was moved.")
                }
                val app = context.applicationContext
                val requestId = AgentRequests.add(pending) {
                    val r = PhoneAlbums.transfer(app, photos, target, move = true)
                    LibraryChanges.changed()
                    PhoneAlbums.summary(r, target, move = true)
                }
                val open = Intent(context, AgentRequestActivity::class.java)
                    .putExtra(AgentRequestActivity.EXTRA_REQUEST_ID, requestId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                AgentActions.postRequest(context, "Move ${count(uris.size)} to ${target.name}?",
                    "Tap to confirm. Android will ask you once more.", open)
                return Outcome.AskedOnPhone(uris.size,
                    "Lumora put a notification on the phone: the user taps it and confirms in Android's dialog to move " +
                        "${count(uris.size)} into ${target.relativePath}. Nothing moves until they do; then list_albums shows it.")
            }
        }
        val r = PhoneAlbums.transfer(context, photos, target, move)
        LibraryChanges.changed()
        if (r.done == 0 && r.skipped == 0) {
            return Outcome.Failed(
                if (r.needsAllFiles > 0) "Android needs All files access for Lumora to write into ${target.relativePath}. The user can allow it in Lumora's settings, or pick a folder in Pictures or DCIM."
                else "Lumora couldn't ${if (move) "move" else "copy"} those into ${target.relativePath}.",
            )
        }
        return Outcome.Done(r, PhoneAlbums.summary(r, target, move))
    }

    private fun count(n: Int) = if (n == 1) "1 item" else "$n items"
}
