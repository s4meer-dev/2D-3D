package dev.capturekit.segment

import kotlin.math.hypot
import kotlin.math.max

/** A remembered object: [id] and [color] never change while it is remembered. */
data class Track(val id: Int, val cocoId: Int, val label: String, val color: Int)

/** One object to draw: its [track], the mask [tile] and the [camera] / [rotationDeg] the tile was made with. */
class TrackedMask(val track: Track, val tile: MaskTile, val camera: CameraSnapshot, val rotationDeg: Int, val score: Float, val missed: Int)

/**
 * Gives every object a stable identity (and colour) across model runs. An object's last box is moved to the new camera
 * with the rotation homography ([MaskWarp]) before comparing, so turning the phone does not break the match; an object
 * that left the picture is remembered by direction and gets its colour back when the camera returns. An object missed by
 * one run keeps its last mask for [HOLD_RUNS] runs: no flicker. Not thread-safe: the segmentation thread owns it.
 */
class InstanceTracker(private val capacity: Int = 64, private val labelOf: (Int) -> String = CocoLabels::name) {
    private class Entry(val track: Track, var box: Box2, var camera: CameraSnapshot, var last: TrackedMask?, var missed: Int)

    private val entries = LinkedHashMap<Int, Entry>()
    private var nextId = 1

    val size: Int get() = entries.size

    /** [found] of one run (upright 0..1 boxes) -> everything to draw now, including briefly missed objects. */
    fun update(found: List<Instance>, camera: CameraSnapshot, rotationDeg: Int): List<TrackedMask> {
        val boxes = found.map { sensorBox(it.box, camera, rotationDeg) }
        val predicted = HashMap<Int, Box2>()
        for (e in entries.values) predict(e, camera)?.let { predicted[e.track.id] = it }

        // Greedy, best pair first. Same class only: a label flip makes a new object rather than stealing one.
        class Pair(val i: Int, val id: Int, val score: Float)
        val pairs = ArrayList<Pair>()
        for ((i, inst) in found.withIndex()) for (e in entries.values) {
            if (e.track.cocoId != inst.cocoId) continue
            val p = predicted[e.track.id] ?: continue
            val s = similarity(boxes[i], p, camera)
            if (s > 0f) pairs.add(Pair(i, e.track.id, s + if (e.missed == 0) 0.1f else 0f))
        }
        pairs.sortByDescending { it.score }
        val idOf = HashMap<Int, Int>()
        val used = HashSet<Int>()
        for (p in pairs) if (p.i !in idOf && used.add(p.id)) idOf[p.i] = p.id else if (p.i !in idOf) continue

        val out = ArrayList<TrackedMask>()
        val seen = HashSet<Int>()
        for ((i, inst) in found.withIndex()) {
            val e = idOf[i]?.let { entries[it] } ?: newEntry(inst.cocoId, boxes[i], camera)
            val tile = MaskRaster.tile(inst, e.track.color) ?: continue
            entries.remove(e.track.id)   // re-insert: least recently seen first
            entries[e.track.id] = e
            e.box = boxes[i]; e.camera = camera; e.missed = 0
            e.last = TrackedMask(e.track, tile, camera, rotationDeg, inst.score, 0)
            seen.add(e.track.id)
            out.add(e.last!!)
        }
        for (e in entries.values) {
            if (e.track.id in seen) continue
            e.missed++
            val l = e.last ?: continue
            if (e.missed > HOLD_RUNS || l.rotationDeg != rotationDeg) { e.last = null; continue }
            out.add(TrackedMask(l.track, l.tile, l.camera, l.rotationDeg, l.score, e.missed))
        }
        val it = entries.values.iterator()
        while (entries.size > capacity && it.hasNext()) if (it.next().track.id !in seen) it.remove()
        return out
    }

    fun clear() { entries.clear() }

    private fun newEntry(cocoId: Int, box: Box2, camera: CameraSnapshot): Entry {
        val id = nextId++
        return Entry(Track(id, cocoId, labelOf(cocoId), Palette.colorFor(id)), box, camera, null, 0).also { entries[id] = it }
    }

    /** The entry's last box seen from [now]: the warped corners' bounds; null when it is behind the camera. */
    private fun predict(e: Entry, now: CameraSnapshot): Box2? {
        val h = MaskWarp.homography(e.camera, now)
        val p = FloatArray(2)
        var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
        for (cx in floatArrayOf(e.box.x0, e.box.x1)) for (cy in floatArrayOf(e.box.y0, e.box.y1)) {
            if (!MaskWarp.apply(h, cx, cy, p)) return null
            x0 = minOf(x0, p[0]); y0 = minOf(y0, p[1]); x1 = maxOf(x1, p[0]); y1 = maxOf(y1, p[1])
        }
        return Box2(x0, y0, x1, y1)
    }

    /** > 0 when the two boxes may be one object: by overlap, else by centre distance (walking shifts near objects). */
    private fun similarity(a: Box2, b: Box2, cam: CameraSnapshot): Float {
        val iou = a.iou(b)
        if (iou >= MIN_IOU) return 1f + iou
        val reach = MAX_SHIFT * max(cam.w, cam.h)
        val d = hypot(a.cx - b.cx, a.cy - b.cy)
        val ratio = if (a.area > 0f && b.area > 0f) minOf(a.area, b.area) / maxOf(a.area, b.area) else 0f
        return if (d < reach && ratio > MIN_SIZE_RATIO) 1f - d / reach else 0f
    }

    companion object {
        const val HOLD_RUNS = 2
        private const val MIN_IOU = 0.25f
        private const val MAX_SHIFT = 0.16f
        private const val MIN_SIZE_RATIO = 0.35f

        /** Upright 0..1 box -> sensor-image pixels. */
        fun sensorBox(b: Box2, cam: CameraSnapshot, rotationDeg: Int): Box2 {
            val p = Upright.toSensor(b.x0, b.y0, rotationDeg)
            val q = Upright.toSensor(b.x1, b.y1, rotationDeg)
            val xa = Upright.x(p) * cam.w; val xb = Upright.x(q) * cam.w
            val ya = Upright.y(p) * cam.h; val yb = Upright.y(q) * cam.h
            return Box2(minOf(xa, xb), minOf(ya, yb), maxOf(xa, xb), maxOf(ya, yb))
        }
    }
}

/** Vivid, well-separated mask colours (opaque ARGB); neighbouring ids never look alike. */
object Palette {
    private val COLORS = intArrayOf(
        0xFF2EE66B.toInt(), 0xFFFF3B5C.toInt(), 0xFF3D7BFF.toInt(), 0xFFFFD60A.toInt(), 0xFFE23DFF.toInt(), 0xFF00E0D3.toInt(),
        0xFFFF8A1F.toInt(), 0xFF8F6BFF.toInt(), 0xFFB6F23A.toInt(), 0xFFFF6FB5.toInt(), 0xFF22B8FF.toInt(), 0xFFFFB199.toInt(),
    )

    fun colorFor(id: Int): Int = COLORS[Math.floorMod(id - 1, COLORS.size)]
}
