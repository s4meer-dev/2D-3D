package dev.capturekit.upload

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UploadPlanTest {
    @Test
    fun bundleIdComesFromTheManifest() {
        assertEquals("abc-1", UploadPlan.bundleId("""{"bundle_id": "abc-1"}"""))
        assertNull(UploadPlan.bundleId("{}"))
    }

    @Test
    fun sha256Known() {
        val f = Files.createTempFile("s", ".bin").toFile().apply { writeText("abc") }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", UploadPlan.sha256(f))
    }
}
