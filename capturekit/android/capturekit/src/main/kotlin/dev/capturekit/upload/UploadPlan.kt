package dev.capturekit.upload

import java.io.File
import java.security.MessageDigest

/** Pure helpers (JVM-testable): manifest reading and hashing. */
object UploadPlan {
    const val MANIFEST = "manifest.json"

    fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { s -> val b = ByteArray(1 shl 16); while (true) { val n = s.read(b); if (n < 0) break; md.update(b, 0, n) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun bundleId(manifestJson: String): String? = Regex("\"bundle_id\"\\s*:\\s*\"([^\"]+)\"").find(manifestJson)?.groupValues?.get(1)
}
