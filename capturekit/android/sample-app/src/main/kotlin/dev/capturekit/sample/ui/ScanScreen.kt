package dev.capturekit.sample.ui

import android.content.Intent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.capturekit.backend.BackendException
import dev.capturekit.backend.BackendJson
import dev.capturekit.backend.FloorPlan
import dev.capturekit.backend.ScanSummary
import dev.capturekit.sample.R
import dev.capturekit.sample.FoundObjects
import dev.capturekit.sample.ScanUi
import dev.capturekit.sample.UiKit
import dev.capturekit.sample.Saver
import dev.capturekit.sample.viewer.RoomModel
import dev.capturekit.sample.viewer.RoomViewer
import dev.capturekit.verdict.VerdictText
import java.io.File
import java.io.IOException
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class Tab(val label: String) { MODEL("3D model"), PLAN("Floor plan"), PHOTOS("Photos") }

private fun tabsFor(s: ScanItem) = if (s.video) listOf(Tab.MODEL, Tab.PHOTOS) else Tab.entries

/** Everything about one scan: the 3D model, plan, photos, measurements, and what to do next. */
@Composable
fun ScanScreen(model: AppModel, s: ScanItem, onBack: () -> Unit, onConnect: () -> Unit, onScanAgain: () -> Unit, onAllowSending: () -> Unit, sendingAllowed: Boolean, onMessage: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    var tab by rememberSaveable(s.dir.path) { mutableStateOf(if (s.stage == Stage.READY) Tab.MODEL else Tab.PHOTOS) }
    var menu by remember { mutableStateOf(false) }
    val summary by produceState(s.remote?.summary, s.id, s.remote?.summary, s.stage) {
        if (s.remote?.summary != null) value = s.remote.summary
        else if (s.stage == Stage.READY) value = withContext(Dispatchers.IO) { model.resultFile(s.id, "summary.json").takeIf { it.exists() }?.let { BackendJson.summary(it.readText()) } }
    }
    LaunchedEffect(s.stage == Stage.READY) { if (s.stage == Stage.READY) tab = Tab.MODEL }

    Column(Modifier.fillMaxSize().background(Ck.c.bg)) {
        Row(Modifier.fillMaxWidth().padding(20.dp, insets.calculateTopPadding() + 8.dp, 20.dp, 10.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundIcon(R.drawable.ic_arrow_back, "Back", onBack)
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                T(s.name, Type.head, maxLines = 1)
                T(s.date, Type.small, Ck.c.soft, maxLines = 1)
            }
            RoundIcon(R.drawable.ic_more_horiz, "More", { menu = true })
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = insets.calculateBottomPadding() + 28.dp)) {
            if (s.stage == Stage.READY) {
                Tabs(tab, tabsFor(s), s.video) { tab = it }
                Spacer(Modifier.height(12.dp))
                Crossfade(tab, label = "tab") { t ->
                    when (t) {
                        Tab.MODEL -> ModelPane(model, s)
                        Tab.PLAN -> PlanPane(summary?.plan)
                        Tab.PHOTOS -> PhotosPane(model, s)
                    }
                }
                summary?.let { Measurements(it) }
                if (s.video) T("Built from ${summary?.photosUsed ?: s.photos} frames of your video. Sizes are relative: a video alone has no real-world scale.",
                    Type.small, Ck.c.soft, Modifier.padding(top = 12.dp))
                ShareRow(model, s, onMessage)
                summary?.let { ModelNotes(it) }
            } else {
                PhotosPane(model, s)
                NextStep(model, s, sendingAllowed, onConnect, onScanAgain, onAllowSending,
                    onSend = { model.send(s, restart = true) }, onRetry = { model.retryRemote(s, onMessage) })
            }
            CheckNotes(s)
            Details(s)
        }
    }
    if (menu) ScanMenu(s, { menu = false }, onRename = { model.rename(s, it) }, onDelete = { onBack(); model.delete(s) }, onShareScan = {
        scope.launch {
            try {
                shareFile(ctx, withContext(Dispatchers.IO) { File(ctx.cacheDir, "share/${s.dir.name}.zip").also { z ->
                    if (s.video) dev.capturekit.backend.ScanZip.packFrameSet(s.dir, z) else dev.capturekit.backend.ScanZip.pack(s.dir, z) } }, "application/zip")
            } catch (e: IOException) { onMessage(e.message ?: "Sharing failed.") }
        }
    })
}

@Composable
private fun Tabs(tab: Tab, tabs: List<Tab>, video: Boolean, onTab: (Tab) -> Unit) {
    val c = Ck.c
    Row(Modifier.fillMaxWidth().background(c.surface2, CircleShape).padding(4.dp)) {
        for (t in tabs) Box(Modifier.weight(1f).press({ onTab(t) }, CircleShape).background(if (t == tab) c.surface else c.surface2, CircleShape).padding(vertical = 10.dp), Alignment.Center) {
            T(if (video && t == Tab.PHOTOS) "Frames" else t.label, Type.smallStrong, if (t == tab) c.ink else c.soft, maxLines = 1)
        }
    }
}

private sealed interface Load { data class Busy(val f: Float) : Load; data class Ready(val m: RoomModel) : Load; data class Failed(val why: String) : Load }

@Composable
private fun ModelPane(model: AppModel, s: ScanItem) {
    var attempt by remember { mutableStateOf(0) }
    val bg = Ck.c.surface.toArgb()
    val state by produceState<Load>(Load.Busy(0f), s.id, attempt) {
        value = Load.Busy(0f)
        value = withContext(Dispatchers.IO) {
            val name = if (s.remote == null || "mesh.bin" in s.remote.files) "mesh.bin" else "cloud.bin"
            try { Load.Ready(RoomModel.load(model.result(s.id, name) { p -> value = Load.Busy(p) })) }
            catch (e: BackendException) { Load.Failed(e.message ?: "") }
            catch (e: IOException) { model.resultFile(s.id, name).delete(); Load.Failed("The model file was damaged. Try again.") }
        }
    }
    Box(Modifier.fillMaxWidth().aspectRatio(0.92f).clip(CardShape).background(Ck.c.surface), Alignment.Center) {
        when (val l = state) {
            is Load.Ready -> {
                val ctx = LocalContext.current
                val viewer = remember(l.m) { RoomViewer(ctx, bg).apply { show(l.m) } }
                LifecycleResumeEffect(viewer) { viewer.onResume(); onPauseOrDispose { viewer.onPause() } }
                AndroidView({ viewer }, Modifier.fillMaxSize())
                RoundIcon(R.drawable.ic_cube, "Reset view", { viewer.reset() }, Modifier.align(Alignment.BottomEnd).padding(12.dp), Ck.c.surface2, size = 44.dp)
            }
            is Load.Busy -> Column(Modifier.width(180.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                T("Loading the model", Type.small, Ck.c.soft, Modifier.padding(bottom = 12.dp)); ProgressBar(l.f)
            }
            is Load.Failed -> Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                T(l.why, Type.small, Ck.c.soft); Btn("Try again", { attempt++ }, Modifier.padding(top = 12.dp), Kind.TONAL)
            }
        }
    }
}

@Composable
private fun PlanPane(plan: FloorPlan?) {
    val c = Ck.c
    val measure = rememberTextMeasurer()
    Box(Modifier.fillMaxWidth().aspectRatio(0.92f).clip(CardShape).background(c.surface), Alignment.Center) {
        if (plan == null || plan.outline.isEmpty()) { T("No closed floor outline was found in this scan.", Type.small, c.soft, Modifier.padding(32.dp)); return@Box }
        Canvas(Modifier.fillMaxSize().padding(58.dp).semantics { contentDescription = "Floor plan. Wall lengths: ${plan.edgesM.joinToString { meters(it.toDouble()) }}" }) {
            val w = plan.outline.maxOf { it.first }; val h = plan.outline.maxOf { it.second }
            val k = min(size.width / max(w, 0.1f), size.height / max(h, 0.1f))
            val ox = (size.width - w * k) / 2; val oy = (size.height - h * k) / 2
            val p = plan.outline.map { Offset(ox + it.first * k, oy + (h - it.second) * k) }
            val path = Path().apply { p.forEachIndexed { i, o -> if (i == 0) moveTo(o.x, o.y) else lineTo(o.x, o.y) }; close() }
            drawPath(path, c.accentSoft)
            drawPath(path, c.ink, style = Stroke(5.dp.toPx(), join = StrokeJoin.Round))
            val cx = p.map { it.x }.average().toFloat(); val cy = p.map { it.y }.average().toFloat()
            for (i in p.indices) {
                if (plan.edgesM[i] < 0.45f) continue   // a label on every jog would be unreadable
                val a = p[i]; val b = p[(i + 1) % p.size]
                val mid = (a + b) / 2f
                val out = Offset(mid.x - cx, mid.y - cy).let { val d = it.getDistance().coerceAtLeast(1f); it / d }
                val t = measure.measure(meters(plan.edgesM[i].toDouble()), Type.tiny)
                val away = 12.dp.toPx() + kotlin.math.abs(out.x) * t.size.width / 2f + kotlin.math.abs(out.y) * t.size.height / 2f
                val at = mid + out * away - Offset(t.size.width / 2f, t.size.height / 2f)
                drawText(t, c.ink, at)
            }
        }
    }
}

@Composable
private fun PhotosPane(model: AppModel, s: ScanItem) {
    val files by produceState(emptyList<File>(), s.dir.path, s.stage) { value = withContext(Dispatchers.IO) { model.photos(s) } }
    Box(Modifier.fillMaxWidth().aspectRatio(0.92f).clip(CardShape).background(Ck.c.surface2)) {
        if (files.isEmpty()) Box(Modifier.fillMaxSize(), Alignment.Center) { T(if (s.video) "The frames appear here once they are picked" else "No photos in this scan", Type.small, Ck.c.soft) }
        LazyVerticalGrid(GridCells.Fixed(3), Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            items(files, key = { it.name }) { f ->
                val b = bitmap(f.path) { model.image(f, 320, model.upright(s)) }
                Box(Modifier.aspectRatio(0.75f).background(Ck.c.surface2)) { if (b != null) Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            }
        }
    }
}

@Composable
private fun Measurements(m: ScanSummary) {
    val cells = listOfNotNull(
        m.floorAreaM2?.let { "Floor" to meters2(it) }, m.ceilingHeightM?.let { "Ceiling" to meters(it) },
        m.perimeterM?.let { "Walls around" to meters(it) }, m.volumeM3?.let { "Volume" to String.format(java.util.Locale.US, "%.0f m³", it) },
    )
    if (cells.isEmpty()) return
    Card(Modifier.padding(top = 14.dp)) {
        for (row in cells.chunked(2)) Row(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
            for ((k, v) in row) Column(Modifier.weight(1f)) { T(v, Type.bigNum); T(k, Type.small, Ck.c.soft) }
            if (row.size == 1) Spacer(Modifier.weight(1f))
        }
        T("Measured from photos. Expect a few centimetres of error.", Type.small, Ck.c.soft, Modifier.padding(top = 6.dp))
    }
}

/** One file the user can keep: the result name on the computer (or a local file), what to call it, its type. */
private class Keep(val title: String, val sub: String, val ext: String, val mime: String, val remote: String?, val local: File?)

/** Every result of the scan, each with Save (to Downloads / Movies) and Share. */
@Composable
private fun ShareRow(model: AppModel, s: ScanItem, onMessage: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf<String?>(null) }
    val files = s.remote?.files.orEmpty()
    val video = File(s.dir, dev.capturekit.upload.UploadWorker.SOURCE_VIDEO).takeIf { it.isFile }
    val keep = listOfNotNull(
        files["room.glb"]?.let { Keep("3D model", "glTF · ${UiKit.humanSize(it)} · opens in most 3D apps", "glb", "model/gltf-binary", "room.glb", null) },
        files["model.ply"]?.let { Keep("Point cloud", "PLY · ${UiKit.humanSize(it)}", "ply", "application/octet-stream", "model.ply", null) },
        files["plan.svg"]?.let { Keep("Floor plan", "SVG · ${UiKit.humanSize(it)}", "svg", "image/svg+xml", "plan.svg", null) },
        files["plan.dxf"]?.let { Keep("CAD plan", "DXF · ${UiKit.humanSize(it)}", "dxf", "application/dxf", "plan.dxf", null) },
        video?.let { Keep("Original video", "MP4 · ${UiKit.humanSize(it.length())}", "mp4", "video/mp4", null, it) },
    )
    if (keep.isEmpty()) return
    fun run(k: Keep, save: Boolean) {
        if (busy != null) return
        busy = k.title
        scope.launch {
            try {
                val f = withContext(Dispatchers.IO) { k.local ?: model.result(s.id, k.remote!!) }
                val name = "${s.name} ${k.title}.${k.ext}"
                if (save && Saver.canSave()) onMessage("Saved to " + withContext(Dispatchers.IO) { Saver.save(ctx, f, name, k.mime) })
                else shareFile(ctx, withContext(Dispatchers.IO) { f.copyTo(File(ctx.cacheDir, "share/" + Saver.safe(name)), true) }, k.mime)
            } catch (e: IOException) { onMessage(e.message ?: "That did not work. Try again.") } finally { busy = null }
        }
    }
    SectionTitle("Files")
    Group {
        for ((i, k) in keep.withIndex()) {
            if (i > 0) Line()
            SettingRow(k.title, if (busy == k.title) "Preparing…" else k.sub) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (Saver.canSave()) RoundIcon(R.drawable.ic_download, "Save ${k.title} to this phone", { run(k, true) }, size = 40.dp, bg = Ck.c.accentSoft, tint = Ck.c.accent)
                    RoundIcon(R.drawable.ic_share, "Share ${k.title}", { run(k, false) }, size = 40.dp, bg = Ck.c.surface2)
                }
            }
        }
    }
}

fun shareFile(ctx: android.content.Context, f: File, mime: String) {
    val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", f)
    val i = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    ctx.startActivity(Intent.createChooser(i, null))
}

@Composable
private fun NextStep(model: AppModel, s: ScanItem, allowed: Boolean, onConnect: () -> Unit, onScanAgain: () -> Unit, onAllow: () -> Unit, onSend: () -> Unit, onRetry: () -> Unit) {
    val pc = model.link.paired
    val (status, color) = stageText(s, pc)
    AnimatedContent(s.stage, Modifier.padding(top = 14.dp), label = "next") { stage ->
        Card(pad = 22.dp) {
            Status(status, color)
            when (stage) {
                Stage.UNFINISHED, Stage.CHECK_FAILED, Stage.TOO_FEW_PHOTOS -> {
                    T(when (stage) {
                        Stage.TOO_FEW_PHOTOS -> "This scan is too short for a 3D model. Record at least ${ScanReadiness.MIN_VIDEO_S} seconds while walking slowly around the whole room."
                        Stage.UNFINISHED -> "The scan was interrupted before it was saved."
                        else -> "The photos did not pass the check. Scan again, moving slowly and covering the whole room."
                    }, Type.body, modifier = Modifier.padding(top = 10.dp))
                    Btn("Scan again", onScanAgain, Modifier.fillMaxWidth().padding(top = 18.dp))
                }
                Stage.PREPARING -> {
                    val f = model.preparing[s.dir.path] ?: 0f
                    Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        T("${(f * 100).toInt()} %", Type.bigNum, modifier = Modifier.weight(1f))
                        CircularProgressIndicator(Modifier.size(22.dp), Ck.c.accent, 2.5.dp)
                    }
                    ProgressBar(f, Modifier.padding(top = 12.dp))
                    T(if (f < 0.8f) "Reading the video and scoring every moment for sharpness and movement." else "Saving the chosen frames.",
                        Type.small, Ck.c.soft, Modifier.padding(top = 12.dp))
                }
                Stage.PREP_FAILED -> {
                    T(s.error ?: "The video could not be read.", Type.body, modifier = Modifier.padding(top = 10.dp))
                    Btn("Try another video", onScanAgain, Modifier.fillMaxWidth().padding(top = 18.dp))
                }
                Stage.ON_PHONE, Stage.SEND_FAILED -> {
                    T(when { pc == null -> "Connect your computer to turn this ${if (s.video) "video" else "scan"} into a 3D model."; !allowed -> "Sending scans is turned off."; else -> "Ready to become a 3D model." }, Type.body, modifier = Modifier.padding(top = 10.dp))
                    when {
                        pc == null -> Btn("Connect a computer", onConnect, Modifier.fillMaxWidth().padding(top = 18.dp))
                        !allowed -> Btn("Allow sending", onAllow, Modifier.fillMaxWidth().padding(top = 18.dp))
                        else -> Btn(if (stage == Stage.SEND_FAILED) "Send again" else "Build 3D model", onSend, Modifier.fillMaxWidth().padding(top = 18.dp), icon = R.drawable.ic_cloud_upload)
                    }
                }
                Stage.WAITING -> {
                    T("It is sent as soon as the computer answers. Start the Room Scan server there.", Type.body, modifier = Modifier.padding(top = 10.dp))
                    Btn("Try now", onSend, Modifier.fillMaxWidth().padding(top = 18.dp), Kind.TONAL)
                }
                Stage.SENDING, Stage.SENT, Stage.QUEUED, Stage.PROCESSING -> {
                    Row(Modifier.fillMaxWidth().padding(top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        T("${(s.progress * 100).toInt()} %", Type.bigNum, modifier = Modifier.weight(1f))
                        CircularProgressIndicator(Modifier.size(22.dp), Ck.c.accent, 2.5.dp)
                    }
                    ProgressBar(s.progress, Modifier.padding(top = 12.dp))
                    T("This takes a few minutes. You can close the app.", Type.small, Ck.c.soft, Modifier.padding(top = 12.dp))
                }
                Stage.FAILED -> {
                    T(s.remote?.error ?: "The computer could not build the model.", Type.body, modifier = Modifier.padding(top = 10.dp))
                    Btn("Try again", onRetry, Modifier.fillMaxWidth().padding(top = 18.dp))
                    Btn(if (s.video) "Try another video" else "Scan again", onScanAgain, Modifier.fillMaxWidth().padding(top = 4.dp), Kind.QUIET)
                }
                Stage.READY -> {}
            }
        }
    }
}

@Composable
private fun ModelNotes(m: ScanSummary) {
    if (m.warnings.isEmpty()) return
    SectionTitle("About this model")
    Card { for ((i, w) in m.warnings.withIndex()) T(w.replaceFirstChar { it.uppercase() } + ".", Type.small, Ck.c.soft, Modifier.padding(top = if (i == 0) 0.dp else 8.dp)) }
}

/** The on-device check, in plain words (only when it has something to say). */
@Composable
private fun CheckNotes(s: ScanItem) {
    val ctx = LocalContext.current
    val notes by produceState(emptyList<VerdictText.Entry>(), s.dir.path) {
        value = withContext(Dispatchers.IO) { try { ScanUi.verdictText(ctx).describe(VerdictText.issuesOf(File(s.dir, "manifest.json").readText())) } catch (_: IOException) { emptyList() } }
    }
    if (notes.isEmpty()) return
    SectionTitle("Scan check")
    Group { for ((i, n) in notes.withIndex()) { if (i > 0) Line(); SettingRow(n.title, "${n.text} ${n.action}".trim(), if (n.severity == "ERROR") R.drawable.ic_error else R.drawable.ic_warning) } }
}

@Composable
private fun Details(s: ScanItem) {
    val found by produceState<String?>(null, s.dir.path) { value = withContext(Dispatchers.IO) { FoundObjects.read(s.dir) } }
    SectionTitle("Details")
    Group {
        found?.let { SettingRow("Recognised", it); Line() }
        val rows = listOfNotNull((if (s.video) "Frames picked" else "Photos") to "${s.photos}", s.durationMs?.let { "Duration" to mmss(it) }, "Size" to UiKit.humanSize(s.sizeBytes))
        for ((i, r) in rows.withIndex()) { if (i > 0) Line(); SettingRow(r.first) { T(r.second, Type.num, Ck.c.soft) } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScanMenu(s: ScanItem, onClose: () -> Unit, onRename: (String) -> Unit, onDelete: () -> Unit, onShareScan: () -> Unit) {
    var mode by remember { mutableStateOf(0) }
    var name by remember { mutableStateOf(s.name) }
    ModalBottomSheet(onClose, containerColor = Ck.c.surface) {
        Column(Modifier.padding(24.dp, 0.dp, 24.dp, 32.dp)) {
            when (mode) {
                0 -> {
                    SettingRow("Rename", s.name, onClick = { mode = 1 })
                    SettingRow("Share the scan file", "Photos and motion data as one zip", onClick = { onClose(); onShareScan() })
                    SettingRow("Delete", "From this phone and the computer", titleColor = Ck.c.bad, onClick = { mode = 2 })
                }
                1 -> {
                    T("Name this room", Type.title)
                    BasicTextField(name, { name = it.take(40) }, Modifier.fillMaxWidth().padding(vertical = 18.dp).background(Ck.c.surface2, RoundedCornerShape(16.dp)).padding(18.dp),
                        textStyle = Type.body.copy(color = Ck.c.ink), singleLine = true, cursorBrush = SolidColor(Ck.c.accent))
                    Btn("Save", { onRename(name); onClose() }, Modifier.fillMaxWidth())
                }
                else -> {
                    T("Delete this scan?", Type.title)
                    T("The photos and the 3D model are removed. This cannot be undone.", Type.body, Ck.c.soft, Modifier.padding(top = 8.dp, bottom = 18.dp))
                    Btn("Delete", { onClose(); onDelete() }, Modifier.fillMaxWidth(), Kind.DANGER)
                    Btn("Keep it", onClose, Modifier.fillMaxWidth(), Kind.TONAL)
                }
            }
        }
    }
}
