package dev.capturekit.sample

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.util.Log
import android.view.View
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import dev.capturekit.segment.CameraSnapshot
import dev.capturekit.segment.MaskWarp
import dev.capturekit.segment.SegResult
import dev.capturekit.segment.SegmentationFeed
import dev.capturekit.segment.Upright

/**
 * Instance masks over the camera feed: one solid-edged coloured shape per object, its name at the mask centre. Colour and
 * name stay with the object across runs ([dev.capturekit.segment.InstanceTracker]). Between runs each mask is warped by
 * the camera rotation since its own run ([MaskWarp]) and mapped image -> view with Frame.transformCoordinates2d, so crop
 * and rotation match the camera picture. When ARCore feature points give the object's distance, the warp also follows
 * walking ([MaskWarp.planeHomography]) and travel only counts relative to that distance; without it the mask fades as
 * the phone moves ([MaskWarp.trust]). Masks with a distorted warped shape or older than [STALE_MS] are hidden: no mask
 * is better than a wrong one. Must fill the same parent as the AR view.
 * Display-only: masks are never written to the bundle.
 *
 * Threads: [setResult] on the segmentation thread, [onArFrame] on the GL thread, drawing on the UI thread. Each hand-over
 * is one immutable object behind a @Volatile reference: no lock, nothing blocks the AR thread.
 */
class MaskOverlayView(ctx: Context) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density

    /** One mask ready to place: 4 tile corners + label anchor in sensor-image pixels of [cam]. */
    private class Item(val bmp: Bitmap, val cam: CameraSnapshot, val pts: FloatArray, val label: String?, val color: Int)
    private class Pending(val items: List<Item>, val arrivedMs: Long)

    /** GL thread -> UI thread: 5 points (4 corners + anchor) per item, in view pixels. */
    private class Mapped(val items: List<Item>, val pts: FloatArray, val alpha: FloatArray, val arrivedMs: Long)

    @Volatile private var pending: Pending? = null
    @Volatile private var mapped: Mapped? = null
    private var mapErrors = 0L   // GL thread only
    private var depthFor: Pending? = null        // GL thread only: the run [depths] belongs to
    private var depths = DoubleArray(0)          // per item, metres in front of its camera; NaN = unknown
    private var depthTries = 0

    /** Off = nothing is mapped or drawn. Any thread. */
    @Volatile var showMasks = true
        set(v) { field = v; if (!v) { pending = null; mapped = null }; postInvalidate() }

    private val maskPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val tagBg = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tagDot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tagText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12.5f * d; color = -1; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val m = Matrix()
    private val src = FloatArray(8)
    private val dst = FloatArray(8)
    private val r = RectF()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO   // visual hint only
        isClickable = false; isFocusable = false                     // touches fall through
    }

    /** Segmentation thread: one run. A run with no objects clears the overlay. */
    fun setResult(res: SegResult) {
        if (!showMasks) return
        val items = res.masks.sortedByDescending { it.tile.box.area }.map { tm ->
            val t = tm.tile
            val pts = FloatArray(10)
            put(pts, 0, t.box.x0, t.box.y0, tm.rotationDeg, tm.camera)
            put(pts, 1, t.box.x1, t.box.y0, tm.rotationDeg, tm.camera)
            put(pts, 2, t.box.x1, t.box.y1, tm.rotationDeg, tm.camera)
            put(pts, 3, t.box.x0, t.box.y1, tm.rotationDeg, tm.camera)
            put(pts, 4, t.cx, t.cy, tm.rotationDeg, tm.camera)
            Item(Bitmap.createBitmap(t.px, t.w, t.h, Bitmap.Config.ARGB_8888), tm.camera, pts, tm.track.label.takeIf { tm.score >= LABEL_MIN_SCORE }, tm.track.color)
        }
        pending = Pending(items, SystemClock.uptimeMillis())
        if (items.isEmpty()) { mapped = null; postInvalidate() }
    }

    private fun put(out: FloatArray, i: Int, u: Float, v: Float, rot: Int, cam: CameraSnapshot) {
        val p = Upright.toSensor(u, v, rot)
        out[2 * i] = Upright.x(p) * cam.w
        out[2 * i + 1] = Upright.y(p) * cam.h
    }

    /** GL thread, every AR frame: warps the last masks to the current camera and maps them to the view. Never throws. */
    fun onArFrame(frame: Frame) {
        val p = pending ?: return
        if (!showMasks || p.items.isEmpty()) return
        if (SystemClock.uptimeMillis() - p.arrivedMs > STALE_MS) { pending = null; mapped = null; postInvalidate(); return }
        try {
            val now = SegmentationFeed.snapshot(frame.camera)
            val n = p.items.size
            val img = FloatArray(10 * n)
            val alpha = FloatArray(n)
            if (depthFor !== p) { depthFor = p; depthTries = 0; depths = DoubleArray(n) { Double.NaN } }
            if (depthTries < DEPTH_TRIES && depths.any { it.isNaN() }) { depthTries++; estimateDepths(frame, p.items) }
            val quad = FloatArray(8)
            for ((i, it) in p.items.withIndex()) {
                val d = depths[i]
                val h = if (d.isNaN()) MaskWarp.homography(it.cam, now) else MaskWarp.planeHomography(it.cam, now, d)
                val trust = if (d.isNaN()) MaskWarp.trust(it.cam, now) else MaskWarp.trustWithDepth(it.cam, now, d)
                var good = trust > 0f
                for (k in 0 until 5) good = MaskWarp.apply(h, it.pts[2 * k], it.pts[2 * k + 1], img, 10 * i + 2 * k) && good
                if (good) { System.arraycopy(img, 10 * i, quad, 0, 8); good = MaskWarp.saneQuad(it.pts, quad) }
                alpha[i] = if (good) trust else 0f
            }
            val view = FloatArray(10 * n)
            frame.transformCoordinates2d(Coordinates2d.IMAGE_PIXELS, img, Coordinates2d.VIEW, view)
            mapped = Mapped(p.items, view, alpha, p.arrivedMs)
            postInvalidateOnAnimation()
        } catch (t: Throwable) {   // e.g. a frame without an image yet: skip, never break the AR callback
            if (mapErrors++ % 100 == 0L) Log.w(TAG, "mask mapping failed ($mapErrors)", t)
        }
    }

    /**
     * GL thread: each unknown item depth = median distance of the ARCore feature points that fall inside its box in its
     * own camera (at least [MIN_DEPTH_POINTS]); unknown items keep the rotation-only warp.
     */
    private fun estimateDepths(frame: Frame, items: List<Item>) {
        val pc = try { frame.acquirePointCloud() } catch (_: Exception) { return }
        pc.use {
            val buf = it.points
            val count = buf.remaining() / 4
            if (count == 0) return
            for ((i, item) in items.withIndex()) {
                if (!depths[i].isNaN()) continue
                var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
                for (k in 0 until 4) { val x = item.pts[2 * k]; val y = item.pts[2 * k + 1]; x0 = minOf(x0, x); x1 = maxOf(x1, x); y0 = minOf(y0, y); y1 = maxOf(y1, y) }
                val inside = ArrayList<Double>()
                for (k in 0 until count) {
                    val q = MaskWarp.project(item.cam, buf.get(4 * k).toDouble(), buf.get(4 * k + 1).toDouble(), buf.get(4 * k + 2).toDouble()) ?: continue
                    if (q[0] in x0.toDouble()..x1.toDouble() && q[1] in y0.toDouble()..y1.toDouble()) inside.add(q[2])
                }
                if (inside.size >= MIN_DEPTH_POINTS) depths[i] = inside.sorted()[inside.size / 2]
            }
        }
    }

    /** Drops everything (scan finished or paused). Any thread. */
    fun clear() { pending = null; mapped = null; postInvalidate() }

    override fun onDraw(c: Canvas) {
        val mp = mapped ?: return
        if (!showMasks) return
        val age = SystemClock.uptimeMillis() - mp.arrivedMs
        val fade = if (age < FADE_FROM_MS) 1f else (1f - (age - FADE_FROM_MS).toFloat() / (STALE_MS - FADE_FROM_MS)).coerceIn(0f, 1f)
        for ((i, it) in mp.items.withIndex()) {
            if (mp.alpha[i] <= 0f) continue
            maskPaint.alpha = (255 * fade * mp.alpha[i]).toInt()
            val w = it.bmp.width.toFloat(); val h = it.bmp.height.toFloat()
            src[0] = 0f; src[1] = 0f; src[2] = w; src[3] = 0f; src[4] = w; src[5] = h; src[6] = 0f; src[7] = h
            System.arraycopy(mp.pts, 10 * i, dst, 0, 8)
            if (m.setPolyToPoly(src, 0, dst, 0, 4)) c.drawBitmap(it.bmp, m, maskPaint)
        }
        drawTags(c, mp, fade)
    }

    private fun drawTags(c: Canvas, mp: Mapped, fade: Float) {
        val padX = 10f * d; val padY = 5f * d; val dot = 4f * d; val gap = 6f * d; val edge = 4f * d
        val fm = tagText.fontMetrics
        val tagH = fm.descent - fm.ascent + 2 * padY
        for ((i, it) in mp.items.withIndex()) {
            val label = it.label ?: continue   // unsure objects keep their colour but get no name
            val a = fade * mp.alpha[i]
            if (a <= 0f) continue
            tagBg.color = TAG_BG; tagBg.alpha = (TAG_ALPHA * a).toInt()
            tagText.alpha = (255 * a).toInt()
            val x = mp.pts[10 * i + 8]; val y = mp.pts[10 * i + 9]
            if (x < 0 || y < 0 || x > width || y > height) continue
            val tw = tagText.measureText(label) + 2 * padX + 2 * dot + gap
            val l = (x - tw / 2).coerceIn(edge, maxOf(edge, width - tw - edge))
            r.set(l, y - tagH / 2, l + tw, y + tagH / 2)
            c.drawRoundRect(r, tagH / 2, tagH / 2, tagBg)
            tagDot.color = it.color; tagDot.alpha = (255 * a).toInt()
            c.drawCircle(l + padX + dot, y, dot, tagDot)
            c.drawText(label, l + padX + 2 * dot + gap, y - (fm.ascent + fm.descent) / 2, tagText)
        }
    }

    private companion object {
        const val TAG = "CKMasks"
        const val TAG_BG = 0xFF101114.toInt()
        const val TAG_ALPHA = 0xB8
        const val STALE_MS = 3_500L
        const val FADE_FROM_MS = 2_500L
        /** Below this the model often names the wrong thing (a laptop lid as "book"): show the mask, not the name. */
        const val LABEL_MIN_SCORE = 0.6f
        const val MIN_DEPTH_POINTS = 3
        const val DEPTH_TRIES = 6   // AR frames to look for points after a run arrives
    }
}
