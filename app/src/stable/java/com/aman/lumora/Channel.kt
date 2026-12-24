// The Stable build adds nothing to the gallery. src/insider has the same functions for what only it has.
// Keep the names of Insider-only features out of this source set and out of src/main's strings.
package com.aman.lumora

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable

/** Settings rows that only this build has. */
fun LazyListScope.channelSettingsItems(label: @Composable (String) -> Unit) = Unit

/** Nothing outside the gallery changes its albums in this build. */
suspend fun watchOutsideChanges(context: Context, reload: suspend () -> Unit) = Unit

/** Extra entries at the top of a share menu of photos. */
fun addShareTargets(context: Context, chooser: Intent, share: Intent) = Unit

/** A button in the viewer that only this build has. */
fun galleryViewerAction(context: Context, photo: GalleryPhoto): ViewerAction? = null
