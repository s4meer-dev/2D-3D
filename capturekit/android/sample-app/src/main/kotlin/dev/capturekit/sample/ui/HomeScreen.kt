package dev.capturekit.sample.ui

import android.graphics.Bitmap
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.capturekit.sample.R
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Plain words and the colour for a stage. */
@Composable
fun stageText(s: ScanItem, computer: String?): Pair<String, Color> {
    val c = Ck.c
    val pc = computer ?: "your computer"
    return when (s.stage) {
        Stage.UNFINISHED -> "Not saved completely" to c.bad
        Stage.CHECK_FAILED -> "Needs another pass" to c.bad
        Stage.TOO_FEW_PHOTOS -> "Too short for a 3D model" to c.warn
        Stage.PREPARING -> "Picking the best frames" to c.accent
        Stage.PREP_FAILED -> (s.error ?: "The video could not be read") to c.bad
        Stage.ON_PHONE -> "On this phone" to c.soft
        Stage.WAITING -> "Waiting for $pc" to c.warn
        Stage.SENDING -> "Sending to $pc" to c.accent
        Stage.SEND_FAILED -> (s.upload.error ?: "Sending failed") to c.bad
        Stage.SENT -> "Sent to $pc" to c.accent
        Stage.QUEUED -> "Waiting to be processed" to c.accent
        Stage.PROCESSING -> (s.remote?.label?.ifEmpty { null } ?: "Building the 3D model") to c.accent
        Stage.READY -> "3D model ready" to c.accent
        Stage.FAILED -> "3D model failed" to c.bad
    }
}

fun meters2(v: Double) = String.format(Locale.US, "%.1f m²", v)
fun meters(v: Double) = String.format(Locale.US, "%.2f m", v)
fun mmss(ms: Long) = String.format(Locale.US, "%d:%02d", ms / 60000, ms / 1000 % 60)

@Composable
fun HomeScreen(model: AppModel, alerts: @Composable () -> Unit, onScan: () -> Unit, onVideo: () -> Unit, onOpen: (ScanItem) -> Unit, onSettings: () -> Unit, onConnect: () -> Unit) {
    val c = Ck.c
    val scans = model.scans
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    Box(Modifier.fillMaxSize().background(c.bg)) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(20.dp, insets.calculateTopPadding() + 12.dp, 20.dp, insets.calculateBottomPadding() + 170.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item(key = "top") {
                Column {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        LinkChip(model.link, onConnect)
                        Spacer(Modifier.weight(1f))
                        RoundIcon(R.drawable.ic_settings, "Settings", onSettings)
                    }
                    T("Your models", Type.display, modifier = Modifier.padding(top = 22.dp, bottom = 4.dp))
                    if (!scans.isNullOrEmpty()) T(if (scans.size == 1) "1 capture" else "${scans.size} captures", Type.body, c.soft)
                }
            }
            item(key = "alerts") { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) { alerts() } }
            when {
                scans == null -> items(listOf("s1", "s2"), key = { it }) { Box(Modifier.fillMaxWidth().height(228.dp).background(c.surface2, CardShape)) }
                scans.isEmpty() -> item(key = "empty") { EmptyHome() }
                else -> items(scans, key = { it.dir.name }) { s -> ScanCard(model, s, { onOpen(s) }, Modifier.animateItem()) }
            }
        }
        // Scan button floats over a soft fade so cards never collide with it.
        Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Brush.verticalGradient(0f to c.bg.copy(alpha = 0f), 0.4f to c.bg, 1f to c.bg))
            .padding(20.dp, 28.dp, 20.dp, insets.calculateBottomPadding() + 6.dp)) {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Btn("Video to 3D", onVideo, Modifier.fillMaxWidth(), icon = R.drawable.ic_play)
                Btn("Scan a room", onScan, Modifier.padding(top = 2.dp), Kind.QUIET, icon = R.drawable.ic_cube)
            }
        }
    }
}

@Composable
private fun LinkChip(l: LinkState, onClick: () -> Unit) {
    val c = Ck.c
    val (text, dot) = when {
        l.paired == null -> "Connect a computer" to c.soft
        l.online == true -> (if (l.usb) "${l.paired} · USB" else l.paired) to c.accent
        l.online == false -> "${l.paired} is offline" to c.warn
        else -> l.paired to c.soft
    }
    Row(Modifier.press(onClick, CircleShape).background(c.surface, CircleShape).padding(horizontal = 16.dp, vertical = 12.dp)
        .semantics { contentDescription = "Computer: $text" }, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(9.dp).background(dot, CircleShape))
        Spacer(Modifier.width(10.dp))
        T(text, Type.smallStrong, maxLines = 1)
    }
}

@Composable
private fun EmptyHome() {
    Card(Modifier.padding(top = 6.dp), pad = 26.dp) {
        Box(Modifier.size(64.dp).background(Ck.c.accentSoft, RoundedCornerShape(20.dp)), Alignment.Center) { Ic(R.drawable.ic_cube, Ck.c.accent, 30.dp) }
        T("Nothing here yet", Type.title, modifier = Modifier.padding(top = 20.dp))
        T("Record or pick any video and this phone picks its best frames for your computer to turn into a 3D model. Or scan a room with AR for a measured floor plan.",
            Type.body, Ck.c.soft, Modifier.padding(top = 6.dp))
    }
}

/** Loads a bitmap off the main thread; null until it is there. */
@Composable
fun bitmap(vararg keys: Any?, load: () -> Bitmap?): Bitmap? {
    val b by produceState<Bitmap?>(null, *keys) { value = withContext(Dispatchers.IO) { load() } }
    return b
}

@Composable
private fun ScanCard(model: AppModel, s: ScanItem, onClick: () -> Unit, modifier: Modifier) {
    val c = Ck.c
    val (status, color) = stageText(s, model.link.paired)
    val cover = bitmap(s.dir.path, s.stage == Stage.READY, s.stage == Stage.PREPARING) { model.cover(s) }
    val topView = s.stage == Stage.READY && (model.resultFile(s.id, "topdown.png").exists() || model.resultFile(s.id, "preview.png").exists())
    Card(modifier.semantics { contentDescription = "${s.name}, ${s.date}. $status." }, onClick, 0.dp) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clip(RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)).background(if (topView) Color(0xFF15181B) else c.surface2), Alignment.Center) {
            if (cover != null) Image(cover.asImageBitmap(), null, Modifier.fillMaxSize().padding(if (topView) 16.dp else 0.dp), contentScale = if (topView) ContentScale.Fit else ContentScale.Crop)
            else Ic(R.drawable.ic_cube, c.soft, 34.dp)
            s.remote?.summary?.floorAreaM2?.let { Chip(meters2(it), Color.White, Color(0xB3101214), Modifier.align(Alignment.TopEnd).padding(12.dp)) }
        }
        Column(Modifier.padding(18.dp, 14.dp, 18.dp, 16.dp).animateContentSize()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (s.video) Ic(R.drawable.ic_play, c.soft, 16.dp)
                if (s.video) Spacer(Modifier.width(6.dp))
                T(s.name, Type.head, modifier = Modifier.weight(1f), maxLines = 1)
                T(s.date, Type.small, c.soft, maxLines = 1)
            }
            Status(status, color, Modifier.padding(top = 6.dp))
            if (s.stage == Stage.PREPARING) ProgressBar(model.preparing[s.dir.path] ?: 0f, Modifier.padding(top = 12.dp))
            if (s.stage == Stage.SENDING || s.stage == Stage.PROCESSING || s.stage == Stage.QUEUED) ProgressBar(s.progress, Modifier.padding(top = 12.dp))
        }
    }
}
