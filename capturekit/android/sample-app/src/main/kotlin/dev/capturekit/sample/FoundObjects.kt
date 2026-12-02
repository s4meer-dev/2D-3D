package dev.capturekit.sample

import java.io.File

/** "2 chairs, 1 table": the objects recognised during a scan, kept beside the bundle (never inside it). */
object FoundObjects {
    private fun file(bundle: File) = File(bundle.absoluteFile.parentFile, bundle.name + ".found")

    fun write(bundle: File, text: String) { if (text.isNotEmpty()) try { file(bundle).writeText(text) } catch (_: java.io.IOException) {} }
    fun read(bundle: File): String? = try { file(bundle).takeIf { it.exists() }?.readText()?.ifEmpty { null } } catch (_: java.io.IOException) { null }
    fun delete(bundle: File) { file(bundle).delete() }
}
