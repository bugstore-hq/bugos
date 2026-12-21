package dev.localml.bugos.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/** The same palette as the simulator: near-black greens with a lime accent. */
object Ink {
    val Bg = Color(0xFF090B0A)
    val Surface = Color(0xFF121513)
    val Raised = Color(0xFF1A1E1B)
    val Line = Color(0xFF262B27)
    val Text = Color(0xFFEEF2EC)
    val Dim = Color(0xFF8E978F)
    val Faint = Color(0xFF5C645D)
    val Lime = Color(0xFFC6F36B)
    val LimeDeep = Color(0xFF7FD13B)
    val OnLime = Color(0xFF141F04)
    val Red = Color(0xFFFF6B5E)
    val Amber = Color(0xFFF5C451)
    val LimeBrush = Brush.linearGradient(listOf(Color(0xFFDCFF8F), Color(0xFF9BDD45)))
}

object Type {
    val Display = TextStyle(fontSize = 28.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.02).em, color = Ink.Text)
    val Title = TextStyle(fontSize = 18.sp, fontWeight = FontWeight.SemiBold, letterSpacing = (-0.01).em, color = Ink.Text)
    val Body = TextStyle(fontSize = 15.sp, lineHeight = 22.sp, color = Ink.Text)
    val Small = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, color = Ink.Dim)
    val Label = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.12.em, color = Ink.Faint)
    val Mono = TextStyle(fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = Ink.Dim)
}

@Composable
fun Panel(modifier: Modifier = Modifier, padding: Dp = 18.dp, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(Ink.Surface).border(1.dp, Ink.Line, RoundedCornerShape(24.dp)).padding(padding),
        content = content,
    )
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) = Text(text.uppercase(), modifier.padding(start = 6.dp, top = 22.dp, bottom = 10.dp), style = Type.Label)

@Composable
fun Pill(text: String, color: Color = Ink.Dim, dot: Boolean = false, modifier: Modifier = Modifier) {
    Row(
        modifier.clip(CircleShape).background(color.copy(alpha = 0.12f)).padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (dot) Box(Modifier.padding(end = 6.dp).size(6.dp).clip(CircleShape).background(color))
        Text(text, style = Type.Small.copy(color = color, fontWeight = FontWeight.Medium, fontSize = 12.sp))
    }
}

enum class ButtonKind { Primary, Ghost, Danger }

@Composable
fun PressButton(text: String, kind: ButtonKind = ButtonKind.Primary, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.96f else 1f, label = "press")
    val shape = RoundedCornerShape(16.dp)
    val base = Modifier.scale(scale).clip(shape)
    val styled = when (kind) {
        ButtonKind.Primary -> base.background(Ink.LimeBrush)
        ButtonKind.Ghost -> base.background(Ink.Raised).border(1.dp, Ink.Line, shape)
        ButtonKind.Danger -> base.background(Ink.Red.copy(alpha = 0.12f)).border(1.dp, Ink.Red.copy(alpha = 0.35f), shape)
    }
    Box(
        modifier.then(styled).clickable(source, indication = null, enabled = enabled, role = Role.Button, onClick = onClick).padding(PaddingValues(horizontal = 18.dp, vertical = 13.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = Type.Body.copy(
                fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                color = when (kind) { ButtonKind.Primary -> Ink.OnLime; ButtonKind.Ghost -> Ink.Text; ButtonKind.Danger -> Ink.Red }.copy(alpha = if (enabled) 1f else 0.4f),
            ),
        )
    }
}

@Composable
fun Toggle(checked: Boolean, label: String, onChange: (Boolean) -> Unit) {
    val track by animateColorAsState(if (checked) Ink.Lime else Ink.Line, label = "track")
    val x by animateDpAsState(if (checked) 20.dp else 0.dp, label = "thumb")
    Box(
        Modifier.size(48.dp, 28.dp).clip(CircleShape).background(track)
            .clickable(remember { MutableInteractionSource() }, indication = null, role = Role.Switch, onClickLabel = label) { onChange(!checked) }
            .padding(3.dp),
    ) {
        Box(Modifier.offset(x = x).size(22.dp).clip(CircleShape).background(if (checked) Ink.OnLime else Ink.Dim))
    }
}

// ----- system pages: large title, grouped lists -----------------------------------------------------

/** A system page with a back control and a large title, as in a phone's Settings. */
@Composable
fun Page(title: String, onBack: (() -> Unit)?, modifier: Modifier = Modifier, backLabel: String = "Back", trailing: @Composable () -> Unit = {}, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxSize().background(Ink.Bg).windowInsetsPadding(WindowInsets.safeDrawing).imePadding()) {
        Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onBack != null) Row(
                Modifier.clip(CircleShape).clickable(remember { MutableInteractionSource() }, indication = null, role = Role.Button, onClick = onBack).padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Symbol("back", Ink.Lime, 20.dp, weight = 2.2f)
                Text(backLabel, Modifier.padding(start = 2.dp), style = Type.Body.copy(color = Ink.Lime))
            }
            Spacer(Modifier.weight(1f))
            trailing()
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 18.dp).padding(bottom = 28.dp)) {
            Text(title, Modifier.padding(start = 4.dp, top = 2.dp, bottom = 14.dp), style = Type.Display.copy(fontSize = 32.sp, fontWeight = FontWeight.Bold))
            content()
        }
    }
}

/** A rounded group of rows with hairlines between them. */
@Composable
fun Group(header: String? = null, footer: String? = null, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.padding(bottom = 22.dp)) {
        if (header != null) Text(header.uppercase(), Modifier.padding(start = 14.dp, bottom = 8.dp), style = Type.Label)
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Ink.Surface), content = content)
        if (footer != null) Text(footer, Modifier.padding(start = 14.dp, end = 14.dp, top = 8.dp), style = Type.Small.copy(fontSize = 12.sp, color = Ink.Faint))
    }
}

@Composable
fun Hairline() = Box(Modifier.padding(start = 16.dp).fillMaxWidth().height(1.dp).background(Ink.Line.copy(alpha = 0.7f)))

@Composable
fun ListRow(
    title: String, modifier: Modifier = Modifier, subtitle: String? = null, titleColor: Color = Ink.Text, value: String? = null, chevron: Boolean = false,
    leading: (@Composable () -> Unit)? = null, onClick: (() -> Unit)? = null, titleLines: Int = Int.MAX_VALUE, trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier).padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) { leading(); Spacer(Modifier.width(13.dp)) }
        Column(Modifier.weight(1f)) {
            Text(title, style = Type.Body.copy(color = titleColor, fontSize = 16.sp), maxLines = titleLines, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            if (subtitle != null) Text(subtitle, Modifier.padding(top = 1.dp), style = Type.Small)
        }
        if (value != null) Text(value, Modifier.padding(start = 10.dp), style = Type.Body.copy(color = Ink.Dim))
        if (trailing != null) { Spacer(Modifier.width(10.dp)); trailing() }
        if (chevron) Symbol("chevron", Ink.Faint, 16.dp, Modifier.padding(start = 6.dp), weight = 2.2f)
    }
}

/** A small coloured square with a symbol, used at the start of settings rows. */
@Composable
fun RowIcon(symbol: String, color: Color) = IconTile(symbol, color, 30.dp)

@Composable
fun ProgressBar(fraction: Float, modifier: Modifier = Modifier, color: Color = Ink.Lime) {
    val shown by animateFloatAsState(fraction.coerceIn(0f, 1f), label = "progress")
    Box(modifier.fillMaxWidth().height(6.dp).clip(CircleShape).background(Ink.Line)) {
        Box(Modifier.fillMaxWidth(shown).height(6.dp).clip(CircleShape).background(color))
    }
}

@Composable
fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    val bg by animateColorAsState(if (selected) Ink.Lime else Ink.Raised, label = "chip")
    Text(
        text,
        Modifier.clip(CircleShape).background(bg).border(1.dp, if (selected) Color.Transparent else Ink.Line, CircleShape)
            .clickable(remember { MutableInteractionSource() }, indication = null, role = Role.RadioButton, onClick = onClick).padding(horizontal = 14.dp, vertical = 8.dp),
        style = Type.Small.copy(color = if (selected) Ink.OnLime else Ink.Text, fontWeight = FontWeight.Medium),
    )
}
