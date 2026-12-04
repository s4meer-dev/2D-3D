package dev.capturekit.video

import kotlin.math.min

/**
 * Pixel helpers for decoded video frames (YUV 4:2:0 planes with any row and pixel stride, as `android.media.Image`
 * gives them). Pure Kotlin so the JVM tests can check them; [CodecFrames] feeds them.
 */
object Yuv {
    /**
     * Area-average of the luma plane's crop ([cx], [cy], [w] x [h]) into [ow] x [oh], values 0..255 (same rule as
     * [FrameSelector.resizeArea]: each output pixel is the mean of the source pixels whose centres fall inside it).
     */
    fun lumaArea(y: ByteArray, rowStride: Int, pixelStride: Int, cx: Int, cy: Int, w: Int, h: Int, ow: Int, oh: Int): Gray {
        val sum = FloatArray(ow * oh); val cnt = IntArray(ow * oh)
        val col = IntArray(w) { min(ow - 1, ((it + 0.5f) * ow / w).toInt()) }
        for (r in 0 until h) {
            val base = (cy + r) * rowStride + cx * pixelStride
            val o = min(oh - 1, ((r + 0.5f) * oh / h).toInt()) * ow
            for (c in 0 until w) { val k = o + col[c]; sum[k] += (y[base + c * pixelStride].toInt() and 255).toFloat(); cnt[k]++ }
        }
        return Gray(ow, oh, FloatArray(ow * oh) { if (cnt[it] > 0) sum[it] / cnt[it] else 0f })
    }

    /** [g] turned clockwise by [deg] (0, 90, 180, 270): what a player does with a video's rotation tag. */
    fun rotate(g: Gray, deg: Int): Gray = when (((deg % 360) + 360) % 360) {
        90 -> Gray(g.h, g.w, FloatArray(g.px.size) { i -> val x = i % g.h; val y = i / g.h; g[y, g.h - 1 - x] })
        180 -> Gray(g.w, g.h, FloatArray(g.px.size) { i -> g.px[g.px.size - 1 - i] })
        270 -> Gray(g.h, g.w, FloatArray(g.px.size) { i -> val x = i % g.h; val y = i / g.h; g[g.w - 1 - y, x] })
        else -> g
    }

    /** One plane of a frame: its bytes and strides. */
    class Plane(val data: ByteArray, val rowStride: Int, val pixelStride: Int)

    /**
     * ARGB pixels of the crop ([cx], [cy], [w] x [h]) of a YUV 4:2:0 frame (chroma at half resolution), BT.601 limited
     * range (how phone video is encoded).
     */
    fun argb(yp: Plane, up: Plane, vp: Plane, cx: Int, cy: Int, w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        for (r in 0 until h) {
            val yRow = (cy + r) * yp.rowStride + cx * yp.pixelStride
            val cr = (cy + r) / 2
            val uRow = cr * up.rowStride; val vRow = cr * vp.rowStride
            for (c in 0 until w) {
                val cc = (cx + c) / 2
                val yy = 1.164f * ((yp.data[yRow + c * yp.pixelStride].toInt() and 255) - 16)
                val u = (up.data[uRow + cc * up.pixelStride].toInt() and 255) - 128
                val v = (vp.data[vRow + cc * vp.pixelStride].toInt() and 255) - 128
                val red = clamp(yy + 1.596f * v); val green = clamp(yy - 0.392f * u - 0.813f * v); val blue = clamp(yy + 2.017f * u)
                out[r * w + c] = (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
            }
        }
        return out
    }

    private fun clamp(v: Float): Int = if (v <= 0f) 0 else if (v >= 255f) 255 else (v + 0.5f).toInt()
}
