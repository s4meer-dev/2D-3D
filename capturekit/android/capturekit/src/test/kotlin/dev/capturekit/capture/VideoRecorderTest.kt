package dev.capturekit.capture

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class VideoRecorderTest {
    @Test fun `pacer keeps 15 fps from a 30 fps camera`() {
        val p = FramePacer(15)
        var taken = 0
        for (i in 0 until 300) {            // 10 s at 30 fps with a little jitter
            val t = i * 33_333_333L + (if (i % 2 == 0) 2_000_000L else -2_000_000L)
            if (p.due(t)) { p.taken(t); taken++ }
        }
        assertTrue("taken $taken", taken in 148..152)
    }

    @Test fun `pacer restarts after a pause instead of catching up`() {
        val p = FramePacer(15)
        p.taken(0L)
        assertFalse(p.due(30_000_000L))
        val afterPause = 5_000_000_000L
        assertTrue(p.due(afterPause)); p.taken(afterPause)
        assertFalse(p.due(afterPause + 33_333_333L))   // not a burst of frames to make up the gap
        assertTrue(p.due(afterPause + 66_666_667L))
    }

    @Test fun `planes with padding and interleaving copy tightly and back`() {
        val w = 4; val h = 3
        val rowStride = 7
        val src = ByteBuffer.allocate(rowStride * h)
        for (r in 0 until h) for (c in 0 until w) src.put(r * rowStride + c * 1, (10 * r + c).toByte())
        val out = ByteArray(w * h)
        VideoRecorder.copyPlane(src, rowStride, 1, w, h, out)
        assertArrayEquals(ByteArray(w * h) { (10 * (it / w) + it % w).toByte() }, out)

        val inter = ByteBuffer.allocate(2 * w * h)          // chroma plane with pixel stride 2
        for (r in 0 until h) for (c in 0 until w) inter.put(r * 2 * w + 2 * c, (50 + r * w + c).toByte())
        val u = ByteArray(w * h)
        VideoRecorder.copyPlane(inter, 2 * w, 2, w, h, u)
        assertArrayEquals(ByteArray(w * h) { (50 + it).toByte() }, u)

        val dst = ByteBuffer.allocate(2 * w * h)
        VideoRecorder.writePlane(u, w, h, dst, 2 * w, 2)
        for (r in 0 until h) for (c in 0 until w) assertEquals((50 + r * w + c).toByte(), dst.get(r * 2 * w + 2 * c))
    }

    @Test fun `frames json lists every time and says faces are not redacted`() {
        val j = VideoRecorder.framesJson(listOf(10L, 20L, 35L), 15, 2)
        assertTrue(j, j.contains("\"video\":\"video/video.mp4\""))
        assertTrue(j, j.contains("\"faces_redacted\":false"))
        assertTrue(j, j.contains("\"dropped\":2"))
        assertTrue(j, j.endsWith("\"t_ns\":[10,20,35]}"))
    }
}
