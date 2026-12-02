package dev.capturekit.segment

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.util.Log
import dev.capturekit.capture.DetectorScheduler
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** One run's result: what to draw, and how long the model took. Never saved to the bundle. */
class SegResult(val tNs: Long, val masks: List<TrackedMask>, val modelMs: Long)

/** One run's input: the image and the camera it was taken with. */
class SegJob(val tNs: Long, val image: SegImage, val camera: CameraSnapshot)

/** Where results go (the overlay view). Called on the segmentation thread; must not block. */
fun interface SegmentationSink {
    fun onMasks(result: SegResult)
}

/** Seam for the model so the worker is JVM-testable. Segmentation thread only. Null = the run failed. */
interface Segmenter : AutoCloseable {
    val name: String
    fun segment(image: SegImage): List<Instance>?
    override fun close() {}
}

/**
 * Runs segmentation off the AR thread. The GL thread asks [shouldCapture] every frame (cheap): at most one run per
 * [minIntervalNs] / ml_rate_scale of frame time, only while tracking. Queue size 1: while a job is queued or running a
 * due frame and any [submit] are dropped and counted. The model opens lazily on the worker ([open]; null = not available:
 * the feature turns itself off); after [GIVE_UP_AFTER] failures in a row the worker disables itself.
 * Threads: [shouldCapture] from ONE thread (the GL thread); [submit] / [close] from any thread; [post] runs on the worker.
 */
class SegmentationScheduler(
    private val open: () -> Segmenter?,
    private val sink: SegmentationSink,
    private val tracker: InstanceTracker = InstanceTracker(),
    minIntervalNs: Long = DEFAULT_INTERVAL_NS,
    private val post: (Runnable) -> Unit,
    private val onClose: () -> Unit = {},
    private val log: (String, Throwable?) -> Unit = { m, t -> if (t == null) Log.w(TAG, m) else Log.e(TAG, m, t) },
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    /** Called once, on the worker thread, when the model is ready (its name). Must not block. */
    private val onReady: (String) -> Unit = {},
    /** Called once, on the worker thread, when the worker turns itself off (model missing / failing). Must not block. */
    private val onDisabled: () -> Unit = {},
) : AutoCloseable {
    private val gate = DetectorScheduler(minIntervalNs)   // capture-thread only
    private val inFlight = AtomicBoolean(false)
    @Volatile private var pending: SegJob? = null
    private val droppedCount = AtomicLong()
    private val processedCount = AtomicLong()
    private val failedCount = AtomicLong()
    @Volatile private var closed = false
    @Volatile var disabled = false
        private set
    private var segmenter: Segmenter? = null   // worker thread only
    private var opened = false                 // worker thread only
    private var failStreak = 0                 // worker thread only

    val dropped: Long get() = droppedCount.get()
    val processed: Long get() = processedCount.get()
    val failures: Long get() = failedCount.get()
    val busy: Boolean get() = inFlight.get()

    /** Loads the model now, so the first frame does not wait for it. */
    fun warmUp() = post(Runnable { if (!closed && !disabled) ensureOpen() })

    /** True when the caller should copy this frame and [submit] it. A due frame while busy is a counted drop. */
    fun shouldCapture(tNs: Long, mlRateScale: Double = 1.0, trackingNormal: Boolean = true): Boolean {
        if (closed || disabled || inFlight.get()) return false
        return gate.shouldRun(tNs, mlRateScale, false, trackingNormal)
    }

    /** Queues [job] unless one is in flight (then the NEW job is dropped and counted). Never blocks. */
    fun submit(job: SegJob): Boolean {
        if (closed || disabled) return false
        if (!inFlight.compareAndSet(false, true)) {
            val n = droppedCount.incrementAndGet()
            if (n % 100 == 1L) log("segmentation busy: frame dropped (total $n)", null)
            return false
        }
        pending = job
        post(Runnable { drainOne() })
        return true
    }

    private fun drainOne() {
        val job = pending
        pending = null
        try { if (job != null && !closed && !disabled) runJob(job) } finally { inFlight.set(false) }
    }

    private fun ensureOpen(): Segmenter? {
        if (!opened) {
            opened = true
            segmenter = try { open() } catch (t: Throwable) { log("segmenter init failed", t); null }
            val s = segmenter
            if (s == null) { log("segmentation off: model not available", null); disable() }
            else try { onReady(s.name) } catch (t: Throwable) { log("onReady threw", t) }
        }
        return segmenter
    }

    private fun runJob(job: SegJob) {
        val seg = ensureOpen() ?: return
        val t0 = clockMs()
        val found = try { seg.segment(job.image) } catch (t: Throwable) { log("segmenter threw", t); null }
        if (found == null) {
            failedCount.incrementAndGet()
            if (++failStreak >= GIVE_UP_AFTER) { log("segmenter failed $failStreak times in a row: disabled", null); disable() }
            return
        }
        failStreak = 0
        processedCount.incrementAndGet()
        val masks = tracker.update(found, job.camera, job.image.rotationDeg)
        try { sink.onMasks(SegResult(job.tNs, masks, clockMs() - t0)) } catch (t: Throwable) { log("segmentation sink threw", t) }
    }

    /** Worker thread: turns the feature off and tells the host once. */
    private fun disable() {
        if (disabled) return
        disabled = true
        try { onDisabled() } catch (t: Throwable) { log("onDisabled threw", t) }
    }

    /** Stops accepting work and releases the model on the worker. Idempotent. */
    override fun close() {
        if (closed) return
        closed = true
        pending = null
        post(Runnable {
            try { segmenter?.close() } catch (_: Throwable) {}
            segmenter = null
            onClose()
        })
    }

    companion object {
        private const val TAG = "CK/Segment"
        const val GIVE_UP_AFTER = 5
        /** Upper bound on the run rate (10 Hz); the model's own speed is the usual limit. */
        const val DEFAULT_INTERVAL_NS = 100_000_000L

        /** Production worker, or null (feature off) when [enabled] is false or the model files are not packaged. */
        fun create(context: Context, enabled: Boolean, sink: SegmentationSink, onReady: (String) -> Unit = {}, onDisabled: () -> Unit = {}): SegmentationScheduler? {
            if (!enabled) return null
            if (!RfDetrSegmenter.available(context)) {
                Log.w(TAG, "segmentation off: model files not packaged (run scripts/fetch_models.sh)")
                return null
            }
            val app = context.applicationContext
            val thread = HandlerThread("ck-segment", Process.THREAD_PRIORITY_DEFAULT).also { it.start() }
            val handler = Handler(thread.looper)
            return SegmentationScheduler({ RfDetrSegmenter.open(app) }, sink, post = { handler.post(it) }, onClose = { thread.quitSafely() },
                onReady = onReady, onDisabled = onDisabled)
        }
    }
}
