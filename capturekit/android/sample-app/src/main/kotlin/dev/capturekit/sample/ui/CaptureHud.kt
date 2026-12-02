package dev.capturekit.sample.ui

import android.app.Activity
import android.view.View
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.capturekit.capture.CoreEvent
import dev.capturekit.guidance.StatusPill
import dev.capturekit.sample.MicState
import dev.capturekit.sample.R
import dev.capturekit.sample.UiKit

private val Glass = Color(0xC7101214)
private val GlassLine = Color(0x26FFFFFF)
private val Soft = Color(0xFFC9CCD1)
private val Rec = Color(0xFFFF5A52)
private val Mint = Color(0xFF56D8BF)
private val Amber = Color(0xFFF0B45A)

/**
 * The scan screen's controls over the camera picture (always dark). State in, callbacks out: the activity calls the
 * setters on the main thread; a setter with an unchanged value costs nothing.
 */
class CaptureHud(private val act: Activity) {
    // ---- callbacks ----
    var onShutter: () -> Unit = {}
    var onPause: () -> Unit = {}
    var onVoiceToggle: () -> Unit = {}
    var onMasksToggle: () -> Unit = {}
    var onMicClick: () -> Unit = {}
    var onTrialClick: () -> Unit = {}

    // ---- state ----
    var shutterEnabled by mutableStateOf(false)
    var debugOn by mutableStateOf(false)
        private set
    private var recordingS by mutableStateOf(false)
    private var pausedS by mutableStateOf(false)
    private var coachingS by mutableStateOf("")
    private var detailS by mutableStateOf<String?>(null)
    private var voiceLineS by mutableStateOf<String?>(null)
    private var resultS by mutableStateOf<String?>(null)
    private var debugS by mutableStateOf("")
    private var pill by mutableStateOf(StatusPill.STARTING)
    private var clock by mutableStateOf("0:00")
    private var elapsedS by mutableStateOf(0L)   // ms recorded so far
    private var photosS by mutableIntStateOf(0)
    private var yawMask by mutableIntStateOf(0)
    private var objectsS by mutableIntStateOf(0)
    private var voiceOn by mutableStateOf<Boolean?>(null)
    private var masksOn by mutableStateOf<Boolean?>(null)
    private var masksReady by mutableStateOf(false)
    private var micS by mutableStateOf<MicState?>(null)
    private var trialS by mutableStateOf<String?>(null)
    private var recal by mutableStateOf<String?>(null)
    private var bannerS by mutableStateOf<Banner?>(null)
    private var everTracked = false

    private data class Banner(val text: String, val error: Boolean, val action: String?, val run: (() -> Unit)?) {
        override fun equals(other: Any?) = other is Banner && other.text == text && other.action == action && other.error == error
        override fun hashCode() = text.hashCode()
    }

    val root: View = ComposeView(act).apply { setContent { AppTheme(night = true) { Screen() } } }

    fun setRecording(on: Boolean) { recordingS = on; if (!on) pausedS = false }
    fun setPaused(on: Boolean) { pausedS = on }
    fun setRecInfo(elapsedMs: Long) { clock = mmss(elapsedMs); elapsedS = elapsedMs }
    fun setPhotos(n: Int) { photosS = n }
    fun setCoaching(text: String) { coachingS = text }
    fun setDetail(text: String?) { detailS = text }
    fun setVoiceLine(text: String?) { voiceLineS = text }
    fun setResult(text: String?) { resultS = text }
    fun setDebug(text: String) { if (debugOn) debugS = text }
    fun setVoice(on: Boolean?) { voiceOn = on }
    fun setMasks(on: Boolean?) { masksOn = on }
    fun setMasksReady() { masksReady = true }
    fun setObjects(n: Int) { objectsS = n }
    fun setMic(s: MicState?) { micS = s }
    fun setTrial(label: String?) { trialS = label }
    fun setRecalibrate(text: String?) { recal = text }
    fun setBanner(text: String?, error: Boolean = false, action: String? = null, run: (() -> Unit)? = null) { bannerS = text?.let { Banner(it, error, action, run) } }
    fun setUnderstanding(o: CoreEvent.Overlay?) { yawMask = o?.yawMask ?: 0 }

    fun setStatus(state: String, failure: String, reasons: List<String>, thermalLevel: Int, live: Boolean) {
        if (state == "TRACKING") everTracked = true
        pill = if (!live) StatusPill.Pill("Camera pausedS", StatusPill.Tone.NEUTRAL) else StatusPill.statusPill(state, failure, reasons, thermalLevel, everTracked)
    }

    fun haptic(confirm: Boolean) = UiKit.haptic(root, confirm)
    fun hapticFor(haptic: String, priority: Int) = UiKit.hapticFor(root, haptic, priority)

    // ---- layout ----
    @Composable
    private fun Screen() {
        Box(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxWidth().align(Alignment.TopCenter).size(width = 1000.dp, height = 170.dp).background(Brush.verticalGradient(listOf(Color(0x99000000), Color.Transparent))))
            Box(Modifier.fillMaxWidth().align(Alignment.BottomCenter).size(width = 1000.dp, height = 300.dp).background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xCC000000)))))
            Column(Modifier.fillMaxSize().safeArea().padding(horizontal = 16.dp, vertical = 10.dp)) {
                TopBar()
                AnimatedVisibility(bannerS != null, enter = fadeIn() + slideInVertically(), exit = fadeOut() + slideOutVertically()) { bannerS?.let { BannerCard(it) } }
                Spacer(Modifier.weight(1f))
                if (debugOn) Text(debugS)
                detailS?.let { Text(it) }
                voiceLineS?.let { Text(it) }
                Coaching()
                Deck()
            }
            AnimatedVisibility(recal != null, Modifier.align(Alignment.Center), enter = fadeIn(), exit = fadeOut()) { Recalibrate(recal ?: "") }
            AnimatedVisibility(resultS != null, Modifier.align(Alignment.Center), enter = fadeIn(), exit = fadeOut()) { Saving(resultS ?: "") }
        }
    }

    @Composable private fun Text(s: String) = Box(Modifier.padding(bottom = 8.dp).background(Glass, RoundedCornerShape(14.dp)).padding(12.dp, 8.dp)) { T(s, Type.small, Color.White) }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun TopBar() {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            if (!recordingS) GlassIcon(R.drawable.ic_close, "Close") { act.finish() }
            val dot by animateColorAsState(when (pill.tone) { StatusPill.Tone.GOOD -> Mint; StatusPill.Tone.WARN -> Amber; StatusPill.Tone.BAD -> Rec; StatusPill.Tone.NEUTRAL -> Soft }, label = "dot")
            Row(Modifier.clip(CircleShape).combinedClickable(onClick = {}, onLongClick = { debugOn = !debugOn }).background(Glass, CircleShape).border(1.dp, GlassLine, CircleShape)
                .padding(16.dp, 13.dp).semantics { contentDescription = "Status: ${pill.text}" }, verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(9.dp).background(dot, CircleShape))
                Spacer(Modifier.width(9.dp))
                T(pill.text, Type.smallStrong, Color.White, maxLines = 1)
            }
            Spacer(Modifier.weight(1f))
            trialS?.let { Box(Modifier.press(onTrialClick, CircleShape).background(Glass, CircleShape).padding(14.dp, 13.dp)) { T(it, Type.tiny, Color.White, maxLines = 1) } }
            if (recordingS) Row(Modifier.background(Glass, CircleShape).border(1.dp, GlassLine, CircleShape).padding(16.dp, 13.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(9.dp).background(if (pausedS) Soft else Rec, CircleShape))
                Spacer(Modifier.width(9.dp))
                T(if (pausedS) "Paused" else "REC  $clock", Type.num, Color.White)
            }
            micS?.let { m ->
                GlassIcon(R.drawable.ic_mic, when (m) { MicState.IDLE -> "Voice commands"; MicState.LISTENING -> "Listening, tap to cancel"; MicState.THINKING -> "Understanding"; MicState.NEEDS_PERMISSION -> "Microphone permission needed" },
                    if (m == MicState.LISTENING) Rec else if (m == MicState.IDLE) Color.White else Soft, onMicClick)
            }
        }
    }

    @Composable
    private fun GlassIcon(icon: Int, desc: String, tint: Color = Color.White, onClick: () -> Unit) =
        Box(Modifier.size(48.dp).press(onClick, CircleShape).background(Glass, CircleShape).border(1.dp, GlassLine, CircleShape).semantics { contentDescription = desc }, Alignment.Center) { Ic(icon, tint) }

    @Composable
    private fun BannerCard(b: Banner) {
        Row(Modifier.fillMaxWidth().padding(top = 10.dp).background(Glass, RoundedCornerShape(20.dp)).border(1.dp, GlassLine, RoundedCornerShape(20.dp)).padding(16.dp, 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Ic(R.drawable.ic_warning, if (b.error) Rec else Amber)
            T(b.text, Type.small, Color.White, Modifier.weight(1f).padding(horizontal = 12.dp))
            if (b.action != null) Box(Modifier.press({ b.run?.invoke() }, CircleShape).background(Color.White, CircleShape).padding(14.dp, 9.dp)) { T(b.action, Type.smallStrong, Color.Black, maxLines = 1) }
        }
    }

    @Composable
    private fun Coaching() {
        Column(Modifier.fillMaxWidth().padding(bottom = 18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            AnimatedContent(coachingS, transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(120)) }, label = "coach") { t ->
                T(t, Type.head, Color.White, Modifier.widthIn(max = 340.dp), align = TextAlign.Center)
            }
            if (recordingS) {
                val enough = ScanReadiness.enough(photosS, elapsedS / 1000.0)
                val line = buildString {
                    append(if (enough) "Enough for a 3D model" else "Keep recording, at least 0:${ScanReadiness.MIN_VIDEO_S}")
                    if (objectsS > 0) append(if (objectsS == 1) "  ·  1 object in view" else "  ·  $objectsS objects in view")
                }
                T(line, Type.small, if (enough) Mint else Soft, Modifier.padding(top = 6.dp))
            } else if (masksOn == true && !masksReady) T("Preparing object recognition", Type.small, Soft, Modifier.padding(top = 6.dp))
            else if (objectsS > 0) T(if (objectsS == 1) "1 object in view" else "$objectsS objects in view", Type.small, Soft, Modifier.padding(top = 6.dp))
        }
    }

    @Composable
    private fun Deck() {
        Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), Arrangement.SpaceEvenly, Alignment.CenterVertically) {
            Box(Modifier.size(64.dp), Alignment.Center) {
                if (recordingS) Side(if (pausedS) R.drawable.ic_play else R.drawable.ic_pause, if (pausedS) "Resume" else "Pause", true, onPause)
                else voiceOn?.let { Side(R.drawable.ic_speaker, if (it) "Spoken hints on" else "Spoken hints off", it, onVoiceToggle) }
            }
            Shutter()
            Box(Modifier.size(64.dp), Alignment.Center) { masksOn?.let { Side(R.drawable.ic_layers, if (it) "Object masks on" else "Object masks off", it, onMasksToggle) } }
        }
    }

    @Composable
    private fun Side(icon: Int, desc: String, on: Boolean, onClick: () -> Unit) {
        val bg by animateColorAsState(if (on) Color(0x33FFFFFF) else Color(0x14FFFFFF), label = "side")
        Box(Modifier.size(58.dp).press(onClick, CircleShape).background(bg, CircleShape).border(1.dp, GlassLine, CircleShape).semantics { contentDescription = desc }, Alignment.Center) {
            Ic(icon, if (on) Color.White else Color(0x80FFFFFF), 24.dp)
        }
    }

    /** Shutter with a ring of 12 sectors: the directions already photographed. */
    @Composable
    private fun Shutter() {
        val corner by animateDpAsState(if (recordingS) 10.dp else 34.dp, label = "corner")
        val inner by animateDpAsState(if (recordingS) 34.dp else 66.dp, label = "inner")
        val a by animateFloatAsState(if (shutterEnabled) 1f else 0.4f, label = "alpha")
        Box(Modifier.size(108.dp).press({ if (shutterEnabled) onShutter() }, CircleShape).semantics { contentDescription = if (recordingS) "Stop recording" else "Start recording" }, Alignment.Center) {
            Canvas(Modifier.fillMaxSize().padding(5.dp)) {
                val w = 5.dp.toPx()
                if (!recordingS) drawCircle(Color.White.copy(alpha = 0.9f * a), size.minDimension / 2 - w, style = Stroke(w * 0.8f))
                else for (i in 0 until 12) {
                    val seen = yawMask shr i and 1 == 1
                    drawArc(if (seen) Mint else Color(0x40FFFFFF), -90f + i * 30f + 3f, 24f, false, Offset(w, w), Size(size.width - 2 * w, size.height - 2 * w), style = Stroke(w, cap = StrokeCap.Round))
                }
            }
            Box(Modifier.size(inner).background(Rec.copy(alpha = a), RoundedCornerShape(corner)))
        }
    }

    @Composable
    private fun Recalibrate(text: String) = Column(Modifier.padding(32.dp).background(Glass, RoundedCornerShape(26.dp)).border(1.dp, GlassLine, RoundedCornerShape(26.dp)).padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Ic(R.drawable.ic_warning, Amber, 34.dp)
        T("Finding the position again", Type.head, Color.White, Modifier.padding(top = 14.dp), align = TextAlign.Center)
        T(text, Type.body, Soft, Modifier.padding(top = 6.dp), align = TextAlign.Center)
    }

    @Composable
    private fun Saving(text: String) = Row(Modifier.background(Glass, CircleShape).border(1.dp, GlassLine, CircleShape).padding(24.dp, 18.dp), verticalAlignment = Alignment.CenterVertically) {
        androidx.compose.material3.CircularProgressIndicator(Modifier.size(22.dp), Mint, 2.5.dp)
        Spacer(Modifier.width(14.dp))
        T(text, Type.bodyStrong, Color.White)
    }
}
