package dogwatch.core.camera

import java.nio.ByteBuffer
import kotlin.math.abs

/** Pure pixel helpers used by the Android camera driver. Kept here so they're unit-tested on the JVM. */
object Yuv {

    /**
     * Converts the three planes of an Android `YUV_420_888` image into one NV21 array
     * (full-resolution Y, then interleaved V/U at quarter resolution), honouring row and pixel strides.
     * Reads with absolute indexes, so buffer positions are left untouched.
     */
    fun toNv21(
        width: Int,
        height: Int,
        y: ByteBuffer, yRowStride: Int, yPixelStride: Int,
        u: ByteBuffer, uRowStride: Int, uPixelStride: Int,
        v: ByteBuffer, vRowStride: Int, vPixelStride: Int,
        reuse: ByteArray? = null,
    ): ByteArray {
        val size = width * height * 3 / 2
        val out = if (reuse != null && reuse.size == size) reuse else ByteArray(size)
        var pos = 0
        for (row in 0 until height) {
            val base = row * yRowStride
            if (yPixelStride == 1) {
                // Bulk copy of a contiguous row.
                y.duplicate().apply { position(base) }.get(out, pos, width)
                pos += width
            } else {
                for (col in 0 until width) out[pos++] = y.get(base + col * yPixelStride)
            }
        }
        for (row in 0 until height / 2) {
            val uBase = row * uRowStride
            val vBase = row * vRowStride
            for (col in 0 until width / 2) {
                out[pos++] = v.get(vBase + col * vPixelStride)
                out[pos++] = u.get(uBase + col * uPixelStride)
            }
        }
        return out
    }

    data class Image(val data: ByteArray, val width: Int, val height: Int)

    /** Rotates an NV21 image clockwise by 0/90/180/270 degrees. */
    fun rotateNv21(src: ByteArray, width: Int, height: Int, degrees: Int): Image {
        val deg = ((degrees % 360) + 360) % 360
        require(deg % 90 == 0) { "rotation must be a multiple of 90" }
        if (deg == 0) return Image(src, width, height)
        val outW = if (deg == 180) width else height
        val outH = if (deg == 180) height else width
        val dst = ByteArray(src.size)

        // Luma: one byte per pixel.
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                dst[destIndex(x, y, width, height, outW, deg)] = src[row + x]
            }
        }
        // Chroma: interleaved V,U pairs on a half-resolution grid.
        val cw = width / 2
        val ch = height / 2
        val cOutW = outW / 2
        val srcBase = width * height
        for (y in 0 until ch) {
            for (x in 0 until cw) {
                val s = srcBase + (y * cw + x) * 2
                val d = srcBase + destIndex(x, y, cw, ch, cOutW, deg) * 2
                dst[d] = src[s]
                dst[d + 1] = src[s + 1]
            }
        }
        return Image(dst, outW, outH)
    }

    private fun destIndex(x: Int, y: Int, w: Int, h: Int, outW: Int, deg: Int): Int = when (deg) {
        90 -> x * outW + (h - 1 - y)
        180 -> (h - 1 - y) * outW + (w - 1 - x)
        else -> (w - 1 - x) * outW + y // 270
    }
}

object CameraMath {
    data class Size(val width: Int, val height: Int)

    /**
     * Picks a capture size for a target: same aspect ratio if available, the smallest one at least as
     * big as the target, else the biggest one below it.
     */
    fun chooseSize(sizes: List<Size>, targetW: Int, targetH: Int): Size {
        require(sizes.isNotEmpty())
        val aspect = targetW.toDouble() / targetH
        val pool = sizes.filter { abs(it.width.toDouble() / it.height - aspect) < 0.05 }.ifEmpty { sizes }
        return pool.filter { it.width >= targetW && it.height >= targetH }.minByOrNull { it.width * it.height }
            ?: pool.maxBy { it.width * it.height }
    }

    /**
     * Picks an auto-exposure frame-rate range for [fps]: the lowest upper bound that still reaches it,
     * and among those the lowest lower bound. A low lower bound lets the camera expose longer, which
     * matters in a dim room at night.
     */
    fun chooseFpsRange(ranges: List<IntRange>, fps: Int): IntRange? {
        if (ranges.isEmpty()) return null
        return ranges.filter { it.last >= fps }
            .sortedWith(compareBy<IntRange> { it.last }.thenBy { it.first })
            .firstOrNull()
            ?: ranges.maxBy { it.last }
    }
}
