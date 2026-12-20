package dev.localml.bugos.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import dev.localml.bugos.Route
import dev.localml.bugos.Ui
import dev.localml.bugos.core.AppSnapshot
import dev.localml.bugos.core.AppState
import dev.localml.bugos.core.DownloadStatus
import dev.localml.bugos.core.HostSnapshot
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The home screen: a grid of apps over a wallpaper, with the system apps in a dock. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun HomeScreen(ui: Ui, state: HostSnapshot) {
    var menuFor by remember { mutableStateOf<String?>(null) }
    val downloads by ui.app.models.downloads.collectAsState()
    val downloading = downloads.values.firstOrNull { it.status != DownloadStatus.Failed }
    val updatesWaiting = ui.app.store.state.collectAsState().value.updates(state.apps).isNotEmpty()
    val haptics = LocalHapticFeedback.current

    Box(Modifier.fillMaxSize().wallpaper()) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            Clock(state)
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(22.dp)) {
                for (row in state.apps.chunked(4)) Row(Modifier.fillMaxWidth()) {
                    for (app in row) Box(Modifier.weight(1f), contentAlignment = Alignment.TopCenter) {
                        HomeIcon(
                            app.name,
                            badge = when { app.state == AppState.Validated -> Ink.Amber; app.state == AppState.Running -> Ink.Lime; else -> null },
                            modifier = Modifier.combinedClickable(
                                remember { MutableInteractionSource() }, indication = null,
                                onClick = { ui.open(if (app.state == AppState.Validated) Route.Setup(app.id) else Route.App(app.id)) },
                                onLongClick = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); menuFor = app.id },
                            ),
                        ) { AppIconTile(app.icon, app.id, 62.dp) }
                    }
                    repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                }
                if (state.apps.isEmpty()) Text("No apps installed", Modifier.fillMaxWidth().padding(top = 60.dp), style = Type.Small, textAlign = TextAlign.Center)
            }
            // Dock: the system apps.
            Row(
                Modifier.padding(horizontal = 18.dp, vertical = 12.dp).fillMaxWidth().clip(RoundedCornerShape(34.dp)).background(Color.White.copy(alpha = 0.07f))
                    .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(34.dp)).padding(vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
            ) {
                HomeIcon("Bugstore", badge = if (updatesWaiting) Ink.Lime else null, modifier = Modifier.clickable(remember { MutableInteractionSource() }, indication = null) { ui.open(Route.Store()) }) { IconTile("bag", Color(0xFFFF9E7A), 58.dp) }
                HomeIcon("Models", badge = null, progress = downloading?.fraction, modifier = Modifier.clickable(remember { MutableInteractionSource() }, indication = null) { ui.open(Route.Models()) }) { IconTile("cube", Color(0xFFB7A6FF), 58.dp) }
                HomeIcon("Privacy", badge = if (state.devices.any { it.recording }) Ink.Red else null, modifier = Modifier.clickable(remember { MutableInteractionSource() }, indication = null) { ui.open(Route.Settings("privacy")) }) { IconTile("shield", Color(0xFF7FE0C8), 58.dp) }
                HomeIcon("Settings", badge = null, modifier = Modifier.clickable(remember { MutableInteractionSource() }, indication = null) { ui.open(Route.Settings()) }) { IconTile("gear", Color(0xFFA9B3AB), 58.dp) }
            }
        }

        // Long-press menu for an app.
        val target = state.apps.firstOrNull { it.id == menuFor }
        AnimatedVisibility(target != null, enter = fadeIn(), exit = fadeOut()) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f)).clickable(remember { MutableInteractionSource() }, indication = null) { menuFor = null })
        }
        AnimatedVisibility(target != null, Modifier.align(Alignment.BottomCenter), enter = slideInVertically { it } + fadeIn(), exit = slideOutVertically { it } + fadeOut()) {
            val app = target ?: return@AnimatedVisibility
            Column(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(14.dp)) {
                Row(Modifier.padding(start = 6.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    AppIconTile(app.icon, app.id, 44.dp)
                    Column(Modifier.padding(start = 12.dp)) { Text(app.name, style = Type.Title); Text(stateLabel(app).first, style = Type.Small) }
                }
                Group {
                    ListRow("Open", onClick = { menuFor = null; ui.open(if (app.state == AppState.Validated) Route.Setup(app.id) else Route.App(app.id)) })
                    Hairline()
                    ListRow("App settings", onClick = { menuFor = null; ui.open(Route.Settings("app", app.id)) })
                    if (app.state == AppState.Running) { Hairline(); ListRow("Stop", onClick = { menuFor = null; ui.run { ui.app.host.stopApp(app.id) } }) }
                    Hairline()
                    ListRow("Remove app", titleColor = Ink.Red, onClick = { menuFor = null; ui.run { ui.app.host.uninstallApp(app.id) } })
                }
            }
        }
    }
}

private fun Modifier.wallpaper() = drawBehind {
    drawRect(Brush.verticalGradient(listOf(Color(0xFF0B120D), Color(0xFF070908))))
    drawCircle(Brush.radialGradient(listOf(Color(0x40C6F36B), Color.Transparent), Offset(size.width * 0.85f, size.height * 0.08f), size.width * 0.9f), size.width * 0.9f, Offset(size.width * 0.85f, size.height * 0.08f))
    drawCircle(Brush.radialGradient(listOf(Color(0x2E7FE0C8), Color.Transparent), Offset(size.width * 0.05f, size.height * 0.62f), size.width * 0.8f), size.width * 0.8f, Offset(size.width * 0.05f, size.height * 0.62f))
}

@Composable
private fun Clock(state: HostSnapshot) {
    var now by remember { mutableStateOf(Date()) }
    LaunchedEffect(Unit) { while (true) { now = Date(); delay(5_000) } }
    Column(Modifier.fillMaxWidth().padding(start = 26.dp, end = 26.dp, top = 22.dp, bottom = 18.dp)) {
        Text(SimpleDateFormat("EEEE d MMMM", Locale.getDefault()).format(now), style = Type.Body.copy(color = Ink.Dim, fontWeight = FontWeight.Medium))
        Text(SimpleDateFormat("HH:mm", Locale.getDefault()).format(now), style = Type.Display.copy(fontSize = 64.sp, fontWeight = FontWeight.Light, letterSpacing = (-0.03).em))
        Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.offlineMode) Pill("Offline", Ink.Lime, dot = true) else Pill("Online allowed", Ink.Amber, dot = true)
            val onDevice = state.models.count { it.offline }
            Pill("$onDevice model${if (onDevice == 1) "" else "s"} on this phone")
        }
    }
}

@Composable
private fun HomeIcon(label: String, badge: Color?, modifier: Modifier = Modifier, progress: Float? = null, icon: @Composable () -> Unit) {
    Column(modifier.width(78.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box {
            icon()
            if (badge != null) Box(Modifier.align(Alignment.TopEnd).offset(x = 4.dp, y = (-4).dp).size(14.dp).clip(CircleShape).background(Ink.Bg).padding(2.5.dp).clip(CircleShape).background(badge))
        }
        if (progress != null) ProgressBar(progress, Modifier.padding(top = 7.dp, bottom = 3.dp).width(44.dp).height(4.dp))
        else Text(label, Modifier.padding(top = 7.dp), style = Type.Small.copy(color = Ink.Text, fontSize = 12.sp, fontWeight = FontWeight.Medium), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Suppress("unused")
private fun AppSnapshot.needsSetup() = state == AppState.Validated
