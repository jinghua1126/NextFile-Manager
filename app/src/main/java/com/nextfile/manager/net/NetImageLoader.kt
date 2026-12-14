package com.nextfile.manager.net

import android.content.Context
import coil.ImageLoader
import coil.disk.DiskCache
import coil.memory.MemoryCache
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Coil loaders for pictures that come from a share *through the local proxy*.
 *
 * Why this exists: the proxy listens on 127.0.0.1, and every other consumer of
 * it — the player, the range prober — talks to that address with NO_PROXY
 * (see NetStream.probeClient). Coil's default loader does not, so on a device
 * with a VPN or a global HTTP proxy the request is handed to the proxy and
 * fails, while file browsing and video playback keep working. That is exactly
 * the "the album lists fine, every picture is broken" symptom: only image
 * loading took the wrong route.
 *
 * Two loaders, because their budgets differ: thumbnails are small and worth
 * 200 MB of disk (an album you visited once opens instantly afterwards), full
 * pictures are large and only need to survive the swipe to the next one.
 */
object NetImageLoader {

    private const val THUMB_DISK_BYTES = 200L * 1024 * 1024

    /** Thumbnails: short reads, so a dead share must not stall a grid for long. */
    private val thumbClient: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    /** Full pictures: a single 8 MB original over SMB can legitimately take a
     *  while on a slow link, and the viewer shows a progress-free black page. */
    private val fullClient: okhttp3.OkHttpClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .proxy(java.net.Proxy.NO_PROXY)
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    @Volatile
    private var thumbLoader: ImageLoader? = null

    @Volatile
    private var fullLoader: ImageLoader? = null

    /** Loader with a disk cache, for the grid and album covers. */
    fun thumbnails(context: Context): ImageLoader {
        thumbLoader?.let { return it }
        return synchronized(this) {
            thumbLoader ?: com.nextfile.manager.util.AnimatedImages
                .configure(ImageLoader.Builder(context.applicationContext))
                .okHttpClient(thumbClient)
                .diskCache {
                    DiskCache.Builder()
                        .directory(File(context.applicationContext.cacheDir, "net_album_thumbs"))
                        .maxSizeBytes(THUMB_DISK_BYTES)
                        .build()
                }
                .memoryCache {
                    MemoryCache.Builder(context.applicationContext)
                        .maxSizePercent(0.15)
                        .build()
                }
                // The proxy answers plain 200s with no cache headers; Coil
                // would otherwise treat every response as uncacheable.
                .respectCacheHeaders(false)
                .crossfade(false)
                .build()
                .also { thumbLoader = it }
        }
    }

    /**
     * First [maxBytes] of a picture, fetched over the same NO_PROXY route.
     *
     * The details dialog needs EXIF and the pixel size, both of which live near
     * the start of the file. It used to use `URL(...).openConnection()`, which
     * takes the *system* proxy: on a device with a VPN the thumbnail loaded (via
     * this client) while the dialog showed no dimensions and no camera data —
     * the same asymmetry that made every album picture fail before.
     */
    fun headBytes(url: String, maxBytes: Int = 512 * 1024): ByteArray? = try {
        val request = okhttp3.Request.Builder()
            .url(url)
            .header("Range", "bytes=0-" + (maxBytes - 1))
            .build()
        fullClient.newCall(request).execute().use { response ->
            val body = response.body
            if (!response.isSuccessful || body == null) {
                null
            } else {
                val limit = body.contentLength().let { if (it in 1..maxBytes.toLong()) it.toInt() else maxBytes }
                val out = java.io.ByteArrayOutputStream(minOf(limit, 64 * 1024))
                body.byteStream().use { input ->
                    val buf = ByteArray(16 * 1024)
                    while (out.size() < limit) {
                        val n = input.read(buf, 0, minOf(buf.size, limit - out.size()))
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
                if (out.size() > 0) out.toByteArray() else null
            }
        }
    } catch (e: Exception) {
        null
    }

    /** Memory-only loader for the full-screen viewer. */
    fun full(context: Context): ImageLoader {
        fullLoader?.let { return it }
        return synchronized(this) {
            fullLoader ?: com.nextfile.manager.util.AnimatedImages
                .configure(ImageLoader.Builder(context.applicationContext))
                .okHttpClient(fullClient)
                .memoryCache {
                    MemoryCache.Builder(context.applicationContext)
                        .maxSizePercent(0.15)
                        .build()
                }
                .respectCacheHeaders(false)
                .crossfade(false)
                .build()
                .also { fullLoader = it }
        }
    }
}
