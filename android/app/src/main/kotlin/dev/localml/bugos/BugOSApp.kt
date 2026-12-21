package dev.localml.bugos

import android.app.Application
import android.content.Context
import dev.localml.bugos.core.BugOSHost
import dev.localml.bugos.core.BugPackage
import dev.localml.bugos.core.Download
import dev.localml.bugos.core.DownloadStatus
import dev.localml.bugos.core.RuntimeStore
import kotlinx.coroutines.sync.withLock
import dev.localml.bugos.core.DeviceProfile
import dev.localml.bugos.core.runtimesFor
import kotlinx.coroutines.flow.combine
import dev.localml.bugos.core.HuggingFaceSource
import dev.localml.bugos.core.ModelScopeSource
import dev.localml.bugos.core.ModelSource
import dev.localml.bugos.core.ModelStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import java.io.File

data class ModelServer(val endpoint: String, val model: String)

class BugOSApp : Application() {
    lateinit var host: BugOSHost
        private set
    lateinit var phone: PhoneDevice
        private set
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val modelServer = MutableStateFlow<ModelServer?>(null)

    /** The shared model library and the hubs it can download from. */
    lateinit var models: ModelStore
        private set
    lateinit var sources: List<ModelSource>
        private set
    lateinit var gemma: GemmaBackend
        private set
    lateinit var languages: LanguagePacks
        private set
    /** Optional runtimes (llama.cpp, ONNX Runtime). None is part of the app; the user installs each. */
    lateinit var runtimes: RuntimeStore
    lateinit var search: dev.localml.bugos.core.SearchServer
        private set
    lateinit var llama: LlamaBackend
        private set
    lateinit var store: dev.localml.bugos.core.BugStore
        private set
    var device = DeviceProfile()
        private set
    lateinit var whisper: WhisperBackend
        private set
    /** Every download in progress: models and runtimes. */
    val transfers = MutableStateFlow<Map<String, Download>>(emptyMap())
    val hubToken = MutableStateFlow("")
    val developerMode = MutableStateFlow(false)
    private val prefs by lazy { getSharedPreferences("bugos", Context.MODE_PRIVATE) }

    override fun onCreate() {
        super.onCreate()
        BugLog.file = File(filesDir, "bug.log")
        val trusted = runCatching {
            Json.parseToJsonElement(assets.open("apps/trusted-keys.json").bufferedReader().use { it.readText() }).jsonArray.map { it.jsonPrimitive.content }.toSet()
        }.getOrDefault(emptySet())
        host = BugOSHost(File(filesDir, "bugos"), developerMode = prefs.getBoolean("developerMode", false), trustedKeys = trusted, code = IsolatedJs(this))
        // The one source of apps: the Bugstore catalogue this build was made for, checked against the organisation's key.
        val catalogue = dev.localml.bugos.core.StoreSource(BuildConfig.BUGSTORE_URL, BuildConfig.BUGSTORE_KEY).takeIf { it.url.isNotEmpty() && it.key.isNotEmpty() }
        store = dev.localml.bugos.core.BugStore(File(filesDir, "bugstore"), host, catalogue)
        phone = PhoneDevice(this) { event, payload -> host.deviceEvent(PhoneDevice.ID, event, payload) }

        developerMode.value = host.developerMode
        hubToken.value = prefs.getString("hfToken", "") ?: ""
        sources = listOf(HuggingFaceSource({ hubToken.value }), ModelScopeSource())
        models = ModelStore(File(filesDir, "models"), scope, sources)
        val abi = android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: ""
        val gpu = runCatching { Runtime.getRuntime().exec(arrayOf("getprop", "ro.hardware.egl")).inputStream.bufferedReader().use { it.readText().trim() } }.getOrDefault("")
        device = DeviceProfile(abi, android.os.Build.SOC_MANUFACTURER, gpu)
        val searchId = dev.localml.bugos.core.SEARCH_RUNTIME
        runtimes = RuntimeStore(File(filesDir, "runtimes"), scope, runtimesFor(device).map { if (it.id == searchId && BuildConfig.SEARCH_RUNTIME_URL.isNotEmpty()) it.copy(url = BuildConfig.SEARCH_RUNTIME_URL) else it }, abi)
        search = dev.localml.bugos.core.SearchServer(runtimes.home(searchId), File(filesDir, "search-data"), listOf("/system/bin/linker64")) { BugLog.write("search", it) }
        // With no search address set, apps' searches go to the search runtime on this phone, if it is installed.
        host.localSearch = { if (searchId in runtimes.installed.value) search.url() else null }
        // A new llama.cpp build has to start on this phone before it replaces whatever is installed.
        runtimes.verify = { id, folder -> if (id == LlamaBackend.RUNTIME) LlamaBackend.server(folder, { false }).check() else if (id == searchId) search.check(folder) }
        runtimes.onReplace = { id -> when (id) { LlamaBackend.RUNTIME -> llama.kill(); searchId -> search.kill(); else -> whisper.unloadIfIdle() } }
        gemma = GemmaBackend(this)
        llama = LlamaBackend(runtimes)
        whisper = WhisperBackend(this, runtimes)
        host.ai.registerBackend(gemma)
        host.ai.registerBackend(llama)
        host.ai.registerBackend(whisper)
        host.ai.registerBackend(OcrBackend())
        languages = LanguagePacks(scope)
        host.ai.registerBackend(TranslateBackend(languages) { host.ai.offlineMode })
        host.ai.registerBackend(ModelServerBackend())
        host.ai.registerModel(OcrBackend.MODEL)
        host.ai.registerModel(TranslateBackend.MODEL)
        prefs.getString("serverEndpoint", null)?.let { endpoint -> applyModelServer(ModelServer(endpoint, prefs.getString("serverModel", "") ?: "")) }

        // Host and app logs also go to logcat, tagged BugOS.
        scope.launch {
            host.events.collect { e ->
                if (e is dev.localml.bugos.core.HostEvent.Log) BugLog.write(e.entry.source, e.entry.message, e.entry.level)
            }
        }
        // A downloaded model becomes available to every app once it is verified and its runtime is installed.
        scope.launch {
            var known = emptySet<String>()
            combine(models.installed, runtimes.installed) { list, have -> list.filter { it.runtime == "litert" || it.runtime in have } }.collect { usable ->
                for (id in known - usable.map { it.id }.toSet()) {
                    if (gemma.loadedModel == id) gemma.unload()
                    if (llama.loadedModel == id) llama.unload()
                    if (whisper.loadedModel == id) whisper.unload()
                    host.ai.removeModel(id)
                }
                for (m in usable) host.ai.registerModel(when (m.runtime) { "llamacpp" -> LlamaBackend.info(m, models); "onnx" -> WhisperBackend.info(m, models); else -> GemmaBackend.info(m, models.file(m)) })
                known = usable.map { it.id }.toSet()
                host.refresh()
            }
        }
        scope.launch { combine(models.downloads, runtimes.downloads) { a, b -> a + b }.collect { transfers.value = it } }
        scope.launch { transfers.collect { all -> if (all.values.any { it.status != DownloadStatus.Failed }) DownloadService.start(this@BugOSApp) } }
        scope.launch {
            host.setOfflineMode(prefs.getBoolean("offlineMode", true))
            runCatching { host.setSearchUrl(prefs.getString("searchUrl", "").orEmpty()) }
            host.addDevice(phone)
            installBundledApps()
        }
    }

    /** First-party apps ship inside the APK as signed .bug packages and install like any other app. */
    private suspend fun installBundledApps() {
        for (name in assets.list("apps").orEmpty().filter { it.endsWith(".bug") }.sortedBy { it != "look.bug" }) runCatching {
            val bytes = assets.open("apps/$name").use { it.readBytes() }
            val bundled = BugPackage.read(bytes).manifest
            val installed = host.state.value.apps.firstOrNull { it.id == bundled.id }
            // Only when the copy inside Bug is newer: an app updated on its own is never rolled back.
            if (installed == null || dev.localml.bugos.core.compareVersions(bundled.version, installed.version) > 0) host.installApp(bytes)
        }
        installFromInbox()
        watchInbox()
        startStore()
    }

    // ----- Bugstore -------------------------------------------------------------------------------

    private suspend fun startStore() {
        UpdateWorker.schedule(this, store.state.value.settings.check)
        val s = store.state.value
        if (s.settings.check && s.repos.isNotEmpty() && (s.checked == 0L || System.currentTimeMillis() - s.checked > 6 * 3600_000L)) runCatching { checkForUpdates(false) }
    }

    fun setStoreChecks(on: Boolean) { store.configure { it.copy(check = on) }; UpdateWorker.schedule(this, on) }

    /**
     * Refreshes the catalogue and, if the user chose automatic updates, installs the ones that ask
     * for nothing new. In the background the result is a notification; in the app it is the pop-up.
     */
    suspend fun checkForUpdates(background: Boolean) {
        store.refresh()
        store.state.value.repos.mapNotNull { it.error }.forEach { BugLog.write("store", it) }
        val running = host.state.value.apps.filter { it.state == dev.localml.bugos.core.AppState.Running }.map { it.id }.toSet()
        val done = if (!store.state.value.settings.auto) emptyList() else store.installQuietUpdates { !background && it.app.id in running } // not under the user's hands
        val updated = done.mapNotNull { it.getOrNull() }
        done.mapNotNull { it.exceptionOrNull() }.forEach { BugLog.write("store", "Automatic update failed: ${it.message}") }
        val waiting = store.state.value.prompts(host.state.value.apps)
        BugLog.write("store", "Checked for updates: ${updated.size} installed, ${waiting.size} waiting")
        if (updated.isNotEmpty()) {
            val line = "Updated " + updated.joinToString { "${it.app.name} to ${it.to.version}" }
            if (background) notifyStore(2, "Apps updated", line) else arrivals.tryEmit(line)
        }
        if (background && waiting.isNotEmpty())
            notifyStore(3, if (waiting.size == 1) "Update available" else "${waiting.size} updates available", waiting.joinToString { "${it.app.name} ${it.to.version}" })
    }

    private fun notifyStore(id: Int, title: String, text: String) {
        if (!phone.granted(android.Manifest.permission.POST_NOTIFICATIONS)) return
        val manager = getSystemService(android.app.NotificationManager::class.java)
        manager.createNotificationChannel(android.app.NotificationChannel("updates", "App updates", android.app.NotificationManager.IMPORTANCE_DEFAULT))
        val open = android.content.Intent(this, MainActivity::class.java).putExtra("open", "store").addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP)
        manager.notify(100 + id, android.app.Notification.Builder(this, "updates")
            .setSmallIcon(android.R.drawable.stat_sys_download_done).setContentTitle(title).setContentText(text).setAutoCancel(true)
            .setContentIntent(android.app.PendingIntent.getActivity(this, id, open, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT))
            .build())
    }

    /**
     * Where a computer can leave .bug packages for this phone (`bugos push`). Each one goes through
     * the same checks as any other install, and is removed from the folder either way.
     */
    val inbox: File? get() = getExternalFilesDir("inbox")
    private val inboxLock = kotlinx.coroutines.sync.Mutex()
    /** What happened to each package that arrived, for the screen to show. */
    val arrivals = kotlinx.coroutines.flow.MutableSharedFlow<String>(extraBufferCapacity = 8)
    private var inboxWatch: android.os.FileObserver? = null

    /** Installs a package the moment it lands, while Bug is running. Bug also looks each time it comes to the front. */
    private fun watchInbox() {
        val dir = inbox ?: return
        inboxWatch = object : android.os.FileObserver(dir, MOVED_TO or CLOSE_WRITE) {
            override fun onEvent(event: Int, path: String?) { if (path?.endsWith(".bug") == true) scope.launch { installFromInbox() } }
        }.also { it.startWatching() }
    }

    /** Installs what is waiting in the inbox. Returns one line per package saying what happened. */
    suspend fun installFromInbox(): List<String> = inboxLock.withLock {
        inbox?.listFiles { f -> f.name.endsWith(".bug") }.orEmpty().sortedBy { it.name }.map { file ->
            val line = try {
                val bytes = file.takeIf { it.length() <= BugPackage.MAX_TOTAL_BYTES }?.readBytes() ?: throw IllegalStateException("the file is too large to be an app")
                val plan = host.reviewPackage(bytes)
                host.installApp(bytes)
                if (plan.installed == null) "Installed ${plan.manifest.name} ${plan.manifest.version}" else "Updated ${plan.manifest.name} to ${plan.manifest.version}"
            } catch (e: Exception) { "Could not install ${file.name}: ${e.message}" }
            file.delete()
            BugLog.write("apps", "inbox: $line")
            arrivals.tryEmit(line)
            line
        }
    }

    private fun applyModelServer(server: ModelServer?) {
        host.ai.removeModel(ModelServerBackend.MODEL_ID)
        if (server != null) host.ai.registerModel(ModelServerBackend.model(server.endpoint, server.model), prefer = true)
        modelServer.value = server
        host.refresh()
    }

    fun setModelServer(server: ModelServer?) {
        prefs.edit().apply {
            if (server == null) { remove("serverEndpoint"); remove("serverModel") } else { putString("serverEndpoint", server.endpoint); putString("serverModel", server.model) }
        }.apply()
        applyModelServer(server)
    }

    fun setHubToken(token: String) {
        prefs.edit().putString("hfToken", token.trim()).apply()
        hubToken.value = token.trim()
    }

    fun setDeveloperMode(enabled: Boolean) {
        prefs.edit().putBoolean("developerMode", enabled).apply()
        host.developerMode = enabled
        developerMode.value = enabled
        host.refresh()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Leaving the app is not a reason to drop a loaded model: reloading it costs many seconds.
        // Models are only let go when the system says memory is really short.
        if (level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_COMPLETE) { gemma.unloadIfIdle(); llama.unloadIfIdle(); whisper.unloadIfIdle() }
    }

    /** Throws if the address is not one. */
    suspend fun setSearchUrl(url: String) {
        host.setSearchUrl(url)
        prefs.edit().putString("searchUrl", host.searchUrl).apply()
    }

    fun setOfflineMode(enabled: Boolean) {
        prefs.edit().putBoolean("offlineMode", enabled).apply()
        scope.launch { host.setOfflineMode(enabled) }
    }
}

/** Frees every loaded model, in every runtime. */
suspend fun BugOSApp.unloadModels() { gemma.unload(); llama.kill(); llama.unload(); whisper.unload() }

/**
 * The system log. Lines go to logcat (tag BugOS) and to a small file in the app's own storage,
 * because a busy phone's logcat keeps only the last minute or so.
 */
object BugLog {
    var file: File? = null
    private val stamp = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)

    @Synchronized fun write(source: String, message: String, level: String = "info") {
        android.util.Log.println(when (level) { "error" -> android.util.Log.ERROR; "warn" -> android.util.Log.WARN; "debug" -> android.util.Log.DEBUG; else -> android.util.Log.INFO }, "BugOS", "[$source] $message")
        val f = file ?: return
        runCatching {
            if (f.length() > 512 * 1024) { f.copyTo(File(f.path + ".1"), overwrite = true); f.writeText("") }
            f.appendText("${stamp.format(java.util.Date())} [$source] $message\n")
        }
    }
}

/** Looks for app updates about twice a day while Bug is closed, when there is a connection. */
class UpdateWorker(context: Context, params: androidx.work.WorkerParameters) : androidx.work.CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as BugOSApp
        if (app.store.state.value.repos.isEmpty()) return Result.success()
        return runCatching { app.checkForUpdates(true) }.fold({ Result.success() }, { Result.retry() })
    }

    companion object {
        private const val NAME = "bugstore-updates"
        fun schedule(context: Context, on: Boolean) {
            val work = androidx.work.WorkManager.getInstance(context)
            if (!on) { work.cancelUniqueWork(NAME); return }
            val request = androidx.work.PeriodicWorkRequestBuilder<UpdateWorker>(12, java.util.concurrent.TimeUnit.HOURS)
                .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build()).build()
            work.enqueueUniquePeriodicWork(NAME, androidx.work.ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
