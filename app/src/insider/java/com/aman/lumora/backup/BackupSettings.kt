package com.aman.lumora.backup

import android.content.Intent
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.aman.lumora.SettingsValue

/** Settings > PC backup: a row that opens the backup screen. */
fun LazyListScope.backupSettingsItems(label: @Composable (String) -> Unit) {
    item { label("PC backup") }
    item {
        val context = LocalContext.current
        var names by remember { mutableStateOf<List<String>>(emptyList()) }
        LifecycleResumeEffect(Unit) {
            names = BackupStore.locations(context).map { it.name }
            onPauseOrDispose { }
        }
        SettingsValue("Back up to your computer",
            when (names.size) { 0 -> "Not set up"; 1 -> names.first(); else -> "${names.size} locations" }) {
            context.startActivity(Intent(context, BackupActivity::class.java))
        }
    }
}
