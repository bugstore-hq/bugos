package dev.localml.bugos.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.localml.bugos.Route
import dev.localml.bugos.Ui
import dev.localml.bugos.core.AppIcon
import dev.localml.bugos.core.AppState
import dev.localml.bugos.core.AppUpdate
import dev.localml.bugos.core.HostSnapshot
import dev.localml.bugos.core.RepoApp
import dev.localml.bugos.core.StoreState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Bugstore: the catalogue of apps from the repositories the user has added. */
@Composable
fun StoreApp(ui: Ui, state: HostSnapshot, route: Route.Store) {
    val store by ui.app.store.state.collectAsState()
    when (route.page) {
        "app" -> Detail(ui, state, store, route.appId.orEmpty())
        else -> Catalogue(ui, state, store)
    }
}

private fun icon(app: RepoApp) = app.icon?.let { AppIcon(it.symbol, it.color ?: "") }
private val day = SimpleDateFormat("d MMM yyyy", Locale.getDefault())
private fun ago(ts: Long): String {
    val minutes = (System.currentTimeMillis() - ts) / 60_000
    return when { ts == 0L -> "never"; minutes < 2 -> "just now"; minutes < 60 -> "$minutes minutes ago"; minutes < 48 * 60 -> "${minutes / 60} hours ago"; else -> day.format(Date(ts)) }
}
private fun size(bytes: Long) = if (bytes >= 1024 * 1024) "%.1f MB".format(bytes / 1048576.0) else "${(bytes + 1023) / 1024} KB"

private fun update(ui: Ui, u: AppUpdate) = ui.run {
    ui.app.store.install(u.app.id)
    ui.banner = if (u.quiet) "${u.app.name} is now ${u.to.version}" else "${u.app.name} ${u.to.version} is installed. Review its new permissions to use it."
}

@Composable
private fun Catalogue(ui: Ui, state: HostSnapshot, store: StoreState) {
    var query by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf<String?>(null) }
    val updates = store.updates(state.apps)
    // Opening the store looks for news, unless it just did.
    LaunchedEffect(Unit) { if (store.repos.isNotEmpty() && System.currentTimeMillis() - store.checked > 10 * 60_000) ui.app.checkForUpdates(false) }

    Page("Bugstore", onBack = { ui.back() }, backLabel = "Home") {
        val source = store.repos.firstOrNull()
        if (source == null) {
            Panel {
                Text("Bugstore is not set up in this build", style = Type.Title)
                Text("This copy of Bug was built without the Bugstore catalogue's address, so there is nothing to list. Apps already on this phone keep working.", Modifier.padding(top = 8.dp), style = Type.Small)
            }
            return@Page
        }
        if (store.apps.isEmpty() && source.checked == 0L) {
            Panel {
                Text(if (store.refreshing) "Loading the catalogue…" else "Bugstore could not be reached", style = Type.Title)
                Text(source.error ?: "The catalogue has not been loaded yet. It needs a connection the first time.", Modifier.padding(top = 8.dp, bottom = 16.dp), style = Type.Small)
                PressButton(if (store.refreshing) "Checking…" else "Try again", modifier = Modifier.fillMaxWidth(), enabled = !store.refreshing) { ui.run { ui.app.checkForUpdates(false) } }
            }
            LaunchedEffect(Unit) { ui.app.checkForUpdates(false) }
            return@Page
        }
        Field(query, "Search apps", KeyboardType.Text, Modifier.padding(bottom = 10.dp)) { query = it }
        Row(Modifier.padding(bottom = 6.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Chip("All", category == null) { category = null }
            for (c in store.categories) Chip(c, category == c) { category = c }
        }

        if (updates.isNotEmpty() && query.isBlank() && category == null) {
            Group("Updates") {
                updates.forEachIndexed { i, u ->
                    if (i > 0) Hairline()
                    val busy = store.busy[u.app.id]
                    ListRow(
                        u.app.name, leading = { AppIconTile(icon(u.app), u.app.id, 30.dp) },
                        subtitle = "${u.from}  →  ${u.to.version}" + if (u.quiet) "" else "  ·  asks for new permissions",
                        trailing = { Text(busy?.let { "$it…" } ?: "Update", Modifier.clickableText { if (busy == null) update(ui, u) }.padding(8.dp), style = Type.Body.copy(color = if (busy == null) Ink.Lime else Ink.Dim)) },
                        onClick = { ui.open(Route.Store("app", u.app.id)) },
                    )
                }
            }
            if (updates.size > 1) Column(Modifier.padding(top = 10.dp)) { PressButton("Update all", modifier = Modifier.fillMaxWidth(), enabled = store.busy.isEmpty()) { updates.forEach { update(ui, it) } } }
        }

        val found = store.search(query, category)
        Group(if (query.isBlank() && category == null) "All apps" else null) {
            if (found.isEmpty()) ListRow(if (store.apps.isEmpty()) "These repositories list no apps yet" else "No apps match", titleColor = Ink.Dim)
            found.forEachIndexed { i, s ->
                if (i > 0) Hairline()
                val have = state.apps.firstOrNull { it.id == s.app.id }
                ListRow(
                    s.app.name, leading = { AppIconTile(icon(s.app), s.app.id, 30.dp) }, subtitle = s.app.summary,
                    value = when { store.busy[s.app.id] != null -> "${store.busy[s.app.id]}…"; updates.any { it.app.id == s.app.id } -> "Update"; have != null -> "Installed"; else -> null },
                    chevron = true, onClick = { ui.open(Route.Store("app", s.app.id)) },
                )
            }
        }

        Group("Updates", footer = "Automatic updates only install versions that ask for nothing new. A version that wants more permissions always waits for you.") {
            ListRow("Check for updates in the background", trailing = { Toggle(store.settings.check, "Check for updates in the background") { ui.app.setStoreChecks(it); if (it) ui.askNotifications() } })
            Hairline()
            ListRow("Install updates automatically", trailing = { Toggle(store.settings.auto, "Install updates automatically") { on -> ui.app.store.configure { it.copy(auto = on) } } })
            Hairline()
            ListRow(
                if (store.refreshing) "Checking…" else "Check now", subtitle = "Last checked ${ago(store.checked)}",
                titleColor = if (store.refreshing) Ink.Dim else Ink.Lime, onClick = { if (!store.refreshing) ui.run { ui.app.checkForUpdates(false) } },
            )
        }
        Group("Source", footer = "Every app here was submitted to the Bugstore organisation and published by it. Bug checks the catalogue against the organisation's key. Other sources are not supported yet.") {
            ListRow("Bugstore", subtitle = source.error ?: "${source.apps} app${if (source.apps == 1) "" else "s"}", value = if (source.error != null) "Not reached" else "Verified", titleColor = Ink.Text)
            Hairline(); ListRow("Organisation key", value = source.fingerprint.take(16) + "…")
        }
    }
}

@Composable
private fun Detail(ui: Ui, state: HostSnapshot, store: StoreState, appId: String) {
    val listed = store.find(appId)
    if (listed == null) { LaunchedEffect(Unit) { ui.back() }; return }
    val app = listed.app
    val latest = app.latest ?: return
    val have = state.apps.firstOrNull { it.id == appId }
    val update = store.updates(state.apps).firstOrNull { it.app.id == appId }
    val busy = store.busy[appId]
    val foreign = have != null && have.signer != app.signer
    val repo = store.repos.firstOrNull { it.url == listed.repo }

    Page(app.name, onBack = { ui.back() }, backLabel = "Bugstore") {
        Panel {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIconTile(icon(app), app.id, 60.dp)
                Column(Modifier.padding(start = 14.dp)) {
                    Text(app.name, style = Type.Title)
                    Text("${app.author}  ·  ${app.category}", Modifier.padding(top = 2.dp), style = Type.Small)
                }
            }
            Text(app.summary, Modifier.padding(top = 14.dp, bottom = 16.dp), style = Type.Body)
            when {
                busy != null -> PressButton("$busy…", modifier = Modifier.fillMaxWidth(), enabled = false) {}
                have == null -> PressButton("Install", modifier = Modifier.fillMaxWidth()) {
                    ui.run { ui.app.store.install(appId); ui.banner = "${app.name} added"; ui.replace(Route.Setup(appId)) }
                }
                update != null -> PressButton("Update to ${latest.version}", modifier = Modifier.fillMaxWidth()) { update(ui, update) }
                else -> PressButton("Open", ButtonKind.Ghost, Modifier.fillMaxWidth()) { ui.open(if (have.state == AppState.Validated) Route.Setup(appId) else Route.App(appId)) }
            }
            if (foreign) Text("The ${app.name} on this phone comes from a different publisher, so Bugstore will not replace it.", Modifier.padding(top = 10.dp), style = Type.Small.copy(color = Ink.Amber))
            else if (have != null && update == null) Text("Version ${have.version} is installed and up to date.", Modifier.padding(top = 10.dp), style = Type.Small)
        }

        latest.changes?.let { Group("New in ${latest.version}") { Text(it, Modifier.padding(16.dp), style = Type.Body) } }

        Group(if (update != null && !update.quiet) "Permissions  ·  new ones marked" else "Permissions", footer = "You choose which of these to allow when you set the app up.") {
            if (latest.permissions.isEmpty()) ListRow("None", titleColor = Ink.Dim)
            latest.permissions.forEachIndexed { i, p ->
                if (i > 0) Hairline()
                ListRow(permissionName(p), subtitle = permissionDetail(p), value = "New".takeIf { update?.newPermissions?.contains(p) == true })
            }
        }
        if (latest.requirements.ai.isNotEmpty()) Group("Needs a model for") {
            latest.requirements.ai.forEachIndexed { i, cap ->
                if (i > 0) Hairline()
                ListRow(capabilityTitle(cap), value = state.models.firstOrNull { cap in it.capabilities }?.name ?: "Not on this phone yet")
            }
        }
        Group("About") {
            ListRow("Version", value = latest.version)
            Hairline(); ListRow("Size", value = size(latest.size))
            if (latest.added > 0) { Hairline(); ListRow("Released", value = day.format(Date(latest.added))) }
            Hairline(); ListRow("Developer", value = app.author)
            Hairline(); ListRow("Published by", value = repo?.name?.ifEmpty { null } ?: "Bugstore")
            Hairline(); ListRow("Developer key", value = dev.localml.bugos.core.BugStore.fingerprint(app.signer).take(16) + "…")
            if (app.versions.size > 1) { Hairline(); ListRow("Earlier versions", value = app.versions.map { it.version }.filter { it != latest.version }.joinToString(", ")) }
        }
    }
}

/** The pop-up that says an update is available. Shown over the home screen. */
@Composable
fun UpdatePrompt(ui: Ui, state: HostSnapshot) {
    val store by ui.app.store.state.collectAsState()
    val waiting = store.prompts(state.apps)
    if (waiting.isEmpty()) return
    val busy = waiting.any { store.busy[it.app.id] != null }
    val one = waiting.singleOrNull()
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)).clickableText {}.windowInsetsPadding(WindowInsets.safeDrawing), contentAlignment = Alignment.BottomCenter) {
        Column(
            Modifier.padding(14.dp).fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(Ink.Raised).border(1.dp, Ink.Line, RoundedCornerShape(28.dp)).padding(20.dp),
        ) {
            Text(if (one != null) "Update available" else "${waiting.size} updates available", style = Type.Label.copy(color = Ink.Lime))
            if (one != null) {
                Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    AppIconTile(icon(one.app), one.app.id, 44.dp)
                    Column(Modifier.padding(start = 12.dp)) {
                        Text(one.app.name, style = Type.Title)
                        Text("${one.from}  →  ${one.to.version}", style = Type.Small)
                    }
                }
                one.to.changes?.let { Text(it, Modifier.padding(top = 12.dp), style = Type.Body) }
            } else for (u in waiting.take(4)) Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                AppIconTile(icon(u.app), u.app.id, 30.dp)
                Text(u.app.name, Modifier.padding(start = 12.dp).width(150.dp), style = Type.Body)
                Text("${u.from}  →  ${u.to.version}", style = Type.Small)
            }
            if (waiting.any { !it.quiet }) Text(
                if (one != null) "This version asks for new permissions. You review them before the app runs again." else "Some of these ask for new permissions. You review them before those apps run again.",
                Modifier.padding(top = 12.dp), style = Type.Small.copy(color = Ink.Amber),
            )
            Row(Modifier.padding(top = 18.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PressButton(if (busy) "Updating…" else if (one != null) "Update" else "Update all", modifier = Modifier.weight(1f), enabled = !busy) { waiting.forEach { update(ui, it) } }
                PressButton("Later", ButtonKind.Ghost, enabled = !busy) { waiting.forEach { ui.app.store.skip(it.app.id, it.to.version) } }
            }
            Text(
                "See details", Modifier.padding(top = 14.dp).clickableText { ui.open(if (one != null) Route.Store("app", one.app.id) else Route.Store()) },
                style = Type.Small.copy(color = Ink.Lime),
            )
        }
    }
}
