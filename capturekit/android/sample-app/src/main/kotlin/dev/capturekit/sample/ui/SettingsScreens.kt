package dev.capturekit.sample.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.capturekit.backend.BackendException
import dev.capturekit.backend.FoundServer
import dev.capturekit.backend.ServerLink
import dev.capturekit.sample.R
import dev.capturekit.sample.SpeechRenderer
import dev.capturekit.sample.UserPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreen(
    model: AppModel, version: String, consentGiven: Boolean, uploadAllowed: Boolean, onUpload: (Boolean) -> Unit,
    onBack: () -> Unit, onConnect: () -> Unit, onConsent: () -> Unit, onWithdraw: () -> Unit, developer: List<Pair<String, () -> Unit>>,
) {
    val ctx = LocalContext.current
    val prefs = remember { UserPrefs(ctx) }
    var masks by remember { mutableStateOf(prefs.masks) }
    var voice by remember { mutableStateOf(SpeechRenderer.savedEnabled(ctx)) }
    var guidance by remember { mutableStateOf(prefs.guidance) }
    var voiceCmd by remember { mutableStateOf(prefs.voiceCommands) }
    var confirm by remember { mutableStateOf(false) }
    val c = Ck.c
    Column(Modifier.fillMaxSize().background(c.bg).safeArea().verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
        ScreenHeader("Settings", onBack)
        Column(Modifier.padding(horizontal = 20.dp)) {
            Group {
                SettingRow(model.link.paired ?: "Connect a computer", when {
                    model.link.paired == null -> "Turns scans into 3D models"
                    model.link.online == true -> if (model.link.usb) "Connected over USB" else "Connected"
                    else -> "Not reachable right now"
                }, R.drawable.ic_computer, onClick = onConnect)
                Line()
                SwitchRow("Auto-send scans", "Only to the computer you paired", uploadAllowed, R.drawable.ic_send) { if (consentGiven) onUpload(it) else onConsent() }
            }
            SectionTitle("While scanning")
            Group {
                SwitchRow("Object masks", "Colours every recognised object live", masks, R.drawable.ic_layers) { masks = it; prefs.masks = it }
                Line()
                SwitchRow("Spoken hints", "Says when to slow down or add light", voice, R.drawable.ic_speaker) { voice = it; SpeechRenderer.saveEnabled(ctx, it) }
                Line()
                SwitchRow("Room guidance (beta)", "Suggests what to scan next. Can be wrong in cluttered rooms.", guidance, R.drawable.ic_compass) { guidance = it; prefs.guidance = it }
                Line()
                SwitchRow("Voice commands (beta)", "Tap the microphone and say pause, resume or finish", voiceCmd, R.drawable.ic_mic) { voiceCmd = it; prefs.voiceCommands = it }
            }
            SectionTitle("Privacy")
            Group {
                SettingRow("What the app records", if (consentGiven) "You accepted this" else "Not accepted yet", R.drawable.ic_lock, onClick = onConsent)
                if (consentGiven) { Line(); SettingRow("Withdraw consent", null, R.drawable.ic_close, c.bad, onClick = { confirm = !confirm }) }
                AnimatedVisibility(confirm && consentGiven) {
                    Column(Modifier.padding(18.dp, 0.dp, 18.dp, 18.dp)) {
                        T("Scanning and sending stop until you accept again. Scans already saved stay on the phone.", Type.small, c.soft)
                        Btn("Withdraw", { confirm = false; onWithdraw() }, Modifier.fillMaxWidth().padding(top = 10.dp), Kind.DANGER)
                    }
                }
            }
            if (developer.isNotEmpty()) {
                SectionTitle("Developer")
                Group { for ((i, d) in developer.withIndex()) { if (i > 0) Line(); SettingRow(d.first, onClick = d.second) } }
            }
            T("Version $version", Type.small, c.soft, Modifier.padding(4.dp, 26.dp))
        }
    }
}

/** Finds the computer (USB first, then Wi-Fi), pairs with its code, or shows the paired one. */
@Composable
fun ConnectScreen(model: AppModel, onBack: () -> Unit, onPaired: () -> Unit, localNetworkAllowed: Boolean, onAllowLocalNetwork: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val c = Ck.c
    var found by remember { mutableStateOf<List<FoundServer>?>(null) }
    var round by remember { mutableIntStateOf(0) }
    var chosen by remember { mutableStateOf<FoundServer?>(null) }
    var typed by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(round, localNetworkAllowed) { found = null; found = withContext(Dispatchers.IO) { ServerLink.discover() } }

    fun pair(action: () -> Unit) {
        if (busy) return
        busy = true; error = null
        scope.launch {
            try { withContext(Dispatchers.IO) { action() }; model.refreshSoon(); onPaired() }
            catch (e: BackendException) { error = e.message }
            catch (e: Exception) { error = "Pairing failed (${e.javaClass.simpleName})." } finally { busy = false }
        }
    }

    Column(Modifier.fillMaxSize().background(c.bg).safeArea().imePadding().verticalScroll(rememberScrollState()).padding(bottom = 32.dp)) {
        ScreenHeader(if (chosen == null) "Computer" else "Enter the code", { if (chosen != null) { chosen = null; error = null } else onBack() })
        Column(Modifier.padding(horizontal = 20.dp), Arrangement.spacedBy(14.dp)) {
            val pick = chosen
            if (pick != null) {
                T("Open http://localhost:${ServerLink.HTTP_PORT} on ${pick.name}. It shows a 6-digit code.", Type.body, c.soft)
                CodeField(busy) { code -> pair { ServerLink.pair(ctx, pick.url, code) } }
                error?.let { T(it, Type.body, c.bad) }
                return@Column
            }
            model.link.paired?.let { name ->
                Card {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            T(name, Type.head)
                            Status(if (model.link.online == true) (if (model.link.usb) "Connected over USB" else "Connected over Wi-Fi") else "Not reachable right now", if (model.link.online == true) c.accent else c.warn, Modifier.padding(top = 4.dp))
                        }
                        Box(Modifier.press({ model.forgetServer(); round++ }).padding(12.dp)) { T("Forget", Type.smallStrong, c.bad) }
                    }
                }
            }
            if (!localNetworkAllowed) Notice("Local network access", "Needed to find the computer on your Wi-Fi.", c.warn, "Allow", onAllowLocalNetwork)
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionTitle("Found now", Modifier.weight(1f))
                if (found == null) CircularProgressIndicator(Modifier.size(20.dp), c.accent, 2.dp)
                else Box(Modifier.press({ round++ }).padding(10.dp)) { T("Search again", Type.smallStrong, c.accent) }
            }
            val list = found.orEmpty()
            if (list.isNotEmpty()) Group {
                for ((i, f) in list.withIndex()) {
                    if (i > 0) Line()
                    SettingRow(f.name, if (f.usb) "USB cable, no code needed" else f.url.removePrefix("http://"), R.drawable.ic_computer, onClick = { if (f.usb) pair { ServerLink.pairUsb(ctx) } else { chosen = f; error = null } })
                }
            } else if (found != null) Card {
                T("Nothing found", Type.head)
                T("On your computer, start the Room Scan server (start_server.bat). Use the same Wi-Fi, or plug in the USB cable with debugging on.", Type.body, c.soft, Modifier.padding(top = 6.dp))
            }
            SectionTitle("Or type its address")
            Row(verticalAlignment = Alignment.CenterVertically) {
                Field(typed, { typed = it }, "192.168.0.5", Modifier.weight(1f), KeyboardType.Uri)
                Spacer(Modifier.width(10.dp))
                Btn("Next", {
                    val url = ServerLink.normalizeUrl(typed)
                    if (url == null) error = "That does not look like an address." else { error = null; chosen = FoundServer("your computer", url, false) }
                }, kind = Kind.TONAL, enabled = typed.isNotBlank())
            }
            error?.let { T(it, Type.body, c.bad) }
            if (busy) CircularProgressIndicator(Modifier.size(24.dp), c.accent, 2.5.dp)
        }
    }
}

@Composable
private fun Field(value: String, onChange: (String) -> Unit, hint: String, modifier: Modifier, type: KeyboardType) {
    Box(modifier.background(Ck.c.surface, RoundedCornerShape(18.dp)).padding(18.dp, 16.dp)) {
        if (value.isEmpty()) T(hint, Type.body, Ck.c.soft)
        BasicTextField(value, { onChange(it.take(60)) }, Modifier.fillMaxWidth().semantics { contentDescription = "Address, for example $hint" }, textStyle = Type.body.copy(color = Ck.c.ink), singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = type, autoCorrectEnabled = false), cursorBrush = SolidColor(Ck.c.accent))
    }
}

/** Six digit cells; submits by itself when complete. */
@Composable
private fun CodeField(busy: Boolean, onCode: (String) -> Unit) {
    var code by remember { mutableStateOf("") }
    var focused by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(busy) { if (!busy && code.length == 6) code = "" }
    LaunchedEffect(Unit) {   // the keyboard is up as soon as the screen opens; a field not attached yet just stays unfocused
        withFrameNanos { }
        if (runCatching { focus.requestFocus() }.isSuccess) keyboard?.show()
    }
    BasicTextField(code, { v -> val d = v.filter(Char::isDigit).take(6); if (d != code && !busy) { code = d; if (d.length == 6) onCode(d) } },
        Modifier.fillMaxWidth().padding(vertical = 10.dp).focusRequester(focus).onFocusChanged { focused = it.isFocused }
            .semantics { contentDescription = "Pairing code, 6 digits" }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword)) {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
            for (i in 0 until 6) Box(Modifier.weight(1f).height(64.dp).background(if (focused && i == code.length) Ck.c.accentSoft else Ck.c.surface, RoundedCornerShape(16.dp)), Alignment.Center) {
                T(code.getOrNull(i)?.toString() ?: "", Type.bigNum)
            }
        }
    }
}

/** First run: what the app does, then the camera permission. */
@Composable
fun WelcomeScreen(cameraGranted: Boolean, onNext: () -> Unit) {
    val c = Ck.c
    Column(Modifier.fillMaxSize().background(c.bg).safeArea().padding(24.dp)) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), Arrangement.Center) {
            Box(Modifier.size(76.dp).background(c.accent, RoundedCornerShape(24.dp)), Alignment.Center) { Ic(R.drawable.ic_cube, c.onAccent, 36.dp) }
            T("Your room,\nin 3D", Type.display, modifier = Modifier.padding(top = 28.dp, bottom = 30.dp))
            for ((icon, title, body) in listOf(
                Triple(R.drawable.ic_layers, "Walk around once", "The camera recognises what it sees and colours every object live."),
                Triple(R.drawable.ic_computer, "Send it to your computer", "Over your own Wi-Fi or a cable. No cloud, no account."),
                Triple(R.drawable.ic_cube, "Get the model and the plan", "A 3D room you can turn, wall lengths, floor area and ceiling height."),
            )) Row(Modifier.padding(bottom = 22.dp)) {
                Ic(icon, c.accent, 26.dp); Spacer(Modifier.width(18.dp))
                Column { T(title, Type.head); T(body, Type.body, c.soft) }
            }
        }
        Btn(if (cameraGranted) "Continue" else "Allow the camera", onNext, Modifier.fillMaxWidth())
    }
}

private const val END_SLACK_PX = 160   // the bottom padding and half a row

/** Consent text; Accept opens only after the text was scrolled to its end. */
@Composable
fun ConsentScreen(text: String, uploadNow: Boolean, onAccept: (upload: Boolean, telemetry: Boolean) -> Unit, onDecline: () -> Unit) {
    val c = Ck.c
    val scroll = rememberScrollState()
    var reached by remember { mutableStateOf(false) }
    var upload by remember { mutableStateOf(uploadNow) }
    var telemetry by remember { mutableStateOf(false) }
    LaunchedEffect(scroll.value, scroll.maxValue) { if (scroll.maxValue != Int.MAX_VALUE && scroll.value >= scroll.maxValue - END_SLACK_PX) reached = true }
    val parts = remember(text) { text.trim().split(Regex("\n\\s*\n")) }
    Column(Modifier.fillMaxSize().background(c.bg).safeArea()) {
        Column(Modifier.weight(1f).verticalScroll(scroll).padding(24.dp)) {
            T("Before you scan", Type.display, modifier = Modifier.padding(top = 12.dp, bottom = 18.dp))
            for (p in parts) {
                val lines = p.lines()
                if (lines.size > 1) { T(lines.first(), Type.head, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)); T(lines.drop(1).joinToString("\n"), Type.body, c.soft, Modifier.padding(bottom = 12.dp)) }
                else T(p, Type.body, c.soft, Modifier.padding(bottom = 12.dp))
            }
            Group {
                SwitchRow("Allow sending finished scans", "Optional. To the computer you pair.", upload) { upload = it }
                Line()
                SwitchRow("Allow anonymous reports", "Optional. Crashes and usage only.", telemetry) { telemetry = it }
            }
        }
        Column(Modifier.background(c.surface).padding(20.dp)) {
            if (!reached) T("Scroll to the end to accept", Type.small, c.soft, Modifier.padding(start = 4.dp, bottom = 10.dp))
            Btn("Accept and continue", { onAccept(upload, telemetry) }, Modifier.fillMaxWidth(), enabled = reached)
            Btn("Not now", onDecline, Modifier.fillMaxWidth().padding(top = 4.dp), Kind.QUIET)
        }
    }
}
