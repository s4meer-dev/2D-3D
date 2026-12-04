package dev.capturekit.sample

import android.Manifest
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.ar.core.ArCoreApk
import dev.capturekit.backend.ServerLink
import dev.capturekit.capture.SessionManager
import dev.capturekit.consent.ConsentStore
import dev.capturekit.sample.ui.AppModel
import dev.capturekit.sample.ui.AppTheme
import dev.capturekit.sample.ui.Ck
import dev.capturekit.sample.ui.ConnectScreen
import dev.capturekit.sample.ui.ConsentScreen
import dev.capturekit.sample.ui.HomeScreen
import dev.capturekit.sample.ui.Notice
import dev.capturekit.sample.ui.ScanScreen
import dev.capturekit.sample.ui.SettingsScreen
import dev.capturekit.sample.ui.VideoSheet
import dev.capturekit.sample.ui.WelcomeScreen
import dev.capturekit.upload.UploadWorker
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The app outside the camera: welcome, consent, the library, one scan, settings and the computer link. One activity with a
 * small back stack of screens; [CaptureActivity] opens the finished scan through [EXTRA_OPEN_SCAN].
 */
class MainActivity : ComponentActivity() {
    private sealed interface Screen {
        data object Welcome : Screen
        data object Home : Screen
        data object Settings : Screen
        data object Connect : Screen
        data class Consent(val thenScan: Boolean) : Screen
        data class Scan(val dir: String) : Screen
    }

    private val stack = mutableStateListOf<Screen>()
    private val prefs by lazy { getSharedPreferences("ck_prefs", MODE_PRIVATE) }
    private val consent by lazy { ConsentStore.get(this) }
    private val model by lazy { AppModel.get(this) }
    private var recovered by mutableStateOf(false)
    private var cameraOk by mutableStateOf(false)
    private var cameraBlocked by mutableStateOf(false)
    private var arProblem by mutableStateOf<String?>(null)
    private var consentGiven by mutableStateOf(false)
    private var uploadAllowed by mutableStateOf(false)
    private var lanOk by mutableStateOf(true)

    private val askCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        cameraOk = ok
        cameraBlocked = !ok && !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        if (stack.lastOrNull() == Screen.Welcome) leaveWelcome()
    }
    private val askLan = registerForActivityResult(ActivityResultContracts.RequestPermission()) { lanOk = it }
    private var videoSheet by mutableStateOf(false)
    private val pickVideo = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) startVideoProject("gallery", send = true) { uri }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Features.prefetch(this)
        stack.add(if (prefs.getBoolean(KEY_ONBOARDED, false)) Screen.Home else Screen.Welcome)
        openScanFrom(intent)
        if (savedInstanceState == null) openSharedVideo(intent)
        refreshState()
        setContent { AppTheme { Root() } }
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { model.run() } }
        if (savedInstanceState == null) lifecycleScope.launch(Dispatchers.IO) {
            val n = try { SessionManager.recoverInterrupted(this@MainActivity).size } catch (t: Throwable) { Log.w(TAG, "recovery failed", t); 0 }
            if (n > 0) withContext(Dispatchers.Main) { recovered = true; model.refreshSoon() }
        }
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); openScanFrom(intent); openSharedVideo(intent) }

    /** A video shared to the app. Only content:// links: a file:// path could point into this app's own private files. */
    private fun openSharedVideo(i: Intent) {
        if (i.action != Intent.ACTION_SEND || i.type?.startsWith("video/") != true) return
        @Suppress("DEPRECATION")
        val uri = (if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java) else i.getParcelableExtra(Intent.EXTRA_STREAM)) ?: return
        i.action = Intent.ACTION_MAIN   // handled once, also across recreation
        if (uri.scheme != android.content.ContentResolver.SCHEME_CONTENT) { say("This video cannot be opened."); return }
        if (!prefs.getBoolean(KEY_ONBOARDED, false)) leaveWelcome()
        if (!consent.hasConsent()) { push(Screen.Consent(false)); say("Accept the terms, then share the video again."); return }
        startVideoProject("gallery", send = false) { uri }   // another app asked: the user taps "Build 3D model"
    }

    override fun onResume() { super.onResume(); refreshState(); model.refreshSoon(); checkAr(6) }

    private fun openScanFrom(i: Intent) {
        val dir = i.getStringExtra(EXTRA_OPEN_SCAN) ?: return
        i.removeExtra(EXTRA_OPEN_SCAN)
        if (i.getBooleanExtra(EXTRA_JUST_SCANNED, false)) lifecycleScope.launch(Dispatchers.IO) { model.autoSend(File(dir)); model.refreshSoon() }
        stack.clear(); stack.add(Screen.Home); stack.add(Screen.Scan(dir))
    }

    private fun refreshState() {
        cameraOk = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        consentGiven = consent.hasConsent(); uploadAllowed = consent.uploadAllowed()
        lanOk = Build.VERSION.SDK_INT < 37 || checkSelfPermission(PERMISSION_LAN) == PackageManager.PERMISSION_GRANTED
        Telemetry.sync(this)
    }

    /** ARCore answers asynchronously the first time: ask again while it is still thinking. */
    private fun checkAr(tries: Int) {
        val av = try { ArCoreApk.getInstance().checkAvailability(this) } catch (t: Throwable) { Log.w(TAG, "AR check failed", t); return }
        if (av.isTransient) { if (tries > 0) window.decorView.postDelayed({ if (!isDestroyed) checkAr(tries - 1) }, 400); return }
        arProblem = when {
            av == ArCoreApk.Availability.SUPPORTED_NOT_INSTALLED -> "Install Google Play Services for AR to scan."
            av == ArCoreApk.Availability.SUPPORTED_APK_TOO_OLD -> "Update Google Play Services for AR to scan."
            av == ArCoreApk.Availability.UNSUPPORTED_DEVICE_NOT_CAPABLE -> "This phone does not support AR tracking."
            else -> null
        }
    }

    private fun push(s: Screen) { if (stack.lastOrNull() != s) stack.add(s) }
    private fun pop() { if (stack.size > 1) stack.removeAt(stack.lastIndex) else finish() }
    private fun say(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private fun leaveWelcome() {
        prefs.edit().putBoolean(KEY_ONBOARDED, true).apply()
        stack.clear(); stack.add(Screen.Home)
        if (!consent.hasConsent()) push(Screen.Consent(false))
    }

    private fun startScan() {
        when {
            !cameraOk && cameraBlocked -> CameraPermission.openSettings(this)
            !cameraOk -> askCamera.launch(Manifest.permission.CAMERA)
            !consent.hasConsent() -> push(Screen.Consent(true))
            else -> startActivity(Intent(this, CaptureActivity::class.java))
        }
    }

    /** Video to 3D: needs consent like a scan; then record (camera permission) or pick. */
    private fun openVideo() {
        if (!consent.hasConsent()) { push(Screen.Consent(false)); return }
        videoSheet = true
    }

    private fun recordVideoNow() {
        videoSheet = false
        if (model.busyPreparing) { say("Another video is still being prepared. Try again when it is done."); return }
        if (!cameraOk) { askCamera.launch(Manifest.permission.CAMERA); return }
        try {   // our own recorder: live object highlights while filming (ADR 0042)
            val dir = VideoLibrary.create(this, "camera", "Video")
            startActivity(Intent(this, VideoRecordActivity::class.java).putExtra(VideoRecordActivity.EXTRA_DIR, dir.path))
        } catch (e: Exception) { Log.w(TAG, "record", e); say("The camera could not be opened: ${e.message}") }
    }

    private fun pickVideoNow() {
        videoSheet = false
        pickVideo.launch(androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
    }

    private fun startVideoProject(kind: String, send: Boolean, source: () -> android.net.Uri) {
        if (model.busyPreparing) { say("Another video is still being prepared. Try again when it is done."); return }
        lifecycleScope.launch {
            try {
                val dir = withContext(Dispatchers.IO) { VideoLibrary.create(this@MainActivity, kind, "Video") }
                model.extract(dir, source(), send)
                stack.add(Screen.Scan(dir.path))
            } catch (e: java.io.IOException) { say(e.message ?: "The video could not be used.") }
        }
    }

    private fun setUpload(on: Boolean) { model.setUploadAllowed(on); uploadAllowed = consent.uploadAllowed() }

    @Composable
    private fun Root() {
        val top = stack.last()
        BackHandler(stack.size > 1) { pop() }
        Box(Modifier.fillMaxSize().background(Ck.c.bg)) {
            AnimatedContent(top, transitionSpec = { (fadeIn(tween(220)) + slideInHorizontally(tween(260)) { it / 14 }) togetherWith fadeOut(tween(120)) }, label = "screen") { s -> Content(s) }
        }
        if (videoSheet) VideoSheet({ videoSheet = false }, ::recordVideoNow, ::pickVideoNow)
    }

    @Composable
    private fun Content(s: Screen) {
        when (s) {
            Screen.Welcome -> WelcomeScreen(cameraOk) { if (cameraOk) leaveWelcome() else askCamera.launch(Manifest.permission.CAMERA) }
            Screen.Home -> HomeScreen(model, { Alerts() }, ::startScan, ::openVideo, { push(Screen.Scan(it.dir.path)) }, { push(Screen.Settings) }, { push(Screen.Connect) })
            Screen.Settings -> SettingsScreen(model, version(), consentGiven, uploadAllowed, ::setUpload, ::pop, { push(Screen.Connect) }, { push(Screen.Consent(false)) },
                { consent.revoke(); UploadWorker.cancelAll(this); refreshState() }, developerItems())
            Screen.Connect -> ConnectScreen(model, ::pop, { if (consentGiven && !uploadAllowed) setUpload(true); say("Connected. Finished scans are sent to this computer."); pop() }, lanOk) { askLan.launch(PERMISSION_LAN) }
            is Screen.Consent -> ConsentScreen(consentText(), uploadAllowed || ServerLink.paired(this) != null, { up, tel ->
                consent.accept(System.currentTimeMillis(), up, tel); refreshState(); pop(); if (s.thenScan) startScan()
            }, ::pop)
            is Screen.Scan -> {
                val scan = model.scans?.firstOrNull { it.dir.path == s.dir }
                if (scan != null) ScanScreen(model, scan, ::pop, { push(Screen.Connect) }, if (scan.video) ::openVideo else ::startScan, { setUpload(true); model.send(scan) }, uploadAllowed, ::say)
                else Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator(color = Ck.c.accent) }   // the library is still being read
            }
        }
    }

    @Composable
    private fun Alerts() {
        if (recovered) Notice("Scan recovered", "Your last scan ended unexpectedly. It was saved.", Ck.c.accent, "OK", { recovered = false })
        if (!cameraOk) Notice("Camera access needed", "The camera sees the room and tracks your movement.", Ck.c.bad, if (cameraBlocked) "Settings" else "Allow",
            { if (cameraBlocked) CameraPermission.openSettings(this) else askCamera.launch(Manifest.permission.CAMERA) })
        arProblem?.let { Notice("AR tracking", it, Ck.c.warn, "Check", { checkAr(6) }) }
    }

    private fun consentText(): String = resources.openRawResource(R.raw.consent_v1).bufferedReader().use { it.readText() }
    private fun version() = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "" } catch (_: PackageManager.NameNotFoundException) { "" }

    private fun developerItems(): List<Pair<String, () -> Unit>> = if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) emptyList() else listOf(
        "Sensor recorder" to { startActivity(Intent(this, RecorderActivity::class.java)) },
        "Clock check" to { startActivity(Intent(this, ClockCheckActivity::class.java)) },
    )

    companion object {
        const val EXTRA_OPEN_SCAN = "open_scan"
        const val EXTRA_JUST_SCANNED = "just_scanned"
        private const val KEY_ONBOARDED = "onboarded"
        private const val PERMISSION_LAN = "android.permission.ACCESS_LOCAL_NETWORK"
        private const val TAG = "CKMain"
    }
}

/** The scan bundles on this phone (blocking disk reads: worker thread). */
object ScanLibrary {
    fun bundleDirs(ctx: android.content.Context): List<File> = ctx.getExternalFilesDir("bundles")?.listFiles { f -> f.isDirectory }?.toList().orEmpty()
}

/** What the app shows from a bundle's manifest.json. */
object ReviewData {
    data class Parsed(val verdict: String?, val keyframes: Int?, val durationMs: Long?)

    fun parse(text: String): Parsed = try {
        val root = org.json.JSONObject(text)
        val verdict = root.optJSONObject("validation")?.optString("verdict", "")?.takeIf { it == "PASS" || it == "WARN" || it == "FAIL" }
        val kf = root.optJSONObject("counts")?.optInt("keyframes", -1)?.takeIf { it >= 0 }
        val clock = root.optJSONObject("clock")
        val dur = if (clock != null && clock.has("t_start_ns") && clock.has("t_end_ns")) ((clock.optLong("t_end_ns") - clock.optLong("t_start_ns")) / 1_000_000L).takeIf { it > 0 } else null
        Parsed(verdict, kf, dur)
    } catch (_: org.json.JSONException) { Parsed(null, null, null) }   // missing or damaged manifest
}

/** The user's own switches for the scan screen. */
class UserPrefs(ctx: android.content.Context) {
    private val p = ctx.applicationContext.getSharedPreferences("ck_prefs", android.content.Context.MODE_PRIVATE)
    var masks: Boolean get() = p.getBoolean("masks", true); set(v) = p.edit().putBoolean("masks", v).apply()
    var guidance: Boolean get() = p.getBoolean("guidance", false); set(v) = p.edit().putBoolean("guidance", v).apply()
    var voiceCommands: Boolean get() = p.getBoolean("voice_commands", false); set(v) = p.edit().putBoolean("voice_commands", v).apply()
}
