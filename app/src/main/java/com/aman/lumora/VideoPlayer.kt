package com.aman.lumora

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.SurfaceTexture
import android.media.AudioManager
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BrightnessMedium
import androidx.compose.material.icons.rounded.FastForward
import androidx.compose.material.icons.rounded.FastRewind
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.FullscreenExit
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.VolumeOff
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogWindowProvider
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlin.math.abs
import kotlin.math.roundToInt

private const val DOUBLE_TAP_SEEK_MS = 10_000
private val SPEEDS = listOf(0.5f, 1f, 1.25f, 1.5f, 2f)

/** Whether the video gestures from Lumora's Settings are on. On by default. */
fun videoGesturesEnabled(context: Context): Boolean =
    context.getSharedPreferences("lumora_settings", Context.MODE_PRIVATE).getBoolean("video_gestures", true)

/**
 * The one video player for Lumora, used by the gallery and Private Space alike.
 * [open] gives the player its data source and returns anything to close when the player goes.
 *
 * Gestures, when [gestures] is on:
 * - tap: show or hide the controls
 * - double tap left or right side: back or forward 10 seconds (taps in a row add up)
 * - double tap middle: play or pause
 * - slide left or right on the picture: seek
 * - slide up or down on the left half: brightness; on the right half: volume
 * - press and hold: play at 2x until you let go
 */
@Composable
fun LumoraVideoPlayer(
    sourceKey: String,
    active: Boolean,
    open: (MediaPlayer) -> AutoCloseable?,
    gestures: Boolean = true
) {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val audio = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val window = remember(view) { (view.parent as? DialogWindowProvider)?.window ?: context.findActivity()?.window }

    var player by remember(sourceKey) { mutableStateOf<MediaPlayer?>(null) }
    var prepared by remember(sourceKey) { mutableStateOf(false) }
    var playing by remember(sourceKey) { mutableStateOf(false) }
    var duration by remember(sourceKey) { mutableIntStateOf(0) }
    var position by remember(sourceKey) { mutableIntStateOf(0) }
    var aspect by remember(sourceKey) { mutableFloatStateOf(16f / 9f) }
    var error by remember(sourceKey) { mutableStateOf<String?>(null) }
    var surface by remember(sourceKey) { mutableStateOf<Surface?>(null) }
    var speed by remember(sourceKey) { mutableFloatStateOf(1f) }

    // Full screen and rotation. The viewer hides the bars; the player turns the screen.
    val fullscreenState = LocalViewerFullscreen.current
    val fullscreen = fullscreenState?.value == true
    val activity = remember(context) { context.findActivity() }
    val landscapeNow = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    fun lockOrientation(landscape: Boolean?) {
        activity?.requestedOrientation = when (landscape) {
            true -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            false -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            // Lumora follows the phone everywhere else, so letting go means unspecified.
            null -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }
    DisposableEffect(Unit) { onDispose { lockOrientation(null) } }

    var controlsVisible by remember(sourceKey) { mutableStateOf(true) }
    var controlsTick by remember { mutableIntStateOf(0) }
    fun pokeControls() { controlsVisible = true; controlsTick++ }

    // What the gestures show on screen while they run.
    var seekBurst by remember { mutableIntStateOf(0) }           // ms added by double taps in a row
    var burstJob by remember { mutableStateOf<Job?>(null) }
    var scrubFrom by remember { mutableStateOf<Int?>(null) }      // where a seek slide started
    var level by remember { mutableStateOf<Pair<ImageVector, Float>?>(null) }
    var holdingFast by remember { mutableStateOf(false) }

    DisposableEffect(sourceKey) {
        val mediaPlayer = MediaPlayer()
        var closeable: AutoCloseable? = null
        try {
            closeable = open(mediaPlayer)
            mediaPlayer.setOnPreparedListener { duration = it.duration; prepared = true }
            mediaPlayer.setOnVideoSizeChangedListener { _, w, h -> if (w > 0 && h > 0) aspect = w.toFloat() / h }
            mediaPlayer.setOnCompletionListener { playing = false; position = duration; controlsVisible = true }
            mediaPlayer.setOnErrorListener { _, _, _ -> error = "This video can't be played on this phone"; playing = false; true }
            mediaPlayer.prepareAsync()
            player = mediaPlayer
        } catch (e: Exception) {
            error = e.message ?: "Couldn't open this video"
        }
        onDispose {
            player = null
            mediaPlayer.release()
            runCatching { closeable?.close() }
            surface?.release()
        }
    }
    // Hand back the screen brightness when the player goes.
    DisposableEffect(window) {
        onDispose {
            window?.let { w -> w.attributes = w.attributes.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE } }
        }
    }
    LaunchedEffect(player, surface) { player?.setSurface(surface) }

    fun start() {
        val p = player ?: return
        if (!prepared) return
        if (position >= duration - 200) { p.seekTo(0); position = 0 }
        p.start()
        if (speed != 1f) runCatching { p.playbackParams = p.playbackParams.setSpeed(speed) }
        playing = true
    }
    fun pause() { player?.takeIf { prepared && it.isPlaying }?.pause(); playing = false }
    fun seekTo(ms: Int, exact: Boolean = true) {
        val p = player ?: return
        val target = ms.coerceIn(0, duration.coerceAtLeast(0))
        p.seekTo(target.toLong(), if (exact) MediaPlayer.SEEK_CLOSEST else MediaPlayer.SEEK_CLOSEST_SYNC)
        position = target
    }
    fun setSpeed(value: Float) {
        speed = value
        player?.takeIf { prepared && playing }?.let { p -> runCatching { p.playbackParams = p.playbackParams.setSpeed(value) } }
    }

    // Play when the page is open and the video is ready; pause when you swipe away.
    LaunchedEffect(active, prepared) { if (active && prepared) start() else if (!active) pause() }
    LaunchedEffect(playing) { while (playing) { player?.let { position = it.currentPosition }; delay(200) } }
    LaunchedEffect(controlsTick, playing) { if (playing) { delay(3000); controlsVisible = false } }

    fun toggleFullscreen() {
        val state = fullscreenState ?: return
        state.value = !state.value
        // A wide video turns the phone sideways; a tall one stays upright. Leaving puts it back.
        lockOrientation(if (state.value) aspect > 1f else null)
    }
    // Back or swiping to another item leaves full screen; give the screen back its rotation too.
    var wasFullscreen by remember { mutableStateOf(false) }
    LaunchedEffect(fullscreen) { if (wasFullscreen && !fullscreen) lockOrientation(null); wasFullscreen = fullscreen }

    fun doubleTapSeek(forward: Boolean) {
        val step = if (forward) DOUBLE_TAP_SEEK_MS else -DOUBLE_TAP_SEEK_MS
        seekBurst = if (seekBurst == 0 || (seekBurst > 0) != forward) step else seekBurst + step
        seekTo(position + step)
        burstJob?.cancel()
        burstJob = scope.launch { delay(800); seekBurst = 0 }
    }

    val gestureModifier = if (!gestures || error != null) Modifier.pointerInput(Unit) {
        detectTapGestures(onTap = { if (controlsVisible) controlsVisible = false else pokeControls() })
    } else Modifier
        .pointerInput(sourceKey) {
            detectTapGestures(
                onTap = { if (controlsVisible) controlsVisible = false else pokeControls() },
                onDoubleTap = { at ->
                    val third = size.width / 3f
                    when {
                        at.x < third -> doubleTapSeek(false)
                        at.x > third * 2 -> doubleTapSeek(true)
                        else -> { if (playing) pause() else start(); pokeControls() }
                    }
                },
                onLongPress = {
                    val p = player
                    if (p != null && prepared && playing) {
                        holdingFast = true
                        runCatching { p.playbackParams = p.playbackParams.setSpeed(2f) }
                    }
                },
                onPress = {
                    tryAwaitRelease()
                    if (holdingFast) {
                        holdingFast = false
                        player?.takeIf { playing }?.let { p -> runCatching { p.playbackParams = p.playbackParams.setSpeed(speed) } }
                    }
                }
            )
        }
        .pointerInput(sourceKey) {
            // Up or down on the left half sets brightness; on the right half, volume.
            var leftSide = true
            var value = 0f
            val fullSwipe = size.height * 0.6f
            val maxVolume = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            detectVerticalDragGestures(
                onDragStart = { at ->
                    leftSide = at.x < size.width / 2f
                    value = if (leftSide) {
                        window?.attributes?.screenBrightness?.takeIf { it >= 0f }
                            ?: (android.provider.Settings.System.getInt(context.contentResolver,
                                android.provider.Settings.System.SCREEN_BRIGHTNESS, 128) / 255f)
                    } else audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVolume
                },
                onVerticalDrag = { change, dy ->
                    change.consume()
                    value = (value - dy / fullSwipe).coerceIn(0f, 1f)
                    if (leftSide) {
                        window?.let { w -> w.attributes = w.attributes.apply { screenBrightness = value.coerceAtLeast(0.01f) } }
                        level = Icons.Rounded.BrightnessMedium to value
                    } else {
                        audio.setStreamVolume(AudioManager.STREAM_MUSIC, (value * maxVolume).roundToInt(), 0)
                        level = (if (value <= 0f) Icons.Rounded.VolumeOff else Icons.Rounded.VolumeUp) to value
                    }
                },
                onDragEnd = { level = null },
                onDragCancel = { level = null }
            )
        }

    Box(Modifier.fillMaxSize().then(gestureModifier), contentAlignment = Alignment.Center) {
        // Slide left or right on the picture to seek. Swipes on the black bars still move between items.
        val seekModifier = if (!gestures || error != null) Modifier else Modifier.pointerInput(sourceKey) {
            var from = 0
            var moved = 0f
            var wasPlaying = false
            detectHorizontalDragGestures(
                onDragStart = { from = position; moved = 0f; wasPlaying = playing; scrubFrom = from; pause(); controlsVisible = true },
                onHorizontalDrag = { change, dx ->
                    change.consume()
                    moved += dx
                    // A full-width slide covers up to 90 seconds, or the whole video if shorter.
                    val span = minOf(duration, 90_000).coerceAtLeast(1)
                    seekTo(from + (moved / size.width * span).toInt(), exact = false)
                },
                onDragEnd = { seekTo(position); scrubFrom = null; if (wasPlaying) start(); pokeControls() },
                onDragCancel = { scrubFrom = null; if (wasPlaying) start() }
            )
        }
        AndroidView(factory = { ctx ->
            TextureView(ctx).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, w: Int, h: Int) { surface = Surface(texture) }
                    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, w: Int, h: Int) {}
                    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean { player?.setSurface(null); surface = null; return true }
                    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {}
                }
            }
        }, modifier = Modifier.aspectRatio(aspect))
        // The seek slide sits over the picture, not the TextureView, so Compose sees the touches.
        // aspectRatio alone picks the largest size that fits the screen either way round. With
        // fillMaxWidth first, a tall video in landscape was stretched to full width and cropped.
        Box(Modifier.aspectRatio(aspect).then(seekModifier))

        error?.let { Text(it, color = LumoraColors.TextSecondary, modifier = Modifier.padding(24.dp), textAlign = TextAlign.Center) }
        if (error == null && !prepared) CircularProgressIndicator(color = Color.White)

        // Double tap: how far you've jumped, on the side you tapped.
        if (seekBurst != 0) {
            GestureBadge(
                if (seekBurst > 0) Icons.Rounded.FastForward else Icons.Rounded.FastRewind,
                "${if (seekBurst > 0) "+" else "−"}${abs(seekBurst) / 1000}s",
                Modifier.align(if (seekBurst > 0) Alignment.CenterEnd else Alignment.CenterStart).padding(horizontal = 40.dp)
            )
        }
        scrubFrom?.let { from ->
            val delta = (position - from) / 1000
            GestureBadge(null, "${formatVideoTime(position)} / ${formatVideoTime(duration)}\n${if (delta >= 0) "+" else "−"}${abs(delta)}s")
        }
        level?.let { (icon, value) -> GestureBadge(icon, "${(value * 100).roundToInt()}%") }
        if (holdingFast) GestureBadge(Icons.Rounded.FastForward, "2x", Modifier.align(Alignment.TopCenter).padding(top = 96.dp))

        AnimatedVisibility(controlsVisible && prepared && error == null && scrubFrom == null && level == null && seekBurst == 0,
            enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.Center)) {
            Surface(shape = CircleShape, color = LumoraColors.Scrim, modifier = Modifier.size(72.dp)) {
                IconButton(onClick = { if (playing) pause() else start(); pokeControls() }) {
                    Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (playing) "Pause" else "Play",
                        tint = Color.White, modifier = Modifier.size(40.dp))
                }
            }
        }
        // Above the viewer's action bar when it shows; that bar already covers the navigation bar.
        val actionBar = LocalViewerBottomBar.current
        AnimatedVisibility(controlsVisible && prepared && error == null, enter = fadeIn(), exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = actionBar)) {
            // A fade instead of a solid bar, so the picture shows through. In landscape everything
            // sits on one short row, so the bar covers as little of the video as it can.
            Column(Modifier.fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.7f))))
                .then(if (actionBar > 0.dp) Modifier.windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal))
                    else Modifier.navigationBarsPadding()).displayCutoutPadding()
                .padding(horizontal = 12.dp, vertical = if (landscapeNow) 0.dp else 6.dp)) {
                val slider: @Composable (Modifier) -> Unit = { m ->
                    Slider(value = position.toFloat(), valueRange = 0f..duration.coerceAtLeast(1).toFloat(),
                        onValueChange = { seekTo(it.toInt(), exact = false); pokeControls() },
                        onValueChangeFinished = { seekTo(position) }, modifier = m)
                }
                if (!landscapeNow) slider(Modifier.fillMaxWidth())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { if (playing) pause() else start(); pokeControls() }) {
                        Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (playing) "Pause" else "Play", tint = Color.White)
                    }
                    Text("${formatVideoTime(position)} / ${formatVideoTime(duration)}", color = Color.White, fontSize = 12.sp)
                    if (landscapeNow) slider(Modifier.weight(1f).padding(horizontal = 12.dp)) else Spacer(Modifier.weight(1f))
                    TextButton(onClick = { setSpeed(SPEEDS[(SPEEDS.indexOf(speed) + 1) % SPEEDS.size]); pokeControls() }) {
                        Text("${if (speed % 1f == 0f) speed.toInt().toString() else speed.toString()}x", color = Color.White, fontWeight = FontWeight.Medium)
                    }
                    IconButton(onClick = { lockOrientation(!landscapeNow); pokeControls() }) {
                        Icon(Icons.Rounded.ScreenRotation, if (landscapeNow) "Turn to portrait" else "Turn to landscape", tint = Color.White)
                    }
                    if (fullscreenState != null) IconButton(onClick = { toggleFullscreen(); pokeControls() }) {
                        Icon(if (fullscreen) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen,
                            if (fullscreen) "Leave full screen" else "Full screen", tint = Color.White)
                    }
                }
            }
        }
    }
}

@Composable
private fun GestureBadge(icon: ImageVector?, text: String, modifier: Modifier = Modifier) {
    Row(modifier.background(LumoraColors.Scrim, RoundedCornerShape(16.dp)).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) { Icon(icon, null, tint = Color.White, modifier = Modifier.size(22.dp)); Spacer(Modifier.width(8.dp)) }
        Text(text, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
    }
}

private fun Context.findActivity(): android.app.Activity? {
    var c: Context? = this
    while (c is android.content.ContextWrapper) { if (c is android.app.Activity) return c; c = c.baseContext }
    return null
}

fun formatVideoTime(ms: Int): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return if (total >= 3600) "%d:%02d:%02d".format(total / 3600, total / 60 % 60, total % 60) else "%d:%02d".format(total / 60, total % 60)
}

/** Video lengths read from the files themselves, for videos the media library gave none. */
private object VideoDurations {
    val cache = java.util.concurrent.ConcurrentHashMap<String, Long>()
    val gate = kotlinx.coroutines.sync.Semaphore(2)
}

/** The video's length in milliseconds: from the media library, or read from the file once. 0 until known. */
@Composable
fun rememberVideoDuration(photo: GalleryPhoto): Long {
    if (!photo.isVideo) return 0L
    if (photo.durationMs > 0) return photo.durationMs
    val context = LocalContext.current
    var duration by remember(photo.key) { mutableLongStateOf(VideoDurations.cache[photo.key] ?: 0L) }
    if (duration == 0L) LaunchedEffect(photo.key) {
        val read = VideoDurations.gate.withPermit {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    val retriever = android.media.MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(context, photo.uri)
                        retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    } finally { retriever.release() }
                }.getOrDefault(0L)
            }
        }
        if (read > 0) { VideoDurations.cache[photo.key] = read; duration = read }
    }
    return duration
}

/** The little "▶ 0:42" pill on a video thumbnail. Shows just the play mark until the length is known. */
@Composable
fun VideoDurationBadge(durationMs: Long, modifier: Modifier = Modifier) {
    Row(modifier.background(Color.Black.copy(alpha = 0.62f), RoundedCornerShape(50))
        .padding(start = 4.dp, end = if (durationMs > 0) 7.dp else 4.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.PlayArrow, "Video", tint = Color.White, modifier = Modifier.size(16.dp))
        if (durationMs > 0) {
            Spacer(Modifier.width(2.dp))
            Text(formatVideoTime(durationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()), color = Color.White,
                fontSize = 11.sp, fontWeight = FontWeight.Medium)
        }
    }
}
