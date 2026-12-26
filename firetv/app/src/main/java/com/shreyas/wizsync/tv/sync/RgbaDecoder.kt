package com.shreyas.wizsync.tv.sync

import java.nio.ByteBuffer

/** Converts an RGBA_8888 image plane into a [Frame]. */
object RgbaDecoder {
    /**
     * Reads [buf] with absolute gets (its position is untouched) and writes packed 0xRRGGBB ints into [into],
     * which must hold at least `width * height` entries.
     */
    fun decode(buf: ByteBuffer, width: Int, height: Int, rowStride: Int, pixelStride: Int, into: IntArray): Frame {
        require(into.size >= width * height) { "into too small: ${into.size} < ${width * height}" }
        var out = 0
        for (y in 0 until height) {
            var o = y * rowStride
            for (x in 0 until width) {
                val r = buf.get(o).toInt() and 0xFF
                val g = buf.get(o + 1).toInt() and 0xFF
                val b = buf.get(o + 2).toInt() and 0xFF
                into[out++] = (r shl 16) or (g shl 8) or b
                o += pixelStride
            }
        }
        return Frame(width, height, into)
    }

    /** Point-samples a [srcW] x [srcH] RGBA (or RGB_565) image down to [width] x [height]. */
    fun sample(
        buf: ByteBuffer, srcW: Int, srcH: Int, rowStride: Int, pixelStride: Int, rgb565: Boolean,
        width: Int, height: Int, into: IntArray,
    ): Frame {
        var out = 0
        for (y in 0 until height) {
            val sy = ((y + 0.5f) * srcH / height).toInt().coerceIn(0, srcH - 1)
            for (x in 0 until width) {
                val sx = ((x + 0.5f) * srcW / width).toInt().coerceIn(0, srcW - 1)
                val o = sy * rowStride + sx * pixelStride
                into[out++] = if (rgb565) {
                    val v = (buf.get(o).toInt() and 0xFF) or ((buf.get(o + 1).toInt() and 0xFF) shl 8)
                    val r = (v shr 11) and 0x1F; val g = (v shr 5) and 0x3F; val b = v and 0x1F
                    ((r * 255 / 31) shl 16) or ((g * 255 / 63) shl 8) or (b * 255 / 31)
                } else {
                    ((buf.get(o).toInt() and 0xFF) shl 16) or ((buf.get(o + 1).toInt() and 0xFF) shl 8) or (buf.get(o + 2).toInt() and 0xFF)
                }
            }
        }
        return Frame(width, height, into)
    }
}
