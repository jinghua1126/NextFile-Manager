package com.nextfile.manager.image

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsIgnoringVisibility
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.nextfile.manager.R
import com.nextfile.manager.data.Preferences
import com.nextfile.manager.net.NetImageLoader
import com.nextfile.manager.ui.NextFileTheme
import com.nextfile.manager.ui.PanePalette
import com.nextfile.manager.ui.paneChip
import com.nextfile.manager.ui.paneSurface
import com.nextfile.manager.util.Formats
import com.nextfile.manager.util.PsdReader
import com.nextfile.manager.util.ThemeManager
import com.nextfile.manager.util.ThemeMode
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/** Upper zoom bound for pinch gestures: effectively unlimited. */
private const val MAX_ZOOM = 50f

/** Double-tap zoom-in level: a comfortable 2.5x instead of jumping to max. */
private const val DOUBLE_TAP_ZOOM = 3.2f

private val slideshowIntervals = listOf(2, 3, 5, 8, 10, 15)

/**
 * Full-screen image viewer, rewritten without a pager so every gesture is
 * explicit and deterministic:
 *  - one finger horizontal swipe: flip images (left = previous, right = next)
 *  - two fingers: pinch zoom up to MAX_ZOOM + pan (only way to zoom)
 *  - single tap: toggle controls / pause slideshow
 *  - slideshow mode with a selectable interval
 *  - the backdrop follows the app theme (system / light / dark) instead of being
 *    black everywhere: the light theme shows the accent-tinted paper, the dark
 *    theme the theme's own near-black step. Only the controls' fade mask is
 *    translucent; every other fill is opaque (see PanePalette).
 */
class ImageViewerActivity : ComponentActivity() {

    /**
     * The play URLs this screen was opened with. A cloud album mints one per
     * picture, and the proxy keeps each of them (and its SMB/WebDAV session
     * slot) for 30 idle minutes — closing the viewer has to hand them back,
     * otherwise browsing a few albums parks hundreds of dead streams.
     */
    private var openedPaths: List<String> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
        )
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        // Resolve the app theme once: the window backdrop has to be painted
        // before the first Compose frame, otherwise a forced light theme on a
        // dark device flashes black (which is exactly what the old hardcoded
        // black window background did).
        val accentId = Preferences.themeColor(this)
        val modeKey = Preferences.themeMode(this)
        window.setBackgroundDrawable(ColorDrawable(initialBackdrop(accentId, modeKey).toArgb()))
        val holder = consumeHolder()
        val paths = (holder.paths ?: intent.getStringArrayListExtra(EXTRA_PATHS)?.toList()
            ?: debugPaths?.let { ArrayList(it) })
            ?: arrayListOf()
        val pos = intent.getIntExtra(EXTRA_POSITION, holder.position)
        val titles = holder.titles
        openedPaths = paths
        setContent {
            NextFileTheme(accentId = accentId, modeKey = modeKey) {
                // Keep the window plate in step with the resolved scheme: the
                // area the Compose surface does not cover (and the transient
                // system bars) must not show a different colour than the photo
                // backdrop.
                val backdrop = paneSurface(0)
                LaunchedEffect(backdrop) {
                    this@ImageViewerActivity.window
                        .setBackgroundDrawable(ColorDrawable(backdrop.toArgb()))
                }
                ImageViewerScreen(
                    paths = paths,
                    initial = pos,
                    titles = titles,
                    sizes = holder.sizes,
                    modifieds = holder.modifieds,
                    onBack = { finish() },
                )
            }
        }
    }

    /**
     * Backdrop of the viewer for the *resolved* theme (system follows the
     * device's night mode), using the same derivation as the Compose side so
     * there is no visible jump between the window plate and the first frame.
     */
    private fun initialBackdrop(accentId: String, modeKey: String): Color {
        val dark = when (ThemeMode.fromKey(modeKey)) {
            ThemeMode.SYSTEM -> (resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            ThemeMode.LIGHT -> false
            ThemeMode.DARK -> true
        }
        return PanePalette.surface(ThemeManager.scheme(ThemeManager.accent(accentId), dark), 0)
    }

    override fun onDestroy() {
        try {
            WindowCompat.getInsetsController(window, window.decorView).show(
                WindowInsetsCompat.Type.systemBars()
            )
        } catch (_: Exception) {}
        // Local paths are ignored by releasePlayUrl; only proxy URLs match.
        openedPaths.forEach { com.nextfile.manager.net.NetStream.releasePlayUrl(it) }
        openedPaths = emptyList()
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_PATHS = "paths"
        private const val EXTRA_POSITION = "position"
        private const val EXTRA_TITLES = "titles"

        // Large path lists are handed over through this static holder instead
        // of the Intent binder payload. On some ROMs (Huawei etc.) a long
        // list in extras exceeds the transaction size limit and the activity
        // launch fails, which previously surfaced as "no app to open" and a
        // single-image fallback.
        @Volatile
        private var holderPaths: List<String>? = null
        @Volatile
        private var holderPosition: Int = 0
        @Volatile
        private var holderTitles: List<String>? = null
        @Volatile
        private var holderSizes: LongArray? = null
        @Volatile
        private var holderModifieds: LongArray? = null

        // Debug hooks read by the instrumentation test (no effect on release).
        @Volatile
        var debugZoom: Float = 1f
        @Volatile
        var debugIndex: Int = 0
        @Volatile
        var debugPaths: List<String>? = null

        /** sizes/modifieds carry the original file metadata for remote images
         *  (NetStream proxy URLs), so the detail dialog can show the real
         *  size and modification date like local files. */
        fun intent(
            context: Context,
            paths: List<String>,
            position: Int,
            titles: List<String>? = null,
            sizes: LongArray? = null,
            modifieds: LongArray? = null,
        ): Intent {
            holderPaths = paths
            holderPosition = position
            holderTitles = titles
            holderSizes = sizes
            holderModifieds = modifieds
            return Intent(context, ImageViewerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        private fun consumeHolder(): HolderData {
            // Read everything first, then clear: the previous version nulled
            // the arrays before constructing the result, so sizes/modifieds
            // (and titles) were always null and the detail dialog showed "—".
            val p = holderPaths
            val t = holderTitles
            val s = holderSizes
            val m = holderModifieds
            val pos = holderPosition
            holderPaths = null
            holderTitles = null
            holderSizes = null
            holderModifieds = null
            return HolderData(p, pos, t, s, m)
        }
    }

    private data class HolderData(
        val paths: List<String>?,
        val position: Int,
        val titles: List<String>?,
        val sizes: LongArray?,
        val modifieds: LongArray?,
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ImageViewerScreen(
    paths: List<String>,
    initial: Int,
    onBack: () -> Unit,
    titles: List<String>? = null,
    sizes: LongArray? = null,
    modifieds: LongArray? = null,
) {
    val n = paths.size
    // One backdrop / foreground pair for the whole screen, resolved from the
    // app theme: light themes show the accent paper, dark themes the theme's
    // near-black step (never a hardcoded #000000).
    val backdrop = paneSurface(0)
    val fg = MaterialTheme.colorScheme.onSurface
    val fgMuted = MaterialTheme.colorScheme.onSurfaceVariant
    var index by remember { mutableIntStateOf(initial.coerceIn(0, (n - 1).coerceAtLeast(0))) }
    var controlsVisible by rememberSaveable { mutableStateOf(true) }
    var slideshowOn by remember { mutableStateOf(false) }
    var slideshowInterval by remember { mutableIntStateOf(3) }
    var pickInterval by remember { mutableStateOf(false) }
    var showDetails by remember { mutableStateOf(false) }

    // One naming rule for every place a file name is shown. The path is not a
    // name: a cloud picture's "path" is our own proxy URL and ends in a random
    // play token, which is exactly what the slideshow bar used to print.
    fun displayName(i: Int): String {
        titles?.getOrNull(i)?.takeIf { it.isNotEmpty() }?.let { return it }
        val p = paths.getOrNull(i) ?: return ""
        if (p.startsWith("http")) return ""
        return p.substringAfterLast('/').substringBefore('?')
    }

    // Empty path list: show a message instead of rendering File(null).
    if (n == 0) {
        Box(
            Modifier.fillMaxSize().background(backdrop),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                stringResource(R.string.image_unable_preview),
                color = fgMuted,
            )
        }
        return
    }

    var zoomTarget by remember(index) { mutableFloatStateOf(1f) }
    var offsetX by remember(index) { mutableFloatStateOf(0f) }
    var offsetY by remember(index) { mutableFloatStateOf(0f) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    // Intrinsic size of the current picture, reported by ImagePage. The pan
    // limits have to follow the *painted* picture, not the screen: a portrait
    // photo on a landscape screen is much narrower than the box, and using the
    // box would let the finger drag far past the picture's edge without ever
    // counting as "at the edge".
    var imageW by remember(index) { mutableIntStateOf(0) }
    var imageH by remember(index) { mutableIntStateOf(0) }
    val zoom by androidx.compose.animation.core.animateFloatAsState(
        targetValue = zoomTarget,
        // Reset to fit (zoom <= 1f) uses a plain tween so the image does not
        // spring/overshoot (no bouncy "弹动" after double-tap reset or after
        // flipping to a new page). Pinch / double-tap zoom-in keeps the spring.
        animationSpec = if (zoomTarget <= 1f) {
            androidx.compose.animation.core.tween(durationMillis = 180)
        } else {
            androidx.compose.animation.core.spring(
                dampingRatio = 0.7f,
                stiffness = androidx.compose.animation.core.Spring.StiffnessMediumLow,
            )
        },
        label = "zoom",
    )

    // Slideshow timer: advance to the next image every N seconds, looping.
    LaunchedEffect(slideshowOn, index, slideshowInterval) {
        if (!slideshowOn || n < 2) return@LaunchedEffect
        delay(slideshowInterval * 1000L)
        if (!slideshowOn) return@LaunchedEffect
        index = (index + 1) % n
    }
    LaunchedEffect(slideshowOn) {
        if (slideshowOn) controlsVisible = false
    }

    Box(Modifier.fillMaxSize().background(backdrop)) {

        // ---- Current image (translated horizontally while swiping) ----
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            ImagePage(
                path = paths.getOrNull(index),
                onIntrinsicSize = { w, h -> imageW = w; imageH = h },
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = zoom
                        scaleY = zoom
                        translationX = offsetX + dragOffset
                        translationY = offsetY
                    },
            )
        }

        // ---- Gesture layer ----
        // One handler for zoom/pan *and* page flipping. It used to be three
        // stacked detectors (transform, single-finger swipe, taps), and the
        // swipe one had no idea about the zoom level: a zoomed-in picture was
        // panned by the transform detector with one finger *and* dragged
        // towards a page flip by the swipe detector at the same time, so any
        // single-finger drag inside a zoomed picture turned the page.
        //
        // Rules now, the same ones every gallery uses:
        //  * fit (zoom == 1): a horizontal drag moves the page and flips past
        //    22% of the width;
        //  * zoomed in: a single finger pans the picture. Only the part of the
        //    drag that the picture could not absorb — i.e. the finger already
        //    hit the left/right edge and kept going — counts towards a flip,
        //    so panning inside a zoomed picture can never change the page.
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(index, n) {
                    // Pan limits of the painted picture at the current zoom
                    // (fit inside the box, then scaled). Falls back to the box
                    // while the intrinsic size is still unknown.
                    fun maxPan(boxW: Float, boxH: Float): Pair<Float, Float> {
                        val w: Float
                        val h: Float
                        if (imageW > 0 && imageH > 0) {
                            val k = minOf(boxW / imageW, boxH / imageH)
                            w = imageW * k
                            h = imageH * k
                        } else {
                            w = boxW
                            h = boxH
                        }
                        return (zoomTarget - 1f) * w / 2f to (zoomTarget - 1f) * h / 2f
                    }
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        var totalDx = 0f      // fit mode: pending page drag
                        var overflowX = 0f    // zoomed: drag that went past an edge
                        var moved = false
                        var multiTouch = false
                        while (true) {
                            val ev = awaitPointerEvent()
                            val pressed = ev.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break

                            if (pressed.size >= 2) {
                                // Pinch / two-finger pan. Any pending page drag
                                // is dropped: this gesture is about the picture.
                                multiTouch = true
                                totalDx = 0f
                                dragOffset = 0f
                                moved = false
                                val zoomChange = ev.calculateZoom()
                                if (abs(zoomChange - 1f) > 0.001f) {
                                    zoomTarget = (zoomTarget * zoomChange).coerceIn(1f, MAX_ZOOM)
                                    ImageViewerActivity.debugZoom = zoomTarget
                                }
                                val pan = ev.calculatePan()
                                if (zoomTarget > 1f) {
                                    val (maxX, maxY) = maxPan(
                                        size.width.toFloat(),
                                        size.height.toFloat(),
                                    )
                                    offsetX = (offsetX + pan.x).coerceIn(-maxX, maxX)
                                    offsetY = (offsetY + pan.y).coerceIn(-maxY, maxY)
                                }
                                ev.changes.forEach { it.consume() }
                                continue
                            }

                            // A finger lifted from a pinch: the remaining one
                            // must not start a page drag.
                            if (multiTouch) continue

                            val change = ev.changes.first()
                            val dx = change.positionChange().x
                            val dy = change.positionChange().y
                            if (zoomTarget > 1f) {
                                // Pan the picture; remember only what could not
                                // be applied (the finger went past the edge).
                                val (maxX, maxY) = maxPan(
                                    size.width.toFloat(),
                                    size.height.toFloat(),
                                )
                                val wanted = offsetX + dx
                                val clamped = wanted.coerceIn(-maxX, maxX)
                                overflowX += wanted - clamped
                                offsetX = clamped
                                offsetY = (offsetY + dy).coerceIn(-maxY, maxY)
                                dragOffset = 0f
                                if (!moved && (abs(dx) > 10f || abs(dy) > 10f)) moved = true
                                if (moved) change.consume()
                            } else {
                                if (moved || abs(dx) > 10f) {
                                    totalDx += dx
                                    dragOffset = totalDx
                                    moved = true
                                    change.consume()
                                }
                            }
                        }

                        // The picture is back at rest either way: a flip resets
                        // it through remember(index), a rejected drag snaps back.
                        dragOffset = 0f
                        if (moved && n > 1) {
                            val threshold = if (zoomTarget > 1f) {
                                size.width * 0.14f
                            } else {
                                size.width * 0.22f
                            }
                            val travel = if (zoomTarget > 1f) overflowX else totalDx
                            if (travel < -threshold) {
                                // swipe left -> next image
                                index = (index + 1) % n
                                ImageViewerActivity.debugIndex = index
                            } else if (travel > threshold) {
                                // swipe right -> previous image
                                index = (index - 1 + n) % n
                                ImageViewerActivity.debugIndex = index
                            }
                        }
                        // Taps (single/double) are handled by the dedicated
                        // detectTapGestures layer below.
                    }
                }
                .pointerInput(index, n) {
                    detectTapGestures(
                        onDoubleTap = {
                            // Double tap: zoom to a comfortable 2.5x / reset to fit.
                            if (slideshowOn) slideshowOn = false
                            zoomTarget = if (zoomTarget > 1f) 1f else DOUBLE_TAP_ZOOM
                            offsetX = 0f
                            offsetY = 0f
                            ImageViewerActivity.debugZoom = zoomTarget
                        },
                        onTap = {
                            // Single tap: toggle controls (or stop slideshow).
                            if (slideshowOn) {
                                slideshowOn = false
                                controlsVisible = true
                            } else {
                                controlsVisible = !controlsVisible
                            }
                        },
                    )
                },
        )

        // ---- Top controls: back, title, page count, slideshow button ----
        AnimatedVisibility(visible = controlsVisible) {
            Box(Modifier.fillMaxWidth().align(Alignment.TopCenter)) {
                val current = paths.getOrNull(index)
                val title = displayName(index)
                Row(
                    Modifier
                        .fillMaxWidth()
                        // The system bars are hidden here, so `statusBarsPadding()`
                        // resolves to 0 and the bar would sit on the very top
                        // edge — on a full-screen screenshot that strip *is* the
                        // picture's own status bar. IgnoringVisibility keeps the
                        // real inset, and putting it before the background means
                        // the fade starts below that strip as well: the top of
                        // the picture is never covered. The picture itself still
                        // fills the whole screen.
                        .windowInsetsPadding(WindowInsets.statusBarsIgnoringVisibility)
                        .background(
                            // The one translucent fill in this screen: the bar
                            // sits on an arbitrary photo, so it fades into the
                            // backdrop instead of drawing a hard plate. Using
                            // the backdrop colour keeps it "the UI easing out of
                            // the picture" in both the light and dark theme.
                            Brush.verticalGradient(
                                listOf(backdrop.copy(alpha = 0.94f), backdrop.copy(alpha = 0f))
                            )
                        )
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = null,
                            tint = fg,
                        )
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            title,
                            color = fg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.titleMedium,
                        )
                        if (current != null && !current.startsWith("http")) {
                            Text(
                                current,
                                color = fgMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                    Text(
                        "${index + 1} / $n",
                        color = fg,
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(horizontal = 6.dp),
                    )
                    IconButton(onClick = { showDetails = true }) {
                        Icon(
                            Icons.Outlined.Info,
                            contentDescription = stringResource(R.string.details_title),
                            tint = fg,
                        )
                    }
                    IconButton(onClick = {
                        if (slideshowOn) {
                            slideshowOn = false
                            controlsVisible = true
                        } else {
                            pickInterval = true
                        }
                    }) {
                        Icon(
                            if (slideshowOn) Icons.Outlined.Pause
                            else Icons.Outlined.PlayArrow,
                            contentDescription = null,
                            tint = fg,
                        )
                    }
                }
            }
        }

        if (slideshowOn) {
            // Name from the same source as the header, plus a counter: during a
            // slideshow "which of these am I on" is the useful question.
            //
            // Two lines rather than one string, because a single ellipsised
            // line cuts at the *end* — a long file name would swallow the
            // counter and the interval, i.e. exactly the part that must stay
            // readable. The name may be shortened; the position may not.
            val label = displayName(index)
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 14.dp)
                    // Opaque chip: the caption must stay legible over any photo
                    // and must not pick up whatever is behind it (the old fill
                    // was black at 55% alpha).
                    .background(paneChip(), RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (label.isNotEmpty()) {
                    Text(
                        label,
                        color = fg,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    "${index + 1}/$n · ${slideshowInterval}s",
                    color = fg,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }

        if (!slideshowOn) {
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 18.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                repeat(n.coerceAtMost(12)) { i ->
                    val active = i == index
                    Box(
                        Modifier
                            .size(if (active) 8.dp else 6.dp)
                            .background(
                                // Opaque: the inactive dot is the backdrop
                                // blended toward the foreground, not a
                                // translucent white that changes with the photo.
                                if (active) fg else lerp(backdrop, fg, 0.40f),
                                RoundedCornerShape(50),
                            ),
                    )
                }
            }
        }
    }

    if (showDetails) {
        ImageInfoDialog(
            path = paths.getOrNull(index),
            name = displayName(index),
            fileSize = sizes?.getOrNull(index),
            fileModified = modifieds?.getOrNull(index),
            onDismiss = { showDetails = false },
        )
    }

    if (pickInterval) {
        AlertDialog(
            onDismissRequest = { pickInterval = false },
            title = { Text(stringResource(R.string.image_slideshow_interval)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    slideshowIntervals.forEach { sec ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    slideshowInterval = sec
                                    pickInterval = false
                                    slideshowOn = true
                                }
                                .padding(vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "$sec ${stringResource(R.string.image_slideshow_seconds)}",
                                style = MaterialTheme.typography.bodyLarge,
                                modifier = Modifier.weight(1f),
                            )
                            if (sec == slideshowInterval) {
                                Text(
                                    stringResource(R.string.image_slideshow_active),
                                    color = MaterialTheme.colorScheme.primary,
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { pickInterval = false }) {
                    Text(stringResource(R.string.btn_cancel))
                }
            },
        )
    }
}

@Composable
private fun ImagePage(
    path: String?,
    modifier: Modifier = Modifier,
    onIntrinsicSize: (Int, Int) -> Unit = { _, _ -> },
) {
    val isRemote = path?.startsWith("http") == true
    val isPsd = path?.endsWith(".psd", ignoreCase = true) == true
    // Same backdrop as the screen around it: a picture smaller than the screen
    // must not show a differently-coloured letterbox.
    val backdrop = paneSurface(0)
    val fgMuted = MaterialTheme.colorScheme.onSurfaceVariant
    // Remote pictures come from our own 127.0.0.1 proxy, which has to be
    // reached with NO_PROXY — the same trap that made every cloud thumbnail
    // fail while the album listing itself worked.
    val remoteContext = LocalContext.current
    val remoteLoader = if (isRemote) {
        remember { NetImageLoader.full(remoteContext) }
    } else {
        null
    }
    var bitmap by remember(path) { mutableStateOf<Bitmap?>(null) }
    var bitmapFailed by remember(path) { mutableStateOf(false) }
    var coilFailed by remember(path) { mutableStateOf(false) }

    // Painted size is what the pan limits must follow (see the gesture layer).
    LaunchedEffect(bitmap) {
        bitmap?.let { onIntrinsicSize(it.width, it.height) }
    }

    // PSD files are decoded by the dedicated reader (Coil cannot decode them).
    LaunchedEffect(path) {
        if (path == null || !isPsd) return@LaunchedEffect
        val result = withContext(Dispatchers.IO) { PsdReader.decode(File(path)) }
        bitmap = result
        bitmapFailed = result == null
    }

    // BitmapFactory fallback after Coil fails (exotic encodings / oversized).
    LaunchedEffect(path, coilFailed) {
        if (path == null || !coilFailed || isPsd) return@LaunchedEffect
        val result = withContext(Dispatchers.IO) { decodeSampled(File(path)) }
        bitmap = result
        bitmapFailed = result == null
    }

    Box(
        modifier.background(backdrop),
        contentAlignment = Alignment.Center,
    ) {
        when {
            isRemote -> coil.compose.SubcomposeAsyncImage(
                model = path,
                imageLoader = remoteLoader!!,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
                onSuccess = { s ->
                    val d = s.result.drawable
                    onIntrinsicSize(d.intrinsicWidth, d.intrinsicHeight)
                },
                // No spinner: the backdrop is shown while loading.
                error = {
                    Text(
                        stringResource(R.string.image_unable_preview),
                        color = fgMuted,
                    )
                },
            )
            bitmap != null -> Image(
                bitmap = bitmap!!.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
            isPsd && bitmapFailed -> Text(
                stringResource(R.string.image_unable_preview),
                color = fgMuted,
            )
            else -> {
                // Local non-PSD images load through Coil first: it handles
                // EXIF rotation, in-sample downscaling, GIF and more formats
                // than a raw BitmapFactory call. On failure the fallback
                // LaunchedEffect above tries BitmapFactory once more.
                coil.compose.SubcomposeAsyncImage(
                    model = File(path),
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                    onSuccess = { s ->
                        val d = s.result.drawable
                        onIntrinsicSize(d.intrinsicWidth, d.intrinsicHeight)
                    },
                    onError = { coilFailed = true },
                    error = {
                        if (bitmapFailed) {
                            Text(
                                stringResource(R.string.image_unable_preview),
                                color = fgMuted,
                            )
                        }
                    },
                )
            }
        }
    }
}

private fun decodeSampled(f: File): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(f.absolutePath, bounds)
    var sample = 1
    val maxDim = 4096
    while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) {
        sample *= 2
    }
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return try {
        BitmapFactory.decodeFile(f.absolutePath, opts)
    } catch (e: OutOfMemoryError) {
        null
    }
}

/** Image details popup: name, path, pixel size, EXIF camera info, file size
 *  and modification date. Remote (http) images resolve pixel size and EXIF
 *  by downloading the file head through the local proxy (same data the
 *  audio/video details read from their streams); size/modified stay local-only,
 *  matching the player's detail dialog. */
@Composable
private fun ImageInfoDialog(
    path: String?,
    onDismiss: () -> Unit,
    name: String = "",
    fileSize: Long? = null,
    fileModified: Long? = null,
) {
    val context = LocalContext.current
    val isRemote = path?.startsWith("http") == true
    val local = if (!isRemote) path?.let { File(it) }?.takeIf { it.exists() } else null
    // For remote images download the first 512 KB (EXIF + resolution headers
    // live near the start) into cache and parse it like a local file. The fetch
    // goes through the same NO_PROXY client as the picture itself: this dialog
    // talks to the loopback proxy, and HttpURLConnection would hand that request
    // to the system proxy whenever a VPN is up.
    var remoteHead by remember(path) { mutableStateOf<File?>(null) }
    LaunchedEffect(path) {
        if (!isRemote || path == null) return@LaunchedEffect
        remoteHead = withContext(Dispatchers.IO) {
            try {
                val bytes = com.nextfile.manager.net.NetImageLoader.headBytes(path) ?: return@withContext null
                val f = File(context.cacheDir, "imghead_${path.hashCode()}.bin")
                f.writeBytes(bytes)
                if (f.length() > 0) f else null
            } catch (e: Exception) {
                null
            }
        }
    }
    val infoFile = if (!isRemote) local else remoteHead
    val dims = remember(infoFile?.absolutePath) {
        if (infoFile != null) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            try {
                BitmapFactory.decodeFile(infoFile.absolutePath, bounds)
                if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                    "${bounds.outWidth} × ${bounds.outHeight}"
                } else null
            } catch (e: Exception) {
                null
            }
        } else null
    }
    var exif by remember(infoFile?.absolutePath) { mutableStateOf<ExifData?>(null) }
    LaunchedEffect(infoFile?.absolutePath) {
        exif = if (infoFile != null) withContext(Dispatchers.IO) {
            try {
                val e = ExifInterface(infoFile.absolutePath)
                ExifData(
                    model = e.getAttribute(ExifInterface.TAG_MODEL),
                    fnumber = e.getAttribute(ExifInterface.TAG_F_NUMBER),
                    exposure = e.getAttribute(ExifInterface.TAG_EXPOSURE_TIME),
                    iso = e.getAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS)
                        ?: e.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY),
                    focal = e.getAttribute(ExifInterface.TAG_FOCAL_LENGTH),
                    taken = e.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL),
                )
            } catch (e: Exception) {
                null
            }
        } else null
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.details_title)) },
        text = {
            // Scrollable so the details stay reachable on short screens/landscape.
            Column(
                Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(vertical = 4.dp),
            ) {
                DetailRow(
                    stringResource(R.string.detail_name),
                    name.ifEmpty {
                        // Local files carry their own name in the path; a remote
                        // path is a proxy URL and must not stand in for one.
                        if (isRemote) "—"
                        else path?.substringAfterLast('/')?.substringBefore('?') ?: "—"
                    },
                )
                // The local proxy address of a cloud file is an implementation
                // detail (and ends in a one-shot token): hide the row rather
                // than show something meaningless outside the app.
                if (!isRemote) DetailRow(stringResource(R.string.detail_path), path ?: "—")
                DetailRow(stringResource(R.string.detail_resolution), dims ?: "—")
                exif?.model?.takeIf { it.isNotBlank() }?.let {
                    DetailRow(stringResource(R.string.detail_camera), it)
                }
                exif?.fnumber?.takeIf { it.isNotBlank() }?.let {
                    DetailRow(stringResource(R.string.detail_aperture), "f/$it")
                }
                exif?.exposure?.takeIf { it.isNotBlank() }?.let {
                    DetailRow(stringResource(R.string.detail_shutter), "${it}s")
                }
                exif?.iso?.takeIf { it.isNotBlank() }?.let {
                    DetailRow(stringResource(R.string.detail_iso), it)
                }
                exif?.focal?.takeIf { it.isNotBlank() }?.let {
                    DetailRow(stringResource(R.string.detail_focal), "${it}mm")
                }
                exif?.taken?.takeIf { it.isNotBlank() }?.let {
                    DetailRow(stringResource(R.string.detail_taken), formatExifDate(it))
                }
                DetailRow(
                    stringResource(R.string.detail_size),
                    when {
                        // Remote files: the original size travels with the
                        // intent; local files fall back to the file itself.
                        fileSize != null && fileSize > 0 -> Formats.size(fileSize)
                        local != null -> Formats.size(local.length())
                        else -> "—"
                    },
                )
                DetailRow(
                    stringResource(R.string.detail_modified),
                    when {
                        fileModified != null && fileModified > 0 ->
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

private data class ExifData(
    val model: String?,
    val fnumber: String?,
    val exposure: String?,
    val iso: String?,
    val focal: String?,
    val taken: String?,
)

/** EXIF DATETIME_ORIGINAL uses colon separators ("2026:10:22 14:30:00");
 *  reformat to the app's year/month/day style. Falls back to the raw value. */
private fun formatExifDate(raw: String): String = try {
    val parser = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US)
    val formatter = SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault())
    formatter.format(parser.parse(raw))
} catch (e: Exception) {
    raw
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
