package dev.capturekit.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.roundToInt

/** The video could not be turned into frames; [message] is fit to show the user. */
class ExtractException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Thrown when the user stops the extraction. */
class ExtractCancelled : IOException("stopped")

/**
 * Turns a video into a frame set on the phone (ADR 0041): samples candidates, scores sharpness and motion
 * ([FrameSelector]), then saves only the picked frames, upright, long side at most [FrameSelector.OUT_LONG], as JPEG.
 * Blocking and CPU-heavy: call on a background thread. Frames come upright because MediaMetadataRetriever applies the
 * video's rotation tag.
 */
class VideoFrameExtractor(private val ctx: Context) {
    enum class Phase { READING, SAVING }

    data class Meta(val id: String, val name: String, val kind: String, val appVersion: String)

    /** Writes [out]/frames/... and finally [out]/frames.json. [progress] gets the phase and 0..1. */
    fun extract(source: Uri, out: File, meta: Meta, cancelled: () -> Boolean, progress: (Phase, Float) -> Unit): FrameSet.Doc {
        val t0 = SystemClock.elapsedRealtime()
        val r = MediaMetadataRetriever()
        try {
            try { r.setDataSource(ctx, source) } catch (e: RuntimeException) { throw ExtractException("This video cannot be opened.", e) }
            fun key(k: Int) = r.extractMetadata(k)
            val duration = key(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (key(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) != "yes" || duration <= 0) throw ExtractException("This file has no video in it.")
            if (duration < MIN_DURATION_MS) throw ExtractException("The video is too short. Record at least 10 seconds while moving around the subject.")
            val rot = key(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val vw = key(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val vh = key(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            if (vw <= 0 || vh <= 0) throw ExtractException("This video has no picture size.")
            val (uw, uh) = if (rot % 180 != 0) vh to vw else vw to vh   // upright size
            val fps = if (Build.VERSION.SDK_INT >= 28) key(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)?.toDoubleOrNull()?.let { it * 1000 / duration } else null

            // 1. candidates: sharpness at SHARP_LONG, motion thumbnails at THUMB_LONG
            val times = FrameSelector.candidateTimesMs(duration)
            val geo = Geometry(uw, uh, rot)
            val tRead = SystemClock.elapsedRealtime()
            val cands = try { candidatesByCodec(source, times, geo, cancelled, progress) } catch (e: CodecUnsupported) {
                Log.w(TAG, "decoder path unavailable (${e.message}): seeking frame by frame", e)
                candidatesBySeeking(r, times, geo, cancelled, progress)
            }
            if (cands.size < FrameSet.MIN_FRAMES_SERVER) throw ExtractException("Only ${cands.size} pictures could be read from this video. Try another video.")
            val tSelect = SystemClock.elapsedRealtime()
            val sel = FrameSelector.select(cands)
            val tSave = SystemClock.elapsedRealtime()

            // 2. save the picked frames
            if (cancelled()) throw ExtractCancelled()   // the project may have been deleted meanwhile
            val dir = File(out, FrameSet.DIR)
            dir.deleteRecursively(); dir.mkdirs()
            File(out, FrameSet.MANIFEST).delete()
            val (ow, oh) = fit(uw, uh, FrameSelector.OUT_LONG)
            val picked = sel.picked.map { cands[it] }
            val frames = try { saveByCodec(source, picked, geo, ow, oh, out, cancelled, progress) } catch (e: CodecUnsupported) {
                Log.w(TAG, "decoder path unavailable for saving (${e.message}): seeking frame by frame", e)
                dir.listFiles()?.forEach { it.delete() }
                saveBySeeking(r, picked, ow, oh, out, cancelled, progress)
            }
            val tEnd = SystemClock.elapsedRealtime()
            Log.i(TAG, "frames: ${cands.size} candidates read in ${tSelect - tRead} ms, selected ${picked.size} in ${tSave - tSelect} ms, saved in ${tEnd - tSave} ms")
            if (frames.size < FrameSet.MIN_FRAMES_SERVER) throw ExtractException("Too few frames could be saved (${frames.size}). Free some space and try again.")
            val doc = FrameSet.Doc(
                meta.id, meta.name, System.currentTimeMillis(), deviceModel(), "Android ${Build.VERSION.RELEASE}", meta.appVersion,
                FrameSet.Source(meta.kind, duration, uw, uh, rot, fps), cands.size, sel.blurry, sel.overlap,
                SystemClock.elapsedRealtime() - t0, if (meta.kind == "camera") focalHint(ow, oh) else null, ow, oh, frames,
            )
            val tmp = File(out, FrameSet.MANIFEST + ".tmp")
            tmp.writeText(FrameSet.toJson(doc))
            if (!tmp.renameTo(File(out, FrameSet.MANIFEST))) throw ExtractException("The frame list could not be saved.")
            return doc
        } finally {
            try { r.release() } catch (_: IOException) {}
        }
    }

    /** Upright size and the clockwise turn the decoded pictures need. */
    private class Geometry(val uw: Int, val uh: Int, val rot: Int)

    /** One decode pass: every candidate's luma, area-averaged and turned upright, straight from the decoder. */
    private fun candidatesByCodec(source: Uri, times: List<Long>, g: Geometry, cancelled: () -> Boolean, progress: (Phase, Float) -> Unit): List<Candidate> {
        val (sw, sh) = fit(g.uw, g.uh, FrameSelector.SHARP_LONG)
        val (tw, th) = fit(g.uw, g.uh, FrameSelector.THUMB_LONG)
        val (pw, ph) = if (g.rot % 180 != 0) sh to sw else sw to sh   // size before the turn
        val out = ArrayList<Candidate>(times.size)
        CodecFrames.visit(ctx, source, times.map { it * 1000 }, cancelled) { i, f ->
            val y = f.plane(0)
            val gray = Yuv.rotate(Yuv.lumaArea(y.data, y.rowStride, y.pixelStride, f.cropX, f.cropY, f.width, f.height, pw, ph), g.rot)
            out.add(candidate(out.size, times[i], gray, tw, th))
            progress(Phase.READING, (i + 1f) / times.size)
        }
        return out
    }

    /** Fallback: MediaMetadataRetriever, one seek per candidate (slow, but works with any decoder). */
    private fun candidatesBySeeking(r: MediaMetadataRetriever, times: List<Long>, g: Geometry, cancelled: () -> Boolean, progress: (Phase, Float) -> Unit): List<Candidate> {
        val (sw, sh) = fit(g.uw, g.uh, FrameSelector.SHARP_LONG)
        val (tw, th) = fit(g.uw, g.uh, FrameSelector.THUMB_LONG)
        val out = ArrayList<Candidate>(times.size)
        for ((i, t) in times.withIndex()) {
            if (cancelled()) throw ExtractCancelled()
            val b = frameAt(r, t, sw, sh) ?: continue
            try {
                val small = if (b.width == sw && b.height == sh) b else Bitmap.createScaledBitmap(b, sw, sh, true)
                out.add(candidate(out.size, t, gray(small, 1f), tw, th))
                if (small !== b) small.recycle()
            } finally { b.recycle() }
            progress(Phase.READING, (i + 1f) / times.size)
        }
        return out
    }

    /** Sharpness on the 0..255 picture; the motion thumbnail by area averaging, like the server's cv2 INTER_AREA. */
    private fun candidate(index: Int, tMs: Long, g: Gray, tw: Int, th: Int): Candidate =
        Candidate(index, tMs, FrameSelector.sharpness(g), FrameSelector.resizeArea(Gray(g.w, g.h, FloatArray(g.px.size) { g.px[it] / 255f }), tw, th))

    /** Second decode pass: only the picked frames become colour pictures, upright, [ow] x [oh], JPEG. */
    private fun saveByCodec(source: Uri, picked: List<Candidate>, g: Geometry, ow: Int, oh: Int, out: File, cancelled: () -> Boolean, progress: (Phase, Float) -> Unit): List<FrameSet.Frame> {
        val frames = ArrayList<FrameSet.Frame>(picked.size)
        CodecFrames.visit(ctx, source, picked.map { it.tMs * 1000 }, cancelled) { k, f ->
            val px = Yuv.argb(f.plane(0), f.plane(1), f.plane(2), f.cropX, f.cropY, f.width, f.height)
            val raw = Bitmap.createBitmap(px, f.width, f.height, Bitmap.Config.ARGB_8888)
            val turned = if (g.rot % 360 == 0) raw else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, Matrix().apply { postRotate(g.rot.toFloat()) }, false)
            frames.add(write(out, frames.size, picked[k], turned, ow, oh))
            if (turned !== raw) turned.recycle()
            raw.recycle()
            progress(Phase.SAVING, (k + 1f) / picked.size)
        }
        return frames
    }

    /** Fallback: one seek per picked frame. */
    private fun saveBySeeking(r: MediaMetadataRetriever, picked: List<Candidate>, ow: Int, oh: Int, out: File, cancelled: () -> Boolean, progress: (Phase, Float) -> Unit): List<FrameSet.Frame> {
        val frames = ArrayList<FrameSet.Frame>(picked.size)
        for ((k, c) in picked.withIndex()) {
            if (cancelled()) throw ExtractCancelled()
            val b = frameAt(r, c.tMs, ow, oh) ?: continue
            try { frames.add(write(out, frames.size, c, b, ow, oh)) } finally { b.recycle() }
            progress(Phase.SAVING, (k + 1f) / picked.size)
        }
        return frames
    }

    /** frames/NNNNNN.jpg at exactly [ow] x [oh]. */
    private fun write(out: File, n: Int, c: Candidate, b: Bitmap, ow: Int, oh: Int): FrameSet.Frame {
        val rel = "${FrameSet.DIR}/%06d.jpg".format(n)
        val img = if (b.width == ow && b.height == oh) b else Bitmap.createScaledBitmap(b, ow, oh, true)
        try {
            File(out, rel).outputStream().buffered().use { if (!img.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it)) throw ExtractException("A frame could not be saved.") }
        } finally { if (img !== b) img.recycle() }
        return FrameSet.Frame(rel, c.tMs, c.sharpness, sha256(File(out, rel)))
    }

    /** One upright frame near [tMs], about [w]x[h] (exact on API 27+). Null when the decoder has nothing there. */
    private fun frameAt(r: MediaMetadataRetriever, tMs: Long, w: Int, h: Int): Bitmap? = try {
        val us = tMs * 1000
        if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, w, h)
        else r.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST)
    } catch (_: RuntimeException) { null }

    /**
     * Focal length in pixels of the back main camera for a [w]x[h] frame: lens focal length / sensor width x frame long
     * side. Only a starting guess for the server (video stabilisation crops a little); null when unknown.
     */
    private fun focalHint(w: Int, h: Int): Double? = try {
        val cm = ctx.getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
        val ch = id?.let { cm.getCameraCharacteristics(it) }
        val f = ch?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull()
        val size = ch?.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        if (f == null || size == null || size.width <= 0f) null else f.toDouble() / max(size.width, size.height) * max(w, h)
    } catch (_: Exception) { null }

    companion object {
        const val JPEG_QUALITY = 92
        private const val TAG = "capturekit-video"
        const val MIN_DURATION_MS = 8_000L

        /** [w]x[h] scaled so the long side is at most [long] (never upscaled), even sizes. */
        fun fit(w: Int, h: Int, long: Int): Pair<Int, Int> {
            val s = minOf(1.0, long.toDouble() / max(w, h))
            return max(2, (w * s / 2).roundToInt() * 2) to max(2, (h * s / 2).roundToInt() * 2)
        }

        /** Gray (Rec. 601 luma) of an ARGB bitmap, times [scale]. */
        fun gray(b: Bitmap, scale: Float): Gray {
            val px = IntArray(b.width * b.height)
            b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
            val g = FloatArray(px.size)
            for (i in px.indices) { val c = px[i]; g[i] = (0.299f * (c shr 16 and 255) + 0.587f * (c shr 8 and 255) + 0.114f * (c and 255)) * scale }
            return Gray(b.width, b.height, g)
        }

        fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { s -> val buf = ByteArray(1 shl 16); while (true) { val n = s.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        fun deviceModel(): String {
            val m = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
            return if (Build.MODEL.startsWith(m, true)) Build.MODEL else "$m ${Build.MODEL}"
        }
    }
}
