package dev.localml.bugos

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.localml.bugos.core.DownloadRequest
import dev.localml.bugos.core.HostEvent
import dev.localml.bugos.ui.AppScene
import dev.localml.bugos.ui.HomeScreen
import dev.localml.bugos.ui.Ink
import dev.localml.bugos.ui.ModelsApp
import dev.localml.bugos.ui.StoreApp
import dev.localml.bugos.ui.UpdatePrompt
import dev.localml.bugos.ui.SettingsApp
import dev.localml.bugos.ui.SetupFlow
import dev.localml.bugos.ui.Type
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Where the user is. Home is the root; everything else is pushed on top of it. */
sealed interface Route {
    data object Home : Route
    data class App(val id: String) : Route
    data class Setup(val id: String) : Route
    data class Settings(val page: String = "root", val appId: String? = null) : Route
    data class Store(val page: String = "home", val appId: String? = null) : Route
    data class Models(val page: String = "library", val source: String? = null, val repo: String? = null) : Route
}

/** Navigation and transient UI state shared by every screen. */
class Ui(val app: BugOSApp) {
    val stack = mutableStateListOf<Route>(Route.Home)
    var forward by mutableStateOf(true)
        private set
    val errors = mutableStateMapOf<String, String>()
    /** Why an app's last model request failed, in plain words. Cleared when the app next succeeds. */
    val failures = mutableStateMapOf<String, String>()
    var banner by mutableStateOf<String?>(null)
    /** A package the user picked, checked and waiting for their go-ahead. */
    var pendingPackage by mutableStateOf<Pair<ByteArray, dev.localml.bugos.core.PackageReview>?>(null)
    /** Set by the activity: asks for notification access if Bug does not have it. */
    var askNotifications: () -> Unit = {}
    /** Set by the activity: lets the user choose a .bug file. */
    var pickPackage: () -> Unit = {}
    /** Set by the activity: starts a download, asking for notification access the first time. */
    var download: (DownloadRequest) -> Unit = {}

    val route get() = stack.last()
    fun open(route: Route) { if (stack.last() != route) { forward = true; stack.add(route) } }
    fun replace(route: Route) { forward = true; stack[stack.lastIndex] = route }
    fun back() { if (stack.size > 1) { forward = false; stack.removeAt(stack.lastIndex) } }
    fun home() { forward = false; while (stack.size > 1) stack.removeAt(stack.lastIndex) }

    /** Run a host operation; failures surface as a banner instead of being swallowed. */
    fun run(block: suspend () -> Unit) {
        app.scope.launch { try { block() } catch (e: Exception) { banner = e.message ?: "Something went wrong" } }
    }

    fun onEvent(e: HostEvent) {
        when (e) {
            is HostEvent.Spoke -> errors.remove(e.appId)
            is HostEvent.InferenceFailed -> if (!e.reason.startsWith("No installed model")) failures[e.appId] = e.reason // a missing model has its own card
            is HostEvent.Log -> when {
                e.entry.level == "error" -> errors[e.entry.source] = e.entry.message
                e.entry.level == "warn" && e.entry.source in setOf("events", "system") -> banner = e.entry.message
            }
            is HostEvent.Notified -> banner = listOfNotNull(e.notification.title, e.notification.body).joinToString(" · ")
        }
    }
}

class MainActivity : ComponentActivity() {
    /** Leaving Bug, or locking the phone, silences it. */
    override fun onStop() { super.onStop(); (application as BugOSApp).phone.stopSpeaking() }
    private var ui: Ui? = null

    /** Coming back to Bug picks up any app a computer has pushed in the meantime. */
    override fun onResume() {
        super.onResume()
        val app = application as BugOSApp
        app.scope.launch { app.installFromInbox() }
    }
    override fun onNewIntent(intent: android.content.Intent) { super.onNewIntent(intent); setIntent(intent); follow(intent) }
    /** A tap on an update notification opens Bugstore. */
    private fun follow(intent: android.content.Intent?) { if (intent?.getStringExtra("open") == "store") ui?.let { it.home(); it.open(Route.Store()) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val ui = Ui(application as BugOSApp).also { this.ui = it }
        follow(intent)
        setContent { Shell(ui) }
    }
}

@Composable
private fun Shell(ui: Ui) {
    val app = ui.app
    val state by app.host.state.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) { app.host.events.collect(ui::onEvent) }
    LaunchedEffect(Unit) { app.arrivals.collect { ui.banner = it } }
    LaunchedEffect(ui.banner) { if (ui.banner != null) { delay(4500); ui.banner = null } }
    LaunchedEffect(Unit) { runCatching { app.phone.bindCamera() } }
    BackHandler(ui.stack.size > 1) { ui.back() }

    // A download shows its progress in a notification, so ask for that the first time one starts.
    var pending by mutableStateOf<DownloadRequest?>(null)
    val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { pending?.let(app.models::download); pending = null }
    val plainNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    ui.askNotifications = { if (Build.VERSION.SDK_INT >= 33 && !app.phone.granted(Manifest.permission.POST_NOTIFICATIONS)) plainNotify.launch(Manifest.permission.POST_NOTIFICATIONS) }
    ui.download = { request ->
        if (Build.VERSION.SDK_INT >= 33 && !app.phone.granted(Manifest.permission.POST_NOTIFICATIONS)) { pending = request; notify.launch(Manifest.permission.POST_NOTIFICATIONS) }
        else app.models.download(request)
    }

    // Updating or adding an app from a file: the package is checked first, then shown for a go-ahead.
    val context = androidx.compose.ui.platform.LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) ui.run {
            val bytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { it.readNBytes(dev.localml.bugos.core.BugPackage.MAX_TOTAL_BYTES + 1) }
            } ?: throw IllegalStateException("That file could not be opened")
            if (bytes.size > dev.localml.bugos.core.BugPackage.MAX_TOTAL_BYTES) throw IllegalStateException("That file is too large to be a Bug app")
            val review = try { app.host.reviewPackage(bytes) } catch (e: Exception) { throw IllegalStateException("That is not a Bug app: ${e.message}") }
            ui.pendingPackage = bytes to review
            ui.open(Route.Settings("package"))
        }
    }
    ui.pickPackage = { picker.launch(arrayOf("*/*")) }

    Box(Modifier.fillMaxSize().background(Ink.Bg)) {
        AnimatedContent(
            ui.route,
            transitionSpec = {
                val launching = targetState is Route.App || targetState is Route.Setup || initialState is Route.App || initialState is Route.Setup
                val fromHome = initialState is Route.Home || targetState is Route.Home
                when {
                    // Apps open out of the home screen and fall back into it.
                    launching || fromHome ->
                        if (ui.forward) (scaleIn(tween(260), initialScale = 0.88f) + fadeIn(tween(200))) togetherWith fadeOut(tween(160))
                        else fadeIn(tween(200)) togetherWith (scaleOut(tween(220), targetScale = 0.9f) + fadeOut(tween(180)))
                    ui.forward -> (slideInHorizontally(tween(260)) { it / 3 } + fadeIn(tween(200))) togetherWith (slideOutHorizontally(tween(260)) { -it / 5 } + fadeOut(tween(160)))
                    else -> (slideInHorizontally(tween(260)) { -it / 5 } + fadeIn(tween(200))) togetherWith (slideOutHorizontally(tween(260)) { it / 3 } + fadeOut(tween(160)))
                }
            },
            label = "route",
        ) { route ->
            when (route) {
                Route.Home -> HomeScreen(ui, state)
                is Route.App -> AppScene(ui, state, route.id)
                is Route.Setup -> SetupFlow(ui, state, route.id)
                is Route.Settings -> SettingsApp(ui, state, route)
                is Route.Models -> ModelsApp(ui, state, route)
                is Route.Store -> StoreApp(ui, state, route)
            }
        }
        // An update that is waiting is offered on the home screen, not in the middle of something else.
        AnimatedVisibility(ui.route == Route.Home, enter = fadeIn(), exit = fadeOut()) { UpdatePrompt(ui, state) }
        AnimatedVisibility(
            ui.banner != null, Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing),
            enter = slideInVertically { -it } + fadeIn(), exit = fadeOut(),
        ) {
            Text(
                ui.banner.orEmpty(),
                Modifier.padding(14.dp).clip(RoundedCornerShape(18.dp)).background(Ink.Raised).border(1.dp, Ink.Line, RoundedCornerShape(18.dp)).padding(horizontal = 16.dp, vertical = 12.dp),
                style = Type.Small.copy(color = Ink.Text),
            )
        }
    }
}
