// What only the Insider build has: AI agents, MemoryBook and PC backup. src/stable has the same functions, doing nothing.
package com.aman.lumora

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.runtime.Composable
import com.aman.lumora.agent.LibraryChanges
import com.aman.lumora.agent.agentSettingsItems
import com.aman.lumora.agent.syncAgentSchedule
import com.aman.lumora.backup.BackupJob
import com.aman.lumora.backup.BackupReminder
import com.aman.lumora.backup.backupSettingsItems
import com.aman.lumora.memorybook.MemoryBookShareActivity
import com.aman.lumora.memorybook.memoryBookSettingsItems
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Settings rows that only this build has. */
fun LazyListScope.channelSettingsItems(label: @Composable (String) -> Unit) {
    agentSettingsItems(label)
    memoryBookSettingsItems(label)
    backupSettingsItems(label)
}

/** Runs while the gallery is open and calls [reload] when an AI agent has changed Lumora's albums. */
suspend fun watchOutsideChanges(context: Context, reload: suspend () -> Unit) {
    syncAgentSchedule(context)
    withContext(Dispatchers.IO) {
        BackupJob.sync(context)
        BackupReminder.sync(context)
        BackupReminder.check(context, onlyUpdate = true)
    }
    var seen = LibraryChanges.version.value
    LibraryChanges.version.collect { v ->
        if (v != seen) {
            seen = v
            reload()
        }
    }
}

/**
 * Puts Lumora's own "MemoryBook album" first in a share menu of photos, since Android leaves it out when Lumora
 * opens the menu.
 */
fun addShareTargets(context: Context, chooser: Intent, share: Intent) {
    chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS,
        arrayOf(Intent(share).setClassName(context, MemoryBookShareActivity::class.java.name)))
}

/**
 * The viewer's MemoryBook button. Only gallery photos: Private Space (file) and hidden albums (folder access)
 * never go to MemoryBook.
 */
fun galleryViewerAction(context: Context, photo: GalleryPhoto): ViewerAction? {
    if (photo.uri.authority != "media" || photo.isVideo || !photo.mimeType.startsWith("image/")) return null
    return ViewerAction(Icons.Rounded.AutoStories, "MemoryBook", "Add to MemoryBook") {
        context.startActivity(Intent(Intent.ACTION_SEND)
            .setClassName(context, MemoryBookShareActivity::class.java.name)
            .setType(photo.mimeType).putExtra(Intent.EXTRA_STREAM, photo.uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }
}
