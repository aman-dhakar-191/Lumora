package com.aman.lumora

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import kotlinx.coroutines.launch

@Composable
fun PhotoViewer(
    photos: List<GalleryPhoto>,
    initialKey: String,
    dragToCloseDirection: String = "down",
    onClose: () -> Unit
) {
    if (photos.isEmpty()) return
    val initialPage = remember(photos, initialKey) {
        photos.indexOfFirst { it.key == initialKey }.coerceAtLeast(0)
    }
    val pagerState = rememberPagerState(
        initialPage = initialPage,
        pageCount = { photos.size }
    )
    val context = LocalContext.current
    // Keep zoom state observable by the pager. A zoomed image owns horizontal drags;
    // the pager is only allowed to page when the current image is at its fit scale.
    val zoomScales = remember { mutableStateMapOf<String, Float>() }
    val dismissOffset = remember { Animatable(0f) }
    val gestureScope = rememberCoroutineScope()
    val density = LocalDensity.current

    BackHandler(onBack = onClose)
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Box(
            Modifier.fillMaxSize()
                .graphicsLayer {
                    translationY = dismissOffset.value
                    alpha = (1f - (kotlin.math.abs(dismissOffset.value) / size.height.coerceAtLeast(1f)) * 0.65f).coerceIn(0.25f, 1f)
                }
                .background(Color.Black)
        ) {
            HorizontalPager(
                state = pagerState,
                modifier = Modifier.fillMaxSize(),
                userScrollEnabled = (zoomScales[photos[pagerState.currentPage].key] ?: 1f) <= 1.001f,
                key = { page -> photos[page].key }
            ) { page ->
                val photo = photos[page]
                var scale by remember(photo.key) { mutableFloatStateOf(1f) }
                // Primitive state keeps pan updates cheap; graphicsLayer observes these
                // values directly, avoiding a full composable recomposition per pointer move.
                var offsetX by remember(photo.key) { mutableFloatStateOf(0f) }
                var offsetY by remember(photo.key) { mutableFloatStateOf(0f) }
                val transformState = rememberTransformableState { zoomChange, panChange, _ ->
                    val nextScale = (scale * zoomChange).coerceIn(1f, 5f)
                    scale = nextScale
                    zoomScales[photo.key] = nextScale
                    if (nextScale > 1f) {
                        offsetX += panChange.x
                        offsetY += panChange.y
                    } else {
                        offsetX = 0f
                        offsetY = 0f
                    }
                }
                if (photo.isVideo) {
                    var videoView by remember(photo.key) { mutableStateOf<VideoView?>(null) }
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = { viewContext ->
                            VideoView(viewContext).apply {
                                videoView = this
                                setVideoURI(photo.uri)
                                setMediaController(MediaController(viewContext).also { it.setAnchorView(this) })
                                setOnPreparedListener { start() }
                            }
                        },
                        update = { view ->
                            if (view.tag != photo.uri.toString()) {
                                view.tag = photo.uri.toString()
                                view.setVideoURI(photo.uri)
                            }
                        }
                    )
                    DisposableEffect(photo.key) {
                        onDispose { videoView?.stopPlayback() }
                    }
                } else AsyncImage(
                    model = photo.uri,
                    contentDescription = photo.name,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offsetX
                            translationY = offsetY
                        }
                        .transformable(transformState, enabled = scale > 1f)
                        .pointerInput(photo.key, scale, dragToCloseDirection) {
                            if (scale <= 1.001f && dragToCloseDirection != "off") {
                                var verticalDrag = 0f
                                detectVerticalDragGestures(
                                    onVerticalDrag = { change, dragAmount ->
                                        verticalDrag += dragAmount
                                        val allowed = when (dragToCloseDirection) {
                                            "up" -> verticalDrag <= 0f
                                            "both" -> true
                                            else -> verticalDrag >= 0f
                                        }
                                        if (allowed) {
                                            gestureScope.launch { dismissOffset.snapTo(verticalDrag) }
                                            change.consume()
                                        }
                                    },
                                    onDragEnd = {
                                        val threshold = with(density) { 120.dp.toPx() }
                                        val shouldClose = when (dragToCloseDirection) {
                                            "up" -> verticalDrag <= -threshold
                                            "both" -> kotlin.math.abs(verticalDrag) >= threshold
                                            else -> verticalDrag >= threshold
                                        }
                                        gestureScope.launch {
                                            if (shouldClose) {
                                                val target = if (verticalDrag < 0f) -size.height.toFloat() else size.height.toFloat()
                                                dismissOffset.animateTo(target, tween(180))
                                                onClose()
                                            } else dismissOffset.animateTo(0f, tween(220))
                                        }
                                    },
                                    onDragCancel = {
                                        verticalDrag = 0f
                                        gestureScope.launch { dismissOffset.animateTo(0f, tween(180)) }
                                    }
                                )
                            }
                        }
                        .pointerInput(photo.key) {
                            detectTapGestures(onDoubleTap = {
                                if (scale > 1f) {
                                    scale = 1f
                                    zoomScales[photo.key] = 1f
                                    offsetX = 0f
                                    offsetY = 0f
                                } else {
                                    scale = 2.5f
                                    zoomScales[photo.key] = 2.5f
                                }
                            })
                        }
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth().align(Alignment.TopCenter)
                    .statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onClose) {
                    Icon(Icons.Rounded.ArrowBack, contentDescription = "Close viewer", tint = Color.White)
                }
                Column(Modifier.weight(1f)) {
                    Text(photos[pagerState.currentPage].name, color = Color.White,
                        fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                    Text("${pagerState.currentPage + 1} of ${photos.size}",
                        color = Color.White.copy(alpha = 0.65f), fontSize = 12.sp)
                }
                IconButton(onClick = {
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = photos[pagerState.currentPage].mimeType
                        val uri = photos[pagerState.currentPage].uri
                        // A file:// address can't be shared; hand other apps a content address instead.
                        putExtra(Intent.EXTRA_STREAM, if (uri.scheme == "file") androidx.core.content.FileProvider.getUriForFile(
                            context, "${context.packageName}.files", java.io.File(uri.path.orEmpty())) else uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    context.startActivity(Intent.createChooser(share, "Share photo"))
                }) {
                    Icon(Icons.Rounded.Share, contentDescription = "Share photo", tint = Color.White)
                }
            }

            Text(
                "Swipe to browse  ·  Pinch to zoom",
                color = Color.White.copy(alpha = 0.72f),
                fontSize = 12.sp,
                modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 18.dp)
            )
        }
    }
}
