package dev.capturekit.capture

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Records the ARCore CPU camera image as an H.264 video (ADR 0040): `video/video.mp4` plus `video/frames.json` with the
 * capture time (t_ns, the bundle clock) of every encoded frame, so the backend pairs each frame with the recorded pose.
 * Frames stay in sensor orientation, exactly like keyframes and the intrinsics (no rotation hint: decoders would turn
 * the pixels). Faces are NOT redacted in the video; frames.json says so.
 *
 * Threads: [offer] on the AR thread copies the planes into a pooled buffer and returns (a full queue is a counted drop);
 * the "ck-video" thread encodes and muxes. [finish] / [abandon] from any thread, once.
 */
class VideoRecorder(private val dir: File, private val fps: Int = FPS, private val bitrate: Int = BITRATE) {
    private class Raw(var w: Int = 0, var h: Int = 0, var tNs: Long = 0, var y: ByteArray = ByteArray(0), var u: ByteArray = ByteArray(0), var v: ByteArray = ByteArray(0))

    private val pacer = FramePacer(fps)
    private val free = ArrayBlockingQueue<Raw>(POOL).apply { repeat(POOL) { add(Raw()) } }
    private val queue = ArrayBlockingQueue<Raw>(POOL)
    private val times = ArrayList<Long>()          // ck-video thread only until finish
    val dropped = AtomicInteger(0)
    @Volatile private var stopping = false
    @Volatile private var failed = false
    @Volatile var paused = false
    private var thread: Thread? = null
    private val tmp = File(dir, "$VIDEO.tmp")

    /** AR thread: true when the next frame at [tNs] should be recorded (keeps [fps] frames per second). */
    fun wants(tNs: Long): Boolean = !stopping && !failed && !paused && pacer.due(tNs)

    /** AR thread: copies [img] (YUV_420_888) for encoding. Never blocks. */
    fun offer(img: Image, tNs: Long) {
        if (stopping || failed) return
        val raw = free.poll() ?: run { if (dropped.incrementAndGet() % 50 == 1) Log.w(TAG, "encoder behind: video frame dropped ($dropped)"); return }
        val w = img.width and 1.inv(); val h = img.height and 1.inv()
        if (raw.y.size != w * h) { raw.y = ByteArray(w * h); raw.u = ByteArray(w * h / 4); raw.v = ByteArray(w * h / 4) }
        raw.w = w; raw.h = h; raw.tNs = tNs
        val p = img.planes
        copyPlane(p[0].buffer, p[0].rowStride, p[0].pixelStride, w, h, raw.y)
        copyPlane(p[1].buffer, p[1].rowStride, p[1].pixelStride, w / 2, h / 2, raw.u)
        copyPlane(p[2].buffer, p[2].rowStride, p[2].pixelStride, w / 2, h / 2, raw.v)
        pacer.taken(tNs)
        queue.offer(raw)
        if (thread == null) thread = Thread({ encodeLoop(w, h) }, "ck-video").also { it.start() }
    }

    private fun encodeLoop(w: Int, h: Int) {
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        try {
            tmp.parentFile?.mkdirs(); tmp.delete()
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply { configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); start() }
            muxer = MediaMuxer(tmp.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val info = MediaCodec.BufferInfo()
            var track = -1
            var t0 = -1L
            var inputDone = false
            while (true) {
                if (!inputDone) {
                    val raw = queue.poll(10, TimeUnit.MILLISECONDS)
                    if (raw != null || stopping && queue.isEmpty()) {
                        val i = codec.dequeueInputBuffer(TIMEOUT_US)
                        if (i >= 0) {
                            if (raw == null) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                            else {
                                if (t0 < 0) t0 = raw.tNs
                                val image = codec.getInputImage(i)
                                if (image != null && raw.w == w && raw.h == h) {
                                    fillImage(image, raw)
                                    codec.queueInputBuffer(i, 0, w * h * 3 / 2, (raw.tNs - t0) / 1000, 0)
                                    times.add(raw.tNs)
                                } else codec.queueInputBuffer(i, 0, 0, (raw.tNs - t0) / 1000, 0)   // size changed mid-scan: skip
                            }
                        } else if (raw != null) dropped.incrementAndGet()
                        raw?.let { free.offer(it) }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, if (inputDone) TIMEOUT_US else 0)
                when {
                    o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { track = muxer.addTrack(codec.outputFormat); muxer.start() }
                    o >= 0 -> {
                        val buf = codec.getOutputBuffer(o)
                        if (buf != null && info.size > 0 && track >= 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) muxer.writeSampleData(track, buf, info)
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
            codec.stop(); muxer.stop()
        } catch (t: Throwable) {
            failed = true
            Log.e(TAG, "video recording failed: the scan keeps its photos only", t)
        } finally {
            try { codec?.release() } catch (_: Throwable) {}
            try { muxer?.release() } catch (_: Throwable) {}
        }
    }

    /**
     * Stops, drains and moves the video into place with its frame list. Blocking (up to a few seconds); call before the
     * bundle is finalized so both files are listed and hashed. Returns the number of frames kept, 0 when there is no video.
     */
    fun finish(): Int {
        stopping = true
        val t = thread ?: return 0
        t.join(FINISH_TIMEOUT_MS)
        if (t.isAlive || failed || times.isEmpty()) { Log.w(TAG, "no usable video (alive=${t.isAlive} failed=$failed frames=${times.size})"); tmp.delete(); return 0 }
        val target = File(dir, VIDEO)
        val index = File(dir, INDEX)
        index.writeText(framesJson(times, fps, dropped.get()))
        if (!tmp.renameTo(target)) { Log.e(TAG, "video rename failed"); index.delete(); tmp.delete(); return 0 }
        Log.i(TAG, "video: ${times.size} frames, ${dropped.get()} dropped, ${target.length() / 1024} KiB")
        return times.size
    }

    /** Drops the video (scan abandoned). */
    fun abandon() { stopping = true; thread?.join(FINISH_TIMEOUT_MS); tmp.delete() }

    private fun fillImage(img: Image, raw: Raw) {
        val p = img.planes
        writePlane(raw.y, raw.w, raw.h, p[0].buffer, p[0].rowStride, p[0].pixelStride)
        writePlane(raw.u, raw.w / 2, raw.h / 2, p[1].buffer, p[1].rowStride, p[1].pixelStride)
        writePlane(raw.v, raw.w / 2, raw.h / 2, p[2].buffer, p[2].rowStride, p[2].pixelStride)
    }

    companion object {
        private const val TAG = "CKVideo"
        const val VIDEO = "video/video.mp4"
        const val INDEX = "video/frames.json"
        const val FPS = 15
        const val BITRATE = 4_000_000   // 640x480 at 15 fps: sharp enough to pick frames for 3D
        private const val POOL = 6
        private const val TIMEOUT_US = 10_000L
        private const val FINISH_TIMEOUT_MS = 8_000L

        /** Tightly packed copy of one plane (any row / pixel stride) into [out] (width x height). */
        fun copyPlane(src: ByteBuffer, rowStride: Int, pixStride: Int, width: Int, height: Int, out: ByteArray) {
            val b = src.duplicate()
            if (pixStride == 1 && rowStride == width) { b.position(0); b.get(out, 0, minOf(out.size, b.remaining(), width * height)); return }
            for (r in 0 until height) {
                val row = r * rowStride
                if (pixStride == 1) { b.position(row); b.get(out, r * width, width) }
                else for (c in 0 until width) out[r * width + c] = b.get(row + c * pixStride)
            }
        }

        /** Writes a tightly packed plane into an encoder image plane of any stride. */
        fun writePlane(src: ByteArray, width: Int, height: Int, dst: ByteBuffer, rowStride: Int, pixStride: Int) {
            for (r in 0 until height) {
                val row = r * rowStride
                if (pixStride == 1) { dst.position(row); dst.put(src, r * width, width) }
                else for (c in 0 until width) dst.put(row + c * pixStride, src[r * width + c])
            }
        }

        /** video/frames.json: one capture time per encoded frame, in order. */
        fun framesJson(times: List<Long>, fps: Int, dropped: Int): String = buildString {
            append("{\"version\":1,\"video\":\"").append(VIDEO).append("\",\"clock\":\"t_ns\",\"orientation\":\"SENSOR_NATIVE\",")
            append("\"faces_redacted\":false,\"target_fps\":").append(fps).append(",\"dropped\":").append(dropped)
            append(",\"t_ns\":[")
            times.forEachIndexed { i, t -> if (i > 0) append(','); append(t) }
            append("]}")
        }
    }
}

/** Picks frames at a steady rate from a faster camera stream. Single thread. */
class FramePacer(fps: Int) {
    private val periodNs = 1_000_000_000L / fps
    private var next = Long.MIN_VALUE

    /** True when [tNs] is due (a little early is fine: camera frames are not evenly spaced). */
    fun due(tNs: Long): Boolean = next == Long.MIN_VALUE || tNs >= next - periodNs / 4

    /** Call when the frame at [tNs] was taken. */
    fun taken(tNs: Long) { next = if (next == Long.MIN_VALUE || tNs - next > periodNs) tNs + periodNs else next + periodNs }
}
