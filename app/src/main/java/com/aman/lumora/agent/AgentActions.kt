package com.aman.lumora.agent

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.WallpaperManager
import android.content.ClipData
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import com.aman.lumora.LumoraOnlyFolders
import com.aman.lumora.R
import java.util.concurrent.atomic.AtomicInteger

/**
 * Changes agents may ask for. They only ever act on [AgentItem]s (never Private Space, Hidden Space or hidden
 * albums). Nothing here deletes for good or sends anything for the user: Trash is Android's own 30-day Trash,
 * and shares only open the other app ready for the user to tap Send.
 */
object AgentActions {
    sealed interface Outcome {
        data class Done(val count: Int, val note: String) : Outcome
        data class AskedOnPhone(val note: String) : Outcome
        data class Failed(val message: String) : Outcome
    }

    private const val CHANNEL_ID = "agent_actions"
    private const val NOTIFICATION_TIMEOUT_MS = AgentRequests.TTL_MS
    private val WHATSAPP_PACKAGES = listOf("com.whatsapp", "com.whatsapp.w4b")
    private val nextNotificationId = AtomicInteger(41_000)

    // ---------------------------------------------------------------- Trash, restore, favourites

    /** Moves [items] to Android's Trash (kept 30 days). Never deletes for good. */
    fun trash(context: Context, items: List<AgentItem>): Outcome {
        if (Build.VERSION.SDK_INT < 30) return Outcome.Failed("Android 10 and older have no Trash; nothing was deleted")
        if (items.isEmpty()) return Outcome.Failed("No photos or videos to move to Trash")
        return change(
            context, items.map { it.uri }, MediaStore.MediaColumns.IS_TRASHED, 1,
            makeRequest = { uris -> MediaStore.createTrashRequest(context.contentResolver, uris, true) },
            title = { n -> "Move ${plural(n, "item")} to Trash?" },
            doneVerb = "Moved", doneWhat = "to Trash (Android keeps them there for 30 days)",
        )
    }

    /** Takes [uris] out of Android's Trash. Only items that [trashed] lists (so never hidden albums) are touched. */
    fun restore(context: Context, uris: List<Uri>): Outcome {
        if (Build.VERSION.SDK_INT < 30) return Outcome.Failed("Android 10 and older have no Trash")
        val allowed = trashed(context, Int.MAX_VALUE).map { it.first.toString() }.toSet()
        val ok = uris.filter { it.toString() in allowed }
        val skipped = uris.size - ok.size
        if (ok.isEmpty()) return Outcome.Failed("None of those items are in Trash")
        val outcome = change(
            context, ok, MediaStore.MediaColumns.IS_TRASHED, 0,
            makeRequest = { list -> MediaStore.createTrashRequest(context.contentResolver, list, false) },
            title = { n -> "Restore ${plural(n, "item")} from Trash?" },
            doneVerb = "Restored", doneWhat = "from Trash",
        )
        return if (skipped > 0) withExtraNote(outcome, "${plural(skipped, "item")} weren't in Trash and were skipped.") else outcome
    }

    /** Photos and videos in Android's Trash, most recently trashed first, as uri and name. Hidden albums are left out. */
    fun trashed(context: Context, limit: Int): List<Pair<Uri, String>> {
        if (Build.VERSION.SDK_INT < 30 || limit <= 0) return emptyList()
        val hidden = AgentMedia.hiddenFolders(AgentMedia.library(context))
        val found = ArrayList<Triple<Uri, String, Long>>()
        queryTrashed(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, hidden, found)
        try {
            queryTrashed(context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, hidden, found)
        } catch (_: SecurityException) {
            // No video access: photos only.
        }
        return found.sortedByDescending { it.third }.take(limit).map { it.first to it.second }
    }

    @RequiresApi(30)
    private fun queryTrashed(context: Context, collection: Uri, hidden: Set<String>, into: MutableList<Triple<Uri, String, Long>>) {
        val cols = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.DATE_EXPIRES,
            MediaStore.MediaColumns.DATE_MODIFIED,
        )
        val args = Bundle().apply {
            putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY)
        }
        context.contentResolver.query(collection, cols, args, null)?.use { c ->
            val iId = c.getColumnIndex(MediaStore.MediaColumns._ID)
            val iName = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val iPath = c.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
            val iExpires = c.getColumnIndex(MediaStore.MediaColumns.DATE_EXPIRES)
            val iModified = c.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
            while (c.moveToNext()) {
                val relative = (if (iPath >= 0) c.getString(iPath) else null).orEmpty().trim('/')
                val folder = relative.lowercase()
                if (folder in hidden || hidden.any { folder.startsWith("$it/") }) continue
                if (relative.split('/').any { it.startsWith(".") }) continue
                val id = c.getLong(iId)
                val rawName = (if (iName >= 0) c.getString(iName) else null) ?: "Item"
                // Trashed files are renamed ".trashed-<time>-<name>" on disk; show the original name.
                val name = rawName.replace(Regex("^\\.trashed-\\d+-"), "")
                val expires = if (iExpires >= 0) c.getLong(iExpires) else 0L
                val sortKey = if (expires > 0) expires else if (iModified >= 0) c.getLong(iModified) else 0L
                into += Triple(ContentUris.withAppendedId(collection, id), name, sortKey)
            }
        }
    }

    /** Adds [items] to Android's Favourites, or takes them out when [on] is false. */
    fun favourite(context: Context, items: List<AgentItem>, on: Boolean): Outcome {
        if (Build.VERSION.SDK_INT < 30) return Outcome.Failed("Favourites need Android 11 or newer")
        if (items.isEmpty()) return Outcome.Failed("No photos or videos to change")
        return change(
            context, items.map { it.uri }, MediaStore.MediaColumns.IS_FAVORITE, if (on) 1 else 0,
            makeRequest = { uris -> MediaStore.createFavoriteRequest(context.contentResolver, uris, on) },
            title = { n -> if (on) "Add ${plural(n, "item")} to Favourites?" else "Remove ${plural(n, "item")} from Favourites?" },
            doneVerb = if (on) "Added" else "Removed", doneWhat = if (on) "to Favourites" else "from Favourites",
        )
    }

    /**
     * Sets [column] to [value] directly where Lumora has All files access; whatever is left goes to an Android
     * request that the user confirms from a notification.
     */
    @RequiresApi(30)
    private fun change(
        context: Context,
        uris: List<Uri>,
        column: String,
        value: Int,
        makeRequest: (List<Uri>) -> PendingIntent,
        title: (Int) -> String,
        doneVerb: String,
        doneWhat: String,
    ): Outcome {
        val left = if (LumoraOnlyFolders.hasAllFilesAccess()) {
            val extras = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE) }
            uris.filter { uri ->
                val changed = try {
                    context.contentResolver.update(uri, ContentValues().apply { put(column, value) }, extras) > 0
                } catch (_: Exception) {
                    false
                }
                !changed
            }
        } else {
            uris
        }
        val done = uris.size - left.size
        val doneNote = "$doneVerb ${plural(done, "item")} $doneWhat."
        if (left.isEmpty()) return Outcome.Done(done, doneNote)

        val blocked = notificationsBlocked(context)
        if (blocked != null) {
            return if (done > 0) {
                Outcome.Done(done, "$doneNote ${plural(left.size, "item")} need the user's OK on the phone, but $blocked")
            } else {
                Outcome.Failed("Android needs the user's OK on the phone for this, but $blocked Nothing was changed.")
            }
        }
        val pending = try {
            makeRequest(left)
        } catch (e: Exception) {
            val why = e.message ?: "an unknown error"
            return if (done > 0) Outcome.Done(done, "$doneNote Android refused the rest ($why).")
            else Outcome.Failed("Android refused the request ($why). Nothing was changed.")
        }
        val requestId = AgentRequests.add(pending)
        val open = Intent(context, AgentRequestActivity::class.java)
            .putExtra(AgentRequestActivity.EXTRA_REQUEST_ID, requestId)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        post(context, title(left.size), "Tap to confirm. Android will ask you once more.", open)
        val asked = "Lumora put a notification on the phone: the user taps it and confirms in Android's dialog " +
            "to change ${plural(left.size, "item")}. Nothing changes until they do."
        return Outcome.AskedOnPhone(if (done > 0) "$doneNote $asked" else asked)
    }

    // ---------------------------------------------------------------- Wallpaper

    /** Sets [item] (a photo) as the home screen, lock screen or both wallpaper. */
    fun setWallpaper(context: Context, item: AgentItem, which: String): Outcome {
        if (!AgentPrefs(context).wallpaper) return Outcome.Failed("Changing the wallpaper is off in Lumora's Settings > AI agents")
        if (item.isVideo) return Outcome.Failed("Only a photo can be the wallpaper")
        val flags = when (which.trim().lowercase()) {
            "home" -> WallpaperManager.FLAG_SYSTEM
            "lock" -> WallpaperManager.FLAG_LOCK
            "both" -> WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK
            else -> return Outcome.Failed("Pick home, lock or both")
        }
        val manager = WallpaperManager.getInstance(context)
        if (!manager.isWallpaperSupported || !manager.isSetWallpaperAllowed) {
            return Outcome.Failed("This phone doesn't let apps change the wallpaper")
        }
        return try {
            val id = context.contentResolver.openInputStream(item.uri)?.use { input ->
                manager.setStream(input, null, true, flags)
            } ?: return Outcome.Failed("Lumora couldn't open that photo")
            if (id == 0) Outcome.Failed("Android didn't set the wallpaper")
            else Outcome.Done(1, "Set \"${item.name}\" as the ${screenName(which)} wallpaper.")
        } catch (e: SecurityException) {
            Outcome.Failed("Lumora isn't allowed to change the wallpaper")
        } catch (e: Exception) {
            Outcome.Failed("Android couldn't set the wallpaper (${e.message ?: e.javaClass.simpleName})")
        }
    }

    private fun screenName(which: String) = when (which.trim().lowercase()) {
        "home" -> "home screen"
        "lock" -> "lock screen"
        else -> "home and lock screen"
    }

    // ---------------------------------------------------------------- Sharing (never sends)

    /**
     * Puts a notification on the phone; tapping it opens WhatsApp with [items] (and [text]) ready, in the chat
     * with [number] when given. Nothing is sent until the user taps Send in WhatsApp.
     */
    fun shareToWhatsApp(context: Context, items: List<AgentItem>, number: String?, text: String?): Outcome {
        if (items.isEmpty() && text.isNullOrBlank()) return Outcome.Failed("Nothing to share")
        val pkg = WHATSAPP_PACKAGES.firstOrNull { isInstalled(context, it) }
            ?: return Outcome.Failed("WhatsApp isn't installed on the phone")
        notificationsBlocked(context)?.let { return Outcome.Failed("Lumora can't ask on the phone: $it Nothing was shared.") }

        val intent = sendIntent(items, text).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val jid = whatsAppJid(number)
        if (jid != null) intent.putExtra("jid", jid)

        val what = if (items.isEmpty()) "a message" else plural(items.size, if (items.all { !it.isVideo }) "photo" else "item")
        val to = if (jid != null) " to +${jid.substringBefore('@')}" else ""
        post(context, "Send $what on WhatsApp$to?",
            "Tap to open WhatsApp with it ready. Nothing is sent until you tap Send there.", intent)
        return Outcome.AskedOnPhone(
            "Lumora put a notification on the phone. Tapping it opens WhatsApp with $what ready" +
                (if (jid != null) " in the chat with +${jid.substringBefore('@')}" else "; the user picks the chat") +
                ". Nothing is sent until the user taps Send in WhatsApp."
        )
    }

    /**
     * Puts a notification on the phone; tapping it opens Android's share sheet with the photos in [items], where
     * the user picks MemoryBook (an installed web app) and then the album there.
     */
    fun shareToMemoryBook(context: Context, items: List<AgentItem>): Outcome {
        val photos = items.filter { !it.isVideo }
        if (photos.isEmpty()) return Outcome.Failed("MemoryBook takes photos only, and none were given")
        notificationsBlocked(context)?.let { return Outcome.Failed("Lumora can't ask on the phone: $it Nothing was shared.") }

        val send = sendIntent(photos, null)
        val chooser = Intent.createChooser(send, "Share to MemoryBook")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            // Android leaves Lumora's own "MemoryBook album" out of a share menu Lumora opens, so add it first.
            .putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(Intent(send).setClassName(context,
                "com.aman.lumora.memorybook.MemoryBookShareActivity")))
        post(context, "Share ${plural(photos.size, "photo")} to MemoryBook?",
            "Tap, then pick MemoryBook and the album. Nothing is shared until you do.", chooser)
        val skipped = items.size - photos.size
        return Outcome.AskedOnPhone(
            "Lumora put a notification on the phone. Tapping it opens the share sheet with ${plural(photos.size, "photo")}; " +
                "the user picks MemoryBook there and then the album in MemoryBook." +
                (if (skipped > 0) " ${plural(skipped, "video")} left out: MemoryBook takes photos only." else "")
        )
    }

    /** ACTION_SEND or ACTION_SEND_MULTIPLE with read grants for [items], plus optional [text]. */
    private fun sendIntent(items: List<AgentItem>, text: String?): Intent {
        val intent = when {
            items.isEmpty() -> Intent(Intent.ACTION_SEND).setType("text/plain")
            items.size == 1 -> Intent(Intent.ACTION_SEND)
                .setType(items[0].mimeType.ifBlank { if (items[0].isVideo) "video/*" else "image/*" })
                .putExtra(Intent.EXTRA_STREAM, items[0].uri)
            else -> Intent(Intent.ACTION_SEND_MULTIPLE)
                .setType(
                    when {
                        items.all { !it.isVideo } -> "image/*"
                        items.all { it.isVideo } -> "video/*"
                        else -> "*/*"
                    }
                )
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(items.map { it.uri }))
        }
        if (items.isNotEmpty()) {
            val clip = ClipData.newRawUri(items[0].name, items[0].uri)
            items.drop(1).forEach { clip.addItem(ClipData.Item(it.uri)) }
            intent.clipData = clip
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (!text.isNullOrBlank()) intent.putExtra(Intent.EXTRA_TEXT, text)
        return intent
    }

    /** WhatsApp's chat id for [number]: digits only, a bare 10-digit number is taken as Indian (+91). */
    private fun whatsAppJid(number: String?): String? {
        var digits = number?.filter { it.isDigit() }.orEmpty()
        if (digits.isEmpty()) return null
        if (digits.length == 11 && digits.startsWith("0")) digits = digits.drop(1)
        if (digits.length == 10) digits = "91$digits"
        return "$digits@s.whatsapp.net"
    }

    private fun isInstalled(context: Context, pkg: String): Boolean = try {
        @Suppress("DEPRECATION")
        context.packageManager.getPackageInfo(pkg, 0)
        true
    } catch (_: Exception) {
        false
    }

    // ---------------------------------------------------------------- Notifications

    /** Why Lumora can't post its notification, or null when it can. */
    internal fun notificationsBlocked(context: Context): String? {
        val manager = context.getSystemService(NotificationManager::class.java)
            ?: return "Android's notifications aren't available."
        if (!manager.areNotificationsEnabled()) return "Lumora's notifications are off on the phone."
        ensureChannel(manager)
        val channel = manager.getNotificationChannel(CHANNEL_ID)
        if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) {
            return "Lumora's \"Agent actions\" notifications are turned off on the phone."
        }
        return null
    }

    private fun ensureChannel(manager: NotificationManager) {
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, "Agent actions", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Changes and shares an AI agent asked for, waiting for your tap"
        }
        manager.createNotificationChannel(channel)
    }

    /** Posts a high-priority notification whose tap starts [target]. Callers check [notificationsBlocked] first. */
    @SuppressLint("MissingPermission")
    /** Posts the "tap to confirm" notification for an Android request (used by phone album moves too). */
    internal fun postRequest(context: Context, title: String, text: String, target: Intent) = post(context, title, text, target)

    private fun post(context: Context, title: String, text: String, target: Intent) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(manager)
        val id = nextNotificationId.incrementAndGet()
        val pending = PendingIntent.getActivity(
            context, id, target,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_lumora_monochrome)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setTimeoutAfter(NOTIFICATION_TIMEOUT_MS)
            .setContentIntent(pending)
            .build()
        manager.notify(id, notification)
    }

    // ---------------------------------------------------------------- Helpers

    private fun plural(n: Int, word: String) = if (n == 1) "1 $word" else "$n ${word}s"

    private fun withExtraNote(outcome: Outcome, extra: String): Outcome = when (outcome) {
        is Outcome.Done -> outcome.copy(note = "${outcome.note} $extra")
        is Outcome.AskedOnPhone -> outcome.copy(note = "${outcome.note} $extra")
        is Outcome.Failed -> outcome
    }
}
