package dev.capturekit.sample.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ScanReadinessTest {
    @Test fun `twenty seconds of video is enough even with few photos`() {
        assertTrue(ScanReadiness.enough(3, 20.0))
        assertFalse(ScanReadiness.enough(3, 12.0))
        assertTrue(ScanReadiness.enough(AppModel.MIN_PHOTOS, 0.0))
    }

    @Test fun `video length comes from the first and last frame time`() {
        assertEquals(25.0, ScanReadiness.videoSeconds("""{"t_ns":[1000000000,13000000000,26000000000]}"""), 1e-9)
        assertEquals(0.0, ScanReadiness.videoSeconds("""{"t_ns":[5]}"""), 0.0)
        assertEquals(0.0, ScanReadiness.videoSeconds("not json"), 0.0)
        assertEquals(0.0, ScanReadiness.videoSeconds(null as String?), 0.0)
    }
}
