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
import dev.capturekit.video.FrameSet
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
        if (inputData.getBoolean(KEY_VIDEO, false)) return doVideo(dir)
        if (FrameSet.isFrameSet(dir)) return doFrameSet(dir)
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
        return sendSafely(dir, id, server.token, route.base) { ScanZip.pack(dir, it) }
    }

    /** A frame set from a video (no scan check to pass; consent still applies). */
    private fun doFrameSet(dir: File): Result {
        if (!consent()) return fail("Sending scans is turned off.")
        val info = try { FrameSet.read(File(dir, FrameSet.MANIFEST).readText()) } catch (_: java.io.IOException) { null }
            ?: return fail("The frames of this video were not saved completely.")
        val server = ServerLink.paired(applicationContext) ?: return fail("No computer is paired.")
        val route = ServerLink.route(applicationContext) ?: return retry("Waiting for ${server.name}")
        val r = sendSafely(dir, info.id, server.token, route.base) { ScanZip.packFrameSet(dir, it) }
        if (r is Result.Success) enqueueVideo(applicationContext, dir, inputData.getString(KEY_NAME) ?: "")
        return r
    }

    /**
     * The original video of a frame set, sent after the frames so the model starts at once; the computer keeps it beside
     * the job (dashboard player, downloads). A copy made only for sending is deleted afterwards ([SOURCE_KEEP] marks a
     * video the app recorded itself, which stays).
     */
    private fun doVideo(dir: File): Result {
        val video = File(dir, SOURCE_VIDEO)
        if (!video.isFile || videoSentMarker(dir).exists()) return Result.success()
        if (!consent()) return fail("Sending scans is turned off.")
        val info = try { FrameSet.read(File(dir, FrameSet.MANIFEST).readText()) } catch (_: java.io.IOException) { null } ?: return Result.success()
        val server = ServerLink.paired(applicationContext) ?: return fail("No computer is paired.")
        val route = ServerLink.route(applicationContext) ?: return retry("Waiting for ${server.name}")
        return try {
            val up = TusUploader(applicationContext, route.base, server.token, chunkSize = 1 shl 20, onProgress = { _, _ -> if (isStopped || !consent()) throw UploadAborted() })
            when (val o = up.upload(video, info.id, UploadPlan.sha256(video), inputData.getString(KEY_NAME) ?: "", ServerLink.deviceName(), "source_video")) {
                is TusUploader.Outcome.Complete -> {
                    try { videoSentMarker(dir).writeText("sent") } catch (_: java.io.IOException) {}
                    if (!File(dir, SOURCE_KEEP).exists()) video.delete()
                    Result.success()
                }
                is TusUploader.Outcome.Retry -> retry(o.reason)
                is TusUploader.Outcome.Failed -> fail(o.reason)
            }
        } catch (_: UploadAborted) {
            if (isStopped) Result.failure() else fail("Sending scans is turned off.")
        } catch (e: java.io.IOException) {
            retry(e.message ?: "The video could not be read")
        }
    }

    private fun sendSafely(dir: File, id: String, token: String, base: String, pack: (File) -> Unit): Result = try {
        send(dir, zipFor(applicationContext, dir), id, base, token, pack)
    } catch (_: UploadAborted) {
        if (isStopped) Result.failure() else fail("Sending scans is turned off.")
    } catch (e: java.io.IOException) {
        retry(e.message ?: "The scan could not be read")
    }

    private fun send(dir: File, zip: File, id: String, base: String, token: String, pack: (File) -> Unit): Result {
        setProgressAsync(workDataOf(KEY_PROGRESS to 0))
        if (!zip.exists()) pack(zip)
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
        private const val KEY_VIDEO = "video"
        /** A frame set's original video, sent after its frames. */
        const val SOURCE_VIDEO = "source.mp4"
        /** Present when the app recorded the video itself: it stays on the phone after sending. */
        const val SOURCE_KEEP = "source.keep"

        fun videoSentMarker(dir: File) = File(dir, ".video_sent")

        /** Sends [dir]'s original video in the background (its own job: never holds up the frames). */
        fun enqueueVideo(ctx: Context, dir: File, name: String) {
            if (!File(dir, SOURCE_VIDEO).isFile || videoSentMarker(dir).exists()) return
            val req = OneTimeWorkRequestBuilder<UploadWorker>()
                .setInputData(workDataOf(KEY_DIR to dir.absolutePath, KEY_NAME to name, KEY_VIDEO to true))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_REQUIRED).build())
                .addTag(TAG)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork("video-${dir.name}", ExistingWorkPolicy.KEEP, req)
        }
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
            WorkManager.getInstance(ctx).cancelUniqueWork("video-${bundle.name}")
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
