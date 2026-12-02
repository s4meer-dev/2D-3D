package dev.capturekit.segment

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/** Axis-aligned box (x0 < x1, y0 < y1); the unit (pixels or 0..1) is the caller's. */
data class Box2(val x0: Float, val y0: Float, val x1: Float, val y1: Float) {
    val area: Float get() = max(0f, x1 - x0) * max(0f, y1 - y0)
    val cx: Float get() = (x0 + x1) / 2
    val cy: Float get() = (y0 + y1) / 2

    fun intersection(o: Box2): Float {
        val w = min(x1, o.x1) - max(x0, o.x0)
        val h = min(y1, o.y1) - max(y0, o.y0)
        return if (w <= 0f || h <= 0f) 0f else w * h
    }

    fun iou(o: Box2): Float {
        val i = intersection(o)
        val union = area + o.area - i
        return if (union > 0f) i / union else 0f
    }
}

/**
 * One object the model found. [cocoId] = COCO category id, [box] = 0..1 of the UPRIGHT image, [logits] = [side] x [side]
 * row-major mask logits over the whole upright image (inside = > 0).
 */
class Instance(val cocoId: Int, val score: Float, val box: Box2, val side: Int, val logits: FloatArray)

/**
 * Host-side maths of RF-DETR-Seg Nano (model card of litert-community/RF-DETR-Seg-Nano-LiteRT): the proposal step
 * between its two graphs and the decoding of the second graph's outputs. Pure, JVM-tested.
 */
object InstanceDecoder {
    const val QUERIES = 100
    const val CLASSES = 91
    const val GRID = 26
    const val PROPOSALS = GRID * GRID
    const val MASK = 78
    private const val PROPOSAL_WH = 0.05f

    /**
     * Encoder class logits [PROPOSALS x CLASSES] + box deltas [PROPOSALS x 4] + learned [refEmbed] [QUERIES x 4] ->
     * reference boxes [QUERIES x 4] (cx, cy, w, h), best proposal first, written to [out].
     */
    fun referencePoints(encClass: FloatArray, encDelta: FloatArray, refEmbed: FloatArray, out: FloatArray) {
        val best = FloatArray(PROPOSALS) { p ->
            var m = Float.NEGATIVE_INFINITY
            val o = p * CLASSES
            for (c in 0 until CLASSES) if (encClass[o + c] > m) m = encClass[o + c]
            m
        }
        val order = (0 until PROPOSALS).sortedByDescending { best[it] }
        for (q in 0 until QUERIES) {
            val p = order[q]
            val gx = (p % GRID + 0.5f) / GRID
            val gy = (p / GRID + 0.5f) / GRID
            val cx = encDelta[4 * p] * PROPOSAL_WH + gx
            val cy = encDelta[4 * p + 1] * PROPOSAL_WH + gy
            val w = exp(encDelta[4 * p + 2]) * PROPOSAL_WH
            val h = exp(encDelta[4 * p + 3]) * PROPOSAL_WH
            out[4 * q] = refEmbed[4 * q] * w + cx
            out[4 * q + 1] = refEmbed[4 * q + 1] * h + cy
            out[4 * q + 2] = exp(refEmbed[4 * q + 2]) * w
            out[4 * q + 3] = exp(refEmbed[4 * q + 3]) * h
        }
    }

    /** Second graph's outputs -> objects, best first: score gate, then overlap suppression (same class, or near-identical boxes). */
    fun decode(
        boxes: FloatArray, logits: FloatArray, masks: FloatArray,
        minScore: Float = MIN_SCORE, max: Int = MAX_INSTANCES, accept: (Int) -> Boolean = { true },
    ): List<Instance> {
        class Cand(val q: Int, val cls: Int, val score: Float, val box: Box2)
        val cands = ArrayList<Cand>()
        for (q in 0 until QUERIES) {
            var cls = 0
            var top = Float.NEGATIVE_INFINITY
            for (c in 1 until CLASSES) { val l = logits[q * CLASSES + c]; if (l > top) { top = l; cls = c } }   // id 0 is unused
            val score = 1f / (1f + exp(-top))
            if (!(score >= minScore) || !accept(cls)) continue
            val cx = boxes[4 * q]; val cy = boxes[4 * q + 1]; val w = boxes[4 * q + 2]; val h = boxes[4 * q + 3]
            if (!(w > 0f && h > 0f) || !cx.isFinite() || !cy.isFinite()) continue
            val b = Box2((cx - w / 2).coerceIn(0f, 1f), (cy - h / 2).coerceIn(0f, 1f), (cx + w / 2).coerceIn(0f, 1f), (cy + h / 2).coerceIn(0f, 1f))
            if (b.area >= MIN_AREA) cands.add(Cand(q, cls, score, b))
        }
        cands.sortByDescending { it.score }
        val kept = ArrayList<Cand>()
        for (c in cands) {
            if (kept.size >= max) break
            val duplicate = kept.any { k -> val i = k.box.iou(c.box); i > (if (k.cls == c.cls) SAME_CLASS_IOU else ANY_CLASS_IOU) }
            if (!duplicate) kept.add(c)
        }
        val n = MASK * MASK
        return kept.map { Instance(it.cls, it.score, it.box, MASK, masks.copyOfRange(it.q * n, (it.q + 1) * n)) }
            .filter { i -> i.logits.any { it > 0f } }
    }

    const val MIN_SCORE = 0.42f
    const val MAX_INSTANCES = 16
    private const val SAME_CLASS_IOU = 0.6f
    private const val ANY_CLASS_IOU = 0.85f
    private const val MIN_AREA = 0.0012f
}
