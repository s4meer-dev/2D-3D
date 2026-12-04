package dev.capturekit.video

import dev.capturekit.segment.Box2
import dev.capturekit.segment.MaskTile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveMasksTest {
    private fun tile(x0: Float, y0: Float, x1: Float, y1: Float) = MaskTile(2, 2, IntArray(4), Box2(x0, y0, x1, y1), (x0 + x1) / 2, (y0 + y1) / 2)
    private fun seen(id: Int, t: MaskTile, label: String? = "chair") = LiveMasks.Seen(id, label, 0xFF00FF00.toInt(), t)

    @Test fun `a new object fades in and sits where the model put it`() {
        val m = LiveMasks()
        m.onRun(0, listOf(seen(1, tile(0.2f, 0.2f, 0.4f, 0.5f))), 0f, 0f)
        assertEquals(0f, m.frame(0, 0f, 0f).single().alpha, 1e-6f)
        val later = m.frame(300, 0f, 0f).single()
        assertEquals(1f, later.alpha, 1e-6f)
        assertEquals(0.2f, later.box.x0, 1e-4f)
        assertEquals(listOf("chair"), m.labels())
    }

    @Test fun `a moved answer is eased into, not jumped to`() {
        val m = LiveMasks()
        m.onRun(0, listOf(seen(1, tile(0.2f, 0.2f, 0.4f, 0.4f))), 0f, 0f)
        m.frame(0, 0f, 0f)
        m.onRun(1000, listOf(seen(1, tile(0.5f, 0.2f, 0.7f, 0.4f))), 0f, 0f)
        m.frame(1000, 0f, 0f)
        val step = m.frame(1016, 0f, 0f).single()
        assertTrue("moved part of the way: ${step.box.x0}", step.box.x0 > 0.2f && step.box.x0 < 0.4f)
        assertTrue(step.previous != null && step.cross < 1f)   // the old shape is still fading out
        var last = step
        for (t in 1032L..1600L step 16) last = m.frame(t, 0f, 0f).single()
        assertEquals(0.5f, last.box.x0, 2e-3f)
        assertNull(last.previous)
    }

    @Test fun `between answers masks follow the camera motion`() {
        val m = LiveMasks()
        m.onRun(0, listOf(seen(1, tile(0.4f, 0.4f, 0.6f, 0.6f))), 0.1f, 0f)   // made when the total shift was 0.1
        var d = m.frame(0, 0.1f, 0f).single()
        for (t in 16L..800L step 16) d = m.frame(t, 0.0f, 0f).single()      // content moved left by 0.1 since
        assertEquals(0.3f, d.box.x0, 2e-3f)
        assertEquals(0.4f, d.box.y0, 1e-4f)
    }

    @Test fun `a lost object is held briefly, then fades out and is forgotten`() {
        val m = LiveMasks(holdMs = 1000, fadeOutMs = 400)
        m.onRun(0, listOf(seen(1, tile(0.1f, 0.1f, 0.3f, 0.3f))), 0f, 0f)
        assertEquals(1f, m.frame(900, 0f, 0f).single().alpha, 1e-6f)
        assertEquals(0.5f, m.frame(1200, 0f, 0f).single().alpha, 1e-3f)
        assertTrue(m.frame(1500, 0f, 0f).isEmpty())
        assertEquals(0, m.count)
    }

    @Test fun `unsure objects keep their colour but get no name`() {
        val m = LiveMasks()
        m.onRun(0, listOf(seen(1, tile(0.1f, 0.1f, 0.3f, 0.3f), null), seen(2, tile(0.5f, 0.5f, 0.9f, 0.9f), "laptop")), 0f, 0f)
        val d = m.frame(300, 0f, 0f)
        assertEquals(2, d.size)
        assertEquals(2, d.first().id)   // largest first, so small ones draw on top
        assertEquals(listOf("laptop"), m.labels())
    }

    @Test fun `shift reports how the picture content moved`() {
        val w = 96; val h = 54
        val r = java.util.Random(4)
        val scene = FloatArray((w + 20) * h) { r.nextFloat() }
        fun win(x0: Int) = Gray(w, h, FloatArray(w * h) { scene[(it / w) * (w + 20) + x0 + it % w] })
        val (dx, dy, res) = FrameSelector.shift(win(0), win(6), 0.2)   // camera moved right: content moved left by 6
        assertEquals(6, dx); assertEquals(0, dy)
        assertTrue(res < 1e-6)
    }
}
