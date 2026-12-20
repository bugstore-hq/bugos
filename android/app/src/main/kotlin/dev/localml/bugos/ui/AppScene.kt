package dev.localml.bugos.ui

import android.Manifest
import android.graphics.BitmapFactory
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.localml.bugos.Route
import dev.localml.bugos.Ui
import dev.localml.bugos.core.AppSnapshot
import dev.localml.bugos.core.AppState
import dev.localml.bugos.core.Block
import dev.localml.bugos.core.HostSnapshot

/** An open app. The app describes its screen; this draws it, full-screen, in the system's style. */
@Composable
fun AppScene(ui: Ui, state: HostSnapshot, appId: String) {
    DisposableEffect(appId) { onDispose { ui.app.phone.stopSpeaking() } }
    val app = state.apps.firstOrNull { it.id == appId }
    if (app == null) { LaunchedEffect(Unit) { ui.home() }; return }
    val host = ui.app.host

    // Opening an app brings it to the foreground: it becomes the one the button talks to.
    LaunchedEffect(appId) {
        ui.run {
            host.setActiveApp(appId)
            if (host.state.value.apps.firstOrNull { it.id == appId }?.state != AppState.Validated) host.startApp(appId)
        }
        runCatching { ui.app.phone.bindCamera() }
    }

    val recording = state.devices.any { it.recording }
    val blocks = app.screen?.blocks.orEmpty()
    val trigger = blocks.filterIsInstance<Block.Trigger>().firstOrNull()
    val missing = app.requirements.ai.filter { need -> state.models.none { need in it.capabilities } }
    // Get the app's model into memory while the user is still framing the shot.
    LaunchedEffect(app.id, state.models.size) {
        if (app.state == AppState.Validated) return@LaunchedEffect
        val model = (app.requirements.ai + app.requirements.optionalAi).firstNotNullOfOrNull { cap -> host.ai.modelFor(cap)?.takeIf { it.backend == dev.localml.bugos.GemmaBackend.BACKEND } }
        if (model != null) ui.app.gemma.warm(model)
    }
    val loadingModel by ui.app.gemma.loading.collectAsState()

    Column(Modifier.fillMaxSize().background(Ink.Bg).windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundButton("back", "Home") { ui.back() }
            Spacer(Modifier.weight(1f))
            Text(app.screen?.title ?: app.name, style = Type.Title.copy(fontSize = 17.sp))
            Spacer(Modifier.weight(1f))
            RoundButton("more", "${app.name} settings") { ui.open(Route.Settings("app", app.id)) }
        }

        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            when {
                app.state == AppState.Validated -> Notice("${app.name} isn't set up yet", "Choose what it may use and get the models it needs.", "Set up") { ui.replace(Route.Setup(app.id)) }
                app.state == AppState.Crashed -> Notice("${app.name} stopped", app.error ?: "It ran into a problem.", "Open again") { ui.run { host.startApp(app.id) } }
                else -> {
                    if (missing.isNotEmpty()) Notice(
                        "A model is missing", "${app.name} needs a model for ${missing.joinToString(" and ") { capabilityTitle(it).lowercase() }}.", "Get it",
                    ) { ui.open(Route.Setup(app.id)) }
                    for (block in blocks) BlockView(ui, app, block, recording)
                    loadingModel?.let { name ->
                        Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Spinner(); Text("Getting $name ready. This takes a moment the first time.", Modifier.padding(start = 12.dp), style = Type.Small)
                        }
                    }
                    // The system explains a failed model request itself, and offers the fix when there is one.
                    val needed by ui.app.languages.needed.collectAsState()
                    val fetching by ui.app.languages.busy.collectAsState()
                    val packError by ui.app.languages.error.collectAsState()
                    val lang = needed
                    if (lang != null && "text.translate" in app.requirements.ai + app.requirements.optionalAi) Panel {
                        Text("${ui.app.languages.name(lang)} isn't on this phone yet", style = Type.Title)
                        Text("Translating to or from ${ui.app.languages.name(lang)} needs its language pack, about 30 MB. It downloads once and then works offline.", Modifier.padding(top = 6.dp, bottom = 14.dp), style = Type.Small)
                        if (lang in fetching) Row(verticalAlignment = Alignment.CenterVertically) { Spinner(); Text("Downloading…", Modifier.padding(start = 12.dp), style = Type.Body) }
                        else PressButton("Download ${ui.app.languages.name(lang)}", modifier = Modifier.fillMaxWidth()) { ui.failures.remove(app.id); ui.app.languages.download(lang) }
                        packError?.let { Text(it, Modifier.padding(top = 10.dp), style = Type.Small.copy(color = Ink.Red)) }
                    } else ui.failures[app.id]?.let { Text(it, Modifier.padding(horizontal = 4.dp), style = Type.Small.copy(color = Ink.Amber)) }
                    ui.errors[app.id]?.let { Text(it, style = Type.Small.copy(color = Ink.Red)) }
                }
            }
        }

        if (trigger != null && app.state != AppState.Validated && app.state != AppState.Crashed) {
            val speaking by ui.app.phone.speaking.collectAsState()
            // While the phone is talking, the button is a stop button and nothing else.
            Shutter(busy = recording, stop = speaking) { kind ->
                if (speaking) ui.app.phone.stopSpeaking()
                else { ui.failures.remove(app.id); ui.app.languages.needed.value = null; ui.app.phone.press(kind) }
            }
            Text(
                if (speaking) "Tap to stop speaking" else trigger.hints.joinToString("   ·   ").ifEmpty { trigger.label ?: "" },
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 12.dp), style = Type.Small.copy(fontSize = 12.sp, color = Ink.Faint), textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun RoundButton(symbol: String, label: String, onClick: () -> Unit) {
    Box(
        Modifier.padding(4.dp).size(38.dp).clip(CircleShape).background(Ink.Surface).semantics { contentDescription = label }
            .clickable(remember { MutableInteractionSource() }, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Symbol(symbol, Ink.Text, 18.dp, weight = 2.1f) }
}

@Composable
private fun Notice(title: String, text: String, action: String, onClick: () -> Unit) {
    Panel {
        Text(title, style = Type.Title)
        Text(text, Modifier.padding(top = 6.dp, bottom = 14.dp), style = Type.Small)
        PressButton(action, modifier = Modifier.fillMaxWidth(), onClick = onClick)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BlockView(ui: Ui, app: AppSnapshot, block: Block, recording: Boolean) {
    when (block) {
        Block.Camera -> Viewfinder(ui, recording)
        is Block.Trigger -> {}
        is Block.Text -> when (block.style) {
            "title" -> Text(block.text, style = Type.Display.copy(fontSize = 24.sp))
            "result" -> Text(block.text, Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Ink.Surface).padding(18.dp), style = Type.Body.copy(fontSize = 19.sp, lineHeight = 27.sp))
            "caption" -> Text(block.text, Modifier.padding(horizontal = 4.dp), style = Type.Small)
            else -> Text(block.text, Modifier.padding(horizontal = 4.dp), style = Type.Body.copy(color = Ink.Dim, fontSize = 16.sp))
        }
        is Block.Status -> Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Ink.Surface).padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
            if (block.busy) { Spinner(); Spacer(Modifier.width(12.dp)) }
            Text(block.text, style = Type.Body.copy(fontSize = 17.sp))
        }
        is Block.Image -> {
            val bitmap = remember(block) { runCatching { BitmapFactory.decodeByteArray(block.media.bytes, 0, block.media.bytes.size)?.asImageBitmap() }.getOrNull() }
            if (bitmap != null) Image(bitmap, null, Modifier.fillMaxWidth().height(220.dp).clip(RoundedCornerShape(24.dp)), contentScale = ContentScale.Crop)
        }
        is Block.Items -> Group(modifier = Modifier.padding(bottom = 0.dp)) {
            block.items.forEachIndexed { i, item -> if (i > 0) Hairline(); ListRow(item.title, subtitle = item.subtitle) }
        }
        is Block.Actions -> Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            for (a in block.items) PressButton(a.label, if (a.primary) ButtonKind.Primary else ButtonKind.Ghost, Modifier.weight(1f)) { ui.run { ui.app.host.uiAction(app.id, a.id) } }
        }
        is Block.Choice -> Column {
            block.label?.let { Text(it.uppercase(), Modifier.padding(start = 4.dp, bottom = 8.dp), style = Type.Label) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (o in block.options) Chip(o.label, o.value == block.value) { ui.failures.remove(app.id); ui.app.languages.needed.value = null; ui.run { ui.app.host.uiAction(app.id, block.id, o.value) } }
            }
        }
    }
}

@Composable
fun Spinner(color: Color = Ink.Lime) {
    val angle by rememberInfiniteTransition(label = "spin").animateFloat(0f, 360f, infiniteRepeatable(tween(900)), label = "spin")
    androidx.compose.foundation.Canvas(Modifier.size(18.dp).rotate(angle)) {
        drawArc(color, 0f, 270f, false, style = androidx.compose.ui.graphics.drawscope.Stroke(2.5.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round))
    }
}

@Composable
private fun Viewfinder(ui: Ui, recording: Boolean) {
    val phone = ui.app.phone
    val shape = RoundedCornerShape(30.dp)
    Box(Modifier.fillMaxWidth().height(300.dp).clip(shape).background(Ink.Surface).border(1.5.dp, if (recording) Ink.Lime else Color.Transparent, shape)) {
        if (phone.granted(Manifest.permission.CAMERA)) {
            AndroidView(
                factory = { context ->
                    PreviewView(context).apply {
                        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                        scaleType = PreviewView.ScaleType.FILL_CENTER
                        phone.attachPreview(surfaceProvider)
                    }
                },
                modifier = Modifier.fillMaxSize(),
            )
            DisposableEffect(Unit) { onDispose { phone.attachPreview(null) } }
        } else Column(Modifier.align(Alignment.Center).padding(28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Symbol("camera", Ink.Faint, 30.dp)
            Text("Camera access is off for Bug", Modifier.padding(top = 10.dp), style = Type.Body.copy(fontWeight = FontWeight.Medium))
            Text("Turn it on in Android's settings to use this phone's camera.", Modifier.padding(top = 4.dp), style = Type.Small, textAlign = TextAlign.Center)
        }
        AnimatedVisibility(recording, Modifier.align(Alignment.TopEnd).padding(16.dp), enter = fadeIn(), exit = fadeOut()) {
            val pulse by rememberInfiniteTransition(label = "led").animateFloat(1f, 0.3f, infiniteRepeatable(tween(500), RepeatMode.Reverse), label = "led")
            Box(Modifier.size(12.dp).alpha(pulse).clip(CircleShape).background(Ink.Red))
        }
    }
}

/** The on-screen action button: the phone's equivalent of the Beetle's button. */
@Composable
private fun Shutter(busy: Boolean, stop: Boolean = false, onPress: (String) -> Unit) {
    val onPress by rememberUpdatedState(onPress)
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(if (pressed) 0.9f else 1f, label = "shutter")
    val haptics = LocalHapticFeedback.current
    Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(84.dp).scale(scale).clip(CircleShape).border(2.dp, Ink.Lime.copy(alpha = if (busy) 1f else 0.45f), CircleShape).padding(7.dp)
                .clip(CircleShape).then(if (stop) Modifier.background(Ink.Red) else Modifier.background(Ink.LimeBrush)).semantics { contentDescription = if (stop) "Stop speaking" else "Action button" }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onPress = { pressed = true; tryAwaitRelease(); pressed = false },
                        onTap = { onPress("single") },
                        onDoubleTap = { onPress("double") },
                        onLongPress = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); onPress("long") },
                    )
                },
            contentAlignment = Alignment.Center,
        ) { if (stop) Box(Modifier.size(22.dp).clip(RoundedCornerShape(5.dp)).background(Color.White)) }
    }
}
