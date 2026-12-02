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
enum class Stage { UNFINISHED, CHECK_FAILED, TOO_FEW_PHOTOS, ON_PHONE, WAITING, SENDING, SEND_FAILED, SENT, QUEUED, PROCESSING, READY, FAILED }

/** One scan as the UI shows it. */
data class ScanItem(
    val dir: File, val id: String, val name: String, val date: String, val timeMs: Long, val verdict: String?, val photos: Int,
    val durationMs: Long?, val sizeBytes: Long, val upload: UploadStatus, val remote: RemoteScan?, val stage: Stage,
) {
    val progress: Float get() = when (stage) {
        Stage.SENDING -> upload.percent.coerceAtLeast(0) / 100f
        Stage.PROCESSING, Stage.QUEUED -> remote?.progress ?: 0f
        else -> 0f
    }
    val active: Boolean get() = stage == Stage.WAITING || stage == Stage.SENDING || stage == Stage.SENT || stage == Stage.QUEUED || stage == Stage.PROCESSING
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
        val list = ScanLibrary.bundleDirs(ctx).map(::item).sortedByDescending { it.timeMs }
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
        for (n in listOf("summary.json", "topdown.png")) if (n in r.files && !resultFile(s.id, n).exists())
            try { result(s.id, n) } catch (e: BackendException) { Log.w(TAG, "result $n: ${e.message}") }
    }

    private fun offline() = BackendException(BackendException.Kind.OFFLINE, "The computer cannot be reached. Check that the Room Scan server is running and on the same Wi-Fi.")

    // ---- pictures ----
    private val bitmaps = object : LruCache<String, Bitmap>(24 * 1024) { override fun sizeOf(key: String, value: Bitmap) = value.byteCount / 1024 }

    fun photos(s: ScanItem): List<File> = File(s.dir, "keyframes").listFiles { f -> f.name.endsWith(".jpg", true) }?.sortedBy { it.name }.orEmpty()

    /** Best picture of the scan: the top view when the model is ready, else a photo from the middle. Blocking. */
    fun cover(s: ScanItem): Bitmap? = resultFile(s.id, "topdown.png").takeIf { it.exists() }?.let { image(it, 720, 0) } ?: photos(s).let { it.getOrNull(it.size / 2) }?.let { image(it, 720, upright(s)) }

    private val sensorDeg by lazy { SessionManager.sensorOrientationDeg(ctx) }
    private val uprights = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** Clockwise degrees that show this scan's photos upright (portrait scans 90, the old landscape ones 0). Blocking, cached. */
    fun upright(s: ScanItem): Int = uprights.getOrPut(s.dir.path) {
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
        @Volatile private var instance: AppModel? = null
        fun get(ctx: Context): AppModel = instance ?: synchronized(this) { instance ?: AppModel(ctx).also { instance = it } }
    }
}
