package com.aman.lumora.memorybook

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aman.lumora.LumoraColors
import kotlinx.coroutines.launch

/** Settings > MemoryBook: sign in with Google so Lumora can add photos straight into MemoryBook albums. */
fun LazyListScope.memoryBookSettingsItems(label: @Composable (String) -> Unit) {
    item { label("MemoryBook") }
    item { MemoryBookAccount() }
}

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

@Composable
private fun MemoryBookAccount() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var email by remember { mutableStateOf(MemoryBook.signedInEmail()) }
    var error by remember { mutableStateOf<String?>(null) }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface)
            .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(if (email != null) "Signed in as $email" else "Add photos to MemoryBook albums",
                color = LumoraColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(
                error ?: "Share photos and pick \"MemoryBook album\" to add them as new pages, with when and where they were taken.",
                color = if (error != null) LumoraColors.Danger else LumoraColors.TextSecondary, fontSize = 12.sp,
            )
        }
        if (email != null) {
            TextButton(onClick = { MemoryBook.signOut(context); email = null }) { Text("Sign out") }
        } else {
            TextButton(onClick = {
                val activity = context.activity() ?: return@TextButton
                error = null
                scope.launch {
                    try { email = MemoryBook.signIn(activity) } catch (e: Exception) { error = e.message }
                }
            }) { Text("Sign in") }
        }
    }
}
