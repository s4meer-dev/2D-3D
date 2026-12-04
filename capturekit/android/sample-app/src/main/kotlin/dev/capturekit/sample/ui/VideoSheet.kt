package dev.capturekit.sample.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.capturekit.sample.R

/** "Video to 3D": record a new video or pick one, with the few rules that make a good model. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VideoSheet(onClose: () -> Unit, onRecord: () -> Unit, onPick: () -> Unit) {
    val c = Ck.c
    // Fully open at once: half-open, the buttons sat behind the gesture bar on tall phones.
    val state = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onClose, sheetState = state, containerColor = c.surface) {
        Column(Modifier.navigationBarsPadding().padding(24.dp, 0.dp, 24.dp, 20.dp)) {
            Box(Modifier.size(56.dp).background(c.accentSoft, RoundedCornerShape(18.dp)), Alignment.Center) { Ic(R.drawable.ic_play, c.accent, 26.dp) }
            T("Video to 3D", Type.title, modifier = Modifier.padding(top = 16.dp))
            T("This phone picks the sharpest frames of the video and sends only those to your computer, which builds the 3D model.",
                Type.body, c.soft, Modifier.padding(top = 6.dp))
            Column(Modifier.padding(top = 18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Tip("Walk slowly around the subject, 30 to 90 seconds.")
                Tip("Keep it in view the whole time; don't zoom.")
                Tip("Good, even light. Avoid mirrors, glass and plain walls.")
            }
            Btn("Record a video", onRecord, Modifier.fillMaxWidth().padding(top = 24.dp), icon = R.drawable.ic_play)
            Btn("Choose from gallery", onPick, Modifier.fillMaxWidth().padding(top = 6.dp), Kind.TONAL, icon = R.drawable.ic_layers)
        }
    }
}

@Composable
private fun Tip(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(6.dp).background(Ck.c.accent, RoundedCornerShape(3.dp)))
        T(text, Type.small, Ck.c.ink, Modifier.padding(start = 12.dp))
    }
}
