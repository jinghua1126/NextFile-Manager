package com.nextfile.manager.util

import android.graphics.Bitmap
import java.io.File

/**
 * Minimal PSD (Photoshop) decoder: reads the composite image of 8-bit
 * RGB / grayscale files, supporting RAW and PackBits-RLE compression.
 * Layer-embedded (PSB / multi-resolution) and 16-bit files are not supported.
 */
object PsdReader {

    /**
     * 40 MP was 160 MB for the ARGB bitmap alone, plus three full-size channel
     * planes and the file itself. That is more than a phone can hand out, and
     * the failure surfaced as `OutOfMemoryError` — an Error, so the
     * `catch (e: Exception)` around the decoder never saw it and the process
     * died. 16 MP (roughly 4600×3500) still covers normal PSDs.
     */
    private const val MAX_PIXELS = 16_000_000L

    /** The whole file is read into memory before parsing. */
    private const val MAX_FILE_BYTES = 64L * 1024 * 1024

    fun decode(file: File): Bitmap? = try {
        if (file.length() > MAX_FILE_BYTES) null else decode(file.readBytes())
    } catch (e: Throwable) {
        // Throwable, not Exception: OutOfMemoryError has to be caught here or
        // one large PSD takes the app down.
        null
    }

    fun decode(data: ByteArray): Bitmap? {
        if (data.size < 30) return null
        if (String(data, 0, 4, Charsets.US_ASCII) != "8BPS") return null
        if (u16(data, 4) != 1) return null // only PSD v1
        val channels = u16(data, 12)
        val height = u32(data, 14)
        val width = u32(data, 18)
        val depth = u16(data, 22)
        val colorMode = u16(data, 24)
        if (width <= 0 || height <= 0 || depth != 8) return null
        if (colorMode != 3 && colorMode != 1) return null // RGB or grayscale
        if (width.toLong() * height > MAX_PIXELS) return null

        var off = 26
        off += 4 + u32(data, off) // color mode data
        off += 4 + u32(data, off) // image resources
        off += 4 + u32(data, off) // layer and mask
        if (off + 2 > data.size) return null

        val compression = u16(data, off); off += 2
        val planeCount = if (colorMode == 3) minOf(channels, 3) else 1 // B,G,R (no alpha in composite)
        val lineSize = width * height

        // RLE row lengths table (2 bytes per row, 4 if height > 32767)
        val rowLens = if (compression == 1) {
            Array(planeCount) { IntArray(height) }
        } else null
        if (compression == 1) {
            val bpp = if (height > 32767) 4 else 2
            for (c in 0 until planeCount) {
                for (y in 0 until height) {
                    if (off + bpp > data.size) return null
                    rowLens!![c][y] = if (bpp == 2) u16(data, off).also { off += 2 }
                    else u32(data, off).also { off += 4 }
                }
            }
        }

        val planes = ArrayList<ByteArray>(planeCount)
        for (c in 0 until planeCount) {
            val plane = ByteArray(lineSize)
            when (compression) {
                0 -> {
                    if (off + lineSize > data.size) return null
                    System.arraycopy(data, off, plane, 0, lineSize)
                    off += lineSize
                }
                1 -> {
                    val lens = rowLens!![c]
                    for (y in 0 until height) {
                        val row = ByteArray(width)
                        var pos = 0
                        val end = off + lens[y]
                        while (pos < width && off < end && off < data.size) {
                            val h = data[off].toInt(); off++
                            when {
                                h >= 0 -> {
                                    val n = h + 1
                                    if (off + n > end) return null
                                    for (i in 0 until n) {
                                        if (pos < width) row[pos++] = data[off]
                                        off++
                                    }
                                }
                                h < -1 -> {
                                    val n = 1 - h
                                    val b = data[off]; off++
                                    for (i in 0 until n) {
                                        if (pos < width) row[pos++] = b
                                    }
                                }
                            }
                        }
                        System.arraycopy(row, 0, plane, y * width, width)
                    }
                }
                else -> return null
            }
            planes.add(plane)
        }

        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val blue = if (colorMode == 3) planes.getOrNull(0) else null
        val green = if (colorMode == 3) planes.getOrNull(1) else null
        val red = if (colorMode == 3) planes.getOrNull(2) else null
        for (y in 0 until height) {
            for (x in 0 until width) {
                val i = y * width + x
                val v: Int
                if (colorMode == 3) {
                    v = (0xFF shl 24) or
                        ((red?.get(i)?.toInt()?.and(0xFF) ?: 0) shl 16) or
                        ((green?.get(i)?.toInt()?.and(0xFF) ?: 0) shl 8) or
                        (blue?.get(i)?.toInt()?.and(0xFF) ?: 0)
                } else {
                    val g = planes[0][i].toInt() and 0xFF
                    v = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
                }
                bmp.setPixel(x, y, v)
            }
        }
        return bmp
    }

    private fun u16(d: ByteArray, o: Int): Int =
        ((d[o].toInt() and 0xFF) shl 8) or (d[o + 1].toInt() and 0xFF)

    private fun u32(d: ByteArray, o: Int): Int =
        ((d[o].toInt() and 0xFF) shl 24) or ((d[o + 1].toInt() and 0xFF) shl 16) or
            ((d[o + 2].toInt() and 0xFF) shl 8) or (d[o + 3].toInt() and 0xFF)
}
