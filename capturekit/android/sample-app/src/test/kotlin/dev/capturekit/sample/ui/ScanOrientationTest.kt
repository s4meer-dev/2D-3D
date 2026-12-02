package dev.capturekit.sample.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ScanOrientationTest {
    private fun camera(display: Int) = """{"width":640,"height":480,"orientation":{"storage":"SENSOR_NATIVE","display_rotation_deg":$display}}"""
    private fun manifest(version: String) = """{"schema_version":"1.4.0","device":{"platform":"android","app_version":"$version"}}"""

    @Test fun `portrait scan from this app turns a 90 degree sensor upright`() =
        assertEquals(90, ScanOrientation.uprightDeg(camera(0), manifest("1.0.0"), 90))

    @Test fun `landscape scan needs no turn`() =
        assertEquals(0, ScanOrientation.uprightDeg(camera(90), manifest("1.0.0"), 90))

    @Test fun `scans from before 1_0_0 were landscape even though they record 0`() =
        assertEquals(0, ScanOrientation.uprightDeg(camera(0), manifest("0.0.1"), 90))

    @Test fun `unfinished scan without files is treated as portrait`() =
        assertEquals(90, ScanOrientation.uprightDeg(null, null, 90))

    @Test fun `damaged files fall back to portrait`() =
        assertEquals(90, ScanOrientation.uprightDeg("{nope", "also not json", 90))

    @Test fun `other sensor mounting is respected`() =
        assertEquals(270, ScanOrientation.uprightDeg(camera(0), manifest("1.0.0"), 270))
}
