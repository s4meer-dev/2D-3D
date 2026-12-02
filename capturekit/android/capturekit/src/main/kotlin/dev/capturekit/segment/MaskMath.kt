package dev.capturekit.segment

/**
 * The AR camera at one frame: T_world_from_camera (rotation [qw]..[qz], translation [tx]..[tz]; ARCore camera axes,
 * X right / Y up / looking down -Z, aligned with the CPU image) and the CPU-image intrinsics of a [w] x [h] image.
 * The ARCore -> OpenCV axis flip happens only in [MaskWarp] (AGENTS.md C).
 */
data class CameraSnapshot(
    val qw: Double, val qx: Double, val qy: Double, val qz: Double,
    val tx: Double, val ty: Double, val tz: Double,
    val fx: Double, val fy: Double, val cx: Double, val cy: Double,
    val w: Int, val h: Int,
) {
    /** Row-major 3x3 rotation world_from_camera. */
    fun rotation(): DoubleArray {
        val n = Math.sqrt(qw * qw + qx * qx + qy * qy + qz * qz).takeIf { it > 0 } ?: 1.0
        val w = qw / n; val x = qx / n; val y = qy / n; val z = qz / n
        return doubleArrayOf(
            1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w),
            2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w),
            2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y),
        )
    }
}

/**
 * Re-uses the last masks between runs: the masks are warped by the camera ROTATION since
 * their run (infinite-depth homography H = K_to F R_to^T R_from F K_from^-1, F = ARCore->OpenCV flip). Translation is
 * ignored, so near objects lag a little while walking; the next run corrects it.
 */
object MaskWarp {
    /** Row-major 3x3 homography from [from] image pixels to [to] image pixels. */
    fun homography(from: CameraSnapshot, to: CameraSnapshot): DoubleArray {
        val kInv = doubleArrayOf(1 / from.fx, 0.0, -from.cx / from.fx, 0.0, 1 / from.fy, -from.cy / from.fy, 0.0, 0.0, 1.0)
        val k = doubleArrayOf(to.fx, 0.0, to.cx, 0.0, to.fy, to.cy, 0.0, 0.0, 1.0)
        val f = doubleArrayOf(1.0, 0.0, 0.0, 0.0, -1.0, 0.0, 0.0, 0.0, -1.0)
        val rel = mul(transpose(to.rotation()), from.rotation())   // camera_to <- camera_from (ARCore axes)
        return mul(k, mul(f, mul(rel, mul(f, kInv))))
    }

    /**
     * Homography for a mask whose object is about [depthM] metres in front of [from] (a plane facing that camera):
     * H = K_to (R + t n^T / d) K_from^-1 in OpenCV axes. Follows walking as well as turning; the rotation-only
     * [homography] is the limit for a far object.
     */
    fun planeHomography(from: CameraSnapshot, to: CameraSnapshot, depthM: Double): DoubleArray {
        val f = doubleArrayOf(1.0, 0.0, 0.0, 0.0, -1.0, 0.0, 0.0, 0.0, -1.0)
        val rTo = to.rotation()
        val rel = mul(f, mul(transpose(rTo), mul(from.rotation(), f)))
        val d = doubleArrayOf(from.tx - to.tx, from.ty - to.ty, from.tz - to.tz)
        val tAr = DoubleArray(3) { r -> rTo[r] * d[0] + rTo[3 + r] * d[1] + rTo[6 + r] * d[2] }   // R_to^T d
        val t = doubleArrayOf(tAr[0], -tAr[1], -tAr[2])
        val m = rel.copyOf()
        for (r in 0 until 3) m[3 * r + 2] += t[r] / depthM
        val kInv = doubleArrayOf(1 / from.fx, 0.0, -from.cx / from.fx, 0.0, 1 / from.fy, -from.cy / from.fy, 0.0, 0.0, 1.0)
        val k = doubleArrayOf(to.fx, 0.0, to.cx, 0.0, to.fy, to.cy, 0.0, 0.0, 1.0)
        return mul(k, mul(m, kInv))
    }

    /** Image pixel and depth (metres in front) of world point (x, y, z) in [cam]; null when behind it. */
    fun project(cam: CameraSnapshot, x: Double, y: Double, z: Double): DoubleArray? {
        val r = cam.rotation()
        val dx = x - cam.tx; val dy = y - cam.ty; val dz = z - cam.tz
        val cx = r[0] * dx + r[3] * dy + r[6] * dz
        val cy = r[1] * dx + r[4] * dy + r[7] * dz
        val cz = r[2] * dx + r[5] * dy + r[8] * dz
        val depth = -cz
        if (depth <= 1e-6) return null
        return doubleArrayOf(cam.fx * cx / depth + cam.cx, cam.fy * -cy / depth + cam.cy, depth)
    }

    /**
     * Trust of a mask warped with the object's depth: walking is corrected, so travel only counts relative to the
     * object's distance (fades from [RATIO_OK] to [RATIO_HIDE] of it); large turns still hide it.
     */
    fun trustWithDepth(from: CameraSnapshot, to: CameraSnapshot, depthM: Double): Float {
        val moved = Math.sqrt(sq(to.tx - from.tx) + sq(to.ty - from.ty) + sq(to.tz - from.tz))
        return minOf(falloff(moved / depthM, RATIO_OK, RATIO_HIDE), falloff(turnedDeg(from, to), TURN_OK_DEG, TURN_HIDE_DEG)).toFloat()
    }

    /**
     * How far a mask made at [from] can be trusted at [to], 1 (fully) .. 0 (hide it). The rotation warp is exact for
     * turning, so only large turns (object mostly gone) lower it; moving the phone cannot be corrected without depth, so
     * it fades from [MOVE_OK_M] to [MOVE_HIDE_M] metres of camera travel.
     */
    fun trust(from: CameraSnapshot, to: CameraSnapshot): Float {
        val moved = Math.sqrt(sq(to.tx - from.tx) + sq(to.ty - from.ty) + sq(to.tz - from.tz))
        return minOf(falloff(moved, MOVE_OK_M, MOVE_HIDE_M), falloff(turnedDeg(from, to), TURN_OK_DEG, TURN_HIDE_DEG)).toFloat()
    }

    private fun turnedDeg(from: CameraSnapshot, to: CameraSnapshot): Double {
        val a = from.rotation(); val b = to.rotation()
        var trace = 0.0
        for (i in 0 until 3) for (k in 0 until 3) trace += a[3 * k + i] * b[3 * k + i]   // trace(A^T B)
        return Math.toDegrees(Math.acos(((trace - 1) / 2).coerceIn(-1.0, 1.0)))
    }

    /** True when the warped quad [q] (4 points x,y) is still a sane picture of the original [p]: convex, same winding, area within 3x. */
    fun saneQuad(p: FloatArray, q: FloatArray): Boolean {
        val a0 = area(p); val a1 = area(q)
        if (a0 == 0f || a1 == 0f || (a0 > 0) != (a1 > 0)) return false
        val r = a1 / a0
        if (r > MAX_AREA_RATIO || r < 1 / MAX_AREA_RATIO) return false
        var sign = 0
        for (i in 0 until 4) {
            val ax = q[2 * ((i + 1) % 4)] - q[2 * i]; val ay = q[2 * ((i + 1) % 4) + 1] - q[2 * i + 1]
            val bx = q[2 * ((i + 2) % 4)] - q[2 * ((i + 1) % 4)]; val by = q[2 * ((i + 2) % 4) + 1] - q[2 * ((i + 1) % 4) + 1]
            val c = if (ax * by - ay * bx > 0) 1 else -1
            if (sign == 0) sign = c else if (c != sign) return false
        }
        return true
    }

    const val MOVE_OK_M = 0.08
    const val MOVE_HIDE_M = 0.25
    const val TURN_OK_DEG = 25.0
    const val TURN_HIDE_DEG = 45.0
    const val RATIO_OK = 0.12
    const val RATIO_HIDE = 0.4
    private const val MAX_AREA_RATIO = 3f

    private fun sq(x: Double) = x * x
    private fun falloff(x: Double, ok: Double, hide: Double) = when { x <= ok -> 1.0; x >= hide -> 0.0; else -> 1 - (x - ok) / (hide - ok) }
    private fun area(q: FloatArray): Float {
        var s = 0f
        for (i in 0 until 4) s += q[2 * i] * q[2 * ((i + 1) % 4) + 1] - q[2 * ((i + 1) % 4)] * q[2 * i + 1]
        return s / 2
    }

    /** Applies [h] to (x, y) into [out] at [off]; false when the point maps behind the camera. */
    fun apply(h: DoubleArray, x: Float, y: Float, out: FloatArray, off: Int = 0): Boolean {
        val w = h[6] * x + h[7] * y + h[8]
        if (w <= 1e-9) return false
        out[off] = ((h[0] * x + h[1] * y + h[2]) / w).toFloat()
        out[off + 1] = ((h[3] * x + h[4] * y + h[5]) / w).toFloat()
        return true
    }

    private fun transpose(a: DoubleArray) = doubleArrayOf(a[0], a[3], a[6], a[1], a[4], a[7], a[2], a[5], a[8])
    private fun mul(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { i ->
        val r = i / 3; val c = i % 3
        a[3 * r] * b[c] + a[3 * r + 1] * b[3 + c] + a[3 * r + 2] * b[6 + c]
    }
}
