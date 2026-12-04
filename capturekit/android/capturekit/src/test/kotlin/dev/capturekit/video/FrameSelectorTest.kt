package dev.capturekit.video

import dev.capturekit.backend.ScanZip
import java.io.File
import java.nio.file.Files
import java.util.Random
import java.util.zip.ZipFile
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameSelectorTest {
    /** A wide, smooth random texture (values 0..1): a scene the camera pans across. */
    private fun scene(w: Int, h: Int, seed: Long = 1): Gray {
        val r = Random(seed)
        val coarse = Array(h / 8 + 2) { FloatArray(w / 8 + 2) { r.nextFloat() } }
        val px = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val gx = x / 8f; val gy = y / 8f; val ix = gx.toInt(); val iy = gy.toInt(); val fx = gx - ix; val fy = gy - iy
            px[y * w + x] = coarse[iy][ix] * (1 - fx) * (1 - fy) + coarse[iy][ix + 1] * fx * (1 - fy) + coarse[iy + 1][ix] * (1 - fx) * fy + coarse[iy + 1][ix + 1] * fx * fy
        }
        return Gray(w, h, px)
    }

    private fun window(s: Gray, x0: Int, w: Int): Gray = Gray(w, s.h, FloatArray(w * s.h) { s[x0 + it % w, it / w] })

    /** A pan at [pxPerCandidate] across a scene, one candidate every 1/6 s; [blurry] candidates get low sharpness. */
    private fun pan(n: Int, pxPerCandidate: Double, blurry: Set<Int> = emptySet()): List<Candidate> {
        val w = 128
        val s = scene((n * pxPerCandidate).toInt() + w + 2, 72)
        return (0 until n).map { i -> Candidate(i, (i * 1000.0 / FrameSelector.CANDIDATE_FPS).toLong(), if (i in blurry) 5.0 else 100.0 + i % 7, window(s, (i * pxPerCandidate).toInt(), w)) }
    }

    @Test fun `motion finds a known shift and reports the overlap`() {
        val s = scene(300, 72)
        val a = window(s, 0, 128)
        assertEquals(1.0, FrameSelector.motion(a, a).first, 1e-9)
        assertEquals(0.0, FrameSelector.motion(a, a).second, 1e-6)
        val (overlap, res) = FrameSelector.motion(a, window(s, 20, 128))
        assertEquals(1 - 20.0 / 128, overlap, 0.02)
        assertTrue("residual $res", res < 0.02)
    }

    @Test fun `unrelated pictures read as no overlap or a large residual`() {
        val (overlap, res) = FrameSelector.motion(window(scene(200, 72, 1), 0, 128), window(scene(200, 72, 99), 0, 128))
        assertTrue("overlap $overlap residual $res", overlap < 0.85 || res > FrameSelector.RESIDUAL_TRIGGER)
    }

    @Test fun `candidate times are 6 per second and capped for long videos`() {
        val t = FrameSelector.candidateTimesMs(10_000)
        assertEquals(60, t.size)
        assertEquals(0L, t.first())
        assertTrue(t.zipWithNext().all { (a, b) -> b - a in 166..167 })
        assertEquals(FrameSelector.MAX_CANDIDATES, FrameSelector.candidateTimesMs(30 * 60_000).size)
        assertTrue(FrameSelector.candidateTimesMs(0).isEmpty())
    }

    @Test fun `a steady pan keeps consecutive picks overlapping and lands in range`() {
        val c = pan(360, 4.0)   // 60 s
        val sel = FrameSelector.select(c)
        assertTrue("picked ${sel.picked.size}", sel.picked.size in FrameSelector.MIN_FRAMES..FrameSelector.MAX_FRAMES)
        assertEquals(sel.picked, sel.picked.sorted())
        for ((a, b) in sel.picked.zipWithNext()) {
            val shift = abs(b - a) * 4.0
            assertTrue("gap $a->$b shifts $shift px", shift <= (1 - sel.overlap) * 128 + 3 * 4.0 + 1)
            assertTrue("time gap", c[b].tMs - c[a].tMs >= FrameSelector.MIN_GAP_MS)
        }
    }

    @Test fun `blurry candidates are skipped when a sharp neighbour exists`() {
        val blurry = (0 until 360).filter { it % 3 == 1 }.toSet()
        val sel = FrameSelector.select(pan(360, 4.0, blurry))
        assertEquals(blurry.size, sel.blurry)
        assertTrue("picked a blurry frame", sel.picked.none { it in blurry })
    }

    @Test fun `a still video is filled up to the minimum and a fast one is capped`() {
        val still = FrameSelector.select(pan(120, 0.0))   // 20 s without motion: 1 per second, then filled
        assertEquals(FrameSelector.MIN_FRAMES, still.picked.size)
        val fast = FrameSelector.select(pan(720, 30.0))   // 2 min of fast motion
        assertTrue("picked ${fast.picked.size}", fast.picked.size in FrameSelector.MIN_FRAMES..FrameSelector.MAX_FRAMES)
    }

    @Test fun `sharpness is higher for detail than for flat gray`() {
        val flat = Gray(20, 20, FloatArray(400) { 128f })
        val r = Random(3)
        val noisy = Gray(20, 20, FloatArray(400) { r.nextFloat() * 255 })
        assertEquals(0.0, FrameSelector.sharpness(flat), 1e-9)
        assertTrue(FrameSelector.sharpness(noisy) > 1000)
    }

    // ---- frame set file + archive ----
    private fun doc(frames: List<FrameSet.Frame>) = FrameSet.Doc(
        "vid_20261130_005320", "Chair", 1_796_000_000_000, "Pixel 9", "Android 16", "1.0.0",
        FrameSet.Source("gallery", 42_000, 1920, 1080, 90, 30.0), 250, 4, 0.85, 1234, null, 900, 1600, frames,
    )

    @Test fun `frames json round trips and names the format`() {
        val frames = (0 until 3).map { FrameSet.Frame("frames/%06d.jpg".format(it), it * 500L, 12.3456, "ab".repeat(32)) }
        val text = FrameSet.toJson(doc(frames))
        val info = FrameSet.read(text)!!
        assertEquals("vid_20261130_005320", info.id)
        assertEquals(3, info.frames)
        assertEquals(42_000L, info.durationMs)
        assertEquals(frames.map { it.file }, info.files)
        val o = org.json.JSONObject(text)
        assertEquals("roomscan.frames", o.getString("format"))
        assertEquals(1, o.getInt("version"))
        assertTrue(o.getJSONObject("camera").isNull("focal_px"))
        assertEquals("2026-11-30T00:53:20Z", o.getString("created"))
        assertEquals(12.35, o.getJSONArray("frames").getJSONObject(0).getDouble("sharpness"), 1e-9)
    }

    @Test fun `a frame set listing a file outside frames is refused`() {
        assertNull(FrameSet.read(FrameSet.toJson(doc(listOf(FrameSet.Frame("../secret.jpg", 0, 1.0, "00"))))))
        assertNull(FrameSet.read("""{"format":"other"}"""))
        assertNull(FrameSet.read("not json"))
    }

    @Test fun `the archive holds frames json first and only the listed frames`() {
        val d = Files.createTempDirectory("fs").toFile()
        File(d, "frames").mkdirs()
        val frames = (0 until 3).map { i ->
            File(d, "frames/%06d.jpg".format(i)).writeBytes(ByteArray(3000) { (it * (i + 1)).toByte() })
            FrameSet.Frame("frames/%06d.jpg".format(i), i * 400L, 10.0, "00")
        }
        File(d, "frames/extra.jpg").writeBytes(ByteArray(10))
        File(d, "source.mp4").writeBytes(ByteArray(10))
        File(d, FrameSet.MANIFEST).writeText(FrameSet.toJson(doc(frames)))
        val out = File(d.parentFile, d.name + ".zip")
        ScanZip.packFrameSet(d, out)
        ZipFile(out).use { z -> assertEquals(listOf(FrameSet.MANIFEST) + frames.map { it.file }, z.entries().toList().map { it.name }) }
        assertTrue(FrameSet.isFrameSet(d))
    }

    @Test fun `ids are utc timestamps and validated`() {
        assertEquals("vid_20261130_005320", FrameSet.newId(1_796_000_000_000))
        assertTrue(FrameSet.validId("vid_1"))
        assertTrue(!FrameSet.validId("..") && !FrameSet.validId("a/b") && !FrameSet.validId(""))
    }

    @Test fun `area resize averages the covered pixels`() {
        val g = Gray(4, 2, floatArrayOf(0f, 2f, 4f, 6f, 2f, 4f, 6f, 8f))
        val r = FrameSelector.resizeArea(g, 2, 1)
        assertEquals(2.0f, r.px[0], 1e-6f)   // mean of 0, 2, 2, 4
        assertEquals(6.0f, r.px[1], 1e-6f)   // mean of 4, 6, 6, 8
        val big = Gray(480, 270, FloatArray(480 * 270) { 0.5f })
        val t = FrameSelector.resizeArea(big, 128, 72)
        assertTrue(t.px.all { abs(it - 0.5f) < 1e-6f })
    }

    @Test fun `luma is area-averaged from a strided, cropped plane`() {
        // 4x2 crop at (1, 1) of a plane with row stride 8 and pixel stride 2 (interleaved like NV12 chroma)
        val plane = ByteArray(8 * 4)
        val vals = arrayOf(intArrayOf(10, 20, 30, 40), intArrayOf(50, 60, 70, 200))
        for (r in 0 until 2) for (c in 0 until 4) plane[(1 + r) * 8 + (1 + c) * 2] = vals[r][c].toByte()
        val g = Yuv.lumaArea(plane, 8, 2, 1, 1, 4, 2, 2, 1)
        assertEquals((10 + 20 + 50 + 60) / 4f, g.px[0], 1e-4f)
        assertEquals((30 + 40 + 70 + 200) / 4f, g.px[1], 1e-4f)   // 200 > 127: bytes are read unsigned
    }

    @Test fun `rotation turns clockwise like a player does`() {
        val g = Gray(3, 2, floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f))   // rows: 1 2 3 / 4 5 6
        val r90 = Yuv.rotate(g, 90)
        assertEquals(2, r90.w); assertEquals(3, r90.h)
        assertTrue(r90.px.contentEquals(floatArrayOf(4f, 1f, 5f, 2f, 6f, 3f)))   // rows: 4 1 / 5 2 / 6 3
        assertTrue(Yuv.rotate(g, 180).px.contentEquals(floatArrayOf(6f, 5f, 4f, 3f, 2f, 1f)))
        assertTrue(Yuv.rotate(g, 270).px.contentEquals(floatArrayOf(3f, 6f, 2f, 5f, 1f, 4f)))   // rows: 3 6 / 2 5 / 1 4
        assertTrue(Yuv.rotate(Yuv.rotate(Yuv.rotate(Yuv.rotate(g, 90), 90), 90), 90).px.contentEquals(g.px))
    }

    @Test fun `yuv black, white and red convert to the right colours`() {
        fun one(y: Int, u: Int, v: Int): Int {
            val p = { x: Int -> Yuv.Plane(byteArrayOf(x.toByte()), 1, 1) }
            return Yuv.argb(p(y), p(u), p(v), 0, 0, 1, 1)[0]
        }
        assertEquals(0xFF000000.toInt(), one(16, 128, 128))
        assertEquals(0xFFFFFFFF.toInt(), one(235, 128, 128))
        val red = one(81, 90, 240)   // BT.601 limited-range red
        assertTrue("red ${Integer.toHexString(red)}", (red shr 16 and 255) > 240 && (red shr 8 and 255) < 15 && (red and 255) < 15)
    }

    @Test fun `fit keeps the aspect, never upscales and gives even sizes`() {
        assertEquals(1600 to 900, VideoFrameExtractor.fit(3840, 2160, 1600))
        assertEquals(900 to 1600, VideoFrameExtractor.fit(2160, 3840, 1600))
        assertEquals(640 to 480, VideoFrameExtractor.fit(640, 480, 1600))
        assertEquals(128 to 72, VideoFrameExtractor.fit(1920, 1080, 128))
    }
}
