package dev.capturekit.segment

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * One object's mask as a premultiplied-ready ARGB tile: [px] is [w] x [h] covering the [box] part (0..1, upright image)
 * of the picture; [cx], [cy] = centre of the visible mask, 0..1 upright.
 */
class MaskTile(val w: Int, val h: Int, val px: IntArray, val box: Box2, val cx: Float, val cy: Float)

/**
 * Low-resolution mask logits -> smooth coloured tile. The LOGITS are interpolated (not the thresholded mask), so the
 * outline is a clean curve instead of 78-pixel stairs; the band around logit 0 becomes a solid outline in the same colour.
 */
object MaskRaster {
    const val OUT = 320            // pixels along the full image side
    private const val FILL = 0.50f // fill opacity inside
    private const val EDGE = 0.95f // outline opacity
    private const val SOFT_PX = 0.9f
    private const val EDGE_PX = 2.2f

    fun tile(inst: Instance, color: Int, out: Int = OUT): MaskTile? {
        val s = inst.side
        val pad = 2f / s
        val x0 = floor(max(0f, inst.box.x0 - pad) * out).toInt(); val x1 = min(out, ceil(min(1f, inst.box.x1 + pad) * out).toInt())
        val y0 = floor(max(0f, inst.box.y0 - pad) * out).toInt(); val y1 = min(out, ceil(min(1f, inst.box.y1 + pad) * out).toInt())
        val w = x1 - x0; val h = y1 - y0
        if (w < 2 || h < 2) return null
        val f = FloatArray(w * h)
        for (j in 0 until h) {
            val sy = ((y0 + j + 0.5f) / out * s - 0.5f).coerceIn(0f, s - 1f)
            val jy = min(sy.toInt(), s - 2); val ty = sy - jy
            for (i in 0 until w) {
                val sx = ((x0 + i + 0.5f) / out * s - 0.5f).coerceIn(0f, s - 1f)
                val ix = min(sx.toInt(), s - 2); val tx = sx - ix
                val k = jy * s + ix
                val a = inst.logits[k] * (1 - tx) + inst.logits[k + 1] * tx
                val b = inst.logits[k + s] * (1 - tx) + inst.logits[k + s + 1] * tx
                f[j * w + i] = a * (1 - ty) + b * ty
            }
        }
        val px = IntArray(w * h)
        val rgb = color and 0xFFFFFF
        var sx = 0.0; var sy = 0.0; var n = 0L
        for (j in 0 until h) for (i in 0 until w) {
            val k = j * w + i
            val v = f[k]
            // Distance to the outline in pixels = |logit| / gradient.
            val gx = (f[if (i + 1 < w) k + 1 else k] - f[if (i > 0) k - 1 else k]) * 0.5f
            val gy = (f[if (j + 1 < h) k + w else k] - f[if (j > 0) k - w else k]) * 0.5f
            val g = max(0.02f, kotlin.math.sqrt(gx * gx + gy * gy))
            val d = v / g
            if (d < -SOFT_PX) continue
            val alpha = when {
                d < 0f -> EDGE * (1f + d / SOFT_PX)
                d < EDGE_PX -> EDGE
                d < EDGE_PX + SOFT_PX -> EDGE + (FILL - EDGE) * ((d - EDGE_PX) / SOFT_PX)
                else -> FILL
            }
            px[k] = ((alpha * 255f).toInt().coerceIn(0, 255) shl 24) or rgb
            if (v > 0f) { sx += i; sy += j; n++ }
        }
        if (n < 8) return null
        return MaskTile(w, h, px, Box2(x0.toFloat() / out, y0.toFloat() / out, x1.toFloat() / out, y1.toFloat() / out),
            ((x0 + sx / n + 0.5) / out).toFloat(), ((y0 + sy / n + 0.5) / out).toFloat())
    }
}
