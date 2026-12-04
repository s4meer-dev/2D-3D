package dev.capturekit.video

import android.content.Context
import android.graphics.ImageFormat
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build

/** This phone's decoder cannot hand us the video as readable 8-bit YUV; the caller falls back to MediaMetadataRetriever. */
class CodecUnsupported(message: String, cause: Throwable? = null) : Exception(message, cause)

/** One decoded frame, valid only inside the visitor call. Planes are copied on request (0 = Y, 1 = U, 2 = V). */
class DecodedFrame internal constructor(val ptsUs: Long, private val image: Image) {
    val cropX: Int = image.cropRect.left
    val cropY: Int = image.cropRect.top
    val width: Int = image.cropRect.width()
    val height: Int = image.cropRect.height()

    fun plane(i: Int): Yuv.Plane {
        val p = image.planes[i]
        val b = p.buffer.duplicate()
        b.rewind()
        val data = ByteArray(b.remaining()).also { b.get(it) }
        return Yuv.Plane(data, p.rowStride, p.pixelStride)
    }
}

/**
 * Decodes a video once, front to back, with the hardware decoder (ADR 0041): about 20x faster than asking
 * MediaMetadataRetriever for each moment, which seeks back to a keyframe and decodes forward every time.
 */
object CodecFrames {
    private const val TIMEOUT_US = 10_000L
    private const val MAX_IDLE_LOOPS = 1_500   // ~15 s without any output: the decoder is stuck

    /**
     * Calls [visit] with (index into [timesUs], frame) for the first decoded frame at or after each time in [timesUs]
     * (increasing, microseconds); stops once all are visited. Returns how many times were visited. Throws
     * [CodecUnsupported] when the decoder cannot be used here, [ExtractCancelled] when [cancelled] says so.
     */
    fun visit(ctx: Context, source: Uri, timesUs: List<Long>, cancelled: () -> Boolean, visit: (Int, DecodedFrame) -> Unit): Int {
        if (timesUs.isEmpty()) return 0
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            try { ex.setDataSource(ctx, source, null) } catch (e: Exception) { throw CodecUnsupported("extractor", e) }
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                ?: throw CodecUnsupported("no video track")
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val mime = fmt.getString(MediaFormat.KEY_MIME)!!
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            codec = start(mime, fmt)
            return pump(ex, codec, timesUs, cancelled, visit)
        } catch (e: MediaCodec.CodecException) {
            throw CodecUnsupported("codec error ${e.diagnosticInfo}", e)
        } catch (e: IllegalStateException) {
            throw CodecUnsupported("codec state", e)
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            ex.release()
        }
    }

    /** A started decoder, asked to run as fast as it can (not real time); without that request if the codec refuses it. */
    private fun start(mime: String, fmt: MediaFormat): MediaCodec {
        val fast = MediaFormat(fmt).apply {
            setInteger(MediaFormat.KEY_PRIORITY, 1)
            if (Build.VERSION.SDK_INT >= 23) setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
        }
        for (f in listOf(fast, fmt)) {
            val c = try { MediaCodec.createDecoderByType(mime) } catch (e: Exception) { throw CodecUnsupported("no decoder for $mime", e) }
            try { c.configure(f, null, null, 0); c.start(); return c } catch (e: Exception) { c.release() }
        }
        throw CodecUnsupported("decoder refused the video")
    }

    private fun pump(ex: MediaExtractor, codec: MediaCodec, timesUs: List<Long>, cancelled: () -> Boolean, visit: (Int, DecodedFrame) -> Unit): Int {
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var next = 0
        var idle = 0
        while (next < timesUs.size) {
            if (cancelled()) throw ExtractCancelled()
            if (!inputDone) {
                val i = codec.dequeueInputBuffer(TIMEOUT_US)
                if (i >= 0) {
                    val buf = codec.getInputBuffer(i) ?: throw CodecUnsupported("no input buffer")
                    val n = ex.readSampleData(buf, 0)
                    if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                    else { codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                }
            }
            val o = codec.dequeueOutputBuffer(info, TIMEOUT_US)
            if (o < 0) { if (++idle > MAX_IDLE_LOOPS) throw CodecUnsupported("decoder stalled"); continue }
            idle = 0
            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            try {
                if (next < timesUs.size && info.presentationTimeUs >= timesUs[next] && (info.size > 0 || !eos)) {
                    val img = codec.getOutputImage(o) ?: throw CodecUnsupported("no output image")
                    img.use {
                        if (it.format != ImageFormat.YUV_420_888) throw CodecUnsupported("output format ${it.format}")
                        val frame = DecodedFrame(info.presentationTimeUs, it)
                        while (next < timesUs.size && info.presentationTimeUs >= timesUs[next]) visit(next++, frame)
                    }
                }
            } finally { codec.releaseOutputBuffer(o, false) }
            if (eos) break
        }
        return next
    }
}
