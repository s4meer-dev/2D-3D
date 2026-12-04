package dev.capturekit.backend

import dev.capturekit.upload.UploadPlan
import dev.capturekit.video.FrameSet
import java.io.File
import java.io.IOException
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Packs a finished bundle folder into the one-file archive form (SPEC.md "Archive form"): manifest.json first, then the
 * files it lists, sorted; JPEGs stored, everything else deflated; fixed timestamps, so the same bundle always gives the
 * same bytes and an interrupted upload can continue after a restart.
 */
object ScanZip {
    private const val FIXED_TIME = 315_532_800_000L + 24 * 3_600_000L   // 1980-01-02 UTC, the first day zip can hold everywhere
    private val PATH = Regex("\"path\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"")

    /** Relative paths listed in the manifest (files array), sorted. */
    fun listed(manifestJson: String): List<String> {
        val start = manifestJson.indexOf("\"files\"")
        if (start < 0) return emptyList()
        val open = manifestJson.indexOf('[', start)
        val close = manifestJson.indexOf(']', open)
        if (open < 0 || close < 0) return emptyList()
        return PATH.findAll(manifestJson.substring(open, close)).map { it.groupValues[1].replace("\\/", "/") }.sorted().toList()
    }

    /** Writes [out] (via a temporary file, so a half-written zip is never left behind). Blocking. */
    fun pack(bundle: File, out: File) {
        val manifest = File(bundle, UploadPlan.MANIFEST)
        packFiles(bundle, UploadPlan.MANIFEST, listed(manifest.readText()), out)
    }

    /** A frame set (video frames, `frames.json` first): same archive rules as a scan. Blocking. */
    fun packFrameSet(dir: File, out: File) {
        val info = FrameSet.read(File(dir, FrameSet.MANIFEST).readText()) ?: throw IOException("frames.json is not a frame set")
        packFiles(dir, FrameSet.MANIFEST, info.files.sorted(), out)
    }

    /** [first] (the manifest) then [paths] inside [root], into [out]. */
    fun packFiles(root: File, first: String, paths: List<String>, out: File) {
        if (paths.isEmpty()) throw IOException("the manifest lists no files")
        val base = root.canonicalPath + File.separator
        val tmp = File(out.parentFile, out.name + ".tmp")
        out.parentFile?.mkdirs()
        try {
            ZipOutputStream(tmp.outputStream().buffered(1 shl 16)).use { z ->
                put(z, first, File(root, first))
                for (p in paths) {
                    val f = File(root, p)
                    if (!f.canonicalPath.startsWith(base)) throw IOException("file outside the scan: $p")
                    put(z, p, f)
                }
            }
            if (!tmp.renameTo(out)) { out.delete(); if (!tmp.renameTo(out)) throw IOException("cannot write ${out.name}") }
        } finally { tmp.delete() }
    }

    private fun put(z: ZipOutputStream, name: String, f: File) {
        val e = ZipEntry(name)
        e.time = FIXED_TIME
        if (name.endsWith(".jpg", true) || name.endsWith(".jpeg", true)) {
            val crc = CRC32()
            f.inputStream().use { s -> val b = ByteArray(1 shl 16); while (true) { val n = s.read(b); if (n < 0) break; crc.update(b, 0, n) } }
            e.method = ZipEntry.STORED
            e.size = f.length(); e.compressedSize = f.length(); e.crc = crc.value
        }
        z.putNextEntry(e)
        f.inputStream().use { it.copyTo(z, 1 shl 16) }
        z.closeEntry()
    }
}
