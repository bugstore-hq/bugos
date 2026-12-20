package dev.localml.bugos.ui

import android.app.ActivityManager
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.runtime.remember
import androidx.compose.ui.composed
import dev.localml.bugos.Ui
import dev.localml.bugos.core.CatalogEntry
import dev.localml.bugos.core.Download
import dev.localml.bugos.core.DownloadRequest
import dev.localml.bugos.core.DownloadStatus
import dev.localml.bugos.core.ModelStore
import dev.localml.bugos.core.RuntimeSpec
import dev.localml.bugos.core.request

fun deviceRamGB(context: Context): Int {
    val info = ActivityManager.MemoryInfo()
    (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
    return Math.round(info.totalMem / 1e9).toInt()
}

/** Progress, pause and retry for one download. Shown wherever a model is being fetched. */
@Composable
fun DownloadProgress(ui: Ui, d: Download, retry: (() -> Unit)?) {
    Column(Modifier.fillMaxWidth()) {
        when (d.status) {
            DownloadStatus.Failed -> {
                Text(d.error ?: "The download failed.", style = Type.Small.copy(color = Ink.Red))
                Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (retry != null) PressButton(if (d.received > 0) "Resume" else "Try again", modifier = Modifier.weight(1f), onClick = retry)
                    PressButton("Discard", ButtonKind.Ghost, Modifier.weight(1f)) { ui.app.models.discard(d.id) }
                }
            }
            else -> {
                ProgressBar(d.fraction)
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (d.status == DownloadStatus.Verifying) "Checking the file…" else "${ModelStore.gb(d.received)} of ${ModelStore.gb(d.total)}  ·  ${(d.fraction * 100).toInt()}%",
                        Modifier.weight(1f), style = Type.Small,
                    )
                    if (d.status == DownloadStatus.Downloading) Text("Pause", Modifier.padding(start = 12.dp).clickableText { ui.app.models.cancel(d.id) }, style = Type.Small.copy(color = Ink.Lime, fontWeight = FontWeight.SemiBold))
                }
            }
        }
    }
}

/** A recommended model with a one-tap download. */
@Composable
fun CatalogCard(ui: Ui, entry: CatalogEntry, reason: String? = null) {
    val downloads by ui.app.models.downloads.collectAsState()
    val installed by ui.app.models.installed.collectAsState()
    val request: DownloadRequest = entry.request(ui.app.sources)
    val d = downloads[entry.id]
    val done = installed.any { it.id == entry.id }
    val ram = deviceRamGB(LocalContext.current)
    val free = ui.app.models.freeBytes()
    val runtimes by ui.app.runtimes.installed.collectAsState()
    val runtime = ui.app.runtimes.spec(entry.runtime)?.takeIf { it.id !in runtimes }
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconTile("cube", androidx.compose.ui.graphics.Color(0xFFB7A6FF), 44.dp)
            Column(Modifier.padding(start = 12.dp).weight(1f)) {
                Text(entry.title, style = Type.Title)
                Text("${ModelStore.gb(entry.totalSize)}  ·  ${entry.license}  ·  Hugging Face", style = Type.Small)
            }
            if (done) Symbol("check", Ink.Lime, 22.dp, weight = 2.4f)
        }
        Text(reason ?: entry.summary, Modifier.padding(top = 12.dp), style = Type.Small.copy(color = Ink.Text))
        Text(entry.capabilities.joinToString("  ·  ") { capabilityTitle(it) }, Modifier.padding(top = 6.dp), style = Type.Small)
        when {
            done && runtime == null -> Text("On this phone. Every app that needs it can use it.", Modifier.padding(top = 12.dp), style = Type.Small.copy(color = Ink.Lime))
            runtime != null -> {
                // The model runs on a runtime that is not part of Bug. It is only fetched if the user says so.
                Text("Runs on ${runtime.name}, which isn't part of Bug. You can add it from ${runtime.publisher}'s official release and remove it at any time.", Modifier.padding(top = 12.dp), style = Type.Small.copy(color = Ink.Amber))
                Column(Modifier.padding(top = 12.dp)) { RuntimeInstall(ui, runtime) }
            }
            d != null -> Column(Modifier.padding(top = 14.dp)) { DownloadProgress(ui, d) { ui.download(request) } }
            else -> {
                if (ram < entry.minRamGB) Text("This phone has $ram GB of memory; this model wants ${entry.minRamGB} GB and may not run.", Modifier.padding(top = 10.dp), style = Type.Small.copy(color = Ink.Amber))
                if (free < entry.totalSize + 500_000_000L) Text("Not enough free space: ${ModelStore.gb(free)} free, ${ModelStore.gb(entry.totalSize)} needed plus some headroom.", Modifier.padding(top = 10.dp), style = Type.Small.copy(color = Ink.Amber))
                PressButton("Download  ·  ${ModelStore.gb(entry.totalSize)}", modifier = Modifier.fillMaxWidth().padding(top = 14.dp)) { ui.download(request) }
                Text("Downloads once over your connection, then works offline. It keeps going if you leave this screen.", Modifier.padding(top = 10.dp), style = Type.Small.copy(fontSize = 12.sp, color = Ink.Faint))
            }
        }
    }
}

/** The install button, progress and failure for one optional runtime. */
@Composable
fun RuntimeInstall(ui: Ui, spec: RuntimeSpec) {
    val downloads by ui.app.runtimes.downloads.collectAsState()
    val d = downloads[spec.id]
    when {
        !ui.app.runtimes.supported(spec) -> Text("${spec.name} isn't available for this phone's processor.", style = Type.Small.copy(color = Ink.Amber))
        d == null -> PressButton("${if (ui.app.runtimes.upgradable(spec.id)) "Update" else "Install"} ${spec.name}  ·  ${ModelStore.gb(spec.size)}", modifier = Modifier.fillMaxWidth()) { ui.app.runtimes.install(spec.id) }
        d.status == DownloadStatus.Failed -> {
            Text(d.error ?: "The install failed.", style = Type.Small.copy(color = Ink.Red))
            Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PressButton(if (d.received > 0) "Resume" else "Try again", modifier = Modifier.weight(1f)) { ui.app.runtimes.cancel0(spec.id); ui.app.runtimes.install(spec.id) }
                PressButton("Discard", ButtonKind.Ghost, Modifier.weight(1f)) { ui.app.runtimes.cancel(spec.id) }
            }
        }
        else -> {
            ProgressBar(d.fraction)
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (d.status == DownloadStatus.Verifying) "Checking and unpacking…" else "${ModelStore.gb(d.received)} of ${ModelStore.gb(d.total)}  ·  ${(d.fraction * 100).toInt()}%",
                    Modifier.weight(1f), style = Type.Small,
                )
                if (d.status == DownloadStatus.Downloading) Text("Cancel", Modifier.padding(start = 12.dp).clickableText { ui.app.runtimes.cancel(spec.id) }, style = Type.Small.copy(color = Ink.Lime, fontWeight = FontWeight.SemiBold))
            }
        }
    }
}

fun Modifier.clickableText(onClick: () -> Unit): Modifier = composed { clickable(remember { MutableInteractionSource() }, indication = null, onClick = onClick) }
