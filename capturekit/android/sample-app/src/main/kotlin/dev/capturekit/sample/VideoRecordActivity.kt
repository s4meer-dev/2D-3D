package dev.capturekit.sample

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.capturekit.sample.ui.AppModel
import dev.capturekit.sample.ui.AppTheme
import dev.capturekit.sample.ui.Ck
import dev.capturekit.sample.ui.Ic
import dev.capturekit.sample.ui.RoundIcon
import dev.capturekit.sample.ui.T
import dev.capturekit.sample.ui.Type
import dev.capturekit.sample.ui.mmss
import dev.capturekit.sample.ui.press
import dev.capturekit.segment.CameraSnapshot
import dev.capturekit.segment.SegImage
import dev.capturekit.segment.SegJob
import dev.capturekit.segment.SegmentationScheduler
import dev.capturekit.upload.UploadWorker
import dev.capturekit.video.FrameSelector
import dev.capturekit.video.Gray
import dev.capturekit.video.VideoFrameExtractor
import dev.capturekit.video.Yuv
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.hypot

/**
 * "Video to 3D" recording in the app (ADR 0042): CameraX records the video (no sound) while the object model runs on a
 * small copy of the same picture and [LiveMaskView] highlights every object it knows, with its name, moving smoothly
 * with the camera. Live hints keep the video good for a model (pace, light, length). On stop the project's frames are
 * picked on the phone ([AppModel.extract]) and the project screen opens.
 */
class VideoRecordActivity : ComponentActivity() {
    private enum class Rec { STARTING, READY, RECORDING, SAVING }

    private lateinit var dir: File
    private lateinit var preview: PreviewView
    private lateinit var masks: LiveMaskView
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var discard = false
    private val analysis: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "ck-rec-analysis") }
    private var seg: SegmentationScheduler? = null
    private val runShift = ConcurrentHashMap<Long, FloatArray>()

    // analysis thread only
    private var prevThumb: Gray? = null
    private var shiftX = 0f
    private var shiftY = 0f
    private var speed = 0f          // picture widths per second, smoothed
    private var light = 128f        // mean luma, smoothed
    private var lastTNs = 0L
    private var lastHintMs = 0L

    // UI state
    private var state by mutableStateOf(Rec.STARTING)
    private var elapsedMs by mutableLongStateOf(0L)
    private var hint by mutableStateOf<String?>(null)
    private var highlights by mutableStateOf(true)
    private var segStatus by mutableStateOf<String?>("Getting object highlights ready…")
    private var objects by mutableStateOf(emptyList<String>())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dir = File(intent.getStringExtra(EXTRA_DIR) ?: run { finish(); return })
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) { say("Camera access is needed."); finish(); return }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge()
        preview = PreviewView(this).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        masks = LiveMaskView(this).apply { onLabels = { objects = it } }
        seg = SegmentationScheduler.create(this, true, { r ->
            val s = runShift.remove(r.tNs) ?: floatArrayOf(0f, 0f)
            masks.onResult(r, s[0], s[1])
        }, onReady = { runOnUiThread { segStatus = null } }, onDisabled = { runOnUiThread { segStatus = "Highlights are not available on this phone" } })
        if (seg == null) segStatus = "Highlights are not available in this build"
        seg?.warmUp()
        setContent { AppTheme(night = true) { Screen() } }
        startCamera()
    }

    override fun onDestroy() {
        super.onDestroy()
        recording?.stop()
        seg?.close()
        analysis.shutdown()
    }

    private fun say(t: String) = Toast.makeText(this, t, Toast.LENGTH_LONG).show()

    // ---- camera -----------------------------------------------------------------------------------------------------
    private fun startCamera() {
        val f = ProcessCameraProvider.getInstance(this)
        f.addListener({
            try { bind(f.get()) } catch (e: Exception) { Log.e(TAG, "camera", e); say("The camera could not start."); finish() }
        }, mainExecutor)
    }

    private fun bind(provider: ProcessCameraProvider) {
        val ratio = AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY
        val pv = Preview.Builder().setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(ratio).build()).build()
        pv.setSurfaceProvider(preview.surfaceProvider)
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(Quality.FHD, FallbackStrategy.lowerQualityOrHigherThan(Quality.HD)))
            .setAspectRatio(AspectRatio.RATIO_16_9)
            .build()
        val vc = VideoCapture.withOutput(recorder)
        val an = ImageAnalysis.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(ratio)
                .setResolutionStrategy(ResolutionStrategy(Size(640, 360), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)).build())
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .build()
        an.setAnalyzer(analysis, ::analyze)
        provider.unbindAll()
        try {
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, vc, an)
        } catch (e: Exception) {   // some phones cannot stream three outputs at once: record without highlights
            Log.w(TAG, "preview + video + analysis not supported", e)
            provider.unbindAll()
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, vc)
            segStatus = "This phone cannot highlight while recording"
        }
        videoCapture = vc
        state = Rec.READY
    }

    /** Analysis thread: camera motion (for smooth masks and the pace hint), light, and model input now and then. */
    private fun analyze(img: ImageProxy) {
        try {
            val rot = img.imageInfo.rotationDegrees
            val tNs = img.imageInfo.timestamp
            val crop = img.cropRect
            val (uw, uh) = if (rot % 180 != 0) crop.height() to crop.width() else crop.width() to crop.height()
            masks.setFrameSize(uw, uh)
            val yp = img.planes[0]
            val y = bytes(yp.buffer)
            val (tw, th) = VideoFrameExtractor.fit(uw, uh, THUMB)
            val (pw, ph) = if (rot % 180 != 0) th to tw else tw to th
            val g = Yuv.rotate(Yuv.lumaArea(y, yp.rowStride, yp.pixelStride, crop.left, crop.top, crop.width(), crop.height(), pw, ph), rot)
            val thumb = Gray(g.w, g.h, FloatArray(g.px.size) { g.px[it] / 255f })
            light = 0.9f * light + 0.1f * g.px.average().toFloat()
            prevThumb?.let { prev ->
                val (dx, dy, res) = FrameSelector.shift(prev, thumb, 0.2)
                if (res.isFinite()) {
                    val mx = -dx.toFloat() / thumb.w; val my = -dy.toFloat() / thumb.h
                    shiftX += mx; shiftY += my
                    val dt = ((tNs - lastTNs) / 1e9f).coerceIn(0.005f, 0.5f)
                    speed = 0.85f * speed + 0.15f * (hypot(mx, my) / dt)
                }
            }
            prevThumb = thumb
            lastTNs = tNs
            masks.setShift(shiftX, shiftY)
            val s = seg
            if (s != null && highlights && s.shouldCapture(tNs)) {
                val up = img.planes[1]; val vp = img.planes[2]
                val image = SegImage(img.width, img.height, rot, y, yp.rowStride, bytes(up.buffer), bytes(vp.buffer), up.rowStride, up.pixelStride)
                val f = 0.8 * maxOf(img.width, img.height)
                val cam = CameraSnapshot(1.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, f, f, img.width / 2.0, img.height / 2.0, img.width, img.height)
                runShift[tNs] = floatArrayOf(shiftX, shiftY)
                if (runShift.size > 8) runShift.keys.sorted().dropLast(4).forEach { runShift.remove(it) }
                s.submit(SegJob(tNs, image, cam))
            }
            val now = SystemClock.uptimeMillis()
            if (now - lastHintMs > HINT_EVERY_MS) { lastHintMs = now; val sp = speed; val li = light; runOnUiThread { updateHint(sp, li) } }
        } catch (t: Throwable) {
            Log.w(TAG, "analysis frame skipped", t)
        } finally {
            img.close()
        }
    }

    private fun bytes(b: java.nio.ByteBuffer): ByteArray = ByteArray(b.remaining()).also { b.duplicate().get(it) }

    private fun updateHint(speed: Float, light: Float) {
        hint = when {
            state == Rec.SAVING -> null
            light < DARK -> "Too dark — add more light"
            state == Rec.RECORDING && speed > FAST -> "Slow down a little"
            state != Rec.RECORDING -> "Point at what you want in 3D, then tap record"
            elapsedMs < MIN_MS -> "Walk slowly around it"
            elapsedMs < GOOD_MS -> "Keep going — see it from every side"
            elapsedMs < LONG_MS -> "Good length — stop when you have gone around"
            else -> "That is plenty — you can stop"
        }
    }

    // ---- recording --------------------------------------------------------------------------------------------------
    private fun toggle() {
        when (state) {
            Rec.READY -> start()
            Rec.RECORDING -> recording?.stop()
            else -> {}
        }
    }

    private fun start() {
        val vc = videoCapture ?: return
        val file = File(dir, UploadWorker.SOURCE_VIDEO)
        file.delete()
        discard = false
        elapsedMs = 0
        masks.clear()
        recording = vc.output.prepareRecording(this, FileOutputOptions.Builder(file).build()).start(mainExecutor) { e ->
            when (e) {
                is VideoRecordEvent.Start -> state = Rec.RECORDING
                is VideoRecordEvent.Status -> {
                    elapsedMs = e.recordingStats.recordedDurationNanos / 1_000_000
                    if (elapsedMs >= MAX_MS) recording?.stop()
                }
                is VideoRecordEvent.Finalize -> finished(e, file)
                else -> {}
            }
        }
    }

    private fun finished(e: VideoRecordEvent.Finalize, file: File) {
        recording = null
        val ms = e.recordingStats.recordedDurationNanos / 1_000_000
        val broken = e.hasError() && e.error != VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE && e.error != VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED
        when {
            discard -> { dir.deleteRecursively(); finish() }
            broken || !file.isFile || file.length() == 0L -> { Log.w(TAG, "recording failed: ${e.error}", e.cause); file.delete(); state = Rec.READY; say("The video could not be saved. Try again.") }
            ms < MIN_MS -> { file.delete(); state = Rec.READY; elapsedMs = 0; say("Too short for a 3D model: record at least ${MIN_MS / 1000} seconds.") }
            else -> {
                state = Rec.SAVING
                AppModel.get(this).extract(dir, Uri.fromFile(file))
                startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_OPEN_SCAN, dir.path).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                finish()
            }
        }
    }

    private fun leave() {
        if (state == Rec.RECORDING) { discard = true; recording?.stop(); say("Recording discarded.") }
        else { if (!File(dir, UploadWorker.SOURCE_VIDEO).isFile) dir.deleteRecursively(); finish() }
    }

    // ---- screen -----------------------------------------------------------------------------------------------------
    @Composable
    private fun Screen() {
        BackHandler { leave() }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView({ preview }, Modifier.fillMaxSize())
            AndroidView({ masks }, Modifier.fillMaxSize())
            TopBar()
            Bottom(Modifier.align(Alignment.BottomCenter))
        }
    }

    @Composable
    private fun TopBar() {
        Column(Modifier.fillMaxWidth().background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color(0x99000000), Color.Transparent)))
            .padding(16.dp, 44.dp, 16.dp, 24.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                RoundIcon(R.drawable.ic_close, "Close", ::leave, bg = Color(0x66000000), tint = Color.White, size = 44.dp)
                Spacer(Modifier.weight(1f))
                if (state == Rec.RECORDING || state == Rec.SAVING) Timer()
                Spacer(Modifier.weight(1f))
                HighlightsChip()
            }
            AnimatedVisibility(segStatus != null, enter = fadeIn(), exit = fadeOut()) {
                T(segStatus ?: "", Type.tiny, Color(0xCCFFFFFF), Modifier.padding(top = 10.dp).fillMaxWidth(), align = androidx.compose.ui.text.style.TextAlign.Center)
            }
        }
    }

    @Composable
    private fun Timer() {
        Row(Modifier.background(Color(0x99000000), CircleShape).padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(9.dp).background(Color(0xFFFF453A), CircleShape))
            Spacer(Modifier.width(8.dp))
            T(mmss(elapsedMs), Type.num, Color.White)
        }
    }

    @Composable
    private fun HighlightsChip() {
        val on = highlights && segStatus == null
        Row(Modifier.press({ highlights = !highlights; masks.showMasks = highlights }, CircleShape).background(if (on) Ck.c.accent else Color(0x66000000), CircleShape)
            .padding(horizontal = 14.dp, vertical = 10.dp).semantics { contentDescription = if (highlights) "Highlights on" else "Highlights off" },
            verticalAlignment = Alignment.CenterVertically) {
            Ic(R.drawable.ic_layers, if (on) Ck.c.onAccent else Color.White, 18.dp)
            Spacer(Modifier.width(6.dp))
            T(if (highlights) "Highlights" else "Off", Type.smallStrong, if (on) Ck.c.onAccent else Color.White)
        }
    }

    @Composable
    private fun Bottom(modifier: Modifier) {
        Column(modifier.fillMaxWidth().background(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(Color.Transparent, Color(0xB3000000))))
            .padding(20.dp, 32.dp, 20.dp, 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (objects.isNotEmpty() && highlights) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 12.dp)) {
                    T("Seeing", Type.tiny, Color(0xB3FFFFFF), Modifier.align(Alignment.CenterVertically))
                    for (o in objects.take(4)) T(o.replaceFirstChar { it.uppercase() }, Type.tiny, Color.White,
                        Modifier.background(Color(0x66000000), CircleShape).padding(horizontal = 10.dp, vertical = 5.dp))
                }
            }
            hint?.let { T(it, Type.smallStrong, Color.White, Modifier.background(Color(0x80000000), RoundedCornerShape(14.dp)).padding(horizontal = 14.dp, vertical = 9.dp)) }
            if (state == Rec.RECORDING) LengthBar(Modifier.padding(top = 14.dp))
            Spacer(Modifier.height(18.dp))
            RecordButton()
            T(when (state) { Rec.STARTING -> "Starting the camera…"; Rec.READY -> "Tap to record"; Rec.RECORDING -> "Tap to finish"; Rec.SAVING -> "Saving…" },
                Type.tiny, Color(0xCCFFFFFF), Modifier.padding(top = 10.dp))
        }
    }

    /** How far along the ideal 30-90 s the recording is. */
    @Composable
    private fun LengthBar(modifier: Modifier) {
        val f = (elapsedMs.toFloat() / LONG_MS).coerceIn(0f, 1f)
        val good = elapsedMs >= GOOD_MS
        val color by animateColorAsState(if (good) Color(0xFF34D399) else Color.White, label = "bar")
        Box(modifier.width(200.dp).height(4.dp).background(Color(0x40FFFFFF), CircleShape)) {
            Box(Modifier.fillMaxWidth(f).height(4.dp).background(color, CircleShape))
        }
    }

    @Composable
    private fun RecordButton() {
        val rec = state == Rec.RECORDING
        val inner by animateDpAsState(if (rec) 30.dp else 62.dp, label = "inner")
        val corner by animateDpAsState(if (rec) 8.dp else 31.dp, label = "corner")
        Box(Modifier.size(80.dp).border(4.dp, Color.White, CircleShape).press(::toggle, CircleShape, enabled = state == Rec.READY || rec)
            .semantics { contentDescription = if (rec) "Stop recording" else "Start recording" }, Alignment.Center) {
            Box(Modifier.size(inner).background(if (state == Rec.STARTING) Color(0x66FF453A) else Color(0xFFFF453A), RoundedCornerShape(corner)))
        }
    }

    companion object {
        const val EXTRA_DIR = "dir"
        private const val TAG = "CKRecord"
        private const val THUMB = 96
        private const val HINT_EVERY_MS = 400L
        const val MIN_MS = 10_000L
        private const val GOOD_MS = 30_000L
        private const val LONG_MS = 90_000L
        const val MAX_MS = 180_000L
        private const val FAST = 0.45f   // picture widths per second
        private const val DARK = 45f     // mean luma
    }
}
