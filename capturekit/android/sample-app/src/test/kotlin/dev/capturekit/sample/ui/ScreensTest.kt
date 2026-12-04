package dev.capturekit.sample.ui

import android.content.Context
import android.graphics.Bitmap
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.viewinterop.AndroidView
import dev.capturekit.backend.BackendJson
import dev.capturekit.backend.RemoteScan
import dev.capturekit.backend.RemoteState
import dev.capturekit.capture.CoreEvent
import dev.capturekit.sample.R
import dev.capturekit.upload.UploadState
import dev.capturekit.upload.UploadStatus
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Renders the real screens at the size of the test phone and checks what they say and do. Graphics mode comes from the
 * build (native with screenshots locally, legacy on CI).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xxhdpi", application = android.app.Application::class)
class ScreensTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private lateinit var model: AppModel

    @Before fun setUp() { model = AppModel(ctx) }

    private fun shot(name: String) {
        rule.waitForIdle()
        shadowOf(Looper.getMainLooper()).idle()
        val out = File(System.getProperty("ck.shots") ?: return, "$name.png").apply { parentFile?.mkdirs() }
        out.outputStream().use { rule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue(out.length() > 5_000)   // not a blank picture
    }

    private val summaryJson = """{"floor_area_m2":24.94,"ceiling_height_m":2.55,"wall_count":4,"perimeter_m":19.99,"volume_m3":63.6,"photos_used":120,"photos_total":120,
        "points":220000,"triangles":160000,"scale_confidence":0.7,"warnings":["a wall deviates 4.5 deg from perpendicular to the floor"],
        "plan":{"outline":[[0.16,0.0],[4.922,0.205],[4.964,5.197],[0.0,5.261]],"edges_m":[4.766,4.993,4.964,5.264],"source":"wall_intersections"}}"""

    private fun scan(name: String, stage: Stage, remote: RemoteScan? = null, upload: UploadStatus = UploadStatus(UploadState.NONE), photos: Int = 84, date: String = "Today, 18:24"): ScanItem {
        val dir = File(ctx.filesDir, "bundles/$name-${stage.name}").apply { File(this, "keyframes").mkdirs() }
        File(dir, "manifest.json").writeText("""{"validation":{"verdict":"PASS","issues":[]}}""")
        val keyframes = File(System.getProperty("user.dir")).resolve("../../spec/scanbundle/examples/frozen-1.0.0/keyframes")
        keyframes.listFiles().orEmpty().sorted().take(9).forEach { it.copyTo(File(dir, "keyframes/${it.name}"), true) }
        return ScanItem(dir, "id-$name", name, date, 1_700_000_000_000L, "PASS", photos, 96_000, 14_600_000, upload, remote, stage)
    }

    private fun remote(id: String, state: RemoteState, label: String = "", progress: Float = 0f, error: String? = null) =
        RemoteScan(id, state, label, progress, error, if (state == RemoteState.DONE) BackendJson.summary(summaryJson) else null, emptyMap())

    /** Uses real results when CK_RESULTS points at a server job's out folder, so the screenshots show a real room. */
    private fun withResults(id: String) {
        val src = File(System.getProperty("ck.results") ?: return)
        for (n in listOf("topdown.png", "summary.json")) if (File(src, n).exists()) File(src, n).copyTo(model.resultFile(id, n), true)
    }

    private fun setScans(list: List<ScanItem>, link: LinkState) {
        AppModel::class.java.getDeclaredMethod("setScans", List::class.java).apply { isAccessible = true }.invoke(model, list)
        AppModel::class.java.getDeclaredMethod("setLink", LinkState::class.java).apply { isAccessible = true }.invoke(model, link)
    }

    private fun show(night: Boolean = false, content: @Composable () -> Unit) = rule.setContent { AppTheme(night) { Box(Modifier.fillMaxSize().background(Ck.c.bg)) { content() } } }

    private fun home(night: Boolean) {
        withResults("id-Living room")
        setScans(listOf(
            scan("Living room", Stage.READY, remote("id-Living room", RemoteState.DONE)),
            scan("Kitchen", Stage.PROCESSING, remote("id-Kitchen", RemoteState.PROCESSING, "Building 3D geometry", 0.56f), date = "Today, 17:02"),
            scan("Hallway", Stage.TOO_FEW_PHOTOS, photos = 7, date = "Yesterday, 21:58"),
        ), LinkState("STUDIO-PC", true, false))
        var scanned = 0; var videos = 0; var opened: ScanItem? = null
        show(night) { HomeScreen(model, {}, { scanned++ }, { videos++ }, { opened = it }, {}, {}) }
        rule.onNodeWithText("Your models").assertIsDisplayed()
        rule.onNodeWithText("STUDIO-PC").assertIsDisplayed()
        rule.onNodeWithText("24.9 m²").assertIsDisplayed()
        Thread.sleep(300); rule.waitForIdle()
        shot(if (night) "home_night" else "home")
        rule.onNodeWithText("Scan a room").performClick()
        rule.onNodeWithText("Video to 3D").performClick()
        rule.onNodeWithText("Living room").performClick()
        rule.waitForIdle()
        assertEquals(1, scanned)
        assertEquals(1, videos)
        assertEquals("Living room", opened?.name)
    }

    @Test fun homeLight() = home(false)
    @Test fun homeNight() = home(true)

    @Test fun homeEmpty() {
        setScans(emptyList(), LinkState())
        var connect = 0
        show { HomeScreen(model, {}, {}, {}, {}, {}, { connect++ }) }
        rule.onNodeWithText("Nothing here yet").assertIsDisplayed()
        shot("home_empty")
        rule.onNodeWithText("Connect a computer").performClick()
        assertEquals(1, connect)
    }

    private fun scanScreen(s: ScanItem, name: String, night: Boolean = false, allowed: Boolean = true, link: LinkState = LinkState("STUDIO-PC", true)) {
        setScans(listOf(s), link)
        show(night) { ScanScreen(model, s, {}, {}, {}, {}, allowed, {}) }
        Thread.sleep(400); rule.waitForIdle()
        shot(name)
    }

    @Test fun scanPlanAndMeasurements() {
        val s = scan("Living room", Stage.READY, remote("id-Living room", RemoteState.DONE))
        scanScreen(s, "scan_model_loading")
        rule.onNodeWithText("Floor plan").performClick()
        shot("scan_plan")
        rule.onNodeWithText("24.9 m²").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("2.55 m").assertIsDisplayed()
        shot("scan_measurements")
    }

    @Test fun scanProcessing() {
        scanScreen(scan("Kitchen", Stage.PROCESSING, remote("id-Kitchen", RemoteState.PROCESSING, "Building 3D geometry", 0.56f)), "scan_processing", night = true)
        rule.onNodeWithText("56 %").performScrollTo().assertIsDisplayed()
    }

    @Test fun scanWithoutComputerOffersToConnect() {
        scanScreen(scan("Bedroom", Stage.ON_PHONE), "scan_connect", link = LinkState())
        rule.onNodeWithText("Connect a computer").performScrollTo().assertIsDisplayed()
    }

    @Test fun scanFailureShowsTheReason() {
        scanScreen(scan("Attic", Stage.FAILED, remote("id-Attic", RemoteState.FAILED, error = "Not enough 3D detail could be recovered.")), "scan_failed")
        rule.onNodeWithText("Not enough 3D detail could be recovered.").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Try again").assertIsDisplayed()
    }

    @Test fun scanTooShortExplainsWhatToDo() {
        scanScreen(scan("Hallway", Stage.TOO_FEW_PHOTOS, photos = 7), "scan_short")
        rule.onNode(hasText("too short for a 3D model", substring = true)).performScrollTo().assertIsDisplayed()
    }

    @Test fun settings() {
        setScans(emptyList(), LinkState("STUDIO-PC", true, true))
        var upload: Boolean? = null
        show { SettingsScreen(model, "1.0.0", true, false, { upload = it }, {}, {}, {}, {}, emptyList()) }
        rule.onNodeWithText("Connected over USB").assertIsDisplayed()
        shot("settings")
        rule.onNodeWithText("Auto-send scans").performClick()
        assertEquals(true, upload)
    }

    @Test fun connectFindsNothingAndChecksTheAddress() {
        setScans(emptyList(), LinkState())
        show { ConnectScreen(model, {}, {}, true, {}) }
        rule.onNodeWithText("Or type its address").performScrollTo()
        shot("connect")
    }

    @Test fun welcome() {
        var next = 0
        show { WelcomeScreen(false) { next++ } }
        rule.onNodeWithText("Allow the camera").assertIsDisplayed()
        shot("welcome")
        rule.onNodeWithText("Allow the camera").performClick()
        assertEquals(1, next)
    }

    @Test fun consentNeedsTheWholeTextFirst() {
        val text = ctx.resources.openRawResource(R.raw.consent_v1).bufferedReader().use { it.readText() }
        var accepted: Boolean? = null
        show { ConsentScreen(text, false, { up, _ -> accepted = up }, {}) }
        val accept = rule.onNode(hasText("Accept and continue") and hasClickAction())
        rule.waitForIdle()
        // Text measuring differs between machines: when it all fits, there is nothing left to read and Accept is on.
        val range = rule.onAllNodes(hasScrollAction()).fetchSemanticsNodes()
            .firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) }
        if (range != null && range.maxValue() > 0f) accept.assertIsNotEnabled() else accept.assertIsEnabled()
        shot("consent")
        rule.onNodeWithText("Allow anonymous reports").performScrollTo()
        rule.onNode(hasText("Allow sending finished scans")).performClick()
        rule.waitForIdle()
        accept.assertIsEnabled().performClick()
        assertEquals(true, accepted)
    }

    private fun overlay(mask: Int) = CoreEvent.Overlay(0.4, 0.4, 1, "", true, true, false, 2, 0.0, 0.0, 0.0, false, 0.0, 0.0, "", "", emptyList(), yawMask = mask)

    @Test fun captureHud() {
        val hud = CaptureHud(rule.activity)
        var shutter = 0; var masks = 0
        hud.onShutter = { shutter++ }; hud.onMasksToggle = { masks++ }
        hud.setVoice(true); hud.setMasks(true); hud.setCoaching("Tap record, then walk slowly around the room")
        hud.setStatus("TRACKING", "NONE", emptyList(), 0, true)
        rule.setContent { Box(Modifier.fillMaxSize().background(Color(0xFF6E7F80))) { AndroidView({ hud.root }, Modifier.fillMaxSize()) } }
        rule.onNodeWithContentDescription("Start recording").performClick()
        assertEquals(0, shutter)                 // disabled while an interrupted scan is being recovered
        hud.shutterEnabled = true
        shot("capture_idle")
        rule.onNodeWithContentDescription("Start recording").performClick()
        rule.onNodeWithContentDescription("Object masks on").performClick()
        assertEquals(1, shutter); assertEquals(1, masks)
        hud.setRecording(true); hud.setRecInfo(83_000); hud.setPhotos(14); hud.setObjects(3); hud.setUnderstanding(overlay(0b000111100110))
        hud.setCoaching("Walk slowly along the walls")
        rule.onNodeWithContentDescription("Stop recording").assertIsDisplayed()
        shot("capture_recording")
        rule.onNode(hasText("Enough for a 3D model", substring = true)).assertExists()   // 1:23 of video
        rule.onNode(hasText("REC  1:23")).assertExists()
        hud.setRecInfo(9_000)
        rule.onNode(hasText("Keep recording, at least 0:20", substring = true)).assertExists()
        hud.setRecInfo(83_000)
        hud.setBanner("Capture paused: the phone is too hot or the battery is low. Let it rest.")
        hud.setPaused(true)
        rule.onNodeWithContentDescription("Resume").assertIsDisplayed()
        shot("capture_banner")
    }
}
