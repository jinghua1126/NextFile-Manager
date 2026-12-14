package com.nextfile.manager.player

import android.net.Uri
import com.nextfile.manager.net.NetStream
import java.io.File
import java.io.RandomAccessFile

/**
 * Recognises, before the first byte is played, the MP4 pattern that leaves
 * ExoPlayer stuck at 0:00 without an error.
 *
 * The pattern: the video track carries an edit list that trims the encoder's
 * priming frames (`elst.media_time` greater than zero). Media3 honours the
 * trim, throws those samples away, and then needs a *sync* sample to start
 * decoding. Recordings made from slides ("lecture capture": ~3 fps, a keyframe
 * only when the slide changes) put the next sync sample minutes away, so the
 * video renderer waits there: the player never reaches READY, the position
 * stays 0:00, no sound comes out, and no error is raised.
 *
 * That is a purely static property of the container — the `elst` value, the
 * sample durations (`stts`) and the sync sample table (`stss`) are enough to
 * compute where the first decodable frame would be. Reading those tables takes
 * a few small reads, so the caller can pick the tolerant parser up front
 * instead of starting playback and waiting to see whether it gets stuck.
 *
 * The same tables can be read from a remote file through the local stream
 * proxy (`stallsOnStream`): a LAN share answers the handful of Range requests
 * in a fraction of the time the stall watchdog would need to *prove* the same
 * thing, and proving it late is what produced a visible "compatibility" toast.
 *
 * Everything here is best-effort: any file this code does not understand
 * simply returns `false`, which means "behave exactly as before".
 */
internal object Mp4EditList {

    /** Top-level and child boxes walked at most; real files have 3-8. */
    private const val MAX_BOXES = 64

    /** Sample tables this code reads are small; anything huge is not one. */
    private const val MAX_TABLE = 4L shl 20

    /** A jump to the next sync sample shorter than this is over instantly. */
    private const val VISIBLE_GAP_US = 3_000_000L

    /** Bytes pulled in one request when the file lives on a remote share.
     *  One window usually covers the whole `moov` header chain (ftyp, free,
     *  mdat size, then moov + its sample tables), so a probe is 2-4 round
     *  trips on the LAN. */
    private const val WINDOW = 256 * 1024

    /** Whole-probe budget for a remote file. It runs in front of playback, so
     *  a slow share must be given up on — the stall watchdog is still there. */
    private const val REMOTE_BUDGET_MS = 2_000L

    /** True when honouring this file's edit list would hold the player at 0:00. */
    fun stallsOnEditList(uri: Uri?): Boolean {
        val file = localFile(uri) ?: return false
        if (!file.isFile || file.length() < 32) return false
        return try {
            RandomAccessFile(file, "r").use { probe(FileSource(it)) }
        } catch (_: Throwable) {
            // A media file on a failing card must not break playback setup.
            false
        }
    }

    /**
     * Same decision for a file streamed from a network share: [url] is a
     * NetStream `/play/` URL and [length] its size, which the proxy needs for
     * Range support. Returns false whenever the share is too slow or answers
     * something unexpected — the caller then behaves exactly as before.
     */
    fun stallsOnStream(url: String, length: Long): Boolean {
        if (length < 32) return false
        return try {
            probe(RemoteSource(url, length))
        } catch (_: Throwable) {
            false
        }
    }

    /** Only `file://` (or scheme-less) URIs are probed by [stallsOnEditList]. */
    private fun localFile(uri: Uri?): File? {
        if (uri == null) return null
        val scheme = uri.scheme
        if (scheme != null && scheme != "file") return null
        val path = uri.path ?: return null
        if (path.isEmpty()) return null
        return File(path)
    }

    /** Byte access to a file, local or remote; [read] throws when it cannot. */
    private interface Source {
        val length: Long
        fun read(at: Long, len: Int): ByteArray
    }

    private class FileSource(private val raf: RandomAccessFile) : Source {
        override val length: Long get() = raf.length()
        override fun read(at: Long, len: Int): ByteArray {
            val out = ByteArray(len)
            raf.seek(at)
            raf.readFully(out)
            return out
        }
    }

    /**
     * Reads through the local proxy with Range requests, keeping the last
     * window in memory. Walking boxes means many tiny reads a few bytes apart;
     * without the window each of them would be its own request to the share.
     */
    private class RemoteSource(private val url: String, override val length: Long) : Source {
        private var winAt = -1L
        private var win = ByteArray(0)
        private val deadline = System.currentTimeMillis() + REMOTE_BUDGET_MS

        override fun read(at: Long, len: Int): ByteArray {
            if (len <= 0) return ByteArray(0)
            if (at < 0 || at + len > length) throw IllegalStateException("read past end")
            if (winAt >= 0 && at >= winAt && at + len <= winAt + win.size) {
                val from = (at - winAt).toInt()
                return win.copyOfRange(from, from + len)
            }
            if (System.currentTimeMillis() > deadline) {
                throw IllegalStateException("probe budget exceeded")
            }
            val want = minOf(WINDOW.toLong(), length - at).toInt()
            val got = NetStream.readRange(url, at, want)
                ?: throw IllegalStateException("range read refused")
            if (got.size < len) throw IllegalStateException("short read")
            winAt = at
            win = got
            return got.copyOfRange(0, len)
        }
    }

    private class Box(val type: String, val body: Long, val end: Long)

    private fun probe(src: Source): Boolean {
        val moov = child(src, 0L, src.length, "moov") ?: return false
        var pos = moov.body
        var walked = 0
        while (pos + 8 <= moov.end && walked++ < MAX_BOXES) {
            val trak = box(src, pos, moov.end) ?: return false
            if (trak.type == "trak" && stallsVideoTrack(src, trak)) return true
            pos = trak.end
        }
        return false
    }

    /** Reads one box header at [start]; null when the bytes are not a box. */
    private fun box(src: Source, start: Long, limit: Long): Box? {
        if (start < 0 || start + 8 > limit) return null
        val head = src.read(start, 8)
        var size = u32(head, 0).toLong()
        var header = 8L
        if (size == 1L) {
            val large = src.read(start + 8, 8)
            size = u64(large, 0)
            header = 16L
        } else if (size == 0L) {
            // "extends to the end of the enclosing box"
            size = limit - start
        }
        if (size < header) return null
        val body = start + header
        val end = start + size
        // An empty box (size == header) is legal and common — `free` is often
        // exactly that — so it must not end the walk.
        if (end > limit) return null
        return Box(ascii(head, 4), body, end)
    }

    /** First child of the box starting at [from] with [type], scanning siblings. */
    private fun child(src: Source, from: Long, to: Long, type: String): Box? {
        var pos = from
        var walked = 0
        while (pos + 8 <= to && walked++ < MAX_BOXES) {
            val b = box(src, pos, to) ?: return null
            if (b.type == type) return b
            pos = b.end
        }
        return null
    }

    private fun child(src: Source, parent: Box, type: String): Box? =
        child(src, parent.body, parent.end, type)

    /**
     * True when this `trak` is a video track whose edit list skips past the
     * first decodable frame by a visible margin.
     */
    private fun stallsVideoTrack(src: Source, trak: Box): Boolean {
        val mdia = child(src, trak, "mdia") ?: return false
        val hdlr = child(src, mdia, "hdlr") ?: return false
        if (ascii(src.read(hdlr.body + 8, 4), 0) != "vide") return false

        val edts = child(src, trak, "edts") ?: return false
        val elst = child(src, edts, "elst") ?: return false
        val mediaTime = firstMediaTime(src, elst)
        if (mediaTime <= 0L) return false

        val mdhd = child(src, mdia, "mdhd") ?: return false
        val timescale = timescale(src, mdhd)
        if (timescale <= 0L) return false

        val minf = child(src, mdia, "minf") ?: return false
        val stbl = child(src, minf, "stbl") ?: return false
        val stts = table(src, child(src, stbl, "stts") ?: return false) ?: return false
        // No sync sample table at all means every sample can start decoding,
        // so the trim cannot expose a gap.
        val stss = table(src, child(src, stbl, "stss") ?: return false) ?: return false

        // First sample that survives the trim, 0-based.
        val first = sampleAtOrAfter(stts, mediaTime) ?: return false
        if (first < 0) return false
        if (isSyncSample(stss, first + 1)) return false
        val sync = firstSyncSampleAfter(stss, first + 1) ?: return false
        val syncStart = sampleStart(stts, sync) ?: return false
        if (syncStart <= mediaTime) return false
        return (syncStart - mediaTime) * 1_000_000L / timescale >= VISIBLE_GAP_US
    }

    /** `elst` entry 0 `media_time`, in media timescale units. */
    private fun firstMediaTime(src: Source, elst: Box): Long {
        val b = table(src, elst) ?: return 0L
        if (b.size < 8) return 0L
        val version = b[0].toInt() and 0xFF
        val count = u32(b, 4)
        if (count <= 0) return 0L
        return if (version == 1) {
            if (b.size < 24) 0L else s64(b, 16)
        } else {
            if (b.size < 16) 0L else s32(b, 12).toLong()
        }
    }

    /** `mdhd` timescale: units per second for the sample tables of this track. */
    private fun timescale(src: Source, mdhd: Box): Long {
        val b = table(src, mdhd) ?: return 0L
        val version = if (b.isEmpty()) 0 else (b[0].toInt() and 0xFF)
        val at = if (version == 1) 20 else 12
        if (b.size < at + 4) return 0L
        return u32(b, at).toLong()
    }

    /** 0-based index of the sample whose presentation interval contains [time]. */
    private fun sampleAtOrAfter(table: ByteArray, time: Long): Int? {
        val runs = u32(table, 4)
        var pos = 8
        var index = 0
        var clock = 0L
        var n = 0
        while (n++ < runs && pos + 8 <= table.size) {
            val count = u32(table, pos).toLong()
            val delta = u32(table, pos + 4).toLong()
            pos += 8
            if (count <= 0L || delta <= 0L) continue
            val span = count * delta
            if (clock + span > time) {
                val inside = (time - clock) / delta
                return (index + inside).toInt()
            }
            clock += span
            index += count.toInt()
        }
        return null
    }

    /** Start time (media units) of the 1-based sample [number]. */
    private fun sampleStart(table: ByteArray, number: Int): Long? {
        if (number <= 0) return null
        val runs = u32(table, 4)
        var pos = 8
        var index = 1
        var clock = 0L
        var n = 0
        while (n++ < runs && pos + 8 <= table.size) {
            val count = u32(table, pos).toLong()
            val delta = u32(table, pos + 4).toLong()
            pos += 8
            if (count <= 0L || delta <= 0L) continue
            if (index + count > number) {
                return clock + (number - index) * delta
            }
            clock += count * delta
            index += count.toInt()
        }
        return null
    }

    private fun isSyncSample(table: ByteArray, number: Int): Boolean =
        firstSyncSampleAfter(table, number - 1) == number

    /** Smallest 1-based sync sample number strictly greater than [after]. */
    private fun firstSyncSampleAfter(table: ByteArray, after: Int): Int? {
        val count = u32(table, 4)
        var pos = 8
        var n = 0
        while (n++ < count && pos + 4 <= table.size) {
            val sample = u32(table, pos)
            pos += 4
            if (sample > after) return sample
        }
        return null
    }

    /** Whole body of [box], or null when it is implausibly large. */
    private fun table(src: Source, box: Box): ByteArray? {
        val size = box.end - box.body
        if (size <= 0L || size > MAX_TABLE) return null
        return src.read(box.body, size.toInt())
    }

    private fun ascii(b: ByteArray, at: Int): String {
        if (b.size < at + 4) return ""
        return String(b, at, 4, Charsets.US_ASCII)
    }

    private fun u32(b: ByteArray, at: Int): Int {
        if (b.size < at + 4) return 0
        return ((b[at].toInt() and 0xFF) shl 24) or
            ((b[at + 1].toInt() and 0xFF) shl 16) or
            ((b[at + 2].toInt() and 0xFF) shl 8) or
            (b[at + 3].toInt() and 0xFF)
    }

    private fun s32(b: ByteArray, at: Int): Int = u32(b, at)

    private fun u64(b: ByteArray, at: Int): Long {
        if (b.size < at + 8) return 0L
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[at + i].toLong() and 0xFF)
        return v
    }

    private fun s64(b: ByteArray, at: Int): Long = u64(b, at)
}
