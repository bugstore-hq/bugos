package dev.localml.bugos.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.localml.bugos.Route
import dev.localml.bugos.Ui
import dev.localml.bugos.core.CATALOG
import dev.localml.bugos.core.DownloadRequest
import dev.localml.bugos.core.HostSnapshot
import dev.localml.bugos.core.MODEL_EXTENSION
import dev.localml.bugos.core.ModelStore
import dev.localml.bugos.core.RemoteModel
import dev.localml.bugos.core.capabilitiesFor
import dev.localml.bugos.core.modelId
import dev.localml.bugos.core.runtimeForFile
import dev.localml.bugos.core.request
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val Violet = Color(0xFFB7A6FF)

/** The system Models app: the one shared library every app draws from, and the hubs that fill it. */
@Composable
fun ModelsApp(ui: Ui, state: HostSnapshot, route: Route.Models) {
    when (route.page) {
        "discover" -> Discover(ui)
        "detail" -> Detail(ui, route.source.orEmpty(), route.repo.orEmpty())
        "sources" -> Sources(ui)
        "languages" -> Languages(ui)
        "runtimes" -> Runtimes(ui, state)
        else -> Library(ui, state)
    }
}

@Composable
private fun Library(ui: Ui, state: HostSnapshot) {
    val installed by ui.app.models.installed.collectAsState()
    val downloads by ui.app.models.downloads.collectAsState()
    var confirm by remember { mutableStateOf<String?>(null) }
    fun usedBy(caps: Set<String>) = state.apps.filter { a -> (a.requirements.ai + a.requirements.optionalAi).any { it in caps } }.joinToString { it.name }

    Page("Models", onBack = { ui.back() }, backLabel = "Home") {
        Text("One library, shared by every app. A model you download once is used by all the apps that need it.", Modifier.padding(start = 4.dp, end = 4.dp, bottom = 18.dp), style = Type.Small.copy(color = Ink.Dim))

        if (downloads.isNotEmpty()) Group("Downloading") {
            downloads.values.forEachIndexed { i, d ->
                if (i > 0) Hairline()
                Column(Modifier.padding(16.dp)) {
                    Text(d.name, Modifier.padding(bottom = 10.dp), style = Type.Body.copy(fontWeight = FontWeight.Medium))
                    val entry = CATALOG.firstOrNull { it.id == d.id }
                    DownloadProgress(ui, d, retry = entry?.let { e -> { ui.download(e.request(ui.app.sources)) } })
                }
            }
        }

        Group("On this phone", footer = "${ModelStore.gb(installed.sumOf { it.size })} used by downloaded models  ·  ${ModelStore.gb(ui.app.models.freeBytes())} free") {
            state.models.forEachIndexed { i, m ->
                if (i > 0) Hairline()
                val file = installed.firstOrNull { it.id == m.id }
                val users = usedBy(m.capabilities)
                ListRow(
                    m.name,
                    subtitle = listOfNotNull(
                        m.capabilities.joinToString { capabilityTitle(it) },
                        when { file != null -> ModelStore.gb(file.size); m.offline -> "Built in"; else -> "Remote server" },
                        users.takeIf { it.isNotEmpty() }?.let { "Used by $it" },
                    ).joinToString("  ·  "),
                    leading = { RowIcon("cube", if (m.offline) Violet else Ink.Amber) },
                    trailing = if (file != null) ({
                        if (confirm == file.id) Text("Delete?", Modifier.clickableText { ui.app.models.delete(file.id); confirm = null }.padding(6.dp), style = Type.Small.copy(color = Ink.Red, fontWeight = FontWeight.SemiBold))
                        else Symbol("trash", Ink.Faint, 18.dp, Modifier.clickableText { confirm = file.id }.padding(6.dp).size(18.dp))
                    }) else null,
                )
            }
        }

        val runtimes by ui.app.runtimes.installed.collectAsState()
        val waiting = installed.filter { it.runtime != "litert" && it.runtime !in runtimes }
        if (waiting.isNotEmpty()) Group("Waiting for a runtime", footer = "These are downloaded but can't run until their runtime is installed.") {
            waiting.forEachIndexed { i, m ->
                if (i > 0) Hairline()
                ListRow(m.name, subtitle = "${ModelStore.gb(m.size)}  ·  Needs ${ui.app.runtimes.spec(m.runtime)?.name ?: m.runtime}", leading = { RowIcon("cube", Ink.Amber) }, chevron = true, onClick = { ui.open(Route.Models("runtimes")) })
            }
        }

        val suggestions = CATALOG.filter { c -> installed.none { it.id == c.id } }
        if (suggestions.isNotEmpty()) {
            Text("RECOMMENDED", Modifier.padding(start = 14.dp, bottom = 8.dp), style = Type.Label)
            Column(Modifier.padding(bottom = 22.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) { for (entry in suggestions) CatalogCard(ui, entry) }
        }

        val packs by ui.app.languages.installed.collectAsState()
        Group {
            ListRow("Translation languages", subtitle = packs.map { ui.app.languages.name(it) }.sorted().joinToString(), leading = { RowIcon("translate", Color(0xFF7FE0C8)) }, value = "${packs.size}", chevron = true, onClick = { ui.open(Route.Models("languages")) })
        }

        Group {
            ListRow(
                "Runtimes", subtitle = (listOf("LiteRT-LM") + runtimes.mapNotNull { ui.app.runtimes.spec(it)?.name }).joinToString(),
                leading = { RowIcon("spark", Color(0xFFF5C451)) }, value = "${1 + runtimes.size}", chevron = true, onClick = { ui.open(Route.Models("runtimes")) },
            )
        }

        Group("Get more") {
            ListRow("Browse model hubs", subtitle = "Hugging Face and ModelScope", leading = { RowIcon("search", Violet) }, chevron = true, onClick = { ui.open(Route.Models("discover")) })
            Hairline()
            ListRow("Sources and access", subtitle = "Access token for licensed models", leading = { RowIcon("gear", Color(0xFFA9B3AB)) }, chevron = true, onClick = { ui.open(Route.Models("sources")) })
        }
    }
}

@Composable
private fun Discover(ui: Ui) {
    var source by rememberSaveable { mutableStateOf("huggingface") }
    var format by rememberSaveable { mutableStateOf("litert") }
    val runtimes by ui.app.runtimes.installed.collectAsState()
    var query by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf<List<RemoteModel>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val offline = ui.app.host.state.collectAsState().value.offlineMode

    LaunchedEffect(source, query, format) {
        results = null; error = null
        delay(350) // wait for typing to settle
        try { results = ui.app.sources.first { it.id == source }.search(query, format) }
        catch (e: Exception) { error = (e as? dev.localml.bugos.core.HubException)?.message ?: "Couldn't reach ${ui.app.sources.first { it.id == source }.name}. Check your connection." }
    }

    Page("Browse", onBack = { ui.back() }, backLabel = "Models") {
        Row(Modifier.padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) { for (s in ui.app.sources) Chip(s.name, s.id == source) { source = s.id } }
        Field(query, "Search models", KeyboardType.Text, Modifier.padding(bottom = 10.dp)) { query = it }
        Row(Modifier.padding(bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Chip("LiteRT-LM", format == "litert") { format = "litert" }
            Chip("GGUF", format == "llamacpp") { format = "llamacpp" }
        }
        if (format == "llamacpp" && "llamacpp" !in runtimes) Group(footer = "GGUF models run on llama.cpp, which isn't part of Bug. You can browse now and install it when you want to run one.") {
            ListRow("llama.cpp isn't installed", titleColor = Ink.Amber, chevron = true, onClick = { ui.open(Route.Models("runtimes")) })
        }
        Text(
            (if (format == "litert") "LiteRT-LM models run on the runtime built into Bug." else "GGUF models run on llama.cpp. Smaller ones, up to about 4 GB, suit a phone.") +
                if (offline) " Browsing and downloading use the internet; offline mode only governs how apps run." else "",
            Modifier.padding(start = 4.dp, end = 4.dp, bottom = 18.dp), style = Type.Small.copy(fontSize = 12.sp, color = Ink.Faint),
        )
        when {
            error != null -> Group { ListRow(error!!, titleColor = Ink.Amber) }
            results == null -> Row(Modifier.fillMaxWidth().padding(30.dp), horizontalArrangement = Arrangement.Center) { Spinner() }
            results!!.isEmpty() -> Group { ListRow("No models found", titleColor = Ink.Dim) }
            else -> Group {
                results!!.forEachIndexed { i, m ->
                    if (i > 0) Hairline()
                    ListRow(
                        m.name,
                        subtitle = listOfNotNull(m.author, m.license, m.downloads?.let { "${compact(it)} downloads" }, "Needs sign-in".takeIf { m.gated }).joinToString("  ·  "),
                        chevron = true, onClick = { ui.open(Route.Models("detail", m.source, m.repo)) },
                    )
                }
            }
        }
    }
}

private fun compact(n: Long) = when { n >= 1_000_000 -> "%.1fM".format(n / 1e6); n >= 1_000 -> "%.0fk".format(n / 1e3); else -> "$n" }

@Composable
private fun Detail(ui: Ui, sourceId: String, repo: String) {
    val source = ui.app.sources.firstOrNull { it.id == sourceId }
    var model by remember { mutableStateOf<RemoteModel?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val downloads by ui.app.models.downloads.collectAsState()
    val installed by ui.app.models.installed.collectAsState()
    val token by ui.app.hubToken.collectAsState()

    LaunchedEffect(sourceId, repo) {
        try { model = source!!.details(repo) } catch (e: Exception) { error = (e as? dev.localml.bugos.core.HubException)?.message ?: "Couldn't load this model. Check your connection." }
    }

    Page(repo.substringAfterLast('/'), onBack = { ui.back() }, backLabel = "Browse") {
        val m = model
        when {
            error != null -> Group { ListRow(error!!, titleColor = Ink.Amber) }
            m == null -> Row(Modifier.fillMaxWidth().padding(30.dp), horizontalArrangement = Arrangement.Center) { Spinner() }
            else -> {
                val runtimes by ui.app.runtimes.installed.collectAsState()
                val needs = m.files.mapNotNull { runtimeForFile(it.name) }.firstOrNull()?.takeIf { it != "litert" && it !in runtimes }?.let { ui.app.runtimes.spec(it) }
                val caps = capabilitiesFor(m.files.firstOrNull()?.name ?: repo, vision = m.companions.isNotEmpty())
                Group {
                    ListRow("Publisher", value = m.author)
                    Hairline(); ListRow("From", value = source?.name)
                    m.license?.let { Hairline(); ListRow("Licence", value = it) }
                    Hairline(); ListRow("Can be used for", subtitle = caps.joinToString { capabilityTitle(it) })
                }
                if (m.gated && token.isBlank()) Group(footer = "Accept the model's licence on ${source?.name}, then add your access token so the download is allowed.") {
                    ListRow("This model needs sign-in", titleColor = Ink.Amber, chevron = true, onClick = { ui.open(Route.Models("sources")) })
                }
                if (needs != null) Group(footer = "${needs.name} isn't part of Bug. You can download the model now, but it won't run until you install ${needs.name}.") {
                    ListRow("Needs ${needs.name}", titleColor = Ink.Amber, chevron = true, onClick = { ui.open(Route.Models("runtimes")) })
                }
                if (m.files.isEmpty()) Group(footer = "Bug runs LiteRT-LM ($MODEL_EXTENSION) models, and GGUF models with llama.cpp. This repository has neither.") { ListRow("Nothing here can run on this phone", titleColor = Ink.Dim) }
                else Group("Files", footer = if (m.files.any { it.name.endsWith(".gguf", true) }) "The first file is a good balance of size and quality. Larger files are more accurate and slower." + (if (m.companions.isNotEmpty()) " The part that lets the model see images is downloaded with it." else "") else "The first file is the general build. Others are compiled for one chip and only run on phones that have it.") {
                    val ordered = listOfNotNull(m.defaultFile) + m.files.filter { it != m.defaultFile }
                    ordered.forEachIndexed { i, f ->
                        if (i > 0) Hairline()
                        val id = modelId(m.source, m.repo, f.name)
                        val d = downloads[id]
                        val companion = m.companionFor(f)
                        val request = DownloadRequest(m.source, m.repo, f, f.name.substringAfterLast('/').substringBeforeLast('.'), caps, m.license, extras = companion?.let { mapOf("mmproj" to it) }.orEmpty())
                        Column {
                            ListRow(
                                f.name, subtitle = ModelStore.gb(request.totalSize) + if (i == 0) "  ·  Recommended" else "",
                                trailing = {
                                    when {
                                        installed.any { it.id == id } -> Symbol("check", Ink.Lime, 20.dp, weight = 2.4f)
                                        d == null -> Symbol("download", Ink.Lime, 20.dp, Modifier.clickableText { ui.download(request) }.padding(6.dp).size(20.dp))
                                        else -> {}
                                    }
                                },
                            )
                            if (d != null) Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp)) { DownloadProgress(ui, d) { ui.download(request) } }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Sources(ui: Ui) {
    val saved by ui.app.hubToken.collectAsState()
    var token by rememberSaveable(saved) { mutableStateOf(saved) }
    Page("Sources", onBack = { ui.back() }, backLabel = "Models") {
        Group("Hubs", footer = "Models are downloaded straight from the hub to this phone and checked against the hub's checksum before they are added to the library.") {
            ui.app.sources.forEachIndexed { i, s -> if (i > 0) Hairline(); ListRow(s.name, subtitle = s.host, value = "On") }
        }
        Group("Hugging Face access token", footer = "Only needed for models that ask you to accept a licence. Create a read token in your Hugging Face settings. It is stored on this phone and sent only to huggingface.co.") {
            Column(Modifier.padding(16.dp)) {
                Field(token, "hf_…", KeyboardType.Password) { token = it }
                Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    PressButton("Save", modifier = Modifier.weight(1f), enabled = token.trim() != saved) { ui.app.setHubToken(token); ui.banner = if (token.isBlank()) "Token removed" else "Token saved" }
                    if (saved.isNotBlank()) PressButton("Remove", ButtonKind.Ghost, Modifier.weight(1f)) { ui.app.setHubToken("") }
                }
            }
        }
        Group("Formats") {
            ListRow("LiteRT-LM", subtitle = "$MODEL_EXTENSION files, on the built-in runtime", value = "Supported")
            Hairline()
            ListRow("GGUF", subtitle = "Needs the llama.cpp runtime", chevron = true, onClick = { ui.open(Route.Models("runtimes")) })
            Hairline()
            ListRow("ONNX", subtitle = "Whisper speech-to-text, needs ONNX Runtime", chevron = true, onClick = { ui.open(Route.Models("runtimes")) })
        }
    }
}

@Composable
private fun Languages(ui: Ui) {
    val packs = ui.app.languages
    val installed by packs.installed.collectAsState()
    val busy by packs.busy.collectAsState()
    val error by packs.error.collectAsState()
    LaunchedEffect(Unit) { packs.refresh() }
    @Composable
    fun row(lang: String) = ListRow(
        packs.name(lang), subtitle = if (lang == "en") "Built in" else if (lang in installed) "On this phone" else "About 30 MB",
        trailing = {
            when {
                lang in busy -> Spinner()
                lang == "en" -> Symbol("check", Ink.Lime, 20.dp, weight = 2.4f)
                lang in installed -> Symbol("trash", Ink.Faint, 18.dp, Modifier.clickableText { packs.delete(lang) }.padding(6.dp).size(18.dp))
                else -> Symbol("download", Ink.Lime, 20.dp, Modifier.clickableText { packs.download(lang) }.padding(6.dp).size(20.dp))
            }
        },
    )
    Page("Languages", onBack = { ui.back() }, backLabel = "Models") {
        Text("Translation runs on this phone. Each language is a small pack that downloads once and is shared by every app that translates.", Modifier.padding(start = 4.dp, end = 4.dp, bottom = 18.dp), style = Type.Small.copy(color = Ink.Dim))
        error?.let { Group { ListRow(it, titleColor = Ink.Red) } }
        Group("On this phone") { installed.sortedBy { packs.name(it) }.forEachIndexed { i, lang -> if (i > 0) Hairline(); row(lang) } }
        Group("Available") { packs.all.filter { it !in installed }.forEachIndexed { i, lang -> if (i > 0) Hairline(); row(lang) } }
    }
}

@Composable
private fun Runtimes(ui: Ui, state: HostSnapshot) {
    val installed by ui.app.runtimes.installed.collectAsState()
    val models by ui.app.models.installed.collectAsState()
    var confirm by remember { mutableStateOf<String?>(null) }
    val checks = remember { androidx.compose.runtime.mutableStateMapOf<String, Pair<Boolean, String>>() }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    fun check(id: String) { scope.launch {
        checks[id] = true to "Checking…"
        checks[id] = try {
            if (id == "llamacpp") {
                val version = ui.app.llama.check()
                val gpus = ui.app.llama.devices()
                true to "Works on this phone  ·  version $version  ·  " + if (gpus.isEmpty()) "runs on the CPU" else "uses the GPU (${gpus.joinToString { it.substringBefore(" (").substringAfter(": ") }})"
            } else if (id == dev.localml.bugos.core.SEARCH_RUNTIME) true to "Works on this phone  ·  ${ui.app.search.check()}  ·  starts when an app first searches"
            else true to "Works on this phone  ·  version ${ui.app.whisper.check()}  ·  runs on the CPU"
        } catch (e: Exception) { false to (e.message ?: "It did not start.") }
        dev.localml.bugos.BugLog.write("runtimes", "$id check: ${checks[id]}")
    } }
    // A runtime is checked as soon as it is installed, so a phone that cannot run it says so straight away.
    val changed by ui.app.runtimes.changed.collectAsState()
    LaunchedEffect(installed, changed) { for (id in installed) check(id) }
    Page("Runtimes", onBack = { ui.back() }, backLabel = "Models") {
        Text(
            "A runtime is an engine Bug can use: most run a kind of model, one runs web search. One is built into Bug. The others are not part of the app: each is downloaded only if you install it here, is checked against a known checksum, and can be removed at any time.",
            Modifier.padding(start = 4.dp, end = 4.dp, bottom = 18.dp), style = Type.Small.copy(color = Ink.Dim),
        )
        Group("Built in") {
            ListRow("LiteRT-LM", subtitle = "Google  ·  runs $MODEL_EXTENSION models on the GPU or CPU", leading = { RowIcon("spark", Color(0xFFF5C451)) }, value = "Included")
        }
        Text("OPTIONAL", Modifier.padding(start = 14.dp, bottom = 8.dp), style = Type.Label)
        Column(Modifier.padding(bottom = 22.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            for (spec in ui.app.runtimes.specs) Panel {
                val have = spec.id in installed
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconTile("spark", if (have) Ink.Lime else Violet, 44.dp)
                    Column(Modifier.padding(start = 12.dp).weight(1f)) {
                        Text(spec.name, style = Type.Title)
                        Text("${spec.publisher}  ·  ${spec.version}  ·  ${spec.license} licence", style = Type.Small)
                    }
                    if (have) Symbol("check", Ink.Lime, 22.dp, weight = 2.4f)
                }
                Text(spec.summary, Modifier.padding(top = 12.dp), style = Type.Small.copy(color = Ink.Text))
                Text("Adds: ${spec.adds}", Modifier.padding(top = 6.dp), style = Type.Small)
                Text("Chosen for this phone: ${spec.variantName}", Modifier.padding(top = 6.dp), style = Type.Small)
                Text("From ${java.net.URL(spec.url).host}  ·  ${ModelStore.gb(spec.size)} download, about ${ModelStore.gb(spec.installedSize)} installed", Modifier.padding(top = 6.dp), style = Type.Small.copy(fontSize = 12.sp, color = Ink.Faint))
                Column(Modifier.padding(top = 14.dp)) {
                    val better = have && remember(changed) { ui.app.runtimes.upgradable(spec.id) }
                    if (!have) RuntimeInstall(ui, spec)
                    else {
                        if (better) {
                            Text("A better build for this phone is available: ${spec.variantName}. The current one keeps working until the new one is ready.", Modifier.padding(bottom = 12.dp), style = Type.Small.copy(color = Ink.Amber))
                            Column(Modifier.padding(bottom = 12.dp)) { RuntimeInstall(ui, spec) }
                        }
                        val users = models.count { it.runtime == spec.id }
                        Text("Installed  ·  ${ModelStore.gb(ui.app.runtimes.usedBytes(spec.id))}" + if (users > 0) "  ·  $users model${if (users == 1) "" else "s"} use it" else "", style = Type.Small.copy(color = Ink.Lime))
                        checks[spec.id]?.let { (ok, text) -> Text(text, Modifier.padding(top = 6.dp), style = Type.Small.copy(color = if (ok) Ink.Dim else Ink.Red)) }
                        if (confirm == spec.id) Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            PressButton("Remove", ButtonKind.Ghost, Modifier.weight(1f)) { confirm = null; ui.run { when (spec.id) { "llamacpp" -> ui.app.llama.unload(); dev.localml.bugos.core.SEARCH_RUNTIME -> ui.app.search.stop(); else -> ui.app.whisper.unload() }; ui.app.runtimes.remove(spec.id) } }
                            PressButton("Keep", modifier = Modifier.weight(1f)) { confirm = null }
                        } else Text(
                            "Remove", Modifier.padding(top = 12.dp).clickableText { confirm = spec.id }, style = Type.Small.copy(color = Ink.Red, fontWeight = FontWeight.SemiBold),
                        )
                        if (confirm == spec.id && users > 0) Text("Its models stay downloaded but stop working until it is installed again.", Modifier.padding(top = 8.dp), style = Type.Small)
                    }
                }
            }
        }
    }
}
