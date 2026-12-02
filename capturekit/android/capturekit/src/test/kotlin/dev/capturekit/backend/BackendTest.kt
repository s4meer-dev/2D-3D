package dev.capturekit.backend

import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.zip.ZipFile
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class BackendTest {
    private fun bundle(): File {
        val d = Files.createTempDirectory("ck").toFile()
        File(d, "keyframes").mkdirs()
        File(d, "keyframes/000001.jpg").writeBytes(ByteArray(5000) { (it % 251).toByte() })
        File(d, "camera.json").writeText("{}")
        File(d, "not_listed.txt").writeText("x")
        File(d, "manifest.json").writeText("""{"bundle_id":"scan_1","files":[{"path":"keyframes/000001.jpg","size":5000},{"path":"camera.json","size":2}],"x":[{"path":"nope"}]}""")
        return d
    }

    @Test fun `zip holds the manifest first and exactly the listed files`() {
        val d = bundle()
        val out = File(d.parentFile, d.name + ".zip")
        ScanZip.pack(d, out)
        ZipFile(out).use { z ->
            assertEquals(listOf("manifest.json", "camera.json", "keyframes/000001.jpg"), z.entries().toList().map { it.name })
            assertArrayEquals(File(d, "keyframes/000001.jpg").readBytes(), z.getInputStream(z.getEntry("keyframes/000001.jpg")).readBytes())
        }
    }

    @Test fun `packing twice gives identical bytes so a resumed upload continues`() {
        val d = bundle()
        val a = File(d.parentFile, d.name + "a.zip"); val b = File(d.parentFile, d.name + "b.zip")
        ScanZip.pack(d, a); Thread.sleep(20); ScanZip.pack(d, b)
        assertArrayEquals(a.readBytes(), b.readBytes())
    }

    @Test fun `a listed file outside the bundle is refused and leaves nothing behind`() {
        val d = bundle()
        File(d.parentFile, "secret.txt").writeText("s")
        File(d, "manifest.json").writeText("""{"files":[{"path":"../secret.txt"}]}""")
        val out = File(d.parentFile, d.name + ".zip")
        try { ScanZip.pack(d, out); fail("expected IOException") } catch (_: java.io.IOException) {}
        assertTrue(!out.exists() && !File(out.path + ".tmp").exists())
    }

    @Test fun `server scans are parsed with summary and plan`() {
        val s = BackendJson.scans("""{"scans":[{"id":"a","state":"done","progress":1.0,"label":"Done","error":null,"files":{"mesh.bin":12},
            "summary":{"floor_area_m2":24.9,"ceiling_height_m":null,"wall_count":4,"photos_used":120,"photos_total":120,"points":5,"triangles":6,
            "warnings":["w"],"plan":{"outline":[[0,0],[4,0],[4,3]],"edges_m":[4.0,3.0,5.0]}}},{"state":"done"}]}""")
        assertEquals(1, s.size)
        assertEquals(RemoteState.DONE, s[0].state)
        assertEquals(24.9, s[0].summary!!.floorAreaM2!!, 1e-9)
        assertNull(s[0].summary!!.ceilingHeightM)
        assertEquals(3, s[0].summary!!.plan.outline.size)
        assertEquals(12L, s[0].files["mesh.bin"])
    }

    @Test fun `odd answers never throw`() {
        assertTrue(BackendJson.scans("<html>").isEmpty())
        assertNull(BackendJson.scan("[]"))
        assertNull(BackendJson.health("""{"service":"printer"}"""))
        val s = BackendJson.summary("""{"plan":{"outline":[[0,0],[1]],"edges_m":["x"]},"floor_area_m2":"big"}""")!!
        assertTrue(s.plan.outline.isEmpty())
        assertNull(s.floorAreaM2)
    }

    @Test fun `typed addresses are normalised or refused`() {
        assertEquals("http://192.168.0.5:8787", ServerLink.normalizeUrl(" 192.168.0.5 "))
        assertEquals("http://pc.local:9000", ServerLink.normalizeUrl("http://pc.local:9000/"))
        for (bad in listOf("", "https://x", "a b", "host:99999", "ho/st", "x:y", "http://user@host")) assertNull(bad, ServerLink.normalizeUrl(bad))
    }

    @Test fun `discovery answers are checked`() {
        assertEquals(FoundServer("PC", "http://1.2.3.4:8787", false), ServerLink.answer("""{"service":"roomscan","name":"PC","port":8787}""", "1.2.3.4"))
        assertNull(ServerLink.answer("""{"service":"x","port":1}""", "1.2.3.4"))
        assertNull(ServerLink.answer("junk", "1.2.3.4"))
    }

    @Test fun `client reports the server's own sentence, auth and offline`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var auth: String? = null
        fun reply(path: String, code: Int, body: String) = server.createContext(path) { x ->
            auth = x.requestHeaders.getFirst("Authorization")
            x.requestBody.readBytes()
            x.sendResponseHeaders(code, body.length.toLong()); x.responseBody.use { it.write(body.toByteArray()) }
        }
        reply("/api/v1/pair", 403, """{"error":"That code is not right."}""")
        reply("/api/v1/scans", 401, """{"error":"Pair first."}""")
        reply("/api/v1/me", 200, "{}")
        reply("/api/v1/scans/s/files/mesh.bin", 200, "MESHDATA")
        server.start()
        val c = BackendClient("http://127.0.0.1:${server.address.port}/", "tok")
        try { c.pair("123456", "Phone"); fail() } catch (e: BackendException) { assertEquals("That code is not right.", e.message); assertEquals(BackendException.Kind.REJECTED, e.kind) }
        try { c.scans(); fail() } catch (e: BackendException) { assertEquals(BackendException.Kind.UNAUTHORIZED, e.kind) }
        c.checkToken()
        assertEquals("Bearer tok", auth)
        val dest = File(Files.createTempDirectory("dl").toFile(), "x/mesh.bin")
        var last = 0f
        c.download("s", "mesh.bin", dest) { last = it }
        assertEquals("MESHDATA", dest.readText()); assertEquals(1f, last, 0f)
        server.stop(0)
        try { c.scans(); fail() } catch (e: BackendException) { assertEquals(BackendException.Kind.OFFLINE, e.kind) }
        assertNull(c.health(300))
    }
}
