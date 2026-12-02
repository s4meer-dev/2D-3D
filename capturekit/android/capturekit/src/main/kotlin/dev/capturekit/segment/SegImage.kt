package dev.capturekit.segment

/**
 * One camera CPU image (ARCore YUV_420_888, sensor orientation, never rotated) copied off the AR frame. Plane bytes are
 * the raw plane buffers: luma [y] with row stride [yRow]; chroma [u] / [v] with row stride [uvRow] and pixel stride [uvPix].
 * [rotationDeg] (0, 90, 180, 270) is the clockwise rotation that makes it upright for the user.
 */
class SegImage(
    val w: Int, val h: Int, val rotationDeg: Int,
    val y: ByteArray, val yRow: Int,
    val u: ByteArray, val v: ByteArray, val uvRow: Int, val uvPix: Int,
) {
    /**
     * Upright, squashed to [side] x [side], planar RGB (CHW) with per-channel normalisation. Luma is averaged over a
     * 2 x 2 block: enough to stop the aliasing a plain nearest pick gives when 640 pixels become 312.
     */
    fun toChw(side: Int, out: FloatArray) {
        require(out.size == 3 * side * side)
        val plane = side * side
        for (j in 0 until side) for (i in 0 until side) {
            val p = Upright.toSensor((i + 0.5f) / side, (j + 0.5f) / side, rotationDeg)
            val px = (Upright.x(p) * w).toInt().coerceIn(0, w - 1)
            val py = (Upright.y(p) * h).toInt().coerceIn(0, h - 1)
            val x1 = if (px + 1 < w) px + 1 else px
            val y1 = if (py + 1 < h) py + 1 else py
            val yy = (luma(px, py) + luma(x1, py) + luma(px, y1) + luma(x1, y1)) * 0.25f
            val ci = (py / 2) * uvRow + (px / 2) * uvPix
            val uu = chroma(u, ci) - 128f
            val vv = chroma(v, ci) - 128f
            val k = j * side + i
            out[k] = (clamp(yy + 1.402f * vv) / 255f - MEAN_R) / STD_R
            out[plane + k] = (clamp(yy - 0.344136f * uu - 0.714136f * vv) / 255f - MEAN_G) / STD_G
            out[2 * plane + k] = (clamp(yy + 1.772f * uu) / 255f - MEAN_B) / STD_B
        }
    }

    private fun luma(px: Int, py: Int): Int {
        val i = py * yRow + px
        return if (i < y.size) y[i].toInt() and 0xFF else 0
    }
    private fun chroma(c: ByteArray, i: Int): Int = if (c.isEmpty()) 128 else c[if (i < c.size) i else c.size - 1].toInt() and 0xFF
    private fun clamp(f: Float): Float = if (f < 0f) 0f else if (f > 255f) 255f else f

    private companion object {
        const val MEAN_R = 0.485f; const val MEAN_G = 0.456f; const val MEAN_B = 0.406f
        const val STD_R = 0.229f; const val STD_G = 0.224f; const val STD_B = 0.225f
    }
}

/** Upright (what the user sees) <-> sensor image, both in 0..1. The pair is packed in one Long: no allocation per pixel. */
object Upright {
    fun toSensor(u: Float, v: Float, rotationDeg: Int): Long = when (rotationDeg) {
        90 -> pack(v, 1f - u)
        180 -> pack(1f - u, 1f - v)
        270 -> pack(1f - v, u)
        else -> pack(u, v)
    }

    fun x(p: Long): Float = Float.fromBits((p ushr 32).toInt())
    fun y(p: Long): Float = Float.fromBits(p.toInt())
    private fun pack(x: Float, y: Float): Long = (x.toRawBits().toLong() shl 32) or (y.toRawBits().toLong() and 0xFFFFFFFFL)
}
