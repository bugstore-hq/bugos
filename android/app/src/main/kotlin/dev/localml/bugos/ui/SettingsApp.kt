package dev.localml.bugos.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.localml.bugos.BuildConfig
import dev.localml.bugos.ModelServer
import dev.localml.bugos.ModelServerBackend
import dev.localml.bugos.Route
import dev.localml.bugos.Ui
import dev.localml.bugos.unloadModels
import dev.localml.bugos.core.AppSnapshot
import dev.localml.bugos.core.AppState
import dev.localml.bugos.core.HostSnapshot
import dev.localml.bugos.core.PROTOCOL_VERSION
import dev.localml.bugos.core.PackageReview
import dev.localml.bugos.core.SDK_VERSION
import dev.localml.bugos.core.SettingValue
import dev.localml.bugos.core.Trust
import kotlinx.serialization.json.JsonPrimitive

/** The system Settings app. Each installed app also has its page here, with its own settings. */
@Composable
fun SettingsApp(ui: Ui, state: HostSnapshot, route: Route.Settings) {
    when (route.page) {
        "app" -> AppPage(ui, state, route.appId.orEmpty())
        "privacy" -> PrivacyPage(ui, state)
        "search" -> SearchPage(ui, state)
        "devices" -> DevicesPage(ui, state)
        "developer" -> DeveloperPage(ui)
        "package" -> PackagePage(ui)
        "about" -> AboutPage(ui, state)
        else -> Root(ui, state)
    }
}

@Composable
private fun Root(ui: Ui, state: HostSnapshot) {
    Page("Settings", onBack = { ui.back() }, backLabel = "Home") {
        Group(footer = "With offline mode on, only models stored on this phone are used. Anything remote is refused rather than used quietly.") {
            ListRow("Offline mode", leading = { RowIcon("wifi-off", Ink.Lime) }, trailing = { Toggle(state.offlineMode, "Offline mode") { ui.app.setOfflineMode(it) } })
        }
        Group {
            ListRow("Privacy", leading = { RowIcon("shield", Color(0xFF7FE0C8)) }, chevron = true, onClick = { ui.open(Route.Settings("privacy")) })
            Hairline()
            ListRow("Web search", leading = { RowIcon("search", Color(0xFF8FB8FF)) }, value = if (state.searchUrl.isNotEmpty()) "On" else if (dev.localml.bugos.core.SEARCH_RUNTIME in ui.app.runtimes.installed.collectAsState().value) "On this phone" else "Not set up", chevron = true, onClick = { ui.open(Route.Settings("search")) })
            Hairline()
            ListRow("Models", leading = { RowIcon("cube", Color(0xFFB7A6FF)) }, value = "${state.models.size}", chevron = true, onClick = { ui.open(Route.Models()) })
            Hairline()
            ListRow("Devices", leading = { RowIcon("phone", Color(0xFFF5C451)) }, value = "${state.devices.count { it.connected }}", chevron = true, onClick = { ui.open(Route.Settings("devices")) })
        }
        Group("Apps") {
            state.apps.forEachIndexed { i, app ->
                if (i > 0) Hairline()
                ListRow(app.name, leading = { AppIconTile(app.icon, app.id, 30.dp) }, value = if (app.state == AppState.Validated) "Not set up" else null, chevron = true, onClick = { ui.open(Route.Settings("app", app.id)) })
            }
            if (state.apps.isEmpty()) ListRow("No apps installed", titleColor = Ink.Dim)
        }
        Group(footer = "Apps come as .bug files. Choosing a newer version of an app you have updates it and keeps its data. Bug itself does not need reinstalling.") {
            ListRow("Add or update an app", leading = { RowIcon("download", Ink.Lime) }, chevron = true, onClick = { ui.pickPackage() })
        }
        Group {
            ListRow("Developer", leading = { RowIcon("code", Color(0xFFA9B3AB)) }, chevron = true, onClick = { ui.open(Route.Settings("developer")) })
            Hairline()
            ListRow("About", leading = { RowIcon("info", Color(0xFFA9B3AB)) }, chevron = true, onClick = { ui.open(Route.Settings("about")) })
        }
    }
}

// ----- a package waiting for the user's go-ahead ---------------------------------------------------

/** Where apps' web searches go. Bug has no search service of its own, so the user points it at one. */
@Composable
private fun SearchPage(ui: Ui, state: HostSnapshot) {
    var draft by rememberSaveable { mutableStateOf(state.searchUrl) }
    var problem by rememberSaveable { mutableStateOf<String?>(null) }
    val runtimes by ui.app.runtimes.installed.collectAsState()
    val onDevice = dev.localml.bugos.core.SEARCH_RUNTIME in runtimes
    Page("Web search", onBack = { ui.back() }, backLabel = "Settings") {
        Group("On this phone", footer = if (onDevice) "Searches run on this phone and go straight from it to public search sites. It is used whenever no address is set below. It says honestly what it is, so some sites will not answer it."
            else "An optional runtime that runs the SearXNG search engine on this phone, with no server or account. About 21 MB to download.") {
            ListRow(if (onDevice) "On-device search is installed" else "Get on-device search", leading = { RowIcon("search", if (onDevice) Ink.Lime else Color(0xFF8FB8FF)) }, chevron = true, onClick = { ui.open(Route.Models("runtimes")) })
        }
        Group("Search service", footer = "The address of a SearXNG server, yours or one you trust, with JSON results switched on. Apps you allow to use the network can search through it; the searches go to that server and nowhere else. Leave it empty to use on-device search, or for no web search if that is not installed.") {
            Column(Modifier.padding(14.dp)) {
                Field(draft, "https://search.example.org", KeyboardType.Uri) { draft = it; problem = null }
                problem?.let { Text(it, Modifier.padding(top = 8.dp), style = Type.Small.copy(color = Ink.Red)) }
            }
        }
        if (draft.trim().trimEnd('/') != state.searchUrl) Column(Modifier.padding(16.dp)) {
            PressButton(if (draft.isBlank()) "Turn web search off" else "Save", modifier = Modifier.fillMaxWidth()) {
                ui.run { try { ui.app.setSearchUrl(draft) } catch (e: dev.localml.bugos.core.BugOSException) { problem = e.message } }
            }
        }
        if (state.searchUrl.isNotEmpty() && state.offlineMode) Text("Offline mode is on, so apps cannot search until you turn it off.", Modifier.padding(horizontal = 20.dp), style = Type.Small.copy(color = Ink.Amber))
    }
}

@Composable
private fun PackagePage(ui: Ui) {
    val pending = ui.pendingPackage
    if (pending == null) { LaunchedEffect(Unit) { ui.back() }; return }
    val (bytes, review) = pending
    val m = review.manifest
    val update = review.installed != null
    Page(if (update) "Update app" else "Add app", onBack = { ui.pendingPackage = null; ui.back() }) {
        Group {
            ListRow(m.name, leading = { AppIconTile(m.icon, m.id, 30.dp) }, value = m.author)
            Hairline(); ListRow("Version", value = if (update) "${review.installed}  →  ${m.version}" else m.version)
            Hairline(); ListRow("Signature", value = when (review.trust) { Trust.Trusted -> "Verified"; Trust.Untrusted -> "Unknown signer"; Trust.Unsigned -> "Unsigned" })
        }
        if (review.newPermissions.isNotEmpty()) Group(if (update) "New in this version" else "It will ask for", footer = "You review these before the app runs.") {
            review.newPermissions.forEachIndexed { i, p -> if (i > 0) Hairline(); ListRow(permissionName(p), subtitle = permissionDetail(p)) }
        }
        val note = review.problem ?: when (review.kind) {
            PackageReview.Kind.Reinstall -> "This is the version already on this phone. Installing it again changes nothing you have saved."
            PackageReview.Kind.Downgrade -> "This is older than the version on this phone. Developer mode allows it."
            PackageReview.Kind.Update -> "Your settings and saved data in ${m.name} are kept."
            PackageReview.Kind.New -> null
        }
        if (note != null) Text(note, Modifier.padding(horizontal = 20.dp, vertical = 4.dp), style = Type.Small.copy(color = if (review.problem != null) Ink.Red else Ink.Dim))
        if (review.problem == null) Column(Modifier.padding(16.dp)) {
            PressButton(if (update) "Update ${m.name}" else "Add ${m.name}", modifier = Modifier.fillMaxWidth()) {
                ui.run {
                    ui.app.host.installApp(bytes)
                    ui.pendingPackage = null
                    ui.banner = if (update) "${m.name} is now ${m.version}" else "${m.name} added"
                    ui.back()
                }
            }
        }
    }
}

// ----- one app ------------------------------------------------------------------------------------

@Composable
private fun AppPage(ui: Ui, state: HostSnapshot, appId: String) {
    val app = state.apps.firstOrNull { it.id == appId }
    if (app == null) { LaunchedEffect(Unit) { ui.back() }; return }
    val host = ui.app.host
    val (label, color) = stateLabel(app)
    Page(app.name, onBack = { ui.back() }) {
        Row(Modifier.padding(start = 4.dp, bottom = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            AppIconTile(app.icon, app.id, 60.dp)
            Column(Modifier.padding(start = 14.dp)) {
                Text(app.description, style = Type.Small)
                Row(Modifier.padding(top = 8.dp)) { Pill(label, color, dot = true) }
            }
        }
        if (app.state == AppState.Validated) Group { ListRow("Set up ${app.name}", titleColor = Ink.Lime, chevron = true, onClick = { ui.open(Route.Setup(app.id)) }) }
        if (app.error != null) Group(footer = app.error) { ListRow("Open again", titleColor = Ink.Lime, onClick = { ui.run { host.startApp(app.id) } }) }

        if (app.settings.isNotEmpty()) Group("${app.name} settings") {
            app.settings.forEachIndexed { i, s -> if (i > 0) Hairline(); SettingRow(ui, app, s) }
        }

        if (app.permissions.isNotEmpty()) Group("Allow ${app.name} to use", footer = "Changes apply immediately, even while the app is running.") {
            app.permissions.forEachIndexed { i, p ->
                if (i > 0) Hairline()
                ListRow(permissionName(p.name), subtitle = permissionDetail(p.name), trailing = {
                    Toggle(p.granted, permissionName(p.name)) { on -> ui.run { if (on) host.grant(app.id, listOf(p.name)) else host.revoke(app.id, p.name) } }
                })
            }
        }

        val needs = app.requirements.ai + app.requirements.optionalAi.filter { it !in app.requirements.ai }
        if (needs.isNotEmpty()) Group("Models", footer = "Models are shared. ${app.name} uses whichever model in the library provides each ability.") {
            needs.forEachIndexed { i, cap ->
                if (i > 0) Hairline()
                val provider = state.models.firstOrNull { cap in it.capabilities }
                ListRow(capabilityTitle(cap), value = provider?.name ?: "None", chevron = provider == null, onClick = if (provider == null) ({ ui.open(Route.Setup(app.id)) }) else null)
            }
        }

        Group {
            ListRow("Version", value = app.version)
            Hairline(); ListRow("Developer", value = app.author)
            Hairline(); ListRow("Signature", value = when (app.trust) { Trust.Trusted -> "Verified"; Trust.Untrusted -> "Unknown signer"; Trust.Unsigned -> "Unsigned" })
            Hairline(); ListRow("Saved data", value = if (app.storageBytes <= 2) "None" else "${app.storageBytes} bytes")
            Hairline(); ListRow("Memory limit", value = "${app.resources.memoryMB} MB")
        }
        Group {
            if (app.state == AppState.Running) { ListRow("Stop ${app.name}", onClick = { ui.run { host.stopApp(app.id) } }); Hairline() }
            ListRow("Run setup again", onClick = { ui.open(Route.Setup(app.id)) })
            Hairline()
            ListRow("Remove ${app.name}", titleColor = Ink.Red, onClick = { ui.run { host.uninstallApp(app.id) }; ui.home() })
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingRow(ui: Ui, app: AppSnapshot, s: SettingValue) {
    val host = ui.app.host
    val current = (s.value as? JsonPrimitive)?.content.orEmpty()
    when (s.spec.type) {
        "toggle" -> ListRow(s.spec.label, subtitle = s.spec.description, trailing = { Toggle(current == "true", s.spec.label) { ui.run { host.setSetting(app.id, s.spec.key, JsonPrimitive(it)) } } })
        "choice" -> Column(Modifier.padding(horizontal = 16.dp, vertical = 13.dp)) {
            Text(s.spec.label, style = Type.Body.copy(fontSize = 16.sp))
            s.spec.description?.let { Text(it, style = Type.Small) }
            FlowRow(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (o in s.spec.options) Chip(o.label, o.value == current) { ui.run { host.setSetting(app.id, s.spec.key, JsonPrimitive(o.value)) } }
            }
        }
        else -> Column(Modifier.padding(horizontal = 16.dp, vertical = 13.dp)) {
            Text(s.spec.label, style = Type.Body.copy(fontSize = 16.sp))
            s.spec.description?.let { Text(it, style = Type.Small) }
            var text by rememberSaveable(s.spec.key) { mutableStateOf(current) }
            Field(text, s.spec.placeholder ?: "", KeyboardType.Text, Modifier.padding(top = 10.dp)) { text = it; ui.run { host.setSetting(app.id, s.spec.key, JsonPrimitive(it)) } }
        }
    }
}


// ----- privacy ------------------------------------------------------------------------------------

@Composable
private fun PrivacyPage(ui: Ui, state: HostSnapshot) {
    val names = state.apps.associate { it.id to it.name }
    val deviceNames = state.devices.associate { it.info.deviceId to it.info.name }
    val recording = state.devices.filter { it.recording }
    Page("Privacy", onBack = { ui.back() }) {
        Group(footer = "The camera and microphone turn on only while an app you allowed is capturing.") {
            ListRow(
                if (recording.isEmpty()) "Camera and microphone are idle" else "Capturing on ${recording.joinToString { it.info.name }}",
                leading = { Box(Modifier.size(10.dp).clip(CircleShape).background(if (recording.isEmpty()) Ink.Lime else Ink.Red)) },
            )
        }
        Group(footer = "Stops every app and any model that is running, immediately.") {
            ListRow("Stop everything", titleColor = Ink.Red, onClick = { ui.app.phone.stopSpeaking(); ui.run { ui.app.host.emergencyStop(); ui.app.unloadModels() } })
        }
        Group("Recent activity") {
            if (state.activity.isEmpty()) ListRow("Nothing yet", subtitle = "Photos, recordings, speech and model runs appear here.", titleColor = Ink.Dim)
            state.activity.asReversed().take(25).forEachIndexed { i, a ->
                if (i > 0) Hairline()
                val what = when (a.kind) { "camera" -> "took a photo"; "microphone" -> "recorded audio"; "speak" -> "spoke"; "inference" -> "ran a model"; else -> a.kind }
                ListRow("${names[a.appId] ?: a.appId} $what", subtitle = listOfNotNull(time(a.ts), a.deviceId?.let { deviceNames[it] ?: it }, a.detail).joinToString("  ·  "))
            }
        }
        Group("Permission history") {
            if (state.audit.isEmpty()) ListRow("No changes yet", titleColor = Ink.Dim)
            state.audit.asReversed().take(25).forEachIndexed { i, e ->
                if (i > 0) Hairline()
                ListRow("${names[e.appId] ?: e.appId}: ${permissionName(e.permission)}", subtitle = "${e.action}  ·  ${time(e.ts)}", titleColor = if (e.action.startsWith("den")) Ink.Red else Ink.Text)
            }
        }
    }
}

@Composable
private fun DevicesPage(ui: Ui, state: HostSnapshot) {
    Page("Devices", onBack = { ui.back() }) {
        Group(footer = "Apps use whichever connected device has what they need. Pairing a Beetle over Bluetooth is not available in this version, so apps use this phone's camera, microphone and speaker.") {
            state.devices.forEachIndexed { i, d ->
                if (i > 0) Hairline()
                ListRow(d.info.name, subtitle = "${d.info.model}  ·  ${d.info.firmwareVersion}  ·  battery ${d.info.battery.level}%", leading = { RowIcon("phone", Color(0xFFF5C451)) }, value = if (d.connected) "Connected" else "Offline")
            }
        }
    }
}

@Composable
private fun DeveloperPage(ui: Ui) {
    val developer by ui.app.developerMode.collectAsState()
    val saved by ui.app.modelServer.collectAsState()
    var endpoint by rememberSaveable(saved) { mutableStateOf(saved?.endpoint ?: "") }
    var model by rememberSaveable(saved) { mutableStateOf(saved?.model ?: "") }
    Page("Developer", onBack = { ui.back() }) {
        Group(footer = "Lets you install apps that are unsigned or signed by an unknown key. Apps share one process in this version, so only turn this on for apps you wrote or trust.") {
            ListRow("Developer mode", trailing = { Toggle(developer, "Developer mode") { ui.app.setDeveloperMode(it) } })
        }
        Group(
            "Model server",
            footer = "Use an OpenAI-compatible server (llama.cpp, Ollama) instead of a model in the library. A server on this phone counts as on-device; one elsewhere is remote, receives the photos and text apps send, and only works with offline mode off.",
        ) {
            Column(Modifier.padding(16.dp)) {
                Field(endpoint, "http://127.0.0.1:8080/v1", KeyboardType.Uri) { endpoint = it }
                Field(model, "Model name", KeyboardType.Text, Modifier.padding(top = 8.dp)) { model = it }
                if (endpoint.isNotBlank()) Text(
                    if (ModelServerBackend.isOnDevice(endpoint.trim())) "On this phone: works in offline mode." else "Remote: what apps send leaves this phone.",
                    Modifier.padding(top = 8.dp), style = Type.Small.copy(color = if (ModelServerBackend.isOnDevice(endpoint.trim())) Ink.Lime else Ink.Amber),
                )
                Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    val valid = endpoint.trim().startsWith("http") && model.isNotBlank()
                    PressButton("Save", modifier = Modifier.weight(1f), enabled = valid) { if (valid) { ui.app.setModelServer(ModelServer(endpoint.trim(), model.trim())); ui.banner = "Model server saved" } }
                    if (saved != null) PressButton("Remove", ButtonKind.Ghost, Modifier.weight(1f)) { ui.app.setModelServer(null) }
                }
            }
        }
    }
}

@Composable
private fun AboutPage(ui: Ui, state: HostSnapshot) {
    Page("About", onBack = { ui.back() }) {
        Group {
            ListRow("Name", value = "Bug")
            Hairline(); ListRow("Version", value = BuildConfig.VERSION_NAME)
            Hairline(); ListRow("System", value = "BugOS, SDK $SDK_VERSION")
            Hairline(); ListRow("Device protocol", value = PROTOCOL_VERSION)
            Hairline(); ListRow("Model runtimes", value = (listOf("LiteRT-LM${ui.app.gemma.accelerator?.let { " ($it)" }.orEmpty()}") + ui.app.runtimes.installed.collectAsState().value.mapNotNull { ui.app.runtimes.spec(it)?.let { r -> "${r.name} ${r.version}${if (r.id == "llamacpp") ui.app.llama.accelerator?.let { a -> " ($a)" }.orEmpty() else ""}" } }).joinToString())
            Hairline(); ListRow("Apps installed", value = "${state.apps.size}")
        }
    }
}

@Composable
fun Field(value: String, hint: String, type: KeyboardType, modifier: Modifier = Modifier, onChange: (String) -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    BasicTextField(
        value, onChange, modifier.fillMaxWidth().clip(shape).background(Ink.Raised).border(1.dp, Ink.Line, shape).padding(horizontal = 14.dp, vertical = 13.dp),
        textStyle = Type.Body, singleLine = true, cursorBrush = SolidColor(Ink.Lime), keyboardOptions = KeyboardOptions(keyboardType = type, autoCorrectEnabled = false),
        decorationBox = { inner -> Box { if (value.isEmpty()) Text(hint, style = Type.Body.copy(color = Ink.Faint)); inner() } },
    )
}
