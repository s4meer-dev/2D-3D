package dev.capturekit.sample.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.util.Log
import android.util.LruCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.capturekit.backend.BackendClient
import dev.capturekit.backend.BackendException
import dev.capturekit.backend.RemoteScan
import dev.capturekit.backend.RemoteState
import dev.capturekit.backend.ServerLink
import dev.capturekit.capture.ResearchReport
import dev.capturekit.capture.SessionManager
import dev.capturekit.consent.ConsentStore
import dev.capturekit.sample.ScanLibrary
import dev.capturekit.sample.UiKit
import dev.capturekit.upload.UploadPlan
import dev.capturekit.upload.UploadPolicy
import dev.capturekit.upload.UploadState
import dev.capturekit.upload.UploadStatus
import dev.capturekit.upload.UploadWorker
import dev.capturekit.verdict.ScanInfo
import dev.capturekit.video.ExtractCancelled
import dev.capturekit.video.FrameSet
import dev.capturekit.video.VideoFrameExtractor
import dev.capturekit.sample.VideoLibrary
import android.net.Uri
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where a scan is on its way to a 3D model. */
enum class Stage { UNFINISHED, CHECK_FAILED, TOO_FEW_PHOTOS, PREPARING, PREP_FAILED, ON_PHONE, WAITING, SENDING, SEND_FAILED, SENT, QUEUED, PROCESSING, READY, FAILED }

/** One scan as the UI shows it. */
data class ScanItem(
    val dir: File, val id: String, val name: String, val date: String, val timeMs: Long, val verdict: String?, val photos: Int,
    val durationMs: Long?, val sizeBytes: Long, val upload: UploadStatus, val remote: RemoteScan?, val stage: Stage,
    /** A "Video to 3D" project (frames picked on the phone) instead of an AR room scan. */
    val video: Boolean = false,
    /** Why picking the frames failed (video projects only). */
    val error: String? = null,
) {
    val progress: Float get() = when (stage) {
        Stage.SENDING -> upload.percent.coerceAtLeast(0) / 100f
        Stage.PROCESSING, Stage.QUEUED -> remote?.progress ?: 0f
        else -> 0f
    }
    val active: Boolean get() = stage == Stage.PREPARING || stage == Stage.WAITING || stage == Stage.SENDING || stage == Stage.SENT || stage == Stage.QUEUED || stage == Stage.PROCESSING
}

data class LinkState(val paired: String? = null, val online: Boolean? = null, val usb: Boolean = false)

/** App state: the scan library and the computer link. All disk and network work runs on Dispatchers.IO. */
class AppModel(context: Context) {
    private val ctx = context.applicationContext
    private val names = ctx.getSharedPreferences("ck_names", Context.MODE_PRIVATE)

    /** Null until the first load. */
    var scans by mutableStateOf<List<ScanItem>?>(null)
        private set
    var link by mutableStateOf(LinkState())
        private set
    @Volatile private var remote: Map<String, RemoteScan> = emptyMap()
    /** Video projects whose frames are being picked right now: folder path -> 0..1. */
    var preparing by mutableStateOf<Map<String, Float>>(emptyMap())
        private set
    private val stopping = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var poke = false

    /** Outlives any screen: deleting a scan closes the screen that asked for it. */
    private val work = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private fun io(block: suspend () -> Unit) = work.launch { try { block() } catch (e: java.io.IOException) { Log.w(TAG, "action failed", e) } }

    /** Keeps the state fresh while the app is visible: fast while something is moving, slow otherwise. */
    suspend fun run() = withContext(Dispatchers.IO) {
        while (isActive) {
            refreshLink()
            load()
            val active = scans.orEmpty().any { it.active }
            val steps = if (active) 8 else 24
            for (i in 0 until steps) { if (poke) break; delay(250) }
            poke = false
        }
    }

    fun refreshSoon() { poke = true }

    private fun refreshLink() {
        val p = ServerLink.paired(ctx)
        if (p == null) { remote = emptyMap(); link = LinkState(); return }
        val client = ServerLink.route(ctx)
        if (client == null) { link = LinkState(p.name, false); return }
        try {
            remote = client.scans().associateBy { it.id }
            link = LinkState(p.name, true, client.base == ServerLink.USB_URL)
        } catch (e: BackendException) {
            if (e.kind == BackendException.Kind.UNAUTHORIZED) ServerLink.forget(ctx)   // the computer forgot this phone: pair again
            link = if (e.kind == BackendException.Kind.UNAUTHORIZED) LinkState() else LinkState(p.name, false)
        }
    }

    @Synchronized   // the poll and the actions both call it: an older, slower load must not win
    private fun load() {
        val list = (ScanLibrary.bundleDirs(ctx).map(::item) + VideoLibrary.dirs(ctx).map(::videoItem)).sortedByDescending { it.timeMs }
        scans = list
        for (s in list) if (s.stage == Stage.READY) cacheSummaryImage(s)
    }

    private fun item(dir: File): ScanItem {
        val text = try { File(dir, UploadPlan.MANIFEST).readText() } catch (_: java.io.IOException) { "" }
        val m = dev.capturekit.sample.ReviewData.parse(text)
        val id = UploadPlan.bundleId(text) ?: dir.name
        val up = UploadWorker.status(ctx, dir)
        val r = remote[id]
        val photos = m.keyframes ?: 0
        val stage = when {
            text.isEmpty() || m.verdict == null -> Stage.UNFINISHED
            r?.state == RemoteState.DONE -> Stage.READY
            r?.state == RemoteState.PROCESSING -> Stage.PROCESSING
            r?.state == RemoteState.QUEUED -> Stage.QUEUED
            r?.state == RemoteState.FAILED && up.state != UploadState.UPLOADING && up.state != UploadState.WAITING -> Stage.FAILED
            m.verdict == "FAIL" -> Stage.CHECK_FAILED
            up.state == UploadState.UPLOADING -> Stage.SENDING
            up.state == UploadState.WAITING || up.state == UploadState.RETRYING -> Stage.WAITING
            up.state == UploadState.FAILED -> Stage.SEND_FAILED
            up.state == UploadState.VERIFIED -> if (resultFile(id, "mesh.bin").exists()) Stage.READY else Stage.SENT
            !ScanReadiness.enough(photos, ScanReadiness.videoSeconds(dir)) -> Stage.TOO_FEW_PHOTOS
            else -> Stage.ON_PHONE
        }
        val time = ScanInfo.timeMs(dir.name, dir.lastModified())
        val name = names.getString(dir.name, null) ?: "Room"
        return ScanItem(dir, id, name, friendlyDate(time), time, m.verdict, photos, m.durationMs, UiKit.dirSizeBytes(dir), up, r, stage)
    }

    private fun videoItem(dir: File): ScanItem {
        val p = VideoLibrary.read(dir)
        val info = File(dir, FrameSet.MANIFEST).takeIf { it.isFile }?.let { f -> try { FrameSet.read(f.readText()) } catch (_: java.io.IOException) { null } }
        val id = info?.id ?: dir.name
        val up = UploadWorker.status(ctx, dir)
        val r = remote[id]
        val stage = when {
            info == null && dir.path in preparing -> Stage.PREPARING
            info == null -> Stage.PREP_FAILED
            r?.state == RemoteState.DONE -> Stage.READY
            r?.state == RemoteState.PROCESSING -> Stage.PROCESSING
            r?.state == RemoteState.QUEUED -> Stage.QUEUED
            r?.state == RemoteState.FAILED && up.state != UploadState.UPLOADING && up.state != UploadState.WAITING -> Stage.FAILED
            up.state == UploadState.UPLOADING -> Stage.SENDING
            up.state == UploadState.WAITING || up.state == UploadState.RETRYING -> Stage.WAITING
            up.state == UploadState.FAILED -> Stage.SEND_FAILED
            up.state == UploadState.VERIFIED -> if (resultFile(id, "mesh.bin").exists() || resultFile(id, "cloud.bin").exists()) Stage.READY else Stage.SENT
            else -> Stage.ON_PHONE
        }
        val time = p?.createdMs ?: dir.lastModified()
        val name = names.getString(dir.name, null) ?: p?.name ?: "Video"
        val error = if (stage == Stage.PREP_FAILED) p?.error ?: "Picking the frames stopped before it finished." else null
        return ScanItem(dir, id, name, friendlyDate(time), time, null, info?.frames ?: 0, info?.durationMs, UiKit.dirSizeBytes(dir), up, r, stage, true, error)
    }

    /** True while a video's frames are being picked: one at a time (memory, and an app sharing many videos at us). */
    val busyPreparing: Boolean get() = preparing.isNotEmpty()

    /**
     * Picks the frames of [source] into the project [dir] on this phone (the slow part runs here, not on the computer).
     * With [send], they are then sent when a computer is paired and sending is allowed; a video another app shared with
     * us waits for the user's tap instead.
     */
    fun extract(dir: File, source: Uri, send: Boolean = true) = work.launch {
        val p = VideoLibrary.read(dir) ?: VideoLibrary.Project("Video", "gallery", System.currentTimeMillis(), null)
        fun note(error: String?) {
            try { if (dir.exists()) VideoLibrary.write(dir, p.copy(error = error)) } catch (e: java.io.IOException) { Log.w(TAG, "project note", e) }
        }
        note(null)
        stopping.remove(dir.path)
        setPreparing(dir.path, 0f)
        load()
        try {
            val meta = VideoFrameExtractor.Meta(dir.name, names.getString(dir.name, null) ?: p.name, p.kind, appVersion())
            val local = File(dir, UploadWorker.SOURCE_VIDEO)
            if (p.kind == "camera") File(dir, UploadWorker.SOURCE_KEEP).writeText("recorded in the app")
            else copySource(source, local)
            val input = if (local.isFile && local.length() > 0) Uri.fromFile(local) else source
            VideoFrameExtractor(ctx).extract(input, dir, meta, { dir.path in stopping }) { phase, f ->
                val v = if (phase == VideoFrameExtractor.Phase.READING) 0.8f * f else 0.8f + 0.2f * f
                if (v - (preparing[dir.path] ?: 0f) >= 0.01f || f >= 1f) setPreparing(dir.path, v)
            }
            if (send) autoSendVideo(dir)
        } catch (_: ExtractCancelled) {
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: java.io.IOException) {
            Log.w(TAG, "frames failed", e); note(e.message ?: "The video could not be read.")
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "frames: out of memory", e); note("The phone ran out of memory reading this video. Try a shorter or lower-resolution video.")
        } catch (e: Exception) {   // a decoder or bitmap error must never take the app down
            Log.w(TAG, "frames failed", e); note("This video could not be read (${e.javaClass.simpleName}). Try another video.")
        } finally {
            setPreparing(dir.path, null)
            stopping.remove(dir.path)
            load(); refreshSoon()
        }
    }

    /**
     * A copy of a picked or shared video inside the project, so it can be sent to the computer later (a gallery grant
     * does not outlive the app) and read quickly. Skipped (the frames still work) when space is short.
     */
    private fun copySource(source: Uri, dest: File) {
        try {
            val size = ctx.contentResolver.openAssetFileDescriptor(source, "r")?.use { it.length } ?: -1L
            val free = dest.parentFile?.usableSpace ?: 0L
            if (size <= 0 || size > MAX_VIDEO_COPY || free < 2 * size + (200L shl 20)) { Log.i(TAG, "video not copied: $size bytes, $free free"); return }
            val tmp = File(dest.parentFile, dest.name + ".part")
            ctx.contentResolver.openInputStream(source)?.use { i -> tmp.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }
            if (!tmp.renameTo(dest)) tmp.delete()
        } catch (e: Exception) {
            Log.w(TAG, "video copy failed", e)
            File(dest.parentFile, dest.name + ".part").delete()
        }
    }

    /** Progress writes come from several worker threads: one at a time, so none is lost. */
    @Synchronized private fun setPreparing(path: String, v: Float?) { preparing = if (v == null) preparing - path else preparing + (path to v) }

    private fun autoSendVideo(dir: File) {
        val ok = ServerLink.paired(ctx) != null && ConsentStore.get(ctx).uploadAllowed()
        if (ok && UploadWorker.status(ctx, dir).state == UploadState.NONE) UploadWorker.enqueue(ctx, dir, names.getString(dir.name, null) ?: VideoLibrary.read(dir)?.name ?: "Video")
    }

    private fun appVersion(): String = try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "" } catch (_: Exception) { "" }

    // ---- actions ----
    fun rename(s: ScanItem, name: String) = io {
        names.edit().putString(s.dir.name, name.trim().take(40).ifEmpty { "Room" }).commit(); load()
    }

    fun send(s: ScanItem, restart: Boolean = false) = io { UploadWorker.enqueue(ctx, s.dir, s.name, restart); delay(300); load(); refreshSoon() }

    /** After a scan: send it when a computer is paired and the user allowed it. */
    fun autoSend(dir: File) {
        val text = try { File(dir, UploadPlan.MANIFEST).readText() } catch (_: java.io.IOException) { return }
        val ok = ServerLink.paired(ctx) != null && ConsentStore.get(ctx).uploadAllowed() && UploadPolicy.eligible(true, UploadPolicy.verdictOf(text))
        val photos = dev.capturekit.sample.ReviewData.parse(text).keyframes ?: 0
        if (ok && ScanReadiness.enough(photos, ScanReadiness.videoSeconds(dir)) && UploadWorker.status(ctx, dir).state == UploadState.NONE) UploadWorker.enqueue(ctx, dir, names.getString(dir.name, null) ?: "Room")
    }

    fun retryRemote(s: ScanItem, onError: (String) -> Unit) = io {
        try { (ServerLink.route(ctx) ?: throw offline()).retry(s.id); refreshLink(); load() } catch (e: BackendException) { withContext(Dispatchers.Main) { onError(e.message ?: "") } }
        refreshSoon()
    }

    /** Deletes the scan on the phone and, when reachable, on the computer. */
    fun delete(s: ScanItem) = io {
        if (s.dir.path in preparing) stopping.add(s.dir.path)   // stops its extraction, which then forgets the mark
        UploadWorker.cancel(ctx, s.dir)
        if (s.remote != null) try { ServerLink.route(ctx)?.delete(s.id) } catch (e: BackendException) { Log.w(TAG, "remote delete: ${e.message}") }
        s.dir.deleteRecursively()
        ResearchReport.deleteSiblings(s.dir)
        dev.capturekit.sample.FoundObjects.delete(s.dir)
        resultDir(s.id).deleteRecursively()
        names.edit().remove(s.dir.name).apply()
        remote = remote - s.id
        load()
    }

    fun setUploadAllowed(on: Boolean) {
        val store = ConsentStore.get(ctx)
        val c = store.current() ?: return
        store.accept(System.currentTimeMillis(), on, c.telemetry)
        if (!on) UploadWorker.cancelAll(ctx)
    }

    fun forgetServer() { UploadWorker.cancelAll(ctx); ServerLink.forget(ctx); remote = emptyMap(); link = LinkState(); refreshSoon() }

    // ---- results ----
    fun resultDir(id: String) = File(File(ctx.filesDir, "results"), id)
    fun resultFile(id: String, name: String) = File(resultDir(id), name)

    /** The file from the local cache, or downloaded. Throws [BackendException]. Blocking. */
    fun result(id: String, name: String, onProgress: (Float) -> Unit = {}): File {
        val f = resultFile(id, name)
        if (f.exists() && f.length() > 0) return f
        (ServerLink.route(ctx) ?: throw offline()).download(id, name, f, onProgress)
        return f
    }

    private fun cacheSummaryImage(s: ScanItem) {
        val r = s.remote ?: return
        for (n in listOf("summary.json", "topdown.png", "preview.png")) if (n in r.files && !resultFile(s.id, n).exists())
            try { result(s.id, n) } catch (e: BackendException) { Log.w(TAG, "result $n: ${e.message}") }
    }

    private fun offline() = BackendException(BackendException.Kind.OFFLINE, "The computer cannot be reached. Check that the Room Scan server is running and on the same Wi-Fi.")

    // ---- pictures ----
    private val bitmaps = object : LruCache<String, Bitmap>(24 * 1024) { override fun sizeOf(key: String, value: Bitmap) = value.byteCount / 1024 }

    fun photos(s: ScanItem): List<File> = File(s.dir, if (s.video) FrameSet.DIR else "keyframes").listFiles { f -> f.name.endsWith(".jpg", true) }?.sortedBy { it.name }.orEmpty()

    /** Best picture of the scan: the top view when the model is ready, else a photo from the middle. Blocking. */
    fun cover(s: ScanItem): Bitmap? = listOf("preview.png", "topdown.png").map { resultFile(s.id, it) }.firstOrNull { it.exists() }?.let { image(it, 720, 0) } ?: photos(s).let { it.getOrNull(it.size / 2) }?.let { image(it, 720, upright(s)) }

    private val sensorDeg by lazy { SessionManager.sensorOrientationDeg(ctx) }
    private val uprights = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** Clockwise degrees that show this scan's photos upright (portrait scans 90, the old landscape ones 0). Blocking, cached. */
    fun upright(s: ScanItem): Int = if (s.video) 0 else uprights.getOrPut(s.dir.path) {
        fun text(name: String) = File(s.dir, name).takeIf { it.isFile }?.let { f -> try { f.readText() } catch (_: java.io.IOException) { null } }
        ScanOrientation.uprightDeg(text("camera.json"), text("manifest.json"), sensorDeg)
    }

    /** Decoded small and turned upright; cached. Blocking. */
    fun image(f: File, maxSide: Int, rotate: Int): Bitmap? {
        val key = "${f.path}:$maxSide:$rotate:${f.lastModified()}"
        bitmaps.get(key)?.let { return it }
        return try {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.path, o)
            var sample = 1
            while (maxOf(o.outWidth, o.outHeight) / (sample * 2) >= maxSide) sample *= 2
            val b = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
            val out = if (rotate == 0) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(rotate.toFloat()) }, true)
            bitmaps.put(key, out)
            out
        } catch (t: Throwable) { Log.w(TAG, "image failed: ${f.name}", t); null }
    }

    private fun friendlyDate(ms: Long): String {
        val now = Calendar.getInstance(); val c = Calendar.getInstance().apply { timeInMillis = ms }
        fun day(x: Calendar) = x.get(Calendar.YEAR) * 400 + x.get(Calendar.DAY_OF_YEAR)
        val time = android.text.format.DateFormat.getTimeFormat(ctx).format(Date(ms))
        val y = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        return when (day(c)) {
            day(now) -> "Today, $time"
            day(y) -> "Yesterday, $time"
            else -> SimpleDateFormat(if (c.get(Calendar.YEAR) == now.get(Calendar.YEAR)) "d MMM" else "d MMM yyyy", Locale.getDefault()).format(Date(ms)) + ", $time"
        }
    }

    companion object {
        private const val TAG = "CKModel"
        /** The backend needs this many photos for a model (its MIN_FRAMES). */
        const val MIN_PHOTOS = 20
        /** Larger videos are not copied for sending (the model still works from their frames). */
        private const val MAX_VIDEO_COPY = 2L shl 30
        @Volatile private var instance: AppModel? = null
        fun get(ctx: Context): AppModel = instance ?: synchronized(this) { instance ?: AppModel(ctx).also { instance = it } }
    }
}
