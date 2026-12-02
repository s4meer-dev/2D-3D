package dev.capturekit.upload

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.capturekit.backend.ScanZip
import dev.capturekit.backend.ServerLink
import dev.capturekit.consent.ConsentStore
import java.io.File
import java.util.concurrent.TimeUnit

/** Thrown from the progress callback to stop an in-flight upload (consent revoked or work cancelled). */
private class UploadAborted : RuntimeException()

/**
 * Sends one finished scan to the paired computer, in the background: survives process death and reboot and waits for the
 * computer to be reachable (Wi-Fi or USB cable). Consent is checked at enqueue AND on every run and chunk, and a scan
 * whose check failed is never sent. The scan stays on the phone. State for the UI: [status].
 */
class UploadWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val dir = File(inputData.getString(KEY_DIR) ?: return Result.failure())
        val manifest = File(dir, UploadPlan.MANIFEST)
        if (!manifest.exists()) return fail("This scan was not saved completely.")
        val json = manifest.readText()
        when (UploadPolicy.decide(consent(), UploadPolicy.verdictOf(json))) {
            UploadPolicy.Decision.NO_CONSENT -> return fail("Sending scans is turned off.")
            UploadPolicy.Decision.VERDICT_FAIL -> return fail("The scan check failed, so it was not sent.")
            UploadPolicy.Decision.NO_VERDICT -> return fail("This scan was not saved completely.")
            UploadPolicy.Decision.RUN -> {}
        }
        val id = UploadPlan.bundleId(json) ?: return fail("This scan has no id.")
        val server = ServerLink.paired(applicationContext) ?: return fail("No computer is paired.")
        val route = ServerLink.route(applicationContext) ?: return retry("Waiting for ${server.name}")
        return try {
            send(dir, zipFor(applicationContext, dir), id, route.base, server.token)
        } catch (_: UploadAborted) {
            if (isStopped) Result.failure() else fail("Sending scans is turned off.")
        } catch (e: java.io.IOException) {
            retry(e.message ?: "The scan could not be read")
        }
    }

    private fun send(dir: File, zip: File, id: String, base: String, token: String): Result {
        setProgressAsync(workDataOf(KEY_PROGRESS to 0))
        if (!zip.exists()) ScanZip.pack(dir, zip)
        var last = -1
        val up = TusUploader(applicationContext, base, token, onProgress = { done, total ->
            if (isStopped || !consent()) throw UploadAborted()
            val p = UploadPolicy.percent(done, total)
            if (p != last) { last = p; setProgressAsync(workDataOf(KEY_PROGRESS to p)) }
        })
        return when (val o = up.upload(zip, id, UploadPlan.sha256(zip), inputData.getString(KEY_NAME) ?: "", ServerLink.deviceName())) {
            is TusUploader.Outcome.Complete -> {
                zip.delete()
                try { UploadPolicy.verifiedMarker(dir).writeText("verified") } catch (_: java.io.IOException) {}   // survives WorkManager pruning
                Result.success()
            }
            is TusUploader.Outcome.Retry -> retry(o.reason)
            is TusUploader.Outcome.Failed -> { zip.delete(); fail(o.reason) }
        }
    }

    private fun consent() = ConsentStore.get(applicationContext).uploadAllowed()
    private fun fail(why: String) = Result.failure(workDataOf(KEY_ERROR to why))
    private fun retry(why: String): Result { android.util.Log.i(TAG, "will retry: $why"); return Result.retry() }

    companion object {
        const val KEY_DIR = "dir"; const val KEY_NAME = "name"; const val KEY_ERROR = "error"; const val KEY_PROGRESS = "progress"
        private const val TAG = "capturekit-upload"

        private fun name(bundle: File) = "upload-${bundle.name}"
        private fun zipFor(ctx: Context, dir: File) = File(File(ctx.cacheDir, "outbox"), dir.name + ".zip")

        /**
         * One unique job per scan. No network constraint: over the USB cable there may be no network at all; the worker
         * itself waits until the computer answers. [restart] also replaces a waiting job (used to retry right away).
         */
        fun enqueue(ctx: Context, bundle: File, name: String, restart: Boolean = false) {
            UploadPolicy.verifiedMarker(bundle).delete()
            val req = OneTimeWorkRequestBuilder<UploadWorker>()
                .setInputData(workDataOf(KEY_DIR to bundle.absolutePath, KEY_NAME to name))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_REQUIRED).build())
                .addTag(TAG)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 15, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(name(bundle), if (restart) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, req)
        }

        /** Stops every queued or running upload (consent withdrawn or computer forgotten). Safe on any thread. */
        fun cancelAll(ctx: Context) { WorkManager.getInstance(ctx).cancelAllWorkByTag(TAG) }

        /** Stops one upload and forgets that it was sent (scan deleted). */
        fun cancel(ctx: Context, bundle: File) {
            WorkManager.getInstance(ctx).cancelUniqueWork(name(bundle))
            UploadPolicy.verifiedMarker(bundle).delete()
            zipFor(ctx, bundle).delete()
        }

        /** Blocking read of WorkManager: call off the main thread. NONE when nothing was ever queued for this scan. */
        fun status(ctx: Context, bundle: File): UploadStatus {
            if (UploadPolicy.verifiedMarker(bundle).exists()) return UploadStatus(UploadState.VERIFIED, 100)
            val info = try { WorkManager.getInstance(ctx).getWorkInfosForUniqueWork(name(bundle)).get().lastOrNull() } catch (t: Throwable) { null }
            if (info == null || info.state == WorkInfo.State.CANCELLED) return UploadStatus(UploadState.NONE)
            val st = UploadState.fromWork(info.state, info.runAttemptCount)
            return UploadStatus(st, when (st) {
                UploadState.UPLOADING -> info.progress.getInt(KEY_PROGRESS, 0)
                UploadState.VERIFIED -> 100
                else -> -1
            }, if (st == UploadState.FAILED) info.outputData.getString(KEY_ERROR) else null)
        }
    }
}
