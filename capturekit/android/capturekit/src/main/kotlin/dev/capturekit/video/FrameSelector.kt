package dev.capturekit.video

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** A gray picture, row-major. Thumbnails hold 0..1, sharpness pictures 0..255. */
class Gray(val w: Int, val h: Int, val px: FloatArray) {
    init { require(w > 0 && h > 0 && px.size == w * h) { "bad size" } }
    operator fun get(x: Int, y: Int) = px[y * w + x]
}

/** One sampled moment of the video: when, how sharp, and a small picture to measure motion on. */
class Candidate(val index: Int, val tMs: Long, val sharpness: Double, val thumb: Gray)

/** The picked candidate indices (increasing), the overlap target that produced them, and how many candidates were blurry. */
data class Selection(val picked: List<Int>, val overlap: Double, val blurry: Int)

/**
 * Which frames of a video make a good 3D model. Same rules and constants as the server's reference implementation
 * (roomscan-recon `server/frame_select.py`, format docs/FRAMES.md): a keyframe is due when the view overlaps the last
 * keyframe less than the target, or still differs after the best 2D alignment (turns, zoom), or after [MAX_GAP_MS];
 * the sharpest of the last few candidates is taken. The target is tuned so the count lands in
 * [MIN_FRAMES]..[MAX_FRAMES]. Pure Kotlin: unit-tested on the JVM.
 */
object FrameSelector {
    const val CANDIDATE_FPS = 6.0
    const val MAX_CANDIDATES = 720
    const val THUMB_LONG = 128
    const val SHARP_LONG = 480
    const val SEARCH = 0.35
    const val TARGET_OVERLAP = 0.85
    const val MIN_OVERLAP = 0.55
    const val MAX_OVERLAP = 0.92
    const val RESIDUAL_TRIGGER = 0.08
    const val LOOK_BACK = 3
    const val BLUR_REL = 0.35
    const val MIN_GAP_MS = 250L
    const val MAX_GAP_MS = 1000L
    const val MIN_FRAMES = 30
    const val MAX_FRAMES = 200
    const val OUT_LONG = 1600

    /** Sample times in ms: [CANDIDATE_FPS], sparser for long videos (at most [MAX_CANDIDATES]). */
    fun candidateTimesMs(durationMs: Long): List<Long> {
        if (durationMs <= 0) return emptyList()
        val step = max(1000.0 / CANDIDATE_FPS, durationMs.toDouble() / MAX_CANDIDATES)
        val out = ArrayList<Long>()
        var k = 0
        while (k * step < durationMs) { out.add((k * step).roundToInt().toLong()); k++ }
        return out
    }

    /** Variance of the 4-neighbour Laplacian (gray 0..255). */
    fun sharpness(g: Gray): Double {
        if (g.w < 3 || g.h < 3) return 0.0
        var s = 0.0; var s2 = 0.0; var n = 0
        for (y in 1 until g.h - 1) for (x in 1 until g.w - 1) {
            val l = (g[x - 1, y] + g[x + 1, y] + g[x, y - 1] + g[x, y + 1] - 4 * g[x, y]).toDouble()
            s += l; s2 += l * l; n++
        }
        val m = s / n
        return s2 / n - m * m
    }

    /** Area-average resize (like OpenCV INTER_AREA when shrinking): each output pixel is the mean of the source pixels whose centres fall inside it. */
    fun resizeArea(a: Gray, w: Int, h: Int): Gray {
        val sum = FloatArray(w * h); val cnt = IntArray(w * h)
        for (y in 0 until a.h) {
            val oy = min(h - 1, ((y + 0.5f) * h / a.h).toInt())
            for (x in 0 until a.w) {
                val o = oy * w + min(w - 1, ((x + 0.5f) * w / a.w).toInt())
                sum[o] += a[x, y]; cnt[o]++
            }
        }
        return Gray(w, h, FloatArray(w * h) { if (cnt[it] > 0) sum[it] / cnt[it] else 0f })
    }

    fun downsample(a: Gray): Gray {
        val w = a.w / 2; val h = a.h / 2
        val o = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w)
            o[y * w + x] = (a[2 * x, 2 * y] + a[2 * x, 2 * y + 1] + a[2 * x + 1, 2 * y] + a[2 * x + 1, 2 * y + 1]) * 0.25f
        return Gray(w, h, o)
    }

    /** Mean abs difference between a(x, y) and b(x - dx, y - dy) over the overlap; infinity under a fifth of the picture. */
    private fun mad(a: Gray, b: Gray, dx: Int, dy: Int): Double {
        val x0 = max(0, dx); val x1 = min(a.w, a.w + dx)
        val y0 = max(0, dy); val y1 = min(a.h, a.h + dy)
        if ((x1 - x0) * (y1 - y0) < 0.2 * a.w * a.h) return Double.POSITIVE_INFINITY
        var s = 0.0
        for (y in y0 until y1) {
            val ra = y * a.w; val rb = (y - dy) * b.w - dx
            for (x in x0 until x1) s += abs(a.px[ra + x] - b.px[rb + x])
        }
        return s / ((x1 - x0) * (y1 - y0))
    }

    private fun search(a: Gray, b: Gray, cx: Int, cy: Int, r: Int): Triple<Int, Int, Double> {
        var best = Triple(cx, cy, mad(a, b, cx, cy))
        for (dy in cy - r..cy + r) for (dx in cx - r..cx + r) {
            val m = mad(a, b, dx, dy)
            if (m < best.third) best = Triple(dx, dy, m)
        }
        return best
    }

    /**
     * Best 2D shift (dx, dy, residual) between thumbnails: a(x, y) matches b(x - dx, y - dy), so the picture content moved
     * by (-dx, -dy) from [a] to [b]. Coarse-to-fine: quarter size over +-[search] of the side, then +-2 px at half and
     * at full size (same as the server's reference).
     */
    fun shift(a: Gray, b: Gray, search: Double = SEARCH): Triple<Int, Int, Double> {
        if (a.w != b.w || a.h != b.h) return Triple(0, 0, Double.POSITIVE_INFINITY)
        val ha = downsample(a); val hb = downsample(b)
        val qa = downsample(ha); val qb = downsample(hb)
        val r = max(1, (search * max(qa.w, qa.h) + 0.5).toInt())
        val q = search(qa, qb, 0, 0, r)
        val h = search(ha, hb, q.first * 2, q.second * 2, 2)
        return search(a, b, h.first * 2, h.second * 2, 2)
    }

    /** (overlap 0..1, residual) of thumbnail [b] against [a]: coarse-to-fine 2D shift search. */
    fun motion(a: Gray, b: Gray): Pair<Double, Double> {
        if (a.w != b.w || a.h != b.h) return 0.0 to 1.0
        val (dx, dy, res) = shift(a, b)
        if (res.isInfinite()) return 0.0 to 1.0
        val overlap = max(0.0, 1 - abs(dx).toDouble() / a.w) * max(0.0, 1 - abs(dy).toDouble() / a.h)
        return overlap to res
    }

    private fun sharpest(c: List<Candidate>, idx: List<Int>, floor: Double): Int {
        val sharp = idx.filter { c[it].sharpness >= floor }
        return sharp.ifEmpty { idx }.maxBy { c[it].sharpness }
    }

    private fun pass(c: List<Candidate>, target: Double, floor: Double, memo: HashMap<Long, Pair<Double, Double>>): List<Int> {
        fun mo(k: Int, i: Int) = memo.getOrPut((k.toLong() shl 32) or i.toLong()) { motion(c[k].thumb, c[i].thumb) }   // pairs recur across passes
        val n = c.size
        if (n == 0) return emptyList()
        val picked = mutableListOf(sharpest(c, (0 until min(LOOK_BACK, n)).toList(), floor))
        var i = picked[0] + 1
        while (i < n) {
            val k = c[picked.last()]
            val gap = c[i].tMs - k.tMs
            if (gap < MIN_GAP_MS) { i++; continue }
            val (overlap, res) = mo(picked.last(), i)
            if (overlap >= target && res <= RESIDUAL_TRIGGER && gap < MAX_GAP_MS) { i++; continue }
            val back = (max(picked.last() + 1, i - LOOK_BACK + 1)..i).filter { c[it].tMs - k.tMs >= MIN_GAP_MS }
            val j = sharpest(c, back, floor)
            picked.add(j)
            i = j + 1
        }
        val last = picked.last()
        if (n - 1 > last) {
            val (overlap, res) = mo(last, n - 1)
            if (overlap < 0.95 || res > RESIDUAL_TRIGGER / 2) picked.add(sharpest(c, (max(last + 1, n - LOOK_BACK) until n).toList(), floor))
        }
        return picked
    }

    private fun thin(picked: List<Int>, n: Int): List<Int> =
        (0 until n).map { picked[(it * (picked.size - 1).toDouble() / (n - 1)).roundToInt()] }.distinct().sorted()

    private fun fill(c: List<Candidate>, picked: List<Int>, n: Int, floor: Double): List<Int> {
        val out = picked.sorted().toMutableList()
        if (out.isNotEmpty() && out[0] > 0) out.add(0, sharpest(c, (0 until out[0]).toList(), floor))
        while (out.size < min(n, c.size)) {
            var size = 0; var k = 0
            for (j in 0 until out.size - 1) if (out[j + 1] - out[j] >= size) { size = out[j + 1] - out[j]; k = j }   // ties: the later gap, like Python's max
            if (size < 2) break
            out.add(k + 1, sharpest(c, (out[k] + 1 until out[k + 1]).toList(), floor))
        }
        return out
    }

    /** Keyframes for the model, [MIN_FRAMES]..[MAX_FRAMES] of them when the video allows it. */
    fun select(c: List<Candidate>): Selection {
        val floor = if (c.isEmpty()) 0.0 else BLUR_REL * median(c.map { it.sharpness })
        val blurry = c.count { it.sharpness < floor }
        var target = TARGET_OVERLAP
        val memo = HashMap<Long, Pair<Double, Double>>()
        var picked = pass(c, target, floor, memo)
        while (picked.size > MAX_FRAMES && target > MIN_OVERLAP + 1e-9) { target = round2(target - 0.05); picked = pass(c, target, floor, memo) }
        while (picked.size < MIN_FRAMES && target < MAX_OVERLAP - 1e-9) { target = round2(target + 0.04); picked = pass(c, target, floor, memo) }
        if (picked.size > MAX_FRAMES) picked = thin(picked, MAX_FRAMES)
        if (picked.size < MIN_FRAMES) picked = fill(c, picked, MIN_FRAMES, floor)
        return Selection(picked, target, blurry)
    }

    private fun round2(v: Double) = Math.round(v * 100) / 100.0
    private fun median(v: List<Double>): Double { val s = v.sorted(); val n = s.size; return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2 }
}
