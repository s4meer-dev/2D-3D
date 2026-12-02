package dev.capturekit.sample.ui

import android.content.Context
import dev.capturekit.backend.BackendClient
import dev.capturekit.backend.RemoteState
import dev.capturekit.backend.ScanZip
import dev.capturekit.backend.ServerLink
import dev.capturekit.sample.viewer.RoomModel
import dev.capturekit.upload.TusUploader
import dev.capturekit.upload.UploadPlan
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The app code against a REAL Room Scan server: pair, send a real scan in two halves (the first one is cut off), wait for
 * the model, download and open it. Runs only with CK_BUNDLE=<finished bundle folder> while a server is up on this computer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class LiveServerTest {
    @Test fun pairSendProcessDownload() {
        val path = System.getenv("CK_BUNDLE").orEmpty()
        assumeTrue(path.isNotBlank() && File(path).isDirectory)
        val bundle = File(path)
        val ctx: Context = RuntimeEnvironment.getApplication()
        assertTrue(ServerLink.discover(1500).any { it.usb })
        val paired = ServerLink.pairUsb(ctx)
        val client = ServerLink.route(ctx)!!
        client.checkToken()
        val tmp = Files.createTempDirectory("live").toFile()
        val zip = File(tmp, "scan.zip")
        ScanZip.pack(bundle, zip)
        val id = UploadPlan.bundleId(File(bundle, "manifest.json").readText())!!
        client.delete(id)
        val sha = UploadPlan.sha256(zip)

        class Cut : RuntimeException()
        try {
            TusUploader(ctx, client.base, paired.token, 64 * 1024, onProgress = { done, total -> if (done > total / 2) throw Cut() }).upload(zip, id, sha, "Living room", "JVM")
        } catch (_: Cut) {}
        var first = -1L
        val o = TusUploader(ctx, client.base, paired.token, onProgress = { done, _ -> if (first < 0) first = done }).upload(zip, id, sha, "Living room", "JVM")
        assertEquals(TusUploader.Outcome.Complete, o)
        println("resumed at $first of ${zip.length()}")
        assertTrue(first > 0)

        val end = System.currentTimeMillis() + 15 * 60_000
        val labels = LinkedHashSet<String>()
        var s = client.scan(id)!!
        while (s.state != RemoteState.DONE && s.state != RemoteState.FAILED && System.currentTimeMillis() < end) { labels.add("${s.label}"); Thread.sleep(1000); s = client.scan(id)!! }
        println("labels $labels -> ${s.state} ${s.error}")
        assertEquals(RemoteState.DONE, s.state)
        assertNotNull(s.summary!!.floorAreaM2)
        println("area ${s.summary!!.floorAreaM2} ceiling ${s.summary!!.ceilingHeightM} plan ${s.summary!!.plan.edgesM}")
        for (n in listOf("mesh.bin", "cloud.bin")) {
            val f = File(tmp, n)
            client.download(id, n, f)
            val m = RoomModel.load(f)
            println("$n ${m.count} vertices radius ${m.radius} height ${m.height}")
            assertTrue(m.count > 1000 && m.radius in 1f..20f && m.height in 1f..6f)
        }
        assertTrue(client.scans().any { it.id == id })
        assertEquals(null, BackendClient(client.base, "wrong").let { try { it.scans(); "open" } catch (e: dev.capturekit.backend.BackendException) { if (e.kind == dev.capturekit.backend.BackendException.Kind.UNAUTHORIZED) null else e.message } })
    }
}
