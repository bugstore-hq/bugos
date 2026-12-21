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
import androidx.compose.foundation.layout.widthIn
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
import dev.localml.bugos.core.MAX_ATTACHMENTS
import dev.localml.bugos.core.Picked
import androidx.compose.foundation.horizontalScroll
import kotlinx.coroutines.launch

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
        // An app's own inner screens go back inside the app; only its first screen leaves it.
        val inner = app.screen?.back
        val goBack = { if (inner != null) ui.run { host.uiAction(app.id, inner) } else ui.back() }
        androidx.activity.compose.BackHandler(inner != null) { goBack() }
        val tools = app.screen?.toolbar.orEmpty()
        Row(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundButton("back", if (inner != null) "Back" else "Home") { goBack() }
            Text(
                app.screen?.title ?: app.name, Modifier.weight(1f).padding(horizontal = 8.dp), style = Type.Title.copy(fontSize = 17.sp),
                textAlign = if (tools.isEmpty()) TextAlign.Center else TextAlign.Start, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
            if (tools.isEmpty()) Spacer(Modifier.width(0.dp))
            for (t in tools) RoundButton(t.icon, t.label) { ui.failures.remove(app.id); ui.run { host.uiAction(app.id, t.id) } }
            if (inner == null) RoundButton("more", "${app.name} settings") { ui.open(Route.Settings("app", app.id)) }
        }

        val scroll = rememberScrollState()
        val input = blocks.filterIsInstance<Block.Input>().firstOrNull()
        // A conversation stays at its newest line: when a message arrives, and when the keyboard shrinks the view.
        val talk = blocks.filterIsInstance<Block.Messages>().firstOrNull()
        LaunchedEffect(talk?.items?.size, talk?.items?.lastOrNull()?.text, blocks.size, scroll.maxValue) { if (talk != null) scroll.animateScrollTo(scroll.maxValue) }
        Column(Modifier.weight(1f).verticalScroll(scroll).padding(horizontal = 18.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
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

        if (input != null && app.state != AppState.Validated && app.state != AppState.Crashed) Composer(input) { text, picked ->
            ui.failures.remove(app.id); ui.errors.remove(app.id)
            ui.run { host.uiAction(app.id, input.id, text, picked) }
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
        is Block.Input -> {} // pinned under the screen, see Composer
        is Block.Messages -> Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(22.dp)) {
            for (m in block.items) MessageView(m) { id -> ui.failures.remove(app.id); ui.run { ui.app.host.uiAction(app.id, id) } }
        }
        is Block.Text -> when (block.style) {
            "title" -> Text(block.text, style = Type.Display.copy(fontSize = 24.sp))
            "hero" -> Text(block.text, Modifier.fillMaxWidth().padding(top = 72.dp, bottom = 18.dp, start = 12.dp, end = 12.dp), style = Type.Display.copy(fontSize = 27.sp, lineHeight = 34.sp), textAlign = TextAlign.Center)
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
            block.items.forEachIndexed { i, item ->
                if (i > 0) Hairline()
                val tap = item.id
                val remove = item.remove
                ListRow(
                    item.title, subtitle = item.subtitle, value = item.trailing, titleLines = if (tap != null) 2 else Int.MAX_VALUE,
                    onClick = if (tap != null) ({ ui.failures.remove(app.id); ui.run { ui.app.host.uiAction(app.id, tap) } }) else null,
                    trailing = if (remove != null) ({ RemoveButton(remove, item.title) { ui.run { ui.app.host.uiAction(app.id, remove) } } }) else null,
                )
            }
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

/** Deleting takes two taps: the first arms the button, and it disarms itself if left alone. */
@Composable
private fun RemoveButton(key: String, what: String, onRemove: () -> Unit) {
    var armed by remember(key) { mutableStateOf(false) }
    LaunchedEffect(armed) { if (armed) { kotlinx.coroutines.delay(2500); armed = false } }
    Row(
        Modifier.clip(RoundedCornerShape(12.dp)).background(if (armed) Ink.Red.copy(alpha = 0.16f) else Color.Transparent).semantics { contentDescription = if (armed) "Tap again to delete $what" else "Delete $what" }
            .clickable(role = Role.Button) { if (armed) onRemove() else armed = true }.padding(horizontal = 9.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (armed) Text("Delete", Modifier.padding(end = 6.dp), style = Type.Small.copy(color = Ink.Red, fontWeight = FontWeight.Medium))
        Symbol("trash", if (armed) Ink.Red else Ink.Faint, 17.dp)
    }
}

/** One turn of a conversation: the user's in a bubble, the assistant's as laid-out text with its sources and actions. */
@Composable
private fun MessageView(m: Block.Message, onAction: (String) -> Unit) {
    if (m.fromUser) return Column(Modifier.fillMaxWidth().padding(start = 44.dp), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (m.attachments.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (a in m.attachments) {
                val bitmap = remember(a) { a.media?.let { runCatching { BitmapFactory.decodeByteArray(it.bytes, 0, it.bytes.size)?.asImageBitmap() }.getOrNull() } }
                if (bitmap != null) Image(bitmap, a.name, Modifier.size(132.dp).clip(RoundedCornerShape(18.dp)), contentScale = ContentScale.Crop)
                else FileChip(a.name, null)
            }
        }
        androidx.compose.foundation.text.selection.SelectionContainer {
            Text(m.text, Modifier.clip(RoundedCornerShape(22.dp, 22.dp, 6.dp, 22.dp)).background(Ink.Raised).padding(horizontal = 16.dp, vertical = 11.dp), style = Type.Body.copy(fontSize = 16.sp, lineHeight = 23.sp))
        }
    }
    if (m.pending) return Row(Modifier.padding(start = 2.dp, top = 2.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        ThinkingDots()
        Text(m.text, Modifier.padding(start = 12.dp), style = Type.Small.copy(fontSize = 14.sp))
    }
    if (m.streaming) return Column(Modifier.fillMaxWidth().padding(horizontal = 2.dp)) {
        Markdown(m.text)
        Box(Modifier.padding(top = 12.dp)) { ThinkingDots() }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 2.dp)) {
        androidx.compose.foundation.text.selection.SelectionContainer { Markdown(m.text) }
        if (m.sources.isNotEmpty()) {
            val uri = androidx.compose.ui.platform.LocalUriHandler.current
            Row(Modifier.padding(top = 14.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                m.sources.forEachIndexed { i, s ->
                    val site = s.url.removePrefix("https://").substringBefore('/').removePrefix("www.")
                    Column(
                        Modifier.width(176.dp).clip(RoundedCornerShape(16.dp)).background(Ink.Surface).border(1.dp, Ink.Line.copy(alpha = 0.6f), RoundedCornerShape(16.dp))
                            .clickable(onClickLabel = "Open $site", role = Role.Button) { runCatching { uri.openUri(s.url) } }.padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(18.dp).clip(CircleShape).background(Ink.Raised), contentAlignment = Alignment.Center) { Text("${i + 1}", style = Type.Small.copy(fontSize = 10.sp, color = Ink.Dim, fontWeight = FontWeight.SemiBold)) }
                            Text(site, Modifier.padding(start = 7.dp), style = Type.Small.copy(fontSize = 12.sp, color = Ink.Dim), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        }
                        Text(s.title, Modifier.padding(top = 6.dp), style = Type.Small.copy(color = Ink.Text, lineHeight = 17.sp), maxLines = 2, minLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                }
            }
        }
        Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
            var copied by remember(m.text) { mutableStateOf(false) }
            LaunchedEffect(copied) { if (copied) { kotlinx.coroutines.delay(1600); copied = false } }
            SmallAction(if (copied) "check" else "copy", if (copied) "Copied" else "Copy answer", null) { clipboard.setText(androidx.compose.ui.text.AnnotatedString(m.text)); copied = true }
            for (a in m.actions) SmallAction(if (a.id == "retry") "refresh" else "spark", a.label, a.label.takeIf { a.id != "retry" }) { onAction(a.id) }
            m.note?.let { Text(it, Modifier.padding(start = 8.dp), style = Type.Small.copy(fontSize = 11.5.sp, color = Ink.Faint), maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }
        }
    }
}

@Composable
private fun SmallAction(symbol: String, label: String, text: String?, onClick: () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(10.dp)).semantics { contentDescription = label }.clickable(role = Role.Button, onClick = onClick).padding(horizontal = 7.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Symbol(symbol, Ink.Dim, 17.dp)
        if (text != null) Text(text, Modifier.padding(start = 6.dp), style = Type.Small)
    }
}

@Composable
private fun ThinkingDots() {
    val t = rememberInfiniteTransition(label = "dots")
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        for (i in 0 until 3) {
            val a by t.animateFloat(0.25f, 1f, infiniteRepeatable(tween(520, delayMillis = i * 170), RepeatMode.Reverse), label = "dot$i")
            Box(Modifier.size(7.dp).alpha(a).clip(CircleShape).background(Ink.Lime))
        }
    }
}

@Composable
private fun FileChip(name: String, onRemove: (() -> Unit)?) {
    Row(Modifier.clip(RoundedCornerShape(14.dp)).background(Ink.Surface).border(1.dp, Ink.Line, RoundedCornerShape(14.dp)).padding(start = 10.dp, end = if (onRemove != null) 4.dp else 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Symbol("doc", Ink.Lime, 18.dp)
        Text(name, Modifier.padding(start = 8.dp).widthIn(max = 190.dp), style = Type.Small.copy(color = Ink.Text), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        if (onRemove != null) Box(Modifier.padding(start = 4.dp).size(26.dp).clip(CircleShape).clickable(onClickLabel = "Remove $name", role = Role.Button, onClick = onRemove), contentAlignment = Alignment.Center) { Symbol("close", Ink.Dim, 12.dp, weight = 2.2f) }
    }
}

/** Reads what the user picked: a photo is scaled down and re-encoded, anything else is taken as it is. */
private fun readPicked(context: android.content.Context, uri: android.net.Uri): Picked {
    val resolver = context.contentResolver
    val name = runCatching {
        resolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file"
    val mime = resolver.getType(uri).orEmpty()
    if (mime.startsWith("image/")) {
        val bitmap = android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
            decoder.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > 1600) decoder.setTargetSize(info.size.width * 1600 / longest, info.size.height * 1600 / longest)
        }
        val out = java.io.ByteArrayOutputStream()
        bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 88, out)
        return Picked(name, "image/jpeg", out.toByteArray())
    }
    val bytes = resolver.openInputStream(uri)?.use { it.readNBytes(dev.localml.bugos.core.MAX_ATTACHMENT_BYTES + 1) } ?: error("could not open")
    if (bytes.size > dev.localml.bugos.core.MAX_ATTACHMENT_BYTES) error("too large")
    if (bytes.take(4096).any { it == 0.toByte() }) error("not text")
    return Picked(name, mime, bytes)
}

/** The box an app's `input` block is typed into. Stays above the keyboard; sending clears it. */
@Composable
private fun Composer(input: Block.Input, onSend: (String, List<Picked>) -> Unit) {
    var draft by androidx.compose.runtime.saveable.rememberSaveable(input.id) { androidx.compose.runtime.mutableStateOf("") }
    val picked = remember(input.id) { androidx.compose.runtime.mutableStateListOf<Picked>() }
    var problem by remember { mutableStateOf<String?>(null) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        scope.launch(kotlinx.coroutines.Dispatchers.IO) {
            var said: String? = if (uris.size > MAX_ATTACHMENTS - picked.size) "Up to $MAX_ATTACHMENTS attachments at a time." else null
            for (uri in uris.take(MAX_ATTACHMENTS - picked.size)) {
                val one = runCatching { readPicked(context, uri) }
                    .onFailure { said = if (it.message == "too large") "That file is too large." else "Bug can read photos and text files. That one is something else." }.getOrNull()
                if (one != null) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { picked += one }
            }
            problem = said
        }
    }
    val ready = (draft.isNotBlank() || picked.isNotEmpty()) && !input.busy
    val send = { if (ready) { onSend(draft.trim().take(dev.localml.bugos.core.MAX_INPUT), picked.toList()); draft = ""; picked.clear(); problem = null } }
    Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 10.dp, top = 6.dp, bottom = 10.dp)) {
        problem?.let { Text(it, Modifier.padding(start = 6.dp, bottom = 8.dp), style = Type.Small.copy(color = Ink.Amber)) }
        if (picked.isNotEmpty()) Row(Modifier.padding(bottom = 8.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            for (p in picked) {
                if (p.mime.startsWith("image/")) Box {
                    val bitmap = remember(p) { runCatching { BitmapFactory.decodeByteArray(p.bytes, 0, p.bytes.size, BitmapFactory.Options().apply { inSampleSize = 4 })?.asImageBitmap() }.getOrNull() }
                    if (bitmap != null) Image(bitmap, p.name, Modifier.size(64.dp).clip(RoundedCornerShape(14.dp)), contentScale = ContentScale.Crop)
                    Box(Modifier.align(Alignment.TopEnd).padding(3.dp).size(22.dp).clip(CircleShape).background(Color(0xCC000000)).clickable(onClickLabel = "Remove ${p.name}", role = Role.Button) { picked.remove(p) }, contentAlignment = Alignment.Center) { Symbol("close", Color.White, 10.dp, weight = 2.4f) }
                } else FileChip(p.name) { picked.remove(p) }
            }
        }
        Row(verticalAlignment = Alignment.Bottom) {
            if (input.attach) Box(
                Modifier.padding(end = 8.dp).size(46.dp).clip(CircleShape).background(Ink.Raised).semantics { contentDescription = "Attach a photo or file" }
                    .clickable(enabled = !input.busy && picked.size < MAX_ATTACHMENTS, role = Role.Button) { problem = null; picker.launch(arrayOf("*/*")) },
                contentAlignment = Alignment.Center,
            ) { Symbol("plus", if (input.busy) Ink.Faint else Ink.Text, 20.dp, weight = 2f) }
            val shape = RoundedCornerShape(23.dp)
            androidx.compose.foundation.text.BasicTextField(
                draft, { draft = it.take(dev.localml.bugos.core.MAX_INPUT) },
                Modifier.weight(1f).clip(shape).background(Ink.Raised).border(1.dp, Ink.Line, shape).padding(horizontal = 16.dp, vertical = 12.dp),
                textStyle = Type.Body.copy(fontSize = 16.sp), maxLines = 6, cursorBrush = androidx.compose.ui.graphics.SolidColor(Ink.Lime),
                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.Sentences),
                decorationBox = { inner -> Box { if (draft.isEmpty()) Text(input.placeholder ?: "Message", style = Type.Body.copy(fontSize = 16.sp, color = Ink.Faint)); inner() } },
            )
            Box(
                Modifier.padding(start = 8.dp).size(46.dp).clip(CircleShape).background(if (ready) Ink.Lime else Ink.Raised).semantics { contentDescription = "Send" }.clickable(enabled = ready, role = Role.Button) { send() },
                contentAlignment = Alignment.Center,
            ) { if (input.busy) Spinner() else Symbol("arrow-up", if (ready) Ink.OnLime else Ink.Faint, 20.dp, weight = 2.2f) }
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
