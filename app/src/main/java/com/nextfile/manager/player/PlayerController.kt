package com.nextfile.manager.player

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.view.TextureView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp4.Mp4Extractor
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import com.nextfile.manager.data.Preferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Player backed by AndroidX Media3 / ExoPlayer: a small pure-Java engine that
 * uses the platform MediaCodec decoders. Keeps the APK tiny (no bundled
 * FFmpeg) while playing the mainstream formats (mp4/mkv/webm/ts,
 * h264/hevc/mpeg4, aac/mp3/flac/opus/vorbis/...) that devices support.
 *
 * Remote files stream through the local NetStream HTTP proxy
 * (http://127.0.0.1:<port>/play/<token>), which honours Range requests so
 * seeking works; the load control below keeps a generous buffer so slow
 * WebDAV/SMB sources do not stall playback.
 */
@UnstableApi
class PlayerController(
    private val context: Context,
    private val path: String?,
    items: List<Uri>,
    startIndex: Int,
    requestHeaders: Map<String, String> = emptyMap(),
    private val isVideo: Boolean = false,
) {

    /** UI-facing event stream; PlayerScreen subscribes through [events]. */
    interface Events {
        fun onPlayingChanged(playing: Boolean)
        fun onReady(durationMs: Long, positionMs: Long)
        fun onVideoSizeChanged(w: Int, h: Int, pixelRatio: Float)
        fun onPosition(durationMs: Long, positionMs: Long)
        fun onError(msg: String?)
    }

    var events: Events? = null

    val player: ExoPlayer

    private val uris: List<Uri> = items
    private var repeatMode = 0 // 0 none, 1 all, 2 one
    private var retried = false

    /** Data-source factory shared by the normal and the fallback source factories. */
    private lateinit var dataSourceFactory: DefaultDataSource.Factory

    /** Builds the same playlist but with MP4 edit lists ignored; see [startStallWatch]. */
    private lateinit var ignoreEditListFactory: DefaultMediaSourceFactory

    /** The edit-list fallback must run at most once: afterwards every item in the
     *  playlist already comes from [ignoreEditListFactory]. */
    private var editListFixTried = false
    private var stallWatchJob: Job? = null

    private val controllerScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var finishWatchJob: Job? = null

    /** Latest decoded subtitle cues. Media3 1.4+ delivers them through the
     *  Player.Listener.onCues callback — without a registered consumer the text
     *  is dropped, so this snapshot is what the Compose overlay polls. */
    @Volatile
    private var cues: List<Cue> = emptyList()

    /** Plain-text subtitle line with optional layout hints for the overlay. */
    data class SubtitleLine(val text: String, val line: Float, val position: Float)

    /** Current subtitle lines as plain text (called from the UI thread). */
    fun subtitleLines(): List<SubtitleLine> =
        cues.mapNotNull { cue ->
            val t = cue.text?.toString()?.trim()
            if (t.isNullOrEmpty()) return@mapNotNull null
            // Cue.DIMENSION_UNSET equals Float.MIN_VALUE, so a range check
            // doubles as the "not set" test (works across media3 versions).
            val l = if (cue.line in 0f..1f) cue.line else -1f
            val p = if (cue.position in 0f..1f) cue.position else 0.5f
            SubtitleLine(t, l, p)
        }

    /** Current video size reported by the player (0,0 until known).
     *  Rotation metadata (90/270, common for phone-shot videos) is applied:
     *  the display aspect is the decoded size after the rotation. */
    val videoSize: Pair<Int, Int>
        get() {
            val v = player.videoSize
            if (v.width <= 0 || v.height <= 0) return (0 to 0)
            val rotated = v.unappliedRotationDegrees == 90 || v.unappliedRotationDegrees == 270
            return if (rotated) (v.height to v.width) else (v.width to v.height)
        }

    /** Pixel aspect ratio (non-square pixels, e.g. 720x576 DVDs). Falls back to 1. */
    val videoPixelRatio: Float
        get() {
            val r = player.videoSize.pixelWidthHeightRatio
            return if (r > 0f && r.isFinite()) r else 1f
        }

    private val playerListener: Player.Listener by lazy {
        object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                events?.onPlayingChanged(playing)
                if (playing) {
                    // Watch for the end of the current item while playing with
                    // repeat off: intercept ~250ms BEFORE it ends so Media3
                    // never auto-advances to the next file (which would flash
                    // the next video then jump back).
                    if (repeatMode == 0) startFinishWatch()
                    events?.onReady(durationMs, positionMs)
                } else {
                    stopFinishWatch()
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_READY -> {
                        events?.onReady(durationMs, positionMs)
                        // Fallback for players that never fire onVideoSizeChanged:
                        // read the size directly so auto-rotate still works.
                        val (w, h) = videoSize
                        if (w > 0 && h > 0) events?.onVideoSizeChanged(w, h, videoPixelRatio)
                    }
                    Player.STATE_ENDED -> {
                        if (repeatMode == 0) {
                            events?.onPlayingChanged(false)
                            // Playback finished: pause and return to 0:00. It must
                            // stay PAUSED (not resume), otherwise it looks like
                            // the video is looping.
                            pauseAtStart()
                        }
                    }
                    else -> {}
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    // Apply rotation metadata so the display aspect is correct
                    // for phone-shot (rotated) videos.
                    val rotated = videoSize.unappliedRotationDegrees == 90 || videoSize.unappliedRotationDegrees == 270
                    val w = if (rotated) videoSize.height else videoSize.width
                    val h = if (rotated) videoSize.width else videoSize.height
                    val pr = videoSize.pixelWidthHeightRatio
                    events?.onVideoSizeChanged(w, h, if (pr > 0f && pr.isFinite()) pr else 1f)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                // Transient failures (slow network proxy hiccups, codec cold
                // start) deserve one automatic retry before we give up.
                if (!retried) {
                    retried = true
                    if (retryPrepare()) return
                }
                val sb = StringBuilder()
                sb.append(context.getString(com.nextfile.manager.R.string.player_error))
                sb.append("\n(").append(error.errorCodeName).append(") ").append(error.message ?: "")
                com.nextfile.manager.net.NetStream.lastOpenError?.let { sb.append("\n[").append(it).append("]") }
                sb.append("\n[").append(com.nextfile.manager.net.NetStream.proxyStatus).append("]")
                uris.firstOrNull()?.let { sb.append("\n[uri=").append(it).append("]") }
                events?.onError(sb.toString())
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                // A different file can hit the edit-list stall even when the
                // previous one played fine, and the watchdog stops itself as
                // soon as playback starts — so arm it again for every new item.
                if (!editListFixTried) startStallWatch()
                // A media item finished by itself (AUTO) must NOT auto-advance
                // to the next file: return to the finished item at 0:00 and
                // stay paused, exactly like the user asked.
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && repeatMode == 0) {
                    stopAutoAdvance()
                    events?.onPlayingChanged(false)
                }
                events?.onReady(durationMs, positionMs)
            }

            override fun onTracksChanged(tracks: Tracks) {
                events?.onReady(durationMs, positionMs)
            }

            override fun onCues(cues: List<Cue>) {
                this@PlayerController.cues = cues
            }
        }
    }

    init {
        // Fast start: begin playback as soon as ~2s are buffered so slow
        // WebDAV/SMB/FTP streams don't sit in BUFFERING for 5+ seconds.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                10_000,          // minBufferMs: keep 10s buffered ahead
                60_000,          // maxBufferMs: stop buffering at 60s ahead
                2_000,           // bufferForPlaybackMs: start after 2s
                8_000,           // bufferForPlaybackAfterRebufferMs: 8s after a stall
            )
            .build()
        // Long data-source timeouts for the local streaming proxy: the proxy
        // blocks while a slow SMB/WebDAV/FTP source delivers its first bytes,
        // and the Media3 default 8s read timeout used to abort those loads.
        // OkHttp backend + Proxy.NO_PROXY: the loopback connection to
        // 127.0.0.1 must NEVER go through a system HTTP proxy (the previous
        // HttpURLConnection backend could be hijacked, failing every remote
        // stream with ERROR_CODE_IO_NETWORK_CONNECTION_FAILED).
        val okHttp = OkHttpClient.Builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
        val httpFactory = OkHttpDataSource.Factory(okHttp)
        // Composite source: file:// content uses the platform data source
        // (a pure http factory cannot open local files), while http(s) —
        // i.e. the local NetStream proxy for SMB/WebDAV/FTP — uses the long
        // timeout factory above.
        dataSourceFactory = DefaultDataSource.Factory(context, httpFactory)
        // Same data source, but the MP4 parser is told to ignore edit lists:
        // some recordings trim their priming frames there, and honouring the
        // trim makes Media3 start on a non-keyframe and skip forward to the
        // next sync sample (minutes away on a slide-show recording). Only used
        // by the stall fallback so normal files keep their exact timing.
        ignoreEditListFactory = DefaultMediaSourceFactory(
            context,
            DefaultExtractorsFactory()
                .setMp4ExtractorFlags(Mp4Extractor.FLAG_WORKAROUND_IGNORE_EDIT_LISTS),
        ).setDataSourceFactory(dataSourceFactory)
        // Decoder fallback: if the platform hardware decoder refuses a stream
        // (e.g. unusually low frame rates from PPT/slideshow exports, non
        // standard audio sample rates), Media3 retries with a software
        // decoder when one is available.
        val renderersFactory = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
        // Decide the parser *before* the first frame is requested. An MP4 whose
        // edit list would bury the first decodable frame can be spotted from its
        // sample tables in a handful of reads — for a local file here, for a
        // streamed one in the caller (which probes through the proxy and stores
        // the verdict, so this lookup is a memory read). Either way playback
        // starts on frame 0 instead of first proving it is stuck, which is what
        // the stall watchdog below still has to do when a probe was not possible
        // (slow share, container the probe does not understand, next playlist item).
        val firstIndex = startIndex.coerceIn(0, (uris.size - 1).coerceAtLeast(0))
        val startsOnTrap = isKnownTrap(uris.getOrNull(firstIndex)) ||
            Mp4EditList.stallsOnEditList(uris.getOrNull(firstIndex))
        player = ExoPlayer.Builder(context)
            .setRenderersFactory(renderersFactory)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(
                if (startsOnTrap) ignoreEditListFactory
                else DefaultMediaSourceFactory(context).setDataSourceFactory(dataSourceFactory)
            )
            .build()
        // The whole playlist already comes from the tolerant parser, so the
        // watchdog has nothing to switch and must not restart a playing file.
        editListFixTried = startsOnTrap
        // A playlist is loaded (all sibling audio/video files), but finished
        // items must NOT auto-advance: playback stops at 0:00, paused.
        player.repeatMode = Player.REPEAT_MODE_OFF

        val mediaItems = uris.map { uri ->
            MediaItem.Builder().setUri(uri).build()
        }
        player.setMediaItems(mediaItems, firstIndex, 0L)
        player.addListener(playerListener)
        player.prepare()
        player.play()
        startStallWatch()
    }

    /**
     * Recovers from MP4s whose edit list stops the player before its first frame.
     *
     * Recordings produced from slides (the "lecture capture" pattern: 3 fps, a
     * keyframe only when the slide changes) often carry an edit list trimming the
     * encoder's priming frames off the video track — `elst.media_time` = two
     * frames here. Media3 honours that trim, drops the two samples, and then
     * cannot start decoding on the following non-keyframe samples, so it jumps
     * forward to the next sync sample. With keyframes minutes apart the video
     * renderer waits minutes for its first frame; the player never leaves
     * BUFFERING, the position stays at 0:00, no audio comes out, and no error is
     * ever raised — while the duration is already known from the container, so
     * the UI looks "loaded but frozen".
     *
     * Ignoring edit lists makes the extractor start at the first chunk instead.
     * Verified on a real affected file with Mp4Extractor 1.4.1 (the version this
     * app ships): first video sample 82.667s / not decodable -> 0.000s / keyframe.
     *
     * Applied only when the player is demonstrably stuck, because a trim is
     * occasionally genuine audio/video sync information worth keeping.
     */
    private fun startStallWatch() {
        stallWatchJob?.cancel()
        stallWatchJob = controllerScope.launch {
            val watchStart = SystemClock.elapsedRealtime()
            var stuckSince = 0L
            while (isActive) {
                // Once the first frame has been rendered the container cannot
                // stall us at 0:00 any more, and the watchdog has nothing left
                // to watch for — stop instead of polling for two hours.
                if (player.playbackState == Player.STATE_READY || player.isPlaying) return@launch
                if (SystemClock.elapsedRealtime() - watchStart > 60_000) return@launch
                // Local files, plus files this app itself streams through the
                // NetStream proxy: for those the bytes are on a LAN share, but
                // the *container* is exactly the kind of file that can stall
                // for the edit-list reason, so excluding them left every
                // network lecture stuck at 0:00 while the local copy played.
                // A genuinely slow source is still protected by the longer
                // threshold: the proxy may need a few seconds to deliver the
                // tail of a big MP4 and the first frame after it.
                val uri = uris.getOrNull(player.currentMediaItemIndex)
                val local = uri?.scheme == null || uri.scheme == "file"
                val viaProxy = !local && com.nextfile.manager.net.NetStream.isPlayUrl(uri)
                val eligible = local || viaProxy
                // Time-based limits: the only evidence available for a stream
                // that cannot be inspected beforehand.
                val stallMs = if (local) 2_500L else 6_000L
                // `duration > 0` is the discriminator: the trap only exists
                // after the container has been parsed (the duration is known,
                // the timeline is seekable) and yet no frame ever arrives. A
                // file that is merely slow to open still reports no duration,
                // so it is left alone instead of being restarted under the
                // user's feet.
                val stuck = eligible && !editListFixTried && player.playWhenReady &&
                    player.duration > 0 &&
                    player.playbackState == Player.STATE_BUFFERING &&
                    player.currentPosition <= 0L
                if (stuck) {
                    val now = SystemClock.elapsedRealtime()
                    if (stuckSince == 0L) {
                        stuckSince = now
                    } else {
                        // Second, much earlier signal: while the trap is in
                        // effect the extractor happily reads on (it is looking
                        // for a sync sample) so more than a second of media is
                        // queued, while the renderers still cannot start. A
                        // genuinely slow file or share stays far below that, so
                        // waiting the full timeout is only needed when nothing
                        // has been buffered — which also keeps a slow disk from
                        // being mistaken for the trap and restarted.
                        val waited = now - stuckSince
                        val bufferedAhead = player.totalBufferedDuration >= 1_500_000L
                        if (waited >= stallMs || (bufferedAhead && waited >= 900L)) {
                            applyEditListWorkaround()
                            return@launch
                        }
                    }
                } else {
                    stuckSince = 0L
                }
                delay(250)
            }
        }
    }

    /** Rebuilds the whole playlist through [ignoreEditListFactory]. */
    private fun applyEditListWorkaround() {
        editListFixTried = true
        // Remember it: the next time this file is opened the tolerant parser is
        // chosen up front, so it plays immediately instead of spending the
        // watchdog's timeout proving the same thing again.
        rememberTrap(uris.getOrNull(player.currentMediaItemIndex))
        // Recorded, not shown: the switch is a fallback that saved playback, so
        // interrupting a video the user just opened with a toast only ever
        // looked like a fault. The line is still one `adb logcat -s
        // NextFilePlayer` away when a file needs diagnosing.
        android.util.Log.w(
            "NextFilePlayer",
            "edit-list fallback: " + (trapKey(uris.getOrNull(player.currentMediaItemIndex)) ?: "?"),
        )
        val index = player.currentMediaItemIndex.coerceIn(0, (uris.size - 1).coerceAtLeast(0))
        val sources: List<MediaSource> = uris.map { uri ->
            ignoreEditListFactory.createMediaSource(MediaItem.Builder().setUri(uri).build())
        }
        player.setMediaSources(sources, index, 0L)
        player.prepare()
        player.play()
    }

    /**
     * Stable identity of the file for the compatibility memory.
     *
     * A remote file is played through `http://host:port/play/<token>`, and the
     * token is new on every open — storing the URI would therefore never match
     * a second time and every playback would pay for the switch again (which
     * is exactly what a repeated "compatibility" toast looked like). For those
     * URLs the key is the share path behind the token.
     */
    private fun trapKey(uri: Uri?): String? {
        val raw = uri?.toString() ?: return null
        return com.nextfile.manager.net.NetStream.stableKey(raw) ?: raw
    }

    /** Files that already needed the tolerant parser, remembered across sessions. */
    private fun isKnownTrap(uri: Uri?): Boolean = EditListMemory.isTrap(context, trapKey(uri))

    private fun rememberTrap(uri: Uri?) = EditListMemory.remember(context, trapKey(uri))

    /** Attaches the video output to a Compose-hosted TextureView. */
    fun attachVideo(textureView: TextureView) {
        player.setVideoTextureView(textureView)
    }

    /** Returns to the start (0:00) when playback finishes, staying paused. */
    private fun pauseAtStart() {
        player.pause()
        player.seekTo(0)
    }

    /** When an item finishes by itself, go back to it at 0:00 and stay paused. */
    private fun stopAutoAdvance() {
        player.pause()
        val idx = player.currentMediaItemIndex
        if (idx > 0) player.seekTo(idx - 1, 0L)
    }

    /** Polls the playhead while playing (repeat off) and stops ~100ms before
     *  the end. The final frame stays visible for a short moment, then the
     *  playhead returns to 0:00 paused. Media3 therefore never performs the
     *  automatic transition to the next item — no flicker, no auto-next —
     *  while the very last second of the video is still shown. */
    private fun startFinishWatch() {
        stopFinishWatch()
        finishWatchJob = controllerScope.launch {
            while (isActive) {
                if (!player.isPlaying) break
                val d = player.duration
                val p = player.currentPosition
                if (d != C.TIME_UNSET && d > 0 && p >= d - 100) {
                    player.pause()
                    events?.onPlayingChanged(false)
                    // Hold the final frame briefly, then go back to 0:00 paused
                    // (the user asked for "back to start", not looping). The
                    // delay also lets the UI settle on the last frame instead
                    // of snapping the progress bar to zero instantly.
                    delay(250)
                    player.seekTo(0)
                    break
                }
                delay(100)
            }
        }
    }

    private fun stopFinishWatch() {
        finishWatchJob?.cancel()
        finishWatchJob = null
    }

    val isPlaying: Boolean get() = player.isPlaying
    val positionMs: Long get() = player.currentPosition.coerceAtLeast(0)
    val durationMs: Long get() = player.duration.takeIf { it != C.TIME_UNSET }?.coerceAtLeast(0) ?: 0L

    fun playPause() {
        if (player.isPlaying) player.pause() else player.play()
    }

    /** Explicit pause, for callers that must not toggle (audio focus loss). */
    fun pause() {
        if (player.isPlaying) player.pause()
    }

    fun play() {
        if (!player.isPlaying) player.play()
    }

    fun seekTo(posMs: Long) {
        player.seekTo(posMs.coerceIn(0, durationMs.coerceAtLeast(0)))
        events?.onPosition(durationMs, positionMs)
    }

    fun setSpeed(f: Float) {
        try {
            player.setPlaybackSpeed(f.coerceIn(0.25f, 4f))
        } catch (e: Exception) {
            // speed unsupported for this media; keep the UI in sync anyway
        }
    }

    fun cycleRepeat(): Int {
        repeatMode = (repeatMode + 1) % 3
        player.repeatMode = when (repeatMode) {
            1 -> Player.REPEAT_MODE_ALL
            2 -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        return repeatMode
    }

    /** Manual "retry" button: clears the error state and re-prepares. */
    fun retry() {
        retried = false
        retryPrepare()
    }

    /** Re-prepares the player from its current position; true on success. */
    private fun retryPrepare(): Boolean = try {
        player.prepare()
        player.play()
        true
    } catch (e: Exception) {
        false
    }

    fun next(): Boolean {
        if (!player.hasNextMediaItem()) return false
        player.seekToNextMediaItem()
        return true
    }

    fun previous(): Boolean {
        if (!player.hasPreviousMediaItem()) return false
        player.seekToPreviousMediaItem()
        return true
    }

    fun hasNext(): Boolean = player.hasNextMediaItem()
    fun hasPrevious(): Boolean = player.hasPreviousMediaItem()

    /** Returns (group index, display label) for each audio track group. */
    fun audioTracks(): List<Pair<Int, String>> {
        val result = mutableListOf<Pair<Int, String>>()
        player.currentTracks.groups.forEachIndexed { gi, group ->
            if (group.type == C.TRACK_TYPE_AUDIO) {
                val f = group.mediaTrackGroup.getFormat(0)
                val label = f.label
                    ?: f.language?.let { "Track ${gi + 1} · $it" }
                    ?: "Track ${gi + 1}"
                result.add(gi to label)
            }
        }
        return result
    }

    fun selectAudioTrack(groupIndex: Int) {
        try {
            // groupIndex is a full-groups index (as returned by audioTracks()).
            val group = player.currentTracks.groups.getOrNull(groupIndex) ?: return
            if (group.type != C.TRACK_TYPE_AUDIO) return
            val builder = player.trackSelectionParameters.buildUpon()
            // Drop any previous audio override first so switching always takes effect.
            player.currentTracks.groups.forEach { g ->
                if (g.type == C.TRACK_TYPE_AUDIO) builder.clearOverride(g.mediaTrackGroup)
            }
            builder.addOverride(TrackSelectionOverride(group.mediaTrackGroup, 0))
            player.setTrackSelectionParameters(builder.build())
        } catch (e: Exception) {
            // track switch failed; ignore
        }
    }

    /** Clears any manual audio override so the player auto-picks the default audio track. */
    fun resetAudioTrack() {
        clearOverridesOfType(C.TRACK_TYPE_AUDIO)
    }

    /** Index (within the groups list) of the currently selected audio track, or null when auto. */
    fun currentAudioGroupIndex(): Int? {
        val idx = player.currentTracks.groups.indexOfFirst {
            it.type == C.TRACK_TYPE_AUDIO && it.isSelected
        }
        return if (idx >= 0) idx else null
    }

    /** Returns (group index, display label) for each text (subtitle) track group. */
    fun subtitleTracks(): List<Pair<Int, String>> {
        val result = mutableListOf<Pair<Int, String>>()
        player.currentTracks.groups.forEachIndexed { gi, group ->
            if (group.type == C.TRACK_TYPE_TEXT) {
                val f = group.mediaTrackGroup.getFormat(0)
                val label = f.label
                    ?: f.language?.let { "Subtitle ${gi + 1} · $it" }
                    ?: "Subtitle ${gi + 1}"
                result.add(gi to label)
            }
        }
        return result
    }

    fun selectSubtitleTrack(groupIndex: Int) {
        try {
            // groupIndex is a full-groups index (as returned by subtitleTracks()).
            val group = player.currentTracks.groups.getOrNull(groupIndex) ?: return
            if (group.type != C.TRACK_TYPE_TEXT) return
            val builder = player.trackSelectionParameters.buildUpon()
            // Drop any previous text override first so switching always takes effect.
            player.currentTracks.groups.forEach { g ->
                if (g.type == C.TRACK_TYPE_TEXT) builder.clearOverride(g.mediaTrackGroup)
            }
            builder.addOverride(TrackSelectionOverride(group.mediaTrackGroup, 0))
            player.setTrackSelectionParameters(builder.build())
        } catch (e: Exception) {
            // ignore
        }
    }

    /** Turns subtitles off entirely (no text track selected). */
    fun disableSubtitles() {
        clearOverridesOfType(C.TRACK_TYPE_TEXT)
    }

    /** Drops every manual override of the given track type (audio -> auto, text -> off). */
    private fun clearOverridesOfType(type: Int) {
        try {
            val builder = player.trackSelectionParameters.buildUpon()
            player.currentTracks.groups.forEach { g ->
                if (g.type == type) builder.clearOverride(g.mediaTrackGroup)
            }
            player.setTrackSelectionParameters(builder.build())
        } catch (e: Exception) {
            // ignore
        }
    }

    /** Index (within the groups list) of the currently selected subtitle track, or null when off. */
    fun currentSubtitleGroupIndex(): Int? {
        val idx = player.currentTracks.groups.indexOfFirst {
            it.type == C.TRACK_TYPE_TEXT && it.isSelected
        }
        return if (idx >= 0) idx else null
    }

    fun release() {
        stopFinishWatch()
        controllerScope.cancel()
        player.removeListener(playerListener)
        player.release()
        // Tear down the NetStream proxy connection immediately. Without this
        // the remote SMB/FTP/WebDAV stream lingers until the implicit
        // socket-EOF chain happens to fire, and repeated playback piles up
        // NAS sessions (observed as STATUS_INSUFFICIENT_RESOURCES rejections).
        com.nextfile.manager.net.NetStream.closePlayback(uris.firstOrNull()?.toString())
    }
}
