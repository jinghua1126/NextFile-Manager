package com.nextfile.manager.util

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever

/** Media container metadata: audio sample rate / bit rate / channels,
 *  video codec / frame rate / rotation. Works for local files (path) and
 *  remote streams (NetStream proxy URL). */
object MediaInfo {

    data class Info(
        val samplerate: Long? = null,
        val bitrate: Long? = null,
        val channels: Int? = null,
        val codec: String? = null,
        val frameRate: Int? = null,
        val rotation: Int? = null,
        val width: Int? = null,
        val height: Int? = null,
    )

    fun extract(path: String?, url: String?): Info {
        val src = path ?: url ?: return Info()
        var retriever: MediaMetadataRetriever? = null
        var extractor: MediaExtractor? = null
        return try {
            retriever = MediaMetadataRetriever()
            if (path != null) retriever.setDataSource(path) else retriever.setDataSource(url!!)
            var samplerate = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)?.toLongOrNull()
            var bitrate = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()
            val rotation = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull()

            extractor = MediaExtractor()
            if (path != null) extractor.setDataSource(path) else extractor.setDataSource(url!!)
            var codec: String? = null
            var channels: Int? = null
            var frameRate: Int? = null
            var width: Int? = null
            var height: Int? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    codec = codecName(mime)
                    val fr = fmt.getInteger(MediaFormat.KEY_FRAME_RATE, -1)
                    if (fr > 0) frameRate = fr
                    val w = fmt.getInteger(MediaFormat.KEY_WIDTH, -1)
                    val h = fmt.getInteger(MediaFormat.KEY_HEIGHT, -1)
                    if (w > 0) width = w
                    if (h > 0) height = h
                    if (bitrate == null) {
                        val b = fmt.getInteger(MediaFormat.KEY_BIT_RATE, -1)
                        if (b > 0) bitrate = b.toLong()
                    }
                } else if (mime.startsWith("audio/")) {
                    val ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT, -1)
                    if (ch > 0) channels = ch
                    val sr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE, -1)
                    if (sr > 0) samplerate = sr.toLong()
                    if (bitrate == null) {
                        val b = fmt.getInteger(MediaFormat.KEY_BIT_RATE, -1)
                        if (b > 0) bitrate = b.toLong()
                    }
                }
            }
            Info(samplerate, bitrate, channels, codec, frameRate, rotation, width, height)
        } catch (e: Exception) {
            Info()
        } finally {
            try { retriever?.release() } catch (_: Exception) {}
            try { extractor?.release() } catch (_: Exception) {}
        }
    }

    fun bitrateText(bps: Long?): String? = bps?.let { if (it >= 1000) "${it / 1000} kbps" else "$it bps" }

    private fun codecName(mime: String): String = when (mime) {
        "video/avc" -> "H.264"
        "video/hevc" -> "H.265/HEVC"
        "video/vp9" -> "VP9"
        "video/x-vnd.on2.vp8" -> "VP8"
        "video/av1" -> "AV1"
        "video/mp4v-es" -> "MPEG-4"
        "video/3gpp" -> "H.263"
        "video/x-ms-wmv" -> "WMV"
        else -> mime.removePrefix("video/").uppercase()
    }
}
