package dev.capturekit.segment

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

object TestInstances {
    /** A round object: logits = signed distance to a circle (0..1 upright coordinates), scaled like the model. */
    fun disc(cocoId: Int, cx: Float, cy: Float, r: Float, score: Float = 0.9f): Instance {
        val s = InstanceDecoder.MASK
        val f = FloatArray(s * s) { 40f * (r - hypot((it % s + 0.5f) / s - cx, (it / s + 0.5f) / s - cy)) }
        return Instance(cocoId, score, Box2(cx - r, cy - r, cx + r, cy + r), s, f)
    }
}

class InstanceTest {
    private val cam = CameraSnapshot(1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 500.0, 500.0, 320.0, 240.0, 640, 480)
    private fun yawed(deg: Double): CameraSnapshot { val h = Math.toRadians(deg) / 2; return cam.copy(qw = cos(h), qy = sin(h)) }

    // ---- decoder ----
    @Test fun referencePointsFollowTheBestProposals() {
        val cls = FloatArray(InstanceDecoder.PROPOSALS * InstanceDecoder.CLASSES) { -9f }
        cls[300 * InstanceDecoder.CLASSES + 5] = 4f
        val out = FloatArray(InstanceDecoder.QUERIES * 4)
        val zero = FloatArray(InstanceDecoder.PROPOSALS * 4)
        InstanceDecoder.referencePoints(cls, zero, FloatArray(InstanceDecoder.QUERIES * 4), out)
        assertEquals((300 % 26 + 0.5f) / 26, out[0], 1e-6f)   // zero deltas: the grid cell itself
        assertEquals((300 / 26 + 0.5f) / 26, out[1], 1e-6f)
        assertEquals(0.05f, out[2], 1e-6f)
        val ref = FloatArray(InstanceDecoder.QUERIES * 4).also { it[0] = 2f; it[2] = ln(3f) }
        InstanceDecoder.referencePoints(cls, zero, ref, out)
        assertEquals((300 % 26 + 0.5f) / 26 + 2f * 0.05f, out[0], 1e-6f)
        assertEquals(0.15f, out[2], 1e-6f)
    }

    private fun outputs(vararg objects: Triple<Int, Float, Box2>): Triple<FloatArray, FloatArray, FloatArray> {
        val boxes = FloatArray(InstanceDecoder.QUERIES * 4) { 0.5f }
        val logits = FloatArray(InstanceDecoder.QUERIES * InstanceDecoder.CLASSES) { -9f }
        val m = InstanceDecoder.MASK * InstanceDecoder.MASK
        val masks = FloatArray(InstanceDecoder.QUERIES * m) { -5f }
        for ((q, o) in objects.withIndex()) {
            logits[q * InstanceDecoder.CLASSES + o.first] = ln(o.second / (1 - o.second))
            boxes[4 * q] = o.third.cx; boxes[4 * q + 1] = o.third.cy
            boxes[4 * q + 2] = o.third.x1 - o.third.x0; boxes[4 * q + 3] = o.third.y1 - o.third.y0
            for (i in 0 until 50) masks[q * m + i] = 3f
        }
        return Triple(boxes, logits, masks)
    }

    @Test fun decodeKeepsConfidentObjectsAndDropsDuplicatesAndUnknownClasses() {
        val b = Box2(0.1f, 0.1f, 0.5f, 0.5f)
        val (boxes, logits, masks) = outputs(
            Triple(62, 0.9f, b),
            Triple(62, 0.8f, Box2(0.12f, 0.1f, 0.5f, 0.5f)),      // same chair again
            Triple(63, 0.7f, Box2(0.5f, 0.5f, 0.9f, 0.9f)),
            Triple(64, 0.2f, b),                                  // not confident
            Triple(12, 0.9f, Box2(0.6f, 0f, 0.9f, 0.3f)),         // a gap in the COCO numbering
            Triple(65, 0.9f, Box2(0.5f, 0.5f, 0.505f, 0.505f)),   // too small
        )
        val out = InstanceDecoder.decode(boxes, logits, masks, accept = CocoLabels::known)
        assertEquals(listOf(62, 63), out.map { it.cocoId })
        assertEquals(0.9f, out[0].score, 1e-4f)
        assertEquals(0.1f, out[0].box.x0, 1e-5f)
    }

    @Test fun decodeSurvivesNaN() {
        val (boxes, logits, masks) = outputs(Triple(62, 0.9f, Box2(0.1f, 0.1f, 0.5f, 0.5f)))
        boxes[0] = Float.NaN
        assertTrue(InstanceDecoder.decode(boxes, logits, masks).isEmpty())
    }

    // ---- raster ----
    @Test fun tileCoversTheMaskWithASolidEdgeAndSoftFill() {
        val t = MaskRaster.tile(TestInstances.disc(62, 0.5f, 0.5f, 0.25f), 0xFF00FF00.toInt())!!
        assertEquals(0.5f, t.cx, 0.01f); assertEquals(0.5f, t.cy, 0.01f)
        fun alphaAt(u: Float, v: Float): Int {
            val x = ((u - t.box.x0) / (t.box.x1 - t.box.x0) * t.w).toInt().coerceIn(0, t.w - 1)
            val y = ((v - t.box.y0) / (t.box.y1 - t.box.y0) * t.h).toInt().coerceIn(0, t.h - 1)
            return t.px[y * t.w + x] ushr 24
        }
        assertTrue(alphaAt(0.5f, 0.5f) in 110..145)            // translucent inside
        assertTrue(alphaAt(0.5f + 0.2465f, 0.5f) > 200)        // solid outline
        assertEquals(0, alphaAt(0.5f + 0.19f, 0.5f + 0.19f))   // outside the circle, inside the box
        assertEquals(0x00FF00, t.px[t.h / 2 * t.w + t.w / 2] and 0xFFFFFF)
    }

    @Test fun emptyMaskGivesNoTile() =
        assertNull(MaskRaster.tile(Instance(62, 0.9f, Box2(0.4f, 0.4f, 0.6f, 0.6f), 78, FloatArray(78 * 78) { -1f }), -1))

    // ---- upright mapping ----
    @Test fun uprightMappingIsAQuarterTurnEach() {
        fun at(u: Float, v: Float, r: Int) = Upright.toSensor(u, v, r).let { Upright.x(it) to Upright.y(it) }
        assertEquals(0.2f to 0.7f, at(0.2f, 0.7f, 0))
        val (x, y) = at(0f, 0f, 90)     // top-left of the upright picture = bottom-left of the sensor picture
        assertEquals(0f, x, 1e-6f); assertEquals(1f, y, 1e-6f)
        val (x2, y2) = at(0.2f, 0.7f, 180)
        assertEquals(0.8f, x2, 1e-6f); assertEquals(0.3f, y2, 1e-6f)
        val (x3, y3) = at(0f, 0f, 270)
        assertEquals(1f, x3, 1e-6f); assertEquals(0f, y3, 1e-6f)
    }

    @Test fun chwIsUprightAndNormalised() {
        // 4 x 2 sensor image, right half white: upright (90 degrees clockwise) that is the BOTTOM half.
        val y = ByteArray(8) { if (it % 4 >= 2) -1 else 0 }
        val out = FloatArray(3 * 4 * 4)
        SegImage(4, 2, 90, y, 4, ByteArray(0), ByteArray(0), 2, 1).toChw(4, out)
        assertTrue(out[0] < -1.5f)                   // top-left dark
        assertTrue(out[15] > 1.5f)                   // bottom-right bright
        assertTrue(abs(out[12] - out[15]) < 1e-3f)   // a whole row alike
    }

    // ---- tracker ----
    @Test fun identityAndColourSurviveTurningAwayAndBack() {
        val t = InstanceTracker()
        val a = t.update(listOf(TestInstances.disc(62, 0.5f, 0.5f, 0.1f)), cam, 0).single().track
        repeat(6) { t.update(emptyList(), yawed(60.0), 0) }
        assertEquals(a, t.update(listOf(TestInstances.disc(62, 0.52f, 0.5f, 0.1f)), yawed(1.0), 0).single().track)
    }

    @Test fun aMovedCameraStillMatchesByPrediction() {
        val t = InstanceTracker()
        val a = t.update(listOf(TestInstances.disc(62, 0.3f, 0.5f, 0.08f)), cam, 0).single().track
        val p = FloatArray(2)
        MaskWarp.apply(MaskWarp.homography(cam, yawed(-10.0)), 0.3f * 640, 240f, p)
        assertTrue(abs(p[0] / 640 - 0.3f) > 0.1f)    // the picture moved by more than the object is wide
        assertEquals(a.id, t.update(listOf(TestInstances.disc(62, p[0] / 640, 0.5f, 0.08f)), yawed(-10.0), 0).single().track.id)
    }

    @Test fun twoChairsStayTwoAndOtherClassesNeverSwap() {
        val t = InstanceTracker()
        val first = t.update(listOf(TestInstances.disc(62, 0.25f, 0.5f, 0.1f), TestInstances.disc(62, 0.75f, 0.5f, 0.1f), TestInstances.disc(63, 0.5f, 0.8f, 0.1f)), cam, 0)
        val again = t.update(listOf(TestInstances.disc(63, 0.5f, 0.8f, 0.1f), TestInstances.disc(62, 0.76f, 0.5f, 0.1f), TestInstances.disc(62, 0.26f, 0.5f, 0.1f)), cam, 0)
        assertEquals(first.map { it.track.id }.reversed(), again.map { it.track.id })
        assertEquals(3, first.map { it.track.color }.toSet().size)
        val other = t.update(listOf(TestInstances.disc(65, 0.25f, 0.5f, 0.1f)), cam, 0).first { it.track.cocoId == 65 }
        assertFalse(other.track.id in first.map { it.track.id })
    }

    @Test fun aBrieflyMissedObjectKeepsItsMaskThenGoes() {
        val t = InstanceTracker()
        t.update(listOf(TestInstances.disc(62, 0.5f, 0.5f, 0.1f)), cam, 0)
        repeat(InstanceTracker.HOLD_RUNS) { assertEquals(1, t.update(emptyList(), cam, 0).size) }
        assertTrue(t.update(emptyList(), cam, 0).isEmpty())
    }

    @Test fun memoryIsBounded() {
        val t = InstanceTracker(capacity = 5)
        for (i in 0 until 40) t.update(listOf(TestInstances.disc(i % 80 + 1, (i % 9) / 10f + 0.05f, 0.5f, 0.03f)), cam, 0)
        assertTrue(t.size <= 5)
    }

    @Test fun labelsAndColours() {
        for (i in 1..40) assertNotEquals(Palette.colorFor(i), Palette.colorFor(i + 1))
        assertEquals("sofa", CocoLabels.name(63)); assertFalse(CocoLabels.known(12))
        assertEquals(dev.capturekit.capture.LabelMap.CHAIR, CocoLabels.coreClass(62))
    }
}
