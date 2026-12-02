package dev.capturekit.segment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

class MaskMathTest {
    /** Camera at the origin looking down world -Z (identity rotation), 640 x 480. */
    private val cam = CameraSnapshot(1.0, 0.0, 0.0, 0.0, 0.0, 1.5, 0.0, 500.0, 500.0, 320.0, 240.0, 640, 480)

    private fun yawed(deg: Double): CameraSnapshot {
        val h = Math.toRadians(deg) / 2
        return cam.copy(qw = cos(h), qy = sin(h))
    }

    /** Image pixel of a point (ARCore camera axes: X right, Y up, looking down -Z). */
    private fun project(c: CameraSnapshot, x: Double, y: Double, z: Double): FloatArray {
        val r = c.rotation()
        val d = doubleArrayOf(x - c.tx, y - c.ty, z - c.tz)
        val g = DoubleArray(3) { r[it] * d[0] + r[3 + it] * d[1] + r[6 + it] * d[2] }
        return floatArrayOf((c.fx * g[0] / -g[2] + c.cx).toFloat(), (c.fy * -g[1] / -g[2] + c.cy).toFloat())
    }

    @Test fun warpIsIdentityWithoutMotion() {
        val h = MaskWarp.homography(cam, cam)
        val out = FloatArray(2)
        assertTrue(MaskWarp.apply(h, 100f, 50f, out))
        assertEquals(100f, out[0], 1e-3f); assertEquals(50f, out[1], 1e-3f)
    }

    @Test fun warpMatchesReprojectionUnderPureRotation() {
        val to = yawed(10.0)
        val h = MaskWarp.homography(cam, to)
        val out = FloatArray(2)
        for (p in listOf(doubleArrayOf(0.3, 1.2, -3.0), doubleArrayOf(-0.5, 2.0, -1.5), doubleArrayOf(0.1, 1.5, -6.0))) {
            val a = project(cam, p[0], p[1], p[2]); val b = project(to, p[0], p[1], p[2])
            assertTrue(MaskWarp.apply(h, a[0], a[1], out))
            assertEquals(b[0], out[0], 0.05f); assertEquals(b[1], out[1], 0.05f)
        }
    }

    @Test fun trustIsFullWhenStillAndAfterSmallTurns() {
        assertEquals(1f, MaskWarp.trust(cam, cam), 1e-6f)
        assertEquals(1f, MaskWarp.trust(cam, yawed(20.0)), 1e-6f)
    }

    @Test fun trustFadesWithTravelAndHidesAfterAQuarterMetre() {
        assertEquals(1f, MaskWarp.trust(cam, cam.copy(tx = 0.05)), 1e-6f)
        val mid = MaskWarp.trust(cam, cam.copy(tz = -0.165))
        assertTrue("half way between ok and hide: $mid", mid in 0.45f..0.55f)
        assertEquals(0f, MaskWarp.trust(cam, cam.copy(tx = 0.2, ty = 1.5 + 0.2)), 1e-6f)
    }

    @Test fun trustHidesAfterLargeTurns() {
        val mid = MaskWarp.trust(cam, yawed(35.0))
        assertTrue("$mid", mid in 0.45f..0.55f)
        assertEquals(0f, MaskWarp.trust(cam, yawed(60.0)), 1e-6f)
    }

    @Test fun saneQuadAcceptsSmallWarpsAndRejectsBlowUpsAndFolds() {
        val p = floatArrayOf(100f, 100f, 200f, 100f, 200f, 200f, 100f, 200f)
        assertTrue(MaskWarp.saneQuad(p, floatArrayOf(110f, 105f, 212f, 103f, 214f, 206f, 108f, 204f)))
        assertTrue(!MaskWarp.saneQuad(p, floatArrayOf(0f, 0f, 400f, 0f, 400f, 400f, 0f, 400f)))   // 16x the area
        assertTrue(!MaskWarp.saneQuad(p, floatArrayOf(100f, 100f, 200f, 200f, 200f, 100f, 100f, 200f)))   // bow-tie
        assertTrue(!MaskWarp.saneQuad(p, floatArrayOf(100f, 200f, 200f, 200f, 200f, 100f, 100f, 100f)))   // mirrored
    }

    @Test fun planeWarpFollowsWalkingForAPointAtThatDepth() {
        val to = yawed(12.0).copy(tx = 0.3, tz = -0.2)   // walked 36 cm and turned
        val p = doubleArrayOf(0.4, 1.3, -2.5)            // 2.5 m in front of the start camera
        val a = MaskWarp.project(cam, p[0], p[1], p[2])!!
        val b = MaskWarp.project(to, p[0], p[1], p[2])!!
        val h = MaskWarp.planeHomography(cam, to, a[2])
        val out = FloatArray(2)
        assertTrue(MaskWarp.apply(h, a[0].toFloat(), a[1].toFloat(), out))
        assertEquals(b[0].toFloat(), out[0], 0.05f); assertEquals(b[1].toFloat(), out[1], 0.05f)
        val r = MaskWarp.homography(cam, to)   // rotation only: clearly off for this walk
        MaskWarp.apply(r, a[0].toFloat(), a[1].toFloat(), out)
        assertTrue(Math.hypot(out[0] - b[0], out[1] - b[1].toDouble()) > 20)
    }

    @Test fun projectMatchesTheTestProjection() {
        val p = MaskWarp.project(cam, 0.3, 1.2, -3.0)!!
        val q = project(cam, 0.3, 1.2, -3.0)
        assertEquals(q[0], p[0].toFloat(), 1e-3f); assertEquals(q[1], p[1].toFloat(), 1e-3f); assertEquals(3.0, p[2], 1e-9)
        assertTrue(MaskWarp.project(cam, 0.0, 1.5, 1.0) == null)   // behind
    }

    @Test fun trustWithDepthScalesTravelByDistance() {
        val walked = cam.copy(tx = 0.3)
        assertEquals(1f, MaskWarp.trustWithDepth(cam, walked, 3.0), 1e-6f)    // 10 % of 3 m
        assertEquals(0f, MaskWarp.trustWithDepth(cam, walked, 0.5), 1e-6f)    // 60 % of 0.5 m
        assertEquals(0f, MaskWarp.trust(cam, walked), 1e-6f)                  // without depth it would hide
    }
}
