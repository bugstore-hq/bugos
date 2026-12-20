package dev.localml.bugos.ui

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.localml.bugos.Route
import dev.localml.bugos.Ui
import dev.localml.bugos.core.AppSnapshot
import dev.localml.bugos.core.AppState
import dev.localml.bugos.core.DownloadStatus
import dev.localml.bugos.core.HostSnapshot
import dev.localml.bugos.core.recommendedFor
import kotlinx.coroutines.launch

/**
 * First-run setup for an app, generated from what its package declares: what it does, what it may
 * use, and which models it needs. Models come from the shared library, so anything another app
 * already brought is simply ticked off.
 */
@Composable
fun SetupFlow(ui: Ui, state: HostSnapshot, appId: String) {
    val app = state.apps.firstOrNull { it.id == appId }
    if (app == null) { LaunchedEffect(Unit) { ui.home() }; return }
    // Fixed at entry: granting permissions part-way through must not change which flow this is.
    val reviewed = rememberSaveable { app.state != AppState.Validated }
    // An app that is already set up comes back here only to fetch a model.
    var step by rememberSaveable { mutableStateOf(if (reviewed) 2 else 0) }
    val allowed = remember { mutableStateMapOf<String, Boolean>().apply { app.permissions.forEach { put(it.name, true) } } }
    val host = ui.app.host

    val system = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        ui.app.scope.launch { runCatching { ui.app.phone.bindCamera() } }
        ui.run { host.grant(app.id, app.permissions.map { it.name }.filter { allowed[it] == true }) }
        step = 2
    }

    Column(Modifier.fillMaxSize().background(Ink.Bg).windowInsetsPadding(WindowInsets.safeDrawing)) {
        Row(Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (step == 0 || (reviewed && step == 2)) "Cancel" else "Back", Modifier.clickableText { if (step == 0 || (reviewed && step == 2)) ui.back() else step -= 1 }.padding(8.dp), style = Type.Body.copy(color = Ink.Lime))
            Spacer(Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (i in 0..3) Box(Modifier.size(if (i == step) 18.dp else 6.dp, 6.dp).clip(CircleShape).background(if (i == step) Ink.Lime else Ink.Line))
            }
            Spacer(Modifier.weight(1f))
            Spacer(Modifier.width(64.dp))
        }
        AnimatedContent(step, Modifier.weight(1f), transitionSpec = {
            if (targetState > initialState) (slideInHorizontally { it / 3 } + fadeIn()) togetherWith (slideOutHorizontally { -it / 4 } + fadeOut())
            else (slideInHorizontally { -it / 4 } + fadeIn()) togetherWith (slideOutHorizontally { it / 3 } + fadeOut())
        }, label = "step") { current ->
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 12.dp)) {
                when (current) {
                    0 -> Welcome(app)
                    1 -> Permissions(app, allowed)
                    2 -> Models(ui, state, app)
                    else -> Ready(app)
                }
            }
        }
        Column(Modifier.padding(horizontal = 24.dp, vertical = 16.dp)) {
            when (step) {
                0 -> PressButton("Continue", modifier = Modifier.fillMaxWidth()) { step = if (app.permissions.isEmpty()) 2 else 1 }
                1 -> PressButton("Continue", modifier = Modifier.fillMaxWidth()) {
                    // Android's own prompts come first for the sensors the app was allowed.
                    val needed = buildList {
                        if (allowed["camera.capture"] == true && !ui.app.phone.granted(Manifest.permission.CAMERA)) add(Manifest.permission.CAMERA)
                        if (allowed["microphone.record"] == true && !ui.app.phone.granted(Manifest.permission.RECORD_AUDIO)) add(Manifest.permission.RECORD_AUDIO)
                    }
                    if (needed.isNotEmpty()) system.launch(needed.toTypedArray())
                    else { ui.run { host.grant(app.id, app.permissions.map { it.name }.filter { allowed[it] == true }) }; step = 2 }
                }
                2 -> {
                    val missing = app.requirements.ai.any { need -> state.models.none { need in it.capabilities } }
                    PressButton(if (missing) "Continue without it" else "Continue", if (missing) ButtonKind.Ghost else ButtonKind.Primary, Modifier.fillMaxWidth()) {
                        if (app.state == AppState.Validated) ui.run { host.grant(app.id, app.permissions.map { it.name }.filter { allowed[it] == true }) }
                        if (reviewed) ui.back() else step = 3
                    }
                }
                else -> PressButton("Open ${app.name}", modifier = Modifier.fillMaxWidth()) { ui.replace(Route.App(app.id)) }
            }
        }
    }
}

@Composable
private fun Heading(title: String, text: String) {
    Text(title, Modifier.padding(top = 8.dp), style = Type.Display.copy(fontSize = 30.sp, fontWeight = FontWeight.Bold, lineHeight = 36.sp))
    Text(text, Modifier.padding(top = 8.dp, bottom = 22.dp), style = Type.Body.copy(color = Ink.Dim))
}

@Composable
private fun Welcome(app: AppSnapshot) {
    Column(Modifier.fillMaxWidth().padding(top = 28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        AppIconTile(app.icon, app.id, 96.dp)
        Text(app.name, Modifier.padding(top = 20.dp), style = Type.Display.copy(fontSize = 34.sp, fontWeight = FontWeight.Bold))
        Text(app.description, Modifier.padding(top = 8.dp, bottom = 30.dp), style = Type.Body.copy(color = Ink.Dim), textAlign = TextAlign.Center)
    }
    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
        for (h in app.setup?.highlights.orEmpty()) Row(verticalAlignment = Alignment.Top) {
            Box(Modifier.padding(top = 3.dp).size(26.dp).clip(CircleShape).background(Ink.Lime.copy(alpha = 0.14f)), contentAlignment = Alignment.Center) { Symbol("check", Ink.Lime, 14.dp, weight = 2.6f) }
            Column(Modifier.padding(start = 14.dp)) {
                Text(h.title, style = Type.Body.copy(fontWeight = FontWeight.SemiBold, fontSize = 16.sp))
                Text(h.text, Modifier.padding(top = 2.dp), style = Type.Small.copy(fontSize = 14.sp, lineHeight = 20.sp))
            }
        }
    }
    Text("By ${app.author}  ·  Version ${app.version}", Modifier.fillMaxWidth().padding(top = 30.dp), style = Type.Small.copy(color = Ink.Faint), textAlign = TextAlign.Center)
}

@Composable
private fun Permissions(app: AppSnapshot, allowed: MutableMap<String, Boolean>) {
    Heading("What ${app.name} may use", "It can only use what you allow here. You can change any of these later in the app's settings.")
    Group {
        app.permissions.forEachIndexed { i, p ->
            if (i > 0) Hairline()
            ListRow(permissionName(p.name), subtitle = permissionDetail(p.name), trailing = { Toggle(allowed[p.name] == true, permissionName(p.name)) { allowed[p.name] = it } })
        }
    }
    Text(
        if (app.resources.networkAccess) "${app.name} asks for network access." else "${app.name} has no network access. What it captures stays on this phone.",
        Modifier.padding(horizontal = 8.dp), style = Type.Small,
    )
}

@Composable
private fun Models(ui: Ui, state: HostSnapshot, app: AppSnapshot) {
    val downloads by ui.app.models.downloads.collectAsState()
    Heading("Models for ${app.name}", "Models live in one shared library on this phone. Anything another app already brought is ready to use.")

    val needs = app.requirements.ai.map { it to true } + app.requirements.optionalAi.filter { it !in app.requirements.ai }.map { it to false }
    val runtimes by ui.app.runtimes.installed.collectAsState()
    val have = runtimes + "litert"
    val toFetch = needs.filter { (cap, _) -> state.models.none { cap in it.capabilities } }.mapNotNull { (cap, _) -> recommendedFor(cap, have) }.distinct()

    Group {
        needs.forEachIndexed { i, (cap, required) ->
            if (i > 0) Hairline()
            val provider = state.models.firstOrNull { cap in it.capabilities }
            val pick = recommendedFor(cap, have)
            val runtime = pick?.runtime?.takeIf { it !in have }?.let { ui.app.runtimes.spec(it) }
            val fetching = pick != null && downloads[pick.id]?.status?.let { it != DownloadStatus.Failed } == true
            ListRow(
                capabilityTitle(cap) + if (required) "" else "  (optional)",
                subtitle = when {
                    provider != null -> if (provider.offline) "${provider.name}, on this phone" else "${provider.name}, remote"
                    fetching -> "Downloading ${pick!!.title}…"
                    pick != null && runtime != null -> "Needs ${pick.title} and the ${runtime.name} runtime"
                    pick != null -> "Needs ${pick.title}"
                    else -> "No model for this is available on Android yet"
                },
                trailing = {
                    when {
                        provider != null -> Symbol("check", Ink.Lime, 20.dp, weight = 2.4f)
                        fetching -> Spinner()
                        pick != null -> Symbol("download", Ink.Amber, 20.dp)
                        else -> Symbol("close", Ink.Faint, 16.dp)
                    }
                },
            )
        }
    }
    if (needs.any { it.first == "text.translate" }) {
        val packs by ui.app.languages.installed.collectAsState()
        val busy by ui.app.languages.busy.collectAsState()
        // The languages the app itself offers, read from its settings.
        val wanted = app.settings.filter { it.spec.type == "choice" }.flatMap { s -> s.spec.options.map { it.value } }.filter { it in ui.app.languages.all }.distinct()
        Group("Translation languages", footer = "English is built in. Other languages are packs of about 30 MB each. Text you point at can be in any language, so add the ones you expect to meet.") {
            wanted.forEachIndexed { i, lang ->
                if (i > 0) Hairline()
                ListRow(ui.app.languages.name(lang), subtitle = if (lang in packs) "On this phone" else "About 30 MB", trailing = {
                    when {
                        lang in packs -> Symbol("check", Ink.Lime, 20.dp, weight = 2.4f)
                        lang in busy -> Spinner()
                        else -> Symbol("download", Ink.Lime, 20.dp, Modifier.clickableText { ui.app.languages.download(lang) }.padding(6.dp).size(20.dp))
                    }
                })
            }
            if (wanted.isNotEmpty()) Hairline()
            ListRow("All languages", chevron = true, onClick = { ui.open(Route.Models("languages")) })
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        for (entry in toFetch) CatalogCard(ui, entry, reason = "${app.name} uses this for ${needs.filter { (cap, _) -> cap in entry.capabilities && state.models.none { m -> cap in m.capabilities } }.joinToString(" and ") { capabilityTitle(it.first).lowercase() }}.")
    }
    Text(
        "Browse other models", Modifier.fillMaxWidth().padding(top = 18.dp).clickableText { ui.open(Route.Models("discover")) }.padding(8.dp),
        style = Type.Body.copy(color = Ink.Lime, fontSize = 15.sp), textAlign = TextAlign.Center,
    )
}

@Composable
private fun Ready(app: AppSnapshot) {
    Column(Modifier.fillMaxWidth().padding(top = 70.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(contentAlignment = Alignment.BottomEnd) {
            AppIconTile(app.icon, app.id, 96.dp)
            Box(Modifier.size(34.dp).clip(CircleShape).background(Ink.Bg).padding(3.dp).clip(CircleShape).background(Ink.Lime), contentAlignment = Alignment.Center) { Symbol("check", Ink.OnLime, 16.dp, weight = 2.8f) }
        }
        Text("${app.name} is ready", Modifier.padding(top = 24.dp), style = Type.Display.copy(fontSize = 30.sp, fontWeight = FontWeight.Bold))
        Text("You'll find its settings behind the ··· button once it's open.", Modifier.padding(top = 8.dp), style = Type.Body.copy(color = Ink.Dim), textAlign = TextAlign.Center)
    }
}
