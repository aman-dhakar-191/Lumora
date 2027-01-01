// Turns a saved location into something the backup can talk to.
package com.aman.lumora.backup

import android.content.Context

object BackupTargets {
    /** How Drive is reached; a test puts a pretend Drive here. */
    @Volatile var drive: (Context, BackupLocation) -> DriveApi = { context, location ->
        DriveApi(DriveAuth.tokens(context, location.account))
    }

    fun open(context: Context, location: BackupLocation): BackupTarget =
        if (location.isDrive) DriveTarget(drive(context, location), location.folderId, location.key, location.account,
            BackupStore.uploadSessions(context, location.id))
        else PcTarget(location) { urls -> BackupStore.update(context, location.id) { it.copy(urls = urls) } }
}
