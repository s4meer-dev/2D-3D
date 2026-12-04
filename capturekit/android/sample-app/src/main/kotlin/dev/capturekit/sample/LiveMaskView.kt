package dev.capturekit.sample

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.View
import dev.capturekit.segment.MaskTile
import dev.capturekit.segment.SegResult
import dev.capturekit.video.LiveMasks
import java.util.WeakHashMap
import kotlin.math.max

/**
 * Object highlights over the recording preview (ADR 0042): every detected object gets its colour mask and a name tag,
 * moving smoothly with the camera between model answers ([LiveMasks]). Coordinates are 0..1 of the upright analysis
 * frame; the preview shows the same field of view (same aspect ratio) scaled to fill the view, which [map] reproduces.
 * Threads: [setShift] / [setFrameSize] from the analysis thread, [onResult] from the segmentation thread, drawing on the
 * UI thread (all hand-overs are posted or @Volatile).
 */
class LiveMaskView(ctx: Context) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private val anim = LiveMasks()   // UI thread only
    private val bitmaps = WeakHashMap<MaskTile, Bitmap>()

    @Volatile private var shiftX = 0f
    @Volatile private var shiftY = 0f
    @Volatile private var frameW = 9f
    @Volatile private var frameH = 16f

    /** Off = nothing drawn (the model keeps running so turning it on again is instant). */
    var showMasks = true
        set(v) { field = v; invalidate() }

    /** Called on the UI thread whenever the set of named objects changes. */
    var onLabels: (List<String>) -> Unit = {}
    private var lastLabels = emptyList<String>()

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val tagBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6121318.toInt() }
    private val tagDot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tagText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 13f * d; color = -1; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val dst = RectF()

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false; isFocusable = false
    }

    /** Upright analysis frame size (its aspect ratio decides the mapping). */
    fun setFrameSize(w: Int, h: Int) { frameW = w.toFloat(); frameH = h.toFloat() }

    /** Total picture-content movement since the start, 0..1 of the upright frame. */
    fun setShift(x: Float, y: Float) {
        shiftX = x; shiftY = y
        if (anim.animating) postInvalidateOnAnimation()
    }

    /** One model answer, made when the shift was ([runX], [runY]). */
    fun onResult(res: SegResult, runX: Float, runY: Float) {
        val seen = res.masks.filter { it.missed == 0 }.map {
            LiveMasks.Seen(it.track.id, it.track.label.takeIf { _ -> it.score >= LABEL_MIN_SCORE }, it.track.color, it.tile)
        }
        post {
            anim.onRun(SystemClock.uptimeMillis(), seen, runX, runY)
            postInvalidateOnAnimation()
        }
    }

    fun clear() { post { anim.clear(); bitmaps.clear(); invalidate() } }

    private fun map(u: Float, v: Float, out: FloatArray) {
        val s = max(width / frameW, height / frameH)
        out[0] = (width - frameW * s) / 2 + u * frameW * s
        out[1] = (height - frameH * s) / 2 + v * frameH * s
    }

    private val p0 = FloatArray(2)
    private val p1 = FloatArray(2)

    override fun onDraw(c: Canvas) {
        val draws = anim.frame(SystemClock.uptimeMillis(), shiftX, shiftY)
        val labels = anim.labels()
        if (labels != lastLabels) { lastLabels = labels; onLabels(labels) }
        if (showMasks) {
            for (dr in draws) {
                map(dr.box.x0, dr.box.y0, p0); map(dr.box.x1, dr.box.y1, p1)
                dst.set(p0[0], p0[1], p1[0], p1[1])
                val prev = dr.previous
                if (prev != null) { paint.alpha = (255 * dr.alpha * (1f - dr.cross)).toInt(); c.drawBitmap(bitmap(prev), null, dst, paint) }
                paint.alpha = (255 * dr.alpha * (if (prev != null) dr.cross else 1f)).toInt()
                c.drawBitmap(bitmap(dr.tile), null, dst, paint)
            }
            for (dr in draws) tag(c, dr)
        }
        if (anim.animating) postInvalidateOnAnimation()
    }

    private fun bitmap(t: MaskTile): Bitmap = bitmaps.getOrPut(t) { Bitmap.createBitmap(t.px, t.w, t.h, Bitmap.Config.ARGB_8888) }

    private fun tag(c: Canvas, dr: LiveMasks.Draw) {
        val label = dr.label ?: return
        map(dr.anchorX, dr.anchorY, p0)
        val x = p0[0]; val y = p0[1]
        if (x < 0 || y < 0 || x > width || y > height) return
        val padX = 11f * d; val padY = 6f * d; val dot = 4.5f * d; val gap = 7f * d; val edge = 6f * d
        val fm = tagText.fontMetrics
        val h = fm.descent - fm.ascent + 2 * padY
        val text = label.replaceFirstChar { it.uppercase() }
        val w = tagText.measureText(text) + 2 * padX + 2 * dot + gap
        val l = (x - w / 2).coerceIn(edge, max(edge, width - w - edge))
        val a = (255 * dr.alpha).toInt()
        tagBg.alpha = (0xE6 * dr.alpha).toInt(); tagText.alpha = a
        tagDot.color = dr.color; tagDot.alpha = a
        c.drawRoundRect(l, y - h / 2, l + w, y + h / 2, h / 2, h / 2, tagBg)
        c.drawCircle(l + padX + dot, y, dot, tagDot)
        c.drawText(text, l + padX + 2 * dot + gap, y - (fm.ascent + fm.descent) / 2, tagText)
    }

    private companion object {
        /** Below this the model often names the wrong thing: show the mask, not the name. */
        const val LABEL_MIN_SCORE = 0.5f
    }
}
