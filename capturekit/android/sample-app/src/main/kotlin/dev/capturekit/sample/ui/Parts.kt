package dev.capturekit.sample.ui

import androidx.annotation.DrawableRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.capturekit.sample.R

val CardShape = RoundedCornerShape(20.dp)
val ButtonShape = RoundedCornerShape(16.dp)

@Composable
fun T(text: String, style: TextStyle = Type.body, color: Color = Ck.c.ink, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE, align: TextAlign? = null) =
    Text(text, modifier, color = color, style = style, maxLines = maxLines, overflow = TextOverflow.Ellipsis, textAlign = align)

@Composable
fun Ic(@DrawableRes id: Int, tint: Color = Ck.c.ink, size: Dp = 22.dp, desc: String? = null) =
    Icon(painterResource(id), desc, Modifier.size(size), tint)

/** Springy press feedback + ripple; every tappable thing uses it. */
@Composable
fun Modifier.press(onClick: () -> Unit, shape: Shape = ButtonShape, enabled: Boolean = true, role: Role = Role.Button, label: String? = null): Modifier {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val s by animateFloatAsState(if (pressed) 0.97f else 1f, spring(dampingRatio = 0.6f, stiffness = 700f), label = "press")
    return this.scale(s).clip(shape).clickable(src, ripple(), enabled, label, role, onClick)
}

enum class Kind { PRIMARY, TONAL, QUIET, DANGER }

@Composable
fun Btn(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, kind: Kind = Kind.PRIMARY, enabled: Boolean = true, @DrawableRes icon: Int? = null) {
    val c = Ck.c
    val bg = when { !enabled -> c.surface2; kind == Kind.PRIMARY -> c.accent; kind == Kind.TONAL -> c.accentSoft; else -> Color.Transparent }
    val fg = when { !enabled -> c.soft; kind == Kind.PRIMARY -> c.onAccent; kind == Kind.DANGER -> c.bad; kind == Kind.TONAL -> c.accent; else -> c.accent }
    Row(modifier.press(onClick, enabled = enabled).background(bg, ButtonShape).heightIn(min = 54.dp).padding(horizontal = 20.dp, vertical = 14.dp),
        Arrangement.Center, Alignment.CenterVertically) {
        if (icon != null) { Ic(icon, fg, 20.dp); Spacer(Modifier.width(10.dp)) }
        T(text, Type.bodyStrong, fg, maxLines = 1)
    }
}

@Composable
fun RoundIcon(@DrawableRes icon: Int, desc: String, onClick: () -> Unit, modifier: Modifier = Modifier, bg: Color = Ck.c.surface, tint: Color = Ck.c.ink, size: Dp = 48.dp) {
    Box(modifier.size(size).press(onClick, CircleShape).background(bg, CircleShape).semantics { contentDescription = desc }, Alignment.Center) { Ic(icon, tint) }
}

@Composable
fun Card(modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, pad: Dp = 18.dp, content: @Composable ColumnScope.() -> Unit) {
    val c = Ck.c
    val m = if (onClick != null) modifier.press(onClick, CardShape) else modifier
    Column(m.fillMaxWidth().clip(CardShape).background(c.surface).border(1.dp, c.line, CardShape).padding(pad), content = content)
}

/** Screen with a back button and a large title; [content] scrolls under neither. */
@Composable
fun ScreenHeader(title: String, onBack: (() -> Unit)?, trailing: @Composable (() -> Unit)? = null) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) RoundIcon(R.drawable.ic_arrow_back, "Back", onBack)
            Spacer(Modifier.weight(1f))
            trailing?.invoke()
        }
        T(title, Type.display, modifier = Modifier.padding(top = 18.dp, bottom = 18.dp).semantics { heading() })
    }
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) =
    T(text, Type.smallStrong, Ck.c.soft, modifier.padding(start = 4.dp, top = 26.dp, bottom = 10.dp).semantics { heading() })

@Composable
fun SettingRow(title: String, sub: String? = null, @DrawableRes icon: Int? = null, titleColor: Color = Ck.c.ink, onClick: (() -> Unit)? = null, trailing: @Composable (() -> Unit)? = null) {
    val m = if (onClick != null) Modifier.press(onClick, RoundedCornerShape(16.dp)) else Modifier
    Row(m.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 18.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icon != null) { Ic(icon, Ck.c.accent); Spacer(Modifier.width(16.dp)) }
        Column(Modifier.weight(1f)) {
            T(title, Type.bodyStrong, titleColor)
            if (sub != null) T(sub, Type.small, Ck.c.soft)
        }
        if (trailing != null) { Spacer(Modifier.width(14.dp)); trailing() }
        else if (onClick != null) Ic(R.drawable.ic_chevron_right, Ck.c.soft, 20.dp)
    }
}

@Composable
fun SwitchRow(title: String, sub: String?, on: Boolean, @DrawableRes icon: Int? = null, onChange: (Boolean) -> Unit) {
    val c = Ck.c
    SettingRow(title, sub, icon, onClick = { onChange(!on) }) {
        Switch(on, null, colors = SwitchDefaults.colors(checkedTrackColor = c.accent, checkedThumbColor = c.onAccent, uncheckedTrackColor = c.surface2, uncheckedThumbColor = c.soft, uncheckedBorderColor = c.line))
    }
}

@Composable
fun Group(content: @Composable ColumnScope.() -> Unit) = Card(pad = 0.dp, content = content)

@Composable
fun Line() = Box(Modifier.fillMaxWidth().padding(start = 18.dp).height(1.dp).background(Ck.c.line))

/** Dot + words. */
@Composable
fun Status(text: String, color: Color, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).background(color, CircleShape))
        Spacer(Modifier.width(8.dp))
        T(text, Type.small, Ck.c.soft, maxLines = 1)
    }
}

@Composable
fun Chip(text: String, color: Color = Ck.c.ink, bg: Color = Ck.c.surface2, modifier: Modifier = Modifier) =
    Box(modifier.background(bg, CircleShape).padding(horizontal = 12.dp, vertical = 6.dp)) { T(text, Type.tiny, color, maxLines = 1) }

@Composable
fun ProgressBar(fraction: Float, modifier: Modifier = Modifier) {
    val f by animateFloatAsState(fraction.coerceIn(0f, 1f), tween(700), label = "progress")
    Box(modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(Ck.c.surface2)) {
        Box(Modifier.fillMaxHeight().fillMaxWidth(f).background(Ck.c.accent, CircleShape))
    }
}

/** A calm one-line message with an optional action. */
@Composable
fun Notice(title: String, text: String, color: Color = Ck.c.warn, action: String? = null, onAction: () -> Unit = {}, modifier: Modifier = Modifier) {
    Card(modifier, pad = 16.dp) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Ic(R.drawable.ic_warning, color)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) { T(title, Type.bodyStrong); T(text, Type.small, Ck.c.soft) }
            if (action != null) {
                Spacer(Modifier.width(10.dp))
                Box(Modifier.press(onAction).background(Ck.c.accentSoft, ButtonShape).padding(horizontal = 14.dp, vertical = 10.dp)) { T(action, Type.smallStrong, maxLines = 1) }
            }
        }
    }
}

/** Content padded by system bars and cutouts. */
@Composable fun Modifier.safeArea(): Modifier = this.windowInsetsPadding(WindowInsets.safeDrawing)
