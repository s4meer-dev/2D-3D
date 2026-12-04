package dev.capturekit.video

import dev.capturekit.segment.Box2
import dev.capturekit.segment.MaskTile
import kotlin.math.exp

/**
 * Smooth on-screen state of live object masks while recording (ADR 0042). The model answers about once a second, so
 * drawing its raw answers would jump. Between answers each mask follows the camera's own measured motion ([frame]'s
 * shift: how far the picture content moved, 0..1 of the upright frame, summed since recording started); on a new
 * answer it eases to the new place and cross-fades to the new shape; new objects fade in, lost ones fade out.
 * Pure state (no Android): the caller feeds [onRun] and asks [frame] every display frame. Not thread-safe: one thread.
 */
class LiveMasks(
    private val fadeInMs: Long = 220,
    private val fadeOutMs: Long = 420,
    private val crossMs: Long = 200,
    private val followMs: Float = 110f,
    private val holdMs: Long = 1_500,
) {
    /** One object of a model answer. [label] null = not sure enough to name it. */
    class Seen(val id: Int, val label: String?, val color: Int, val tile: MaskTile)

    /** What to draw now: [tile] (and [previous] fading out over [cross]) stretched over [box] at [alpha]. */
    class Draw(
        val id: Int, val label: String?, val color: Int, val tile: MaskTile, val previous: MaskTile?, val cross: Float,
        val box: Box2, val anchorX: Float, val anchorY: Float, val alpha: Float,
    )

    private class Shown(
        val id: Int, var label: String?, val color: Int, var tile: MaskTile, var previous: MaskTile?, var tileAtMs: Long,
        var runX: Float, var runY: Float,          // camera shift when its tile was made
        var box: Box2, val bornMs: Long, var lastSeenMs: Long,
    )

    private val shown = LinkedHashMap<Int, Shown>()
    private var lastFrameMs = -1L

    /** True while anything is on screen or fading: keep asking for frames. */
    var animating: Boolean = false
        private set

    val count: Int get() = shown.size

    /** Names of the objects on screen now, most recently seen first. */
    fun labels(): List<String> = shown.values.sortedByDescending { it.lastSeenMs }.mapNotNull { it.label }.distinct()

    /** A model answer made when the camera shift was ([runX], [runY]). */
    fun onRun(nowMs: Long, seen: List<Seen>, runX: Float, runY: Float) {
        for (s in seen) {
            val e = shown[s.id]
            if (e == null) {
                shown[s.id] = Shown(s.id, s.label, s.color, s.tile, null, nowMs, runX, runY, s.tile.box, nowMs, nowMs)
            } else {
                if (e.tile !== s.tile) { e.previous = e.tile; e.tile = s.tile; e.tileAtMs = nowMs }
                e.runX = runX; e.runY = runY
                e.label = s.label ?: e.label
                e.lastSeenMs = nowMs
            }
        }
        animating = true
    }

    /** Advances the animation to [nowMs] with the camera shift now; returns what to draw, largest first. */
    fun frame(nowMs: Long, shiftX: Float, shiftY: Float): List<Draw> {
        val dt = if (lastFrameMs < 0) 16f else (nowMs - lastFrameMs).coerceIn(0, 100).toFloat()
        lastFrameMs = nowMs
        val k = 1f - exp(-dt / followMs)
        val out = ArrayList<Draw>(shown.size)
        val it = shown.values.iterator()
        while (it.hasNext()) {
            val e = it.next()
            val gone = nowMs - e.lastSeenMs - holdMs
            val alpha = when {
                gone > fadeOutMs -> { it.remove(); continue }
                gone > 0 -> 1f - gone.toFloat() / fadeOutMs
                else -> ((nowMs - e.bornMs).toFloat() / fadeInMs).coerceIn(0f, 1f)
            }
            val dx = shiftX - e.runX; val dy = shiftY - e.runY
            val t = e.tile.box
            val b = e.box
            val nb = Box2(b.x0 + (t.x0 + dx - b.x0) * k, b.y0 + (t.y0 + dy - b.y0) * k, b.x1 + (t.x1 + dx - b.x1) * k, b.y1 + (t.y1 + dy - b.y1) * k)
            e.box = nb
            val cross = ((nowMs - e.tileAtMs).toFloat() / crossMs).coerceIn(0f, 1f)
            if (cross >= 1f) e.previous = null
            val ax = nb.x0 + (e.tile.cx - t.x0) / (t.x1 - t.x0).coerceAtLeast(1e-6f) * (nb.x1 - nb.x0)
            val ay = nb.y0 + (e.tile.cy - t.y0) / (t.y1 - t.y0).coerceAtLeast(1e-6f) * (nb.y1 - nb.y0)
            out.add(Draw(e.id, e.label, e.color, e.tile, e.previous, cross, nb, ax, ay, alpha))
        }
        animating = shown.isNotEmpty()
        return out.sortedByDescending { it.box.area }
    }

    fun clear() { shown.clear(); animating = false; lastFrameMs = -1L }
}
