package com.nextfile.manager.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.nextfile.manager.BaseActivity
import com.nextfile.manager.R
import com.nextfile.manager.util.MimeUtils
import java.io.File

/** Full-screen media player activity (video & audio). */
class PlayerActivity : BaseActivity() {

    private var controller: PlayerController? = null
    /** The URL this screen was opened with; released in [onDestroy] when it is ours. */
    private var proxyUrl: String? = null
    private var focusRequest: AudioFocusRequest? = null
    /** True when a transient focus loss should be undone by resuming. */
    private var resumeOnFocusGain = false
    private var noisyRegistered = false

    private val audioManager by lazy { getSystemService(AudioManager::class.java) }

    /**
     * Pausing when the headphones go away.
     *
     * Without this the decoder keeps running and the sound switches to the
     * loudspeaker at full volume — the classic "phone blasting a video in a
     * quiet room" bug, which is why the platform broadcasts this at all.
     */
    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) controller?.pause()
        }
    }

    /**
     * Audio focus: pause for calls and for other apps taking over, resume only
     * after a *transient* loss. Nothing in the app asked for focus before, so a
     * phone call played straight through and two players could talk at once.
     */
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                resumeOnFocusGain = false
                controller?.pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                resumeOnFocusGain = controller?.isPlaying == true
                controller?.pause()
            }
            AudioManager.AUDIOFOCUS_GAIN -> if (resumeOnFocusGain) {
                resumeOnFocusGain = false
                controller?.play()
            }
        }
    }

    private fun requestFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build(),
                )
                .setOnAudioFocusChangeListener(focusListener)
                .build()
                .also { focusRequest = it }
            am.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(
                focusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN,
            )
        }
    }

    private fun abandonFocus() {
        val am = audioManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(focusListener)
        }
    }

    private fun registerNoisy() {
        if (noisyRegistered) return
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(noisyReceiver, filter)
        }
        noisyRegistered = true
    }

    private fun unregisterNoisy() {
        if (!noisyRegistered) return
        try {
            unregisterReceiver(noisyReceiver)
        } catch (e: Exception) {
        }
        noisyRegistered = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Immersive full-screen: hide system bars so the video/audio surface is all black.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        val path = intent.getStringExtra(EXTRA_PATH)
        val url = intent.getStringExtra(EXTRA_URL)
        proxyUrl = url
        val headerKeys = intent.getStringArrayExtra(EXTRA_HEADER_KEYS)
        val headerValues = intent.getStringArrayExtra(EXTRA_HEADER_VALUES)
        val headers = buildMap {
            if (headerKeys != null && headerValues != null) {
                headerKeys.forEachIndexed { i, k -> if (i < headerValues.size) put(k, headerValues[i]) }
            }
        }
        val title = intent.getStringExtra(EXTRA_TITLE)
            ?: path?.let { File(it).name }
            ?: getString(R.string.app_name)
        val playlist = intent.getStringArrayListExtra(EXTRA_PLAYLIST)
        val index = intent.getIntExtra(EXTRA_INDEX, 0)
        val fileSize = intent.getLongExtra(EXTRA_SIZE, 0L)
        val fileModified = intent.getLongExtra(EXTRA_MODIFIED, 0L)
        val mime = intent.type
            ?: url?.let { MimeUtils.guess(it.substringAfterLast('.').substringBefore('/')) }
            ?: path?.let { MimeUtils.guess(File(it).extension.lowercase()) }
        val isVideo = mime?.startsWith("video") == true

        val uris = buildList {
            if (!url.isNullOrEmpty()) {
                add(Uri.parse(url))
            } else if (!playlist.isNullOrEmpty()) {
                playlist.forEach { add(Uri.fromFile(File(it))) }
            } else if (path != null) {
                add(Uri.fromFile(File(path)))
            } else {
                intent.data?.let { add(it) }
            }
        }
        if (uris.isEmpty()) {
            finish()
            return
        }

        setContent {
            val c = remember {
                PlayerController(this, path, uris, index, headers, isVideo).also { controller = it }
            }
            DisposableEffect(c) {
                onDispose { c.release() }
            }
            PlayerScreen(
                title = title,
                isVideo = isVideo,
                controller = c,
                onClose = { finish() },
                path = path,
                url = url,
                fileSize = fileSize,
                fileModified = fileModified,
            )
        }
    }

    override fun onResume() {
        super.onResume()
        requestFocus()
        registerNoisy()
    }

    override fun onStop() {
        super.onStop()
        // Nothing here lives past the activity (no notification, no foreground
        // service), so a decoder left running in the background only drains the
        // battery and then stops silently when the process is reclaimed.
        controller?.pause()
        abandonFocus()
        unregisterNoisy()
    }

    override fun onDestroy() {
        unregisterNoisy()
        abandonFocus()
        // A remote file is played through a minted `/play/<token>` URL, and that
        // job lives in NetStream until it times out. Nobody released it here, so
        // every network video/audio left one behind. Local paths are ignored by
        // releasePlayUrl.
        proxyUrl?.let { com.nextfile.manager.net.NetStream.releasePlayUrl(it) }
        proxyUrl = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_PATH = "nf_path"
        const val EXTRA_URL = "nf_url"
        const val EXTRA_HEADER_KEYS = "nf_header_keys"
        const val EXTRA_HEADER_VALUES = "nf_header_values"
        const val EXTRA_TITLE = "nf_title"
        const val EXTRA_PLAYLIST = "nf_playlist"
        const val EXTRA_INDEX = "nf_index"
        const val EXTRA_SIZE = "nf_size"
        const val EXTRA_MODIFIED = "nf_modified"

        fun intent(
            context: Context,
            path: String,
            title: String?,
            playlist: List<String>?,
            index: Int,
        ): Intent = Intent(context, PlayerActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(EXTRA_PATH, path)
            if (title != null) putExtra(EXTRA_TITLE, title)
            if (!playlist.isNullOrEmpty()) {
                putStringArrayListExtra(EXTRA_PLAYLIST, ArrayList(playlist))
            }
            putExtra(EXTRA_INDEX, index)
        }

        /** Plays a remote http url (e.g. the NetStream proxy) with optional request headers. */
        fun intentForUrl(
            context: Context,
            url: String,
            title: String?,
            mime: String?,
            headers: Map<String, String> = emptyMap(),
            fileSize: Long = 0,
            fileModified: Long = 0,
        ): Intent = Intent(context, PlayerActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(EXTRA_URL, url)
            if (title != null) putExtra(EXTRA_TITLE, title)
            type = mime
            if (headers.isNotEmpty()) {
                putExtra(EXTRA_HEADER_KEYS, headers.keys.toTypedArray())
                putExtra(EXTRA_HEADER_VALUES, headers.values.toTypedArray())
            }
            if (fileSize > 0) putExtra(EXTRA_SIZE, fileSize)
            if (fileModified > 0) putExtra(EXTRA_MODIFIED, fileModified)
        }

        fun intentForUri(context: Context, uri: Uri, title: String?): Intent =
            Intent(context, PlayerActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                data = uri
                if (title != null) putExtra(EXTRA_TITLE, title)
            }
    }
}
