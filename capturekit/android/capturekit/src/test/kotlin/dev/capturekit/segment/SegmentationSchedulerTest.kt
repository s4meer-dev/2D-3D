package dev.capturekit.segment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SegmentationSchedulerTest {
    private val posted = ArrayDeque<Runnable>()
    private val results = ArrayList<SegResult>()
    private val logs = ArrayList<String>()

    private fun runAll() { while (posted.isNotEmpty()) posted.removeFirst().run() }

    /** Fake model: one chair in the middle of the picture, or null when [fail]. */
    private class FakeSegmenter(var fail: Boolean = false) : Segmenter {
        override val name = "fake"
        var runs = 0
        var closed = false
        var during: (() -> Unit)? = null
        override fun segment(image: SegImage): List<Instance>? {
            runs++
            during?.invoke()
            return if (fail) null else listOf(TestInstances.disc(62, 0.5f, 0.5f, 0.2f))
        }
        override fun close() { closed = true }
    }

    private var disabledCalls = 0

    private fun scheduler(seg: Segmenter?, interval: Long = 500_000_000L) = SegmentationScheduler(
        open = { seg }, sink = { results.add(it) }, minIntervalNs = interval,
        post = { posted.addLast(it) }, log = { m, _ -> logs.add(m) }, onDisabled = { disabledCalls++ },
    )

    private val cam = CameraSnapshot(1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 100.0, 100.0, 2.0, 2.0, 4, 4)
    private val img = SegImage(4, 4, 0, ByteArray(16), 4, ByteArray(8), ByteArray(8), 4, 2)
    private fun job(t: Long) = SegJob(t, img, cam)

    @Test fun busyDropsTheNewJobAndCountsIt() {
        val s = scheduler(FakeSegmenter())
        assertTrue(s.submit(job(0)))
        assertFalse(s.submit(job(1)))            // one in flight (queue size 1): dropped
        assertEquals(1L, s.dropped)
        assertEquals(1, logs.count { it.contains("drop") })
        runAll()
        assertEquals(1L, s.processed)
        assertEquals(1, results.size)
        assertEquals(0L, results[0].tNs)                // the first job ran, the newer one was dropped
        assertTrue(s.submit(job(2)))             // idle again: accepted
        runAll()
        assertEquals(2L, s.processed)
        assertEquals(1L, s.dropped)
    }

    @Test fun submitWhileTheModelRunsIsDropped() {
        val seg = FakeSegmenter()
        val s = scheduler(seg)
        var inner = true
        seg.during = { inner = s.submit(job(9)) }
        assertTrue(s.submit(job(0)))
        runAll()
        assertFalse(inner)
        assertEquals(1L, s.dropped)
        assertEquals(1, seg.runs)
    }

    @Test fun captureGateFollowsIntervalThermalScaleAndTracking() {
        val s = scheduler(FakeSegmenter())
        assertTrue(s.shouldCapture(0L))
        assertFalse(s.shouldCapture(100_000_000L))      // interval not over
        assertTrue(s.submit(job(0L)))
        assertFalse(s.shouldCapture(600_000_000L))      // due but busy
        runAll()
        assertTrue(s.shouldCapture(700_000_000L))       // runs as soon as the model is free
        assertFalse(s.shouldCapture(2_000_000_000L, trackingNormal = false))
        assertFalse(s.shouldCapture(3_000_000_000L, mlRateScale = 0.0))
        assertTrue(s.shouldCapture(4_000_000_000L, mlRateScale = 0.5))
        assertFalse(s.shouldCapture(4_600_000_000L, mlRateScale = 0.5))   // thermal scale 0.5 -> 1 s interval
    }

    @Test fun warmUpOpensTheModelOnce() {
        var opened = 0
        var ready = ""
        val s = SegmentationScheduler(open = { opened++; FakeSegmenter() }, sink = { results.add(it) }, post = { posted.addLast(it) },
            log = { m, _ -> logs.add(m) }, onReady = { ready = it })
        s.warmUp(); s.warmUp(); runAll()
        s.submit(job(0)); runAll()
        assertEquals(1, opened)
        assertEquals("fake", ready)
    }

    @Test fun masksKeepTheirTrackAcrossRuns() {
        val s = scheduler(FakeSegmenter())
        s.submit(job(0)); runAll()
        s.submit(job(1)); runAll()
        assertEquals("chair", results[0].masks.single().track.label)
        assertEquals(results[0].masks.single().track, results[1].masks.single().track)
    }

    @Test fun repeatedFailuresDisableTheWorker() {
        val s = scheduler(FakeSegmenter(fail = true))
        repeat(SegmentationScheduler.GIVE_UP_AFTER - 1) { assertTrue(s.submit(job(it.toLong()))); runAll() }
        assertEquals(0, disabledCalls)
        assertTrue(s.submit(job(50))); runAll()
        assertTrue(s.disabled)
        assertEquals(1, disabledCalls)                   // the host is told exactly once
        assertEquals(SegmentationScheduler.GIVE_UP_AFTER.toLong(), s.failures)
        assertFalse(s.submit(job(99)))
        assertFalse(s.shouldCapture(10_000_000_000L))
        assertTrue(results.isEmpty())
    }

    @Test fun missingModelTurnsTheFeatureOff() {
        val s = scheduler(null)
        assertTrue(s.submit(job(0)))
        runAll()
        assertTrue(s.disabled)
        assertEquals(1, disabledCalls)
        assertTrue(results.isEmpty())
        assertTrue(logs.any { it.contains("not available") })
    }

    @Test fun closeReleasesTheModelOnTheWorker() {
        val seg = FakeSegmenter()
        val s = scheduler(seg)
        s.submit(job(0)); runAll()
        s.close()
        assertFalse(seg.closed)                          // released on the worker thread, not the caller's
        runAll()
        assertTrue(seg.closed)
        assertFalse(s.submit(job(1)))
    }
}
