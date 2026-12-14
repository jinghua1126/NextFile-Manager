package com.nextfile.manager.player

import android.app.Activity
import android.content.Context
import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.os.SystemClock
import android.view.TextureView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Repeat
import androidx.compose.material.icons.outlined.RepeatOne
import androidx.compose.material.icons.outlined.ScreenLockRotation
import androidx.compose.material.icons.outlined.ScreenRotation
import androidx.compose.material.icons.outlined.SkipNext
import androidx.compose.material.icons.outlined.SkipPrevious
import androidx.compose.material.icons.outlined.Subtitles
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.nextfile.manager.R
import com.nextfile.manager.util.Formats
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.nextfile.manager.util.MediaInfo
import kotlin.math.abs
import kotlin.math.sin

private val speedSteps = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

/** VLC-style full screen player: gestures, controls, speed/aspect/repeat/audio track. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(
    title: String,
    isVideo: Boolean,
    controller: PlayerController,
    onClose: () -> Unit,
    path: String? = null,
    url: String? = null,
    fileSize: Long = 0,
    fileModified: Long = 0,
) {
    val context = LocalContext.current
    val activity = context as? Activity

    var isPlaying by remember { mutableStateOf(false) }
    var durationMs by remember { mutableStateOf(0L) }
    var positionMs by remember { mutableStateOf(0L) }
    // True while a finger is on the slider. The 500 ms ticker writes positionMs
    // from the player, so without this it overwrote the dragged value twice a
    // second and the thumb snapped back — which only showed up while playing,
    // never when paused.
    var scrubbing by remember { mutableStateOf(false) }
    var repeatMode by remember { mutableStateOf(0) }
    var speed by remember { mutableStateOf(1f) }
    var controlsVisible by remember { mutableStateOf(true) }
    var locked by remember { mutableStateOf(false) }
    // Manual orientation: 0 = auto (follow video size), 1 = landscape, 2 = portrait.
    // Lets a portrait video be forced full-screen landscape and vice versa.
    var manualOrient by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var hint by remember { mutableStateOf<String?>(null) }
    var hideTick by remember { mutableStateOf(0) }
    var showDetails by remember { mutableStateOf(false) }
    var showTracks by remember { mutableStateOf(false) }
    var mediaInfo by remember(path, url) { mutableStateOf<MediaInfo.Info?>(null) }
    LaunchedEffect(path, url) {
        mediaInfo = withContext(Dispatchers.IO) { MediaInfo.extract(path, url) }
    }
    var videoWidth by remember { mutableStateOf(0) }
    var videoHeight by remember { mutableStateOf(0) }
    var videoPixelRatio by remember { mutableStateOf(1f) }
    var subtitleLines by remember { mutableStateOf<List<PlayerController.SubtitleLine>>(emptyList()) }

    val audioManager = remember {
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    fun currentBrightness(): Float {
        val v = activity?.window?.attributes?.screenBrightness ?: return 0.5f
        return if (v < 0) 0.5f else v
    }

    fun setBrightness(f: Float) {
        val w = activity?.window ?: return
        val lp = w.attributes
        lp.screenBrightness = f.coerceIn(0.01f, 1f)
        w.attributes = lp
    }

    fun currentVolume(): Float {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        return if (max == 0) 0f else {
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
        }
    }

    fun setVolume(f: Float) {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        audioManager.setStreamVolume(
            AudioManager.STREAM_MUSIC,
            (f * max).toInt().coerceIn(0, max),
            0,
        )
    }

    fun toggleControls() {
        controlsVisible = !controlsVisible
        hideTick++
    }

    // Large screens (tablets, foldables) lay the audio page out fine in
    // landscape, so only phones pin the audio player upright.
    val largeScreen = context.resources.configuration.smallestScreenWidthDp >= 600

    /**
     * Orientation policy, matched to what mainstream players (VLC, MX Player,
     * Bilibili) do:
     *
     *  * **Auto** (default) does *not* force the video's own aspect ratio. It
     *    follows the device (and the system auto-rotate switch), so turning the
     *    phone sideways goes full-screen landscape and turning it back returns
     *    to portrait — a portrait clip is letterboxed instead of spinning the
     *    UI around. This is the behaviour every desktop/phone player has.
     *  * **Landscape / portrait** are explicit user choices from the rotate
     *    button and are kept until the user cycles back to auto.
     *  * **Audio** stays upright on phones (as in every mainstream audio
     *    player) and follows the device on large screens.
     */
    fun applyOrientation() {
        val act = activity ?: return
        if (!isVideo) {
            act.requestedOrientation = if (largeScreen) {
                ActivityInfo.SCREEN_ORIENTATION_USER
            } else {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            return
        }
        act.requestedOrientation = when (manualOrient) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            // USER honours the system rotation lock; SENSOR would ignore it.
            else -> ActivityInfo.SCREEN_ORIENTATION_USER
        }
    }

    /** Rotate button: auto -> landscape -> portrait -> auto. */
    fun cycleOrientation() {
        manualOrient = (manualOrient + 1) % 3
        applyOrientation()
    }

    // Controller events -> Compose state
    DisposableEffect(controller) {
        val listener = object : PlayerController.Events {
            override fun onPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) {
                    durationMs = controller.durationMs
                    positionMs = controller.positionMs
                }
            }

            override fun onReady(duration: Long, position: Long) {
                durationMs = duration
                positionMs = position
                error = null
            }

            override fun onVideoSizeChanged(w: Int, h: Int, pixelRatio: Float) {
                videoWidth = w
                videoHeight = h
                videoPixelRatio = pixelRatio
                applyOrientation()
            }

            override fun onPosition(duration: Long, position: Long) {
                durationMs = duration
                positionMs = position
            }

            override fun onError(msg: String?) {
                error = msg ?: context.getString(R.string.player_error)
            }
        }
        controller.events = listener
        onDispose {
            controller.events = null
        }
    }

    // Progress ticker while playing
    LaunchedEffect(isPlaying, scrubbing) {
        while (isPlaying && !scrubbing) {
            positionMs = controller.positionMs
            durationMs = controller.durationMs
            delay(500)
        }
    }

    // Subtitle ticker: polls the TextOutput cue snapshot (cheap list read)
    // so in-stream subtitles appear/disappear promptly.
    LaunchedEffect(Unit) {
        while (true) {
            subtitleLines = controller.subtitleLines()
            delay(200)
        }
    }

    // Auto-hide controls (top bar + bottom controls) after 2s while playing.
    // While the track dialog is open the timer is suspended so controls stay usable.
    LaunchedEffect(isPlaying, hideTick, locked, showTracks) {
        if (isPlaying && !locked && controlsVisible && !showTracks) {
            delay(2000)
            controlsVisible = false
        }
    }

    // Video: auto-rotate according to the real video size; restore on exit.
    DisposableEffect(isVideo, videoWidth, videoHeight) {
        if (isVideo) {
            applyOrientation()
        }
        onDispose {
            if (isVideo) {
                activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {

        // ---- Video surface or audio visual ----
        if (isVideo) {
            // ONE TextureView for the whole playback, only its size changes.
            //
            // This used to be two call sites — "size unknown (fill the window)"
            // and "size known (fit the aspect ratio)" — and switching between
            // them disposed the first view and created a second one. A new
            // TextureView means a new Surface, and Media3 has to hand its
            // decoder a new output surface: on most devices that flushes and
            // reconfigures the codec, so the first moments of playback showed
            // the picture, went black for a few hundred ms, then came back —
            // the "flash" right after opening a video. It also forced an extra
            // wait for the next keyframe on slide-show recordings, where the
            // next keyframe can be minutes away.
            BoxWithConstraints(
                Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center,
            ) {
                val ar = if (videoWidth > 0 && videoHeight > 0) {
                    videoWidth.toFloat() / videoHeight.toFloat() * videoPixelRatio
                } else {
                    0f
                }
                val winAr = maxWidth / maxHeight
                // Fit only: the whole video is visible, letterboxed on the
                // black background (aspect ratio never changes). Before the
                // size is known the view fills the window; there is nothing to
                // show at that point, so the change is a pure relayout.
                val dispW: Dp
                val dispH: Dp
                if (ar <= 0f) {
                    dispW = maxWidth
                    dispH = maxHeight
                } else if (winAr > ar) {
                    dispH = maxHeight
                    dispW = maxHeight * ar
                } else {
                    dispW = maxWidth
                    dispH = maxWidth / ar
                }
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            setOpaque(false)
                            // Attach only once the surface texture is available so
                            // the player never creates its video output without a
                            // live surface.
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(surface: android.graphics.SurfaceTexture, width: Int, height: Int) {
                                    controller.attachVideo(this@apply)
                                }

                                override fun onSurfaceTextureSizeChanged(surface: android.graphics.SurfaceTexture, width: Int, height: Int) {}

                                override fun onSurfaceTextureDestroyed(surface: android.graphics.SurfaceTexture): Boolean = false

                                override fun onSurfaceTextureUpdated(surface: android.graphics.SurfaceTexture) {}
                            }
                            // If the surface is already available, attach now.
                            if (isAvailable) controller.attachVideo(this@apply)
                        }
                    },
                    update = { view -> view.setOpaque(false) },
                    modifier = Modifier.size(dispW, dispH),
                )
            }
        } else {
            AudioVisual(title, isPlaying)
        }

        // ---- In-stream subtitle overlay (bottom-centred, above the video) ----
        if (isVideo && subtitleLines.isNotEmpty()) {
            SubtitleOverlay(subtitleLines)
        }

        // ---- Gesture layer (below controls so buttons win) ----
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(locked) {
                    if (locked) return@pointerInput
                    gestureLoop(
                        controller = controller,
                        onSeek = { target ->
                            controller.seekTo(target)
                            positionMs = controller.positionMs
                            hint = "${Formats.duration(controller.positionMs)} → ${Formats.duration(target)}"
                        },
                        onPlayPause = { controller.playPause() },
                        onToggleControls = { toggleControls() },
                        brightness = { currentBrightness() },
                        onBrightness = { setBrightness(it); hint = "☀ ${(it * 100).toInt()}%" },
                        volume = { currentVolume() },
                        onVolume = { setVolume(it); hint = "♪ ${(it * 100).toInt()}%" },
                        onHintEnd = { hint = null },
                    )
                },
        )

        // ---- Top bar: title on top, auto-hides with the controls ----
        AnimatedVisibility(
            visible = controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Black.copy(alpha = 0.8f), Color.Black.copy(alpha = 0.15f))
                        )
                    )
                    .statusBarsPadding()
                    .padding(horizontal = 2.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
            IconButton(onClick = onClose) {
                Icon(
                    Icons.Outlined.ArrowBack,
                    contentDescription = stringResource(R.string.action_back),
                    tint = Color.White,
                )
            }
            Text(
                title,
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            if (!locked) {
                IconButton(onClick = {
                    cycleOrientation()
                }) {
                    Icon(
                        if (manualOrient != 0) Icons.Outlined.ScreenLockRotation
                        else Icons.Outlined.ScreenRotation,
                        contentDescription = stringResource(
                            when (manualOrient) {
                                1 -> R.string.player_orientation_force_landscape
                                2 -> R.string.player_orientation_force_portrait
                                else -> R.string.player_orientation_auto
                            }
                        ),
                        tint = Color.White,
                    )
                }
            }
            IconButton(onClick = { showDetails = true }) {
                Icon(
                    Icons.Outlined.Info,
                    contentDescription = stringResource(R.string.details_title),
                    tint = Color.White,
                )
            }
            IconButton(onClick = {
                locked = !locked
                if (locked) controlsVisible = false else controlsVisible = true
            }) {
                Icon(
                    Icons.Outlined.Lock,
                    contentDescription = stringResource(
                        if (locked) R.string.player_unlock else R.string.player_lock
                    ),
                    tint = Color.White,
                )
            }
            }
        }

        // ---- Center play / pause (optimistic update so the tap always responds) ----
        AnimatedVisibility(
            visible = !isPlaying && !locked && error == null,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                IconButton(
                    onClick = {
                        isPlaying = true
                        controller.playPause()
                    },
                    modifier = Modifier.size(64.dp),
                ) {
                    Icon(
                        Icons.Outlined.PlayArrow,
                        contentDescription = stringResource(R.string.player_play),
                        modifier = Modifier.size(48.dp),
                        tint = Color.White,
                    )
                }
            }
        }

        // ---- Error state ----
        if (error != null) {
            Column(
                Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Icon(
                    Icons.Outlined.ErrorOutline, null,
                    modifier = Modifier.size(56.dp),
                    tint = Color(0xFFFF8A80),
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    error ?: "",
                    color = Color.White,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 32.dp),
                )
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TextButton(onClick = {
                        error = null
                        controller.retry()
                    }) {
                        Text(stringResource(R.string.player_retry), color = Color.White)
                    }
                    TextButton(onClick = onClose) {
                        Text(stringResource(R.string.btn_cancel), color = Color.White)
                    }
                }
            }
        }

        // ---- File details popup ----
        if (showDetails) {
            PlayerInfoDialog(
                title = title,
                path = path,
                url = url,
                isVideo = isVideo,
                durationMs = durationMs,
                videoWidth = videoWidth,
                videoHeight = videoHeight,
                mediaInfo = mediaInfo,
                fileSize = fileSize,
                fileModified = fileModified,
                onDismiss = { showDetails = false },
            )
        }

        // ---- Audio / subtitle track selector popup ----
        if (showTracks) {
            TrackDialog(
                controller = controller,
                onDismiss = { showTracks = false },
            )
        }

        // ---- Bottom controls: one progress row + one compact button row ----
        AnimatedVisibility(
            visible = controlsVisible && !locked,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, Color.Black.copy(alpha = 0.85f))
                        )
                    )
                    .navigationBarsPadding()
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                // Row 1: progress (time - slider - time)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        Formats.duration(positionMs),
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.width(56.dp),
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Slider(
                        value = positionMs.toFloat()
                            .coerceIn(0f, durationMs.coerceAtLeast(1).toFloat()),
                        onValueChange = {
                            scrubbing = true
                            positionMs = it.toLong()
                        },
                        onValueChangeFinished = {
                            controller.seekTo(positionMs)
                            scrubbing = false
                        },
                        valueRange = 0f..durationMs.coerceAtLeast(1).toFloat(),
                        modifier = Modifier
                            .weight(1f)
                            .height(28.dp)
                            .padding(horizontal = 2.dp),
                    )
                    Text(
                        Formats.duration(durationMs),
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.width(56.dp),
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                // Row 2: transport + settings, centered and enlarged for touch
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { repeatMode = controller.cycleRepeat() }, modifier = Modifier.size(48.dp)) {
                        Icon(
                            if (repeatMode == 2) Icons.Outlined.RepeatOne else Icons.Outlined.Repeat,
                            contentDescription = stringResource(
                                when (repeatMode) {
                                    1 -> R.string.player_repeat_all
                                    2 -> R.string.player_repeat_one
                                    else -> R.string.player_repeat_off
                                }
                            ),
                            modifier = Modifier.size(26.dp),
                            tint = if (repeatMode == 0) Color.White.copy(alpha = 0.5f) else Color.White,
                        )
                    }
                    IconButton(
                        onClick = {
                            if (controller.previous()) {
                                positionMs = controller.positionMs
                                durationMs = controller.durationMs
                            }
                        },
                        enabled = controller.hasPrevious(),
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            Icons.Outlined.SkipPrevious,
                            contentDescription = stringResource(R.string.player_previous),
                            modifier = Modifier.size(28.dp),
                            tint = Color.White,
                        )
                    }
                    IconButton(
                        onClick = {
                            isPlaying = !controller.isPlaying
                            controller.playPause()
                        },
                        modifier = Modifier.size(60.dp),
                    ) {
                        Icon(
                            if (isPlaying) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,
                            contentDescription = stringResource(
                                if (isPlaying) R.string.player_pause else R.string.player_play
                            ),
                            modifier = Modifier.size(42.dp),
                            tint = Color.White,
                        )
                    }
                    IconButton(
                        onClick = {
                            if (controller.next()) {
                                positionMs = controller.positionMs
                                durationMs = controller.durationMs
                            }
                        },
                        enabled = controller.hasNext(),
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(
                            Icons.Outlined.SkipNext,
                            contentDescription = stringResource(R.string.player_next),
                            modifier = Modifier.size(28.dp),
                            tint = Color.White,
                        )
                    }
                    IconButton(onClick = {
                        speed = speedSteps[(speedSteps.indexOf(speed) + 1) % speedSteps.size]
                        controller.setSpeed(speed)
                    }, modifier = Modifier.size(48.dp)) {
                        Text(
                            "${speed}x",
                            color = Color.White,
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                    IconButton(onClick = {
                        // Refresh track lists from the live player state each time.
                        showTracks = true
                        hideTick++
                    }, modifier = Modifier.size(48.dp)) {
                        Icon(
                            Icons.Outlined.Subtitles,
                            contentDescription = stringResource(R.string.player_tracks),
                            modifier = Modifier.size(26.dp),
                            tint = Color.White,
                        )
                    }
                }
            }
        }

        // ---- Gesture hint (seek / brightness / volume feedback) ----
        hint?.let {
            Text(
                it,
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier
                    .align(Alignment.Center)
                    .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }

        // ---- Locked overlay: single unlock button ----
        if (locked) {
            Box(Modifier.fillMaxSize().padding(16.dp), contentAlignment = Alignment.BottomEnd) {
                IconButton(onClick = {
                    locked = false
                    controlsVisible = true
                }) {
                    Icon(
                        Icons.Outlined.Lock,
                        contentDescription = stringResource(R.string.player_unlock),
                        tint = Color.White,
                    )
                }
            }
        }
    }
}

@Composable
private fun AudioVisual(title: String, isPlaying: Boolean) {
    val barCount = 48
    var bars by remember { mutableStateOf(List(barCount) { 0.1f }) }
    var phase by remember { mutableStateOf(0f) }
    LaunchedEffect(isPlaying) {
        while (isPlaying) {
            phase += 0.22f
            bars = List(barCount) { i ->
                val wave = 0.5f + 0.5f * sin(phase * 2f + i * 0.35f)
                val rnd = 0.5f + 0.5f * sin(phase * 1.7f + i * 1.31f)
                (0.1f + wave * rnd * 0.9f)
            }
            delay(90)
        }
    }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0xFF04060B)),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Canvas(Modifier.size(280.dp, 96.dp)) {
                val n = bars.size
                val gap = 4.dp.toPx()
                val bw = ((size.width - gap * (n - 1)) / n).coerceAtLeast(1f)
                for (i in 0 until n) {
                    val h = (bars[i] * size.height).coerceAtLeast(2f)
                    drawRoundRect(
                        color = Color(0xFF4C8DFF),
                        topLeft = Offset(i * (bw + gap), (size.height - h) / 2f),
                        size = Size(bw, h),
                        cornerRadius = CornerRadius(bw / 2f, bw / 2f),
                    )
                }
            }
            Spacer(Modifier.height(18.dp))
            Text(
                title,
                color = Color.White,
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 32.dp),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.player_audio_only),
                color = Color.White.copy(alpha = 0.7f),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

/**
 * VLC-style gestures:
 *  - tap: toggle controls, double-tap: play/pause
 *  - horizontal drag: live seek (120s per full swipe)
 *  - vertical drag: brightness (left half) / volume (right half)
 */
private suspend fun PointerInputScope.gestureLoop(
    controller: PlayerController,
    onSeek: (Long) -> Unit,
    onPlayPause: () -> Unit,
    onToggleControls: () -> Unit,
    brightness: () -> Float,
    onBrightness: (Float) -> Unit,
    volume: () -> Float,
    onVolume: (Float) -> Unit,
    onHintEnd: () -> Unit,
) {
    var lastTapTime = 0L
    awaitEachGesture {
        val down = awaitFirstDown()
        val startX = down.position.x
        val startY = down.position.y
        val isLeftSide = startX < size.width / 2
        var lastX = startX
        var lastY = startY
        var mode = 0 // 0 = tap, 1 = horizontal seek, 2 = vertical (brightness/volume)
        var dragAccum = 0f
        var vAccum = 0f
        var baseBrightness = 0.5f
        var baseVolume = 0f
        var baseCaptured = false
        var consumed = false
        val slop = 14f
        val widthPx = size.width.coerceAtLeast(1)
        val heightPx = size.height.coerceAtLeast(1)

        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull() ?: break
            if (change.changedToUpIgnoreConsumed()) {
                if (!consumed) {
                    val now = SystemClock.uptimeMillis()
                    if (now - lastTapTime < 300) {
                        onPlayPause()
                        lastTapTime = 0
                    } else {
                        lastTapTime = now
                        onToggleControls()
                    }
                }
                break
            }
            if (change.positionChanged()) {
                val dx = change.position.x - lastX
                val dy = change.position.y - lastY
                lastX = change.position.x
                lastY = change.position.y
                if (mode == 0 && (abs(dx) > slop || abs(dy) > slop)) {
                    mode = if (abs(dx) > abs(dy)) 1 else 2
                }
                when (mode) {
                    1 -> {
                        dragAccum += dx
                        val seekTarget =
                            controller.positionMs + (dragAccum / widthPx * 120_000f).toLong()
                        val target = seekTarget.coerceIn(0L, controller.durationMs.coerceAtLeast(0L))
                        onSeek(target)
                    }
                    2 -> {
                        if (!baseCaptured) {
                            baseBrightness = brightness()
                            baseVolume = volume()
                            baseCaptured = true
                        }
                        vAccum += dy
                        val delta = -vAccum / heightPx
                        val step = 0.05f
                        val stepped = (delta / step).toInt() * step
                        if (isLeftSide) {
                            onBrightness((baseBrightness + stepped).coerceIn(0.01f, 1f))
                        } else {
                            onVolume((baseVolume + stepped).coerceIn(0f, 1f))
                        }
                    }
                }
                consumed = true
                change.consume()
            }
        }
        onHintEnd()
    }
}

/** File details popup for the player: name, path, duration, resolution
 *  (video), size and modification date (local files only). */
@Composable
private fun PlayerInfoDialog(
    title: String,
    path: String?,
    url: String?,
    isVideo: Boolean,
    durationMs: Long,
    videoWidth: Int,
    videoHeight: Int,
    mediaInfo: MediaInfo.Info?,
    onDismiss: () -> Unit,
    fileSize: Long = 0,
    fileModified: Long = 0,
) {
    val local = path?.let { File(it) }?.takeIf { it.exists() }
    val displayPath = path ?: url ?: "—"
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.details_title)) },
        text = {
            // Scrollable so the details stay reachable in landscape (short height).
            Column(
                Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 4.dp),
            ) {
                DetailRow(stringResource(R.string.detail_name), title)
                DetailRow(stringResource(R.string.detail_path), displayPath)
                DetailRow(
                    stringResource(R.string.detail_duration),
                    if (durationMs > 0) Formats.duration(durationMs) else "—",
                )
                if (isVideo) {
                    // Resolution: prefer the live player size when the video
                    // opened; fall back to container metadata (MediaExtractor,
                    // no decoder needed) so files that fail to play still show
                    // their real resolution.
                    val rw = if (videoWidth > 0) videoWidth else mediaInfo?.width ?: 0
                    val rh = if (videoHeight > 0) videoHeight else mediaInfo?.height ?: 0
                    DetailRow(
                        stringResource(R.string.detail_resolution),
                        if (rw > 0 && rh > 0) "$rw × $rh" else "—",
                    )
                    DetailRow(
                        stringResource(R.string.detail_codec),
                        mediaInfo?.codec ?: "—",
                    )
                    DetailRow(
                        stringResource(R.string.detail_framerate),
                        mediaInfo?.frameRate?.let { "$it fps" } ?: "—",
                    )
                    DetailRow(
                        stringResource(R.string.detail_bitrate),
                        MediaInfo.bitrateText(mediaInfo?.bitrate) ?: "—",
                    )
                    if ((mediaInfo?.rotation ?: 0) > 0) {
                        DetailRow(
                            stringResource(R.string.detail_rotation),
                            "${mediaInfo?.rotation ?: 0}°",
                        )
                    }
                } else {
                    DetailRow(
                        stringResource(R.string.detail_samplerate),
                        mediaInfo?.samplerate?.let { "$it Hz" } ?: "—",
                    )
                    DetailRow(
                        stringResource(R.string.detail_bitrate),
                        MediaInfo.bitrateText(mediaInfo?.bitrate) ?: "—",
                    )
                    DetailRow(
                        stringResource(R.string.detail_channels),
                        mediaInfo?.channels?.let { "$it" } ?: "—",
                    )
                    DetailRow(
                        stringResource(R.string.detail_codec),
                        mediaInfo?.codec ?: "—",
                    )
                }
                DetailRow(
                    stringResource(R.string.detail_size),
                    when {
                        // Remote files: the original size travels with the
                        // intent; local files fall back to the file itself.
                        fileSize > 0 -> Formats.size(fileSize)
                        local != null -> Formats.size(local.length())
                        else -> "—"
                    },
                )
                DetailRow(
                    stringResource(R.string.detail_modified),
                    when {
                        fileModified > 0 ->
                            SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault())
                                .format(Date(fileModified))
                        local != null ->
                            SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault())
                                .format(Date(local.lastModified()))
                        else -> "—"
                    },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.btn_ok))
            }
        },
    )
}

@Composable
private fun DetailRow(label: String, value: String) {
    Column(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

/**
 * Audio + subtitle track selector. Track lists are read from the live player
 * state when the dialog opens; picking an item applies it immediately and
 * the dialog stays open so the user can compare tracks.
 */
@Composable
private fun TrackDialog(
    controller: PlayerController,
    onDismiss: () -> Unit,
) {
    val audioTracks = remember { controller.audioTracks() }
    val subtitleTracks = remember { controller.subtitleTracks() }
    // Local selection state so the check mark updates immediately on tap
    // (the controller's live state may lag by a beat on some devices).
    var currentAudio by remember { mutableStateOf(controller.currentAudioGroupIndex()) }
    var currentSubtitle by remember { mutableStateOf(controller.currentSubtitleGroupIndex()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.player_tracks_title)) },
        text = {
            Column(
                Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 4.dp),
            ) {
                Text(
                    stringResource(R.string.player_audio_group),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(bottom = 2.dp),
                )
                TrackOption(
                    label = stringResource(R.string.player_track_auto),
                    selected = currentAudio == null,
                    onClick = {
                        controller.resetAudioTrack()
                        currentAudio = null
                    },
                )
                audioTracks.forEach { (gi, label) ->
                    TrackOption(
                        label = label,
                        selected = currentAudio == gi,
                        onClick = {
                            controller.selectAudioTrack(gi)
                            currentAudio = gi
                        },
                    )
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    stringResource(R.string.player_subtitle_group),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(bottom = 2.dp),
                )
                TrackOption(
                    label = stringResource(R.string.player_track_off),
                    selected = currentSubtitle == null,
                    onClick = {
                        controller.disableSubtitles()
                        currentSubtitle = null
                    },
                )
                subtitleTracks.forEach { (gi, label) ->
                    TrackOption(
                        label = label,
                        selected = currentSubtitle == gi,
                        onClick = {
                            controller.selectSubtitleTrack(gi)
                            currentSubtitle = gi
                        },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.btn_ok))
            }
        },
    )
}

/** One selectable row inside [TrackDialog]; the active track shows a check. */
@Composable
private fun TrackOption(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodyMedium,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
        )
        if (selected) {
            Icon(
                Icons.Outlined.Check,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/** Renders the decoded in-stream subtitle cues over the video, bottom-centred
 *  with a translucent backdrop (VLC-style). Multiple simultaneous cues stack. */
@Composable
private fun SubtitleOverlay(lines: List<PlayerController.SubtitleLine>) {
    Column(
        Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Bottom,
    ) {
        lines.forEach { s ->
            Text(
                s.text,
                color = Color.White,
                fontSize = 19.sp,
                lineHeight = 26.sp,
                textAlign = TextAlign.Center,
                softWrap = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 1.dp),
                style = MaterialTheme.typography.bodyLarge.copy(
                    fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
                    shadow = androidx.compose.ui.graphics.Shadow(
                        offset = androidx.compose.ui.geometry.Offset(1f, 1f),
                        blurRadius = 2f,
                        color = Color.Black,
                    ),
                ),
            )
        }
    }
}
