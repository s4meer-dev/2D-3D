package dev.capturekit.upload

import android.content.Context
import io.tus.android.client.TusPreferencesURLStore
import io.tus.java.client.ProtocolException
import io.tus.java.client.TusClient
import io.tus.java.client.TusExecutor
import io.tus.java.client.TusUpload
import java.io.File
import java.io.IOException
import java.net.URL

/**
 * Resumable (tus) upload of one scan archive to the paired computer. The upload URL is remembered in SharedPreferences
 * ([TusPreferencesURLStore]), so a killed app or a lost network continues from the server's offset. Short network breaks
 * are retried here; longer ones end in [Outcome.Retry] and WorkManager's back-off.
 */
class TusUploader(
    context: Context,
    private val baseUrl: String,
    token: String,
    private val chunkSize: Int = 256 * 1024,
    /** (bytes sent so far, total); called on the worker thread after every chunk. May throw to stop the upload. */
    private val onProgress: ((Long, Long) -> Unit)? = null,
) {
    private val store = TusPreferencesURLStore(context.applicationContext.getSharedPreferences("capturekit_tus", Context.MODE_PRIVATE))
    private val client = TusClient().apply {
        uploadCreationURL = URL("$baseUrl/files")
        headers = mapOf("Authorization" to "Bearer $token")
        enableResuming(store)
        enableRemoveFingerprintOnSuccess()
    }

    sealed class Outcome {
        object Complete : Outcome()
        data class Retry(val reason: String) : Outcome()
        data class Failed(val reason: String) : Outcome()
    }

    /** [kind]: "capture" (a scan or frame set to process) or "source_video" (the original video of an existing job). */
    fun upload(zip: File, bundleId: String, sha256: String, name: String, device: String, kind: String = "capture"): Outcome {
        val up = TusUpload(zip).apply {
            metadata = mapOf("bundle_id" to bundleId, "sha256" to sha256, "name" to name, "device" to device, "kind" to kind)
            fingerprint = "$kind:$sha256@$baseUrl"   // the same file on another route is another upload
        }
        return try {
            object : TusExecutor() {
                override fun makeAttempt() {
                    val u = client.resumeOrCreateUpload(up)
                    u.chunkSize = chunkSize
                    do { onProgress?.invoke(u.offset, up.size) } while (u.uploadChunk() > -1)
                    u.finish()
                }
            }.apply { setDelays(intArrayOf(500, 1500, 4000)) }.makeAttempts()
            Outcome.Complete
        } catch (e: ProtocolException) {
            fromStatus(e, up)
        } catch (e: IOException) {
            Outcome.Retry(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun fromStatus(e: ProtocolException, up: TusUpload): Outcome {
        val code = try { e.causingConnection?.responseCode ?: 0 } catch (_: IOException) { 0 }
        return when (code) {
            401 -> Outcome.Failed("Pair this phone with the computer again.")
            409 -> { store.remove(up.fingerprint); Outcome.Retry("the computer is busy with this scan") }
            460, 404, 410 -> { store.remove(up.fingerprint); Outcome.Retry("starting the upload again") }
            413 -> Outcome.Failed("The scan is too large for the computer.")
            422 -> Outcome.Failed("The computer no longer has this job.")
            423 -> Outcome.Retry("another upload of this scan is running")
            507 -> Outcome.Failed("The computer has too little free disk space.")
            else -> Outcome.Retry(e.message ?: "upload protocol error")
        }
    }
}
