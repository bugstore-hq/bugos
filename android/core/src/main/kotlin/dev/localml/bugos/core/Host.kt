package dev.localml.bugos.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.util.Base64
import java.util.UUID

enum class AppState { Validated, Ready, Starting, Running, Stopped, Crashed }
enum class Trust { Trusted, Untrusted, Unsigned }

/** What installing a package would do, worked out before anything changes. */
data class PackageReview(
    val manifest: AppManifest, val trust: Trust,
    /** The version on this host now, or null if the app is not installed. */
    val installed: String?,
    val kind: Kind,
    /** Permissions the installed version does not have. The user reviews these before the app runs again. */
    val newPermissions: List<String>,
    /** Why the host refuses this package, or null if it can be installed. */
    val problem: String?,
) {
    enum class Kind { New, Update, Reinstall, Downgrade }
}

/** Compares dotted versions number by number: 1.10.0 is newer than 1.9.2. */
fun compareVersions(a: String, b: String): Int {
    val x = a.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
    val y = b.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
    for (i in 0 until maxOf(x.size, y.size)) (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 }).let { if (it != 0) return it }
    return 0
}

data class LogEntry(val ts: Long, val level: String, val source: String, val message: String)
data class ActivityEntry(val ts: Long, val appId: String, val kind: String, val deviceId: String? = null, val detail: String? = null)
data class Notification(val ts: Long, val appId: String, val title: String, val body: String?)

data class PermissionSnapshot(val name: String, val granted: Boolean)
data class AppSnapshot(
    val id: String, val name: String, val description: String, val version: String, val author: String,
    val state: AppState, val error: String?, val trust: Trust, val permissions: List<PermissionSnapshot>,
    val requirements: Requirements, val resources: Resources, val storageBytes: Int, val screen: Screen?,
    val icon: AppIcon?, val setup: Setup?, val settings: List<SettingValue>,
    /** The key this app's package is signed with, or null if unsigned. */
    val signer: String? = null,
)
data class SettingValue(val spec: SettingSpec, val value: JsonElement)
data class DeviceSnapshot(val info: DeviceInfo, val connected: Boolean, val recording: Boolean)
data class HostSnapshot(
    val activeAppId: String? = null,
    val offlineMode: Boolean = true,
    val searchUrl: String = "",
    val developerMode: Boolean = false,
    val devices: List<DeviceSnapshot> = emptyList(),
    val apps: List<AppSnapshot> = emptyList(),
    val models: List<ModelInfo> = emptyList(),
    val activity: List<ActivityEntry> = emptyList(),
    val audit: List<AuditEntry> = emptyList(),
    val notifications: List<Notification> = emptyList(),
)

sealed interface HostEvent {
    data class Log(val entry: LogEntry) : HostEvent
    data class Spoke(val appId: String, val deviceId: String, val text: String) : HostEvent
    data class Notified(val notification: Notification) : HostEvent
    /** A model request an app made did not succeed. Shown to the user so a failure is never silent. */
    data class InferenceFailed(val appId: String, val capability: String, val reason: String) : HostEvent
}

/** BugOSHost wires the core services together: devices, events, permissions, apps, AI and storage. */
class BugOSHost(
    private val dataDir: File,
    /** Allows unsigned packages and packages signed by unknown keys. */
    var developerMode: Boolean = false,
    /** Public keys (base64 SPKI) whose packages are trusted. */
    private val trustedKeys: Set<String> = emptySet(),
    private val executionLimitMs: Long = 2000,
    /** How apps with the network permission reach the internet. */
    private val web: WebFetcher = PublicWeb,
    /** How the host reaches the user's own search service. */
    private val searchWeb: WebFetcher = DirectWeb,
    /** Runs code for `code.run`. The Android app passes a process-isolated engine where the device has one. */
    private val code: CodeRunner = QuickJsRunner,
) {
    /** The SearXNG server behind `web.search`. Set by the user in Settings, never by an app. */
    @Volatile var searchUrl: String = ""
        private set
    /** Search that runs on this device, used when no address is set: returns where to ask, or null when it is not installed. */
    @Volatile var localSearch: (suspend () -> String?)? = null
    /** Developer keys the user's Bugstore repositories vouch for, on top of the keys built in. Declared before the apps are loaded, which reads it. */
    @Volatile private var vouched: Set<String> = emptySet()

    private class AppRecord(val manifest: AppManifest, val dir: File, var trust: Trust, var state: AppState, val signer: String? = null) {
        var error: String? = null
        var sandbox: Sandbox? = null
        var screen: Screen? = null
    }

    private class StoredMedia(val owner: String, val kind: String, val media: Media, val expires: Long)

    /** All host state is confined to this single-threaded context. */
    private val ctx = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + ctx)

    val devices = DeviceManager()
    val bus = EventBus()
    val permissions = PermissionManager()
    val ai = AIEngine(CoroutineScope(SupervisorJob() + Dispatchers.Default))
    val storage = StorageManager(File(dataDir, "storage"))

    private val apps = LinkedHashMap<String, AppRecord>()
    private val reviewed = HashSet<String>()
    private val settings = HashMap<String, MutableMap<String, JsonElement>>() // appId → key → value; defaults live in the manifest
    private val media = HashMap<String, StoredMedia>()
    private val streams = java.util.concurrent.ConcurrentHashMap<String, MutableStateFlow<Pair<Int, String>>>()
    private val focus = HashMap<String, String>() // appId → device the user last used with it
    private val activity = ArrayDeque<ActivityEntry>()
    private val notifications = ArrayDeque<Notification>()
    private var activeAppId: String? = null
    val logs = ArrayDeque<LogEntry>()

    private val _state = MutableStateFlow(HostSnapshot())
    val state: StateFlow<HostSnapshot> = _state
    private val _events = MutableSharedFlow<HostEvent>(extraBufferCapacity = 256)
    val events: SharedFlow<HostEvent> = _events

    init {
        File(dataDir, "apps").mkdirs()
        val stateFile = File(dataDir, "state.json")
        if (stateFile.exists()) runCatching {
            val s = Json.parseToJsonElement(stateFile.readText()).jsonObject
            permissions.load(s["grants"]?.jsonObject?.mapValues { (_, v) -> v.jsonArray.map { it.jsonPrimitive.content } }.orEmpty())
            s["reviewed"]?.jsonArray?.forEach { reviewed += it.jsonPrimitive.content }
            s["settings"]?.jsonObject?.forEach { (id, values) -> settings[id] = values.jsonObject.toMutableMap() }
            activeAppId = (s["activeAppId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        }
        for (dir in File(dataDir, "apps").listFiles().orEmpty().sortedBy { it.name }) {
            try {
                val pkg = BugPackage.read(File(dir, "package.bug").readBytes())
                apps[pkg.manifest.id] = AppRecord(pkg.manifest, dir, trustOf(pkg.signer), if (pkg.manifest.id in reviewed) AppState.Ready else AppState.Validated, pkg.signer)
            } catch (e: Exception) {
                log("warn", "apps", "Skipping damaged app ${dir.name}: ${e.message}")
            }
        }
        if (activeAppId !in apps) activeAppId = null
        permissions.onChange = { persist(); changed() }
        permissions.onRevoke = { appId, permission ->
            log("info", "permissions", "$permission revoked for $appId")
            bus.publish("permission.revoked", buildJsonObject { put("permission", permission) }, appId)
        }
        bus.filter = { appId, event -> apps[appId]?.manifest?.events?.contains(event) == true }
        ai.onInference = { r ->
            scope.launch {
                note(ActivityEntry(now(), r.owner, "inference", detail = "${r.capability} on ${r.model}, ${r.ms} ms${if (r.ok) "" else ", failed: ${r.error}"}"))
                log(if (r.ok) "debug" else "warn", "ai", "${r.capability} for ${r.owner} on ${r.model}: ${r.ms} ms${if (r.ok) "" else " (failed: ${r.error})"}")
                if (!r.ok && r.error != null) _events.tryEmit(HostEvent.InferenceFailed(r.owner, r.capability, r.error))
            }
        }
        changed()
    }

    private fun now() = System.currentTimeMillis()
    private fun fail(code: ErrorCode, message: String): Nothing = throw BugOSException(code, message)

    // ----- diagnostics ----------------------------------------------------------------------------

    private fun log(level: String, source: String, message: String) {
        val entry = LogEntry(now(), level, source, message)
        logs.addLast(entry)
        if (logs.size > 500) logs.removeFirst()
        _events.tryEmit(HostEvent.Log(entry))
    }

    private fun note(entry: ActivityEntry) {
        activity.addLast(entry)
        if (activity.size > 200) activity.removeFirst()
        changed()
    }

    private fun persist() {
        File(dataDir, "state.json").writeText(
            buildJsonObject {
                putJsonObject("grants") { permissions.permanent().forEach { (id, perms) -> put(id, buildJsonArray { perms.forEach { add(JsonPrimitive(it)) } }) } }
                put("reviewed", buildJsonArray { reviewed.forEach { add(JsonPrimitive(it)) } })
                putJsonObject("settings") { settings.forEach { (id, values) -> put(id, JsonObject(values)) } }
                put("activeAppId", activeAppId)
            }.toString(),
        )
    }

    private fun changed() {
        _state.value = HostSnapshot(
            activeAppId = activeAppId,
            offlineMode = ai.offlineMode,
            searchUrl = searchUrl,
            developerMode = developerMode,
            devices = devices.devices.values.map { DeviceSnapshot(it.info, it.connected, it.recording) },
            apps = apps.values.map { a ->
                AppSnapshot(
                    a.manifest.id, a.manifest.name, a.manifest.description, a.manifest.version, a.manifest.author, a.state, a.error, a.trust,
                    a.manifest.permissions.map { PermissionSnapshot(it, permissions.has(a.manifest.id, it)) },
                    a.manifest.requirements, a.manifest.resources, storage.bytesUsed(a.manifest.id), a.screen,
                    a.manifest.icon, a.manifest.setup, a.manifest.settings.map { SettingValue(it, setting(a.manifest, it.key)) }, a.signer,
                )
            },
            models = ai.models,
            activity = activity.toList().takeLast(60),
            audit = permissions.audit.toList().takeLast(40),
            notifications = notifications.toList().takeLast(10),
        )
    }

    /** Tell the host that something it reports (a device's battery, a model list) changed. */
    fun refresh() { scope.launch { changed() } }

    // ----- devices --------------------------------------------------------------------------------

    suspend fun addDevice(device: Device) = withContext(ctx) {
        devices.devices[device.info.deviceId] = device
        connectionChanged(device)
    }

    private fun connectionChanged(device: Device) {
        log("info", "devices", "${device.info.name} ${if (device.connected) "connected" else "disconnected"}")
        bus.publish(
            if (device.connected) "device.connected" else "device.disconnected",
            buildJsonObject { put("deviceId", device.info.deviceId); put("deviceType", device.info.deviceType) },
        )
        changed()
    }

    /** Devices report input and state changes here: button, battery, indicator, connection, motion. */
    fun deviceEvent(deviceId: String, event: String, payload: JsonObject = JsonObject(emptyMap())) {
        scope.launch {
            val d = devices.devices[deviceId] ?: return@launch
            when (event) {
                "button" -> {
                    val kind = (payload["kind"] as? JsonPrimitive)?.content.takeIf { it in setOf("single", "double", "long") } ?: "single"
                    log("debug", "devices", "${d.info.name}: $kind press")
                    sendInput("button.pressed", buildJsonObject { put("deviceId", deviceId); put("deviceType", d.info.deviceType); put("kind", kind) }, deviceId)
                }
                "battery.low" -> {
                    log("warn", "devices", "${d.info.name} battery low (${d.info.battery.level}%)")
                    bus.publish("device.battery.low", buildJsonObject { put("deviceId", deviceId); put("level", d.info.battery.level) })
                    changed()
                }
                "connection" -> connectionChanged(d)
                "motion" -> bus.publish("motion.detected", buildJsonObject { put("deviceId", deviceId) })
                else -> changed() // indicator, battery level
            }
        }
    }

    /** Input events go to the active app only, starting it if needed. */
    private suspend fun sendInput(event: String, payload: JsonObject, deviceId: String?) {
        val id = activeAppId
        val app = id?.let { apps[it] }
        if (id == null || app == null) return log("info", "events", "$event ignored: no active app")
        try {
            if (app.state != AppState.Running) startLocked(id)
        } catch (e: Exception) {
            return log("warn", "events", "$event not delivered: ${e.message}")
        }
        if (deviceId != null) focus[id] = deviceId
        bus.publish(event, payload, id)
    }

    // ----- applications ---------------------------------------------------------------------------

    /** Replaces the set of keys vouched for by repositories. Apps already installed are re-rated. */
    fun vouch(keys: Set<String>) {
        if (keys == vouched) return
        vouched = keys
        scope.launch(ctx) { apps.values.forEach { it.trust = trustOf(it.signer) }; changed() }
    }

    private fun trustOf(signer: String?) = when (signer) {
        null -> Trust.Unsigned
        in trustedKeys, in vouched -> Trust.Trusted
        else -> Trust.Untrusted
    }

    private fun app(appId: String) = apps[appId] ?: fail(ErrorCode.INVALID_REQUEST, "App $appId is not installed")

    private fun spec(m: AppManifest, key: String) = m.settings.firstOrNull { it.key == key } ?: fail(ErrorCode.INVALID_REQUEST, "${m.name} has no setting \"$key\"")
    private fun setting(m: AppManifest, key: String): JsonElement = settings[m.id]?.get(key) ?: spec(m, key).default

    private fun writeSetting(app: AppRecord, key: String, value: JsonElement) {
        val spec = spec(app.manifest, key)
        spec.problem(value)?.let { fail(ErrorCode.INVALID_REQUEST, "\"$key\" $it") }
        if (setting(app.manifest, key) == value) return
        settings.getOrPut(app.manifest.id) { mutableMapOf() }[key] = value
        persist()
        bus.publish("settings.changed", buildJsonObject { put("key", key); put("value", value) }, app.manifest.id)
        changed()
    }

    /** The user changed one of an app's settings. */
    suspend fun setSetting(appId: String, key: String, value: JsonElement) = withContext(ctx) { writeSetting(app(appId), key, value) }

    private fun review(pkg: BugPackage): PackageReview {
        val trust = trustOf(pkg.signer)
        val previous = apps[pkg.manifest.id]
        val order = previous?.let { compareVersions(pkg.manifest.version, it.manifest.version) }
        val kind = when { order == null -> PackageReview.Kind.New; order > 0 -> PackageReview.Kind.Update; order == 0 -> PackageReview.Kind.Reinstall; else -> PackageReview.Kind.Downgrade }
        val problem = when {
            developerMode -> null
            trust != Trust.Trusted -> "Package is ${trust.name.lowercase()}; only packages signed by a trusted key can be installed outside developer mode"
            // An update has to come from whoever published the version that is installed.
            previous != null && previous.signer != pkg.signer -> "This package is signed by a different publisher than the ${previous.manifest.name} on this phone, so it cannot replace it"
            kind == PackageReview.Kind.Downgrade -> "${pkg.manifest.name} ${previous!!.manifest.version} is installed, and this package is the older ${pkg.manifest.version}"
            else -> null
        }
        return PackageReview(pkg.manifest, trust, previous?.manifest?.version, kind, pkg.manifest.permissions.filter { previous?.manifest?.permissions?.contains(it) != true }, problem)
    }

    /** Checks a .bug package and says what installing it would do. Changes nothing. */
    suspend fun reviewPackage(bytes: ByteArray): PackageReview = withContext(ctx) { review(BugPackage.read(bytes)) }

    /**
     * Validates and installs a .bug package. Installing over an existing app updates it in place:
     * its storage, settings and permissions stay, and it starts again if it was running.
     */
    suspend fun installApp(bytes: ByteArray): AppManifest = withContext(ctx) {
        val pkg = BugPackage.read(bytes) // paths, sizes, manifest, SDK compatibility and signature
        val checked = review(pkg)
        checked.problem?.let { fail(ErrorCode.INVALID_PACKAGE, it) }
        val trust = checked.trust
        val id = pkg.manifest.id
        val previous = apps[id]
        val wasRunning = previous?.state == AppState.Running || previous?.state == AppState.Starting
        if (previous != null) stopLocked(id)
        val dir = File(dataDir, "apps/$id").apply { mkdirs() }
        File(dir, "package.bug").writeBytes(bytes)
        // An update keeps only the grants the new version still asks for.
        permissions.list(id).filter { it !in pkg.manifest.permissions }.forEach { permissions.revoke(id, it) }
        // ... and only the setting values the new version still accepts.
        settings[id]?.entries?.removeAll { (key, value) -> pkg.manifest.settings.firstOrNull { it.key == key }?.problem(value) != null }
        val needsReview = pkg.manifest.permissions.any { previous?.manifest?.permissions?.contains(it) != true }
        if (needsReview) reviewed -= id else reviewed += id
        apps[id] = AppRecord(pkg.manifest, dir, trust, if (id in reviewed) AppState.Ready else AppState.Validated, pkg.signer)
        if (activeAppId == null) activeAppId = id
        persist()
        log("info", "apps", if (previous == null) "Installed ${pkg.manifest.name} ${pkg.manifest.version} (${trust.name.lowercase()})" else "Updated ${pkg.manifest.name} from ${previous.manifest.version} to ${pkg.manifest.version} (${trust.name.lowercase()})")
        if (wasRunning && id in reviewed) runCatching { startLocked(id) }
        pkg.manifest.requirements.ai.filter { !ai.supports(it) }.forEach { log("warn", "apps", "${pkg.manifest.name} needs $it, but no installed model provides it") }
        changed()
        pkg.manifest
    }

    /** The user's answer to the permission prompt: everything the app asked for, or the subset they allowed. */
    suspend fun grant(appId: String, only: List<String>? = null) = withContext(ctx) {
        val app = app(appId)
        for (p in only ?: app.manifest.permissions) {
            if (p !in app.manifest.permissions) fail(ErrorCode.INVALID_REQUEST, "$appId did not declare \"$p\"")
            permissions.grant(appId, p)
        }
        reviewed += appId
        if (app.state == AppState.Validated) app.state = AppState.Ready
        persist(); changed()
    }

    suspend fun revoke(appId: String, permission: String) = withContext(ctx) { app(appId); permissions.revoke(appId, permission) }

    suspend fun setActiveApp(appId: String?) = withContext(ctx) {
        if (appId != null) app(appId)
        activeAppId = appId
        persist(); changed()
    }

    suspend fun setOfflineMode(enabled: Boolean) = withContext(ctx) { ai.offlineMode = enabled; changed() }

    /** The address of the user's search service, or empty for none. */
    suspend fun setSearchUrl(url: String) = withContext(ctx) {
        val u = url.trim().trimEnd('/')
        if (u.isNotEmpty() && !Regex("^https?://[^/\\s]+(/[^\\s]*)?$").matches(u)) fail(ErrorCode.INVALID_REQUEST, "A search service address starts with http:// or https://")
        searchUrl = u; changed()
    }

    suspend fun startApp(appId: String) = withContext(ctx) { startLocked(appId) }

    private suspend fun startLocked(appId: String) {
        val app = app(appId)
        if (app.state == AppState.Running || app.state == AppState.Starting) return
        if (app.state == AppState.Validated) fail(ErrorCode.PERMISSION_DENIED, "${app.manifest.name} is waiting for its permissions to be reviewed")
        app.manifest.requirements.capabilities.firstOrNull { !devices.provides(it) }
            ?.let { fail(ErrorCode.CAPABILITY_UNAVAILABLE, "${app.manifest.name} needs $it, and no connected device provides it") }
        val pkg = BugPackage.read(File(app.dir, "package.bug").readBytes()) // integrity re-checked on every start
        app.state = AppState.Starting
        app.error = null
        changed()
        lateinit var sandbox: Sandbox
        sandbox = Sandbox(
            info = Sandbox.AppInfo(appId, app.manifest.name, app.manifest.version),
            code = pkg.files.getValue("main.js").decodeToString(),
            memoryMB = app.manifest.resources.memoryMB,
            executionLimitMs = executionLimitMs,
            onCall = { method, argsJson -> envelope(appId, method, argsJson) },
            onExit = { reason ->
                scope.launch {
                    if (app.sandbox !== sandbox) return@launch
                    release(appId, app)
                    app.state = if (reason != null) AppState.Crashed else AppState.Stopped
                    app.error = reason
                    if (reason != null) log("error", appId, "${app.manifest.name} stopped: $reason")
                    changed()
                }
            },
        )
        app.sandbox = sandbox
        sandbox.start() // on failure the sandbox reports through onExit, which marks the app Crashed
        if (app.sandbox === sandbox) {
            app.state = AppState.Running
            log("info", "apps", "${app.manifest.name} started")
            changed()
        }
    }

    /** Releases everything an app holds. Runs on stop and on crash. */
    private fun release(appId: String, app: AppRecord) {
        bus.unsubscribeAll(appId)
        ai.cancelOwner(appId)
        media.entries.removeAll { it.value.owner == appId }
        focus.remove(appId)
        app.sandbox = null
        app.screen = null
    }

    suspend fun stopApp(appId: String) = withContext(ctx) { stopLocked(appId) }

    private suspend fun stopLocked(appId: String) {
        val app = app(appId)
        val sandbox = app.sandbox ?: return
        sandbox.stop()
        release(appId, app)
        app.state = AppState.Stopped
        log("info", "apps", "${app.manifest.name} stopped")
        changed()
    }

    suspend fun uninstallApp(appId: String) = withContext(ctx) {
        val app = app(appId)
        val sandbox = app.sandbox
        release(appId, app)
        sandbox?.kill(null)
        apps.remove(appId)
        permissions.revokeAll(appId)
        reviewed -= appId
        settings.remove(appId)
        storage.clear(appId)
        app.dir.deleteRecursively()
        if (activeAppId == appId) activeAppId = null
        persist()
        log("info", "apps", "Removed ${app.manifest.name}")
        changed()
    }

    /** SEC-009: stop every app and every inference immediately. */
    suspend fun emergencyStop() = withContext(ctx) {
        ai.cancelAll()
        for ((id, app) in apps) {
            val sandbox = app.sandbox ?: continue
            release(id, app)
            sandbox.kill(null)
            app.state = AppState.Stopped
        }
        media.clear()
        log("warn", "system", "Emergency stop: all apps and inference stopped")
        changed()
    }

    /** A tap on a button, or a new pick in a choice, on an app's screen. */
    suspend fun uiAction(appId: String, actionId: String, value: String? = null, picked: List<Picked> = emptyList()) = withContext(ctx) {
        if (app(appId).screen?.accepts(actionId, value, picked.size) != true) fail(ErrorCode.INVALID_REQUEST, if (picked.isEmpty()) "Unknown action" else "That can't be sent here")
        val attachments = picked.map { attach(appId, it) }
        bus.publish("ui.action", buildJsonObject {
            put("actionId", actionId); if (value != null) put("value", value)
            if (attachments.isNotEmpty()) put("attachments", JsonArray(attachments))
        }, appId)
    }

    /** Turns what the user picked into what the app receives: an image handle, or a file's text. */
    private fun attach(appId: String, p: Picked): JsonObject {
        val name = p.name.filter { it >= ' ' }.take(120).ifEmpty { "file" }
        val b = p.bytes
        if (b.size > MAX_ATTACHMENT_BYTES) fail(ErrorCode.INVALID_REQUEST, "$name is too large")
        fun starts(vararg sig: Int) = b.size >= sig.size && sig.indices.all { b[it] == sig[it].toByte() }
        val image = when {
            starts(0xFF, 0xD8) -> "image/jpeg"
            starts(0x89, 0x50, 0x4E, 0x47) -> "image/png"
            starts(0x52, 0x49, 0x46, 0x46) && b.size > 12 && String(b, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "image/webp"
            else -> null
        }
        if (image != null) return buildJsonObject {
            put("kind", "image"); put("name", name)
            put("image", buildJsonObject { put("kind", "image"); put("id", putMedia(appId, "image", Media(b, image))); put("mime", image); put("size", b.size); put("deviceId", "user") })
        }
        val text = runCatching { Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(b)).toString() }.getOrNull()
        if (text == null || '\u0000' in text) fail(ErrorCode.INVALID_REQUEST, "$name is not a photo or a text file")
        return buildJsonObject { put("kind", "file"); put("name", name); put("mime", p.mime.take(80).ifEmpty { "text/plain" }); put("text", text.take(MAX_ATTACHMENT_TEXT)); put("truncated", text.length > MAX_ATTACHMENT_TEXT) }
    }

    suspend fun shutdown() = withContext(ctx) { apps.keys.toList().forEach { stopLocked(it) } }

    // ----- media ----------------------------------------------------------------------------------

    private fun putMedia(owner: String, kind: String, m: Media): String {
        val t = now()
        media.entries.removeAll { it.value.expires < t } // SEC-007: temporary media is discarded
        val id = "${kind}_${UUID.randomUUID()}"
        media[id] = StoredMedia(owner, kind, m, t + MEDIA_TTL_MS)
        return id
    }

    /** Handles are only valid for the app that captured them (no cross-app leakage). */
    private fun getMedia(owner: String, ref: JsonElement?, kind: String): Media {
        val id = ((ref as? JsonObject)?.get("id") as? JsonPrimitive)?.content
        val m = id?.let { media[it] }
        if (m == null || m.owner != owner || m.kind != kind || m.expires < now())
            fail(ErrorCode.INVALID_REQUEST, "Not a valid $kind handle (handles expire after two minutes)")
        return m.media
    }

    // ----- host API -------------------------------------------------------------------------------

    private suspend fun envelope(appId: String, method: String, argsJson: String): String = try {
        val value = call(appId, method, Json.parseToJsonElement(argsJson).jsonArray)
        buildJsonObject { put("ok", true); if (value != null) put("value", value) }.toString()
    } catch (e: BugOSException) {
        buildJsonObject { put("ok", false); putJsonObject("error") { put("code", e.code.name); put("message", e.message) } }.toString()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        buildJsonObject { put("ok", false); putJsonObject("error") { put("code", "INVALID_REQUEST"); put("message", e.message ?: e.toString()) } }.toString()
    }

    /** Every call an app makes lands here. Permissions are checked against current grants each time. */
    suspend fun call(appId: String, method: String, args: JsonArray): JsonElement? = withContext(ctx) {
        val app = app(appId)
        fun need(p: String) = permissions.check(appId, p)
        val a0 = args.getOrNull(0) as? JsonObject ?: JsonObject(emptyMap())
        fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        fun str(v: String?, name: String, max: Int = 20_000): String {
            if (v.isNullOrEmpty() || v.length > max) fail(ErrorCode.INVALID_REQUEST, "$name must be a non-empty string")
            return v
        }
        fun arg0(name: String, max: Int = 20_000) = str((args.getOrNull(0) as? JsonPrimitive)?.takeIf { it.isString }?.content, name, max)
        fun route(capability: String, preferred: String?) = devices.resolve(capability, preferred, focus[appId])
        suspend fun infer(capability: String, input: AiInput, model: String? = null): JsonObject =
            ai.request(capability, input, owner = appId, priority = if (appId == activeAppId) 10 else 0, timeoutMs = 180_000, model = model) // a cold start loads the model first

        when (method) {
            "log" -> {
                val level = arg0("level", 10).takeIf { it in setOf("debug", "info", "warn", "error") } ?: "info"
                log(level, appId, ((args.getOrNull(1) as? JsonPrimitive)?.content ?: "").take(2000)); null
            }
            "events.subscribe" -> {
                val event = arg0("event", 100)
                if (event !in app.manifest.events) fail(ErrorCode.PERMISSION_DENIED, "\"$event\" is not declared in the manifest's events")
                val inputOnly = event in INPUT_EVENTS
                bus.subscribe(appId, event) { name, payload ->
                    if (inputOnly && activeAppId != appId) return@subscribe
                    if (app.sandbox?.deliver(name, payload) != true) log("warn", appId, "$name dropped: app is not keeping up")
                }
                null
            }
            "device.list" -> buildJsonArray {
                for (d in devices.devices.values) add(buildJsonObject {
                    put("id", d.info.deviceId); put("name", d.info.name); put("type", d.info.deviceType); put("connected", d.connected)
                    put("battery", d.info.battery.level); put("capabilities", Json.encodeToJsonElement(d.info.capabilities))
                })
            }
            "camera.capture" -> {
                need("camera.capture")
                val d = route("camera.capture", a0.text("device"))
                val r = d.request("camera.capture", buildJsonObject { put("resolution", a0.text("resolution") ?: "640x480"); put("quality", (a0["quality"] as? JsonPrimitive)?.int ?: 80) })
                val bytes = Base64.getDecoder().decode(r.getValue("data").jsonPrimitive.content)
                val mime = r.text("mime") ?: "image/jpeg"
                note(ActivityEntry(now(), appId, "camera", d.info.deviceId))
                buildJsonObject { put("kind", "image"); put("id", putMedia(appId, "image", Media(bytes, mime))); put("mime", mime); put("size", bytes.size); put("deviceId", d.info.deviceId) }
            }
            "microphone.record" -> {
                need("microphone.record")
                val d = route("microphone.record", a0.text("device"))
                val durationMs = ((a0["durationMs"] as? JsonPrimitive)?.content?.toDoubleOrNull()?.toLong() ?: 4000).coerceIn(250, 15_000)
                val r = d.request("microphone.record", buildJsonObject { put("durationMs", durationMs) })
                val bytes = Base64.getDecoder().decode(r.getValue("data").jsonPrimitive.content)
                val mime = r.text("mime") ?: "audio/wav"
                note(ActivityEntry(now(), appId, "microphone", d.info.deviceId))
                buildJsonObject { put("kind", "audio"); put("id", putMedia(appId, "audio", Media(bytes, mime))); put("mime", mime); put("size", bytes.size); put("durationMs", durationMs); put("deviceId", d.info.deviceId) }
            }
            "audio.speak" -> {
                need("audio.speak")
                val text = arg0("text", 4000)
                val d = route("speaker", (args.getOrNull(1) as? JsonObject)?.text("device"))
                d.request("audio.play", buildJsonObject { put("text", text) })
                note(ActivityEntry(now(), appId, "speak", d.info.deviceId))
                _events.tryEmit(HostEvent.Spoke(appId, d.info.deviceId, text)); null
            }
            "haptics.vibrate" -> { need("haptics"); route("haptics", a0.text("device")).request("haptic.trigger"); null }

            "ai.chat" -> {
                need("ai.text")
                val model = a0.text("model")?.let { str(it, "model", 200) }
                val used = ai.modelFor("text.chat", model)?.id.orEmpty()
                // Streaming: the text so far is kept here, and the app's side collects it with "ai.chat.next".
                val key = a0.text("stream")?.takeIf { it.length <= 40 }?.let { "$appId/$it" }
                val flow = key?.let { k -> MutableStateFlow(0 to "").also { streams[k] = it } }
                val onText: ((String) -> Unit)? = flow?.let { f -> { text -> f.update { (it.first + 1) to text.take(20_000) } } }
                val r = try {
                    infer("text.chat", AiInput(buildJsonObject { put("prompt", str(a0.text("prompt"), "prompt")); a0.text("system")?.let { put("system", it) } }, onText = onText), model)
                } finally {
                    if (key != null) { streams.remove(key); flow?.value = -1 to "" }
                }
                JsonObject(r + ("model" to JsonPrimitive(used)))
            }
            "ai.chat.next" -> {
                need("ai.text")
                val flow = streams["$appId/${arg0("stream", 40)}"]
                val seen = (args.getOrNull(1) as? JsonPrimitive)?.content?.toIntOrNull() ?: 0
                val now = flow?.let { f -> withTimeoutOrNull(10_000) { f.first { it.first != seen } } ?: f.value }
                if (now == null || now.first < 0) JsonNull
                else { delay(50); flow.value.takeIf { it.first >= 0 }?.let { buildJsonObject { put("v", it.first); put("text", it.second) } } ?: JsonNull } // gather a few words per redraw
            }
            "ai.models" -> { need("ai.text"); buildJsonArray { for (m in ai.modelsFor("text.chat")) add(buildJsonObject { put("id", m.id); put("name", m.name); put("offline", m.offline) }) } }
            "ai.translate" -> { need("ai.text"); infer("text.translate", AiInput(buildJsonObject { put("text", str(a0.text("text"), "text")); put("to", str(a0.text("to"), "to", 20)); a0.text("from")?.let { put("from", it) } })) }
            "ai.embed" -> { need("ai.embed"); infer("text.embed", AiInput(buildJsonObject { put("text", str(a0.text("text"), "text")) })) }
            "ai.vision.analyze" -> { need("ai.vision"); infer("vision.analyze", AiInput(buildJsonObject { put("prompt", str(a0.text("prompt"), "prompt")) }, image = getMedia(appId, a0["image"], "image"))) }
            "ai.vision.ocr" -> { need("ai.vision"); infer("vision.ocr", AiInput(image = getMedia(appId, a0["image"], "image"))) }
            "ai.speech.transcribe" -> { need("ai.speech"); infer("speech.transcribe", AiInput(buildJsonObject { put("language", a0.text("language") ?: "auto") }, audio = getMedia(appId, a0["audio"], "audio"))) }

            "storage.get" -> { need("storage.private"); storage.get(appId, arg0("key", 200)) }
            "storage.set" -> { need("storage.private"); storage.set(appId, arg0("key", 200), args.getOrNull(1) ?: JsonNull); changed(); null }
            "storage.delete" -> { need("storage.private"); storage.delete(appId, arg0("key", 200)); null }
            "storage.keys" -> { need("storage.private"); buildJsonArray { storage.keys(appId).forEach { add(JsonPrimitive(it)) } } }

            "notifications.show" -> {
                need("notifications")
                val n = Notification(now(), appId, str(a0.text("title"), "title", 100), a0.text("body")?.take(500))
                notifications.addLast(n)
                if (notifications.size > 50) notifications.removeFirst()
                _events.tryEmit(HostEvent.Notified(n)); changed(); null
            }
            "ui.render" -> {
                // A message's picture stays for as long as the app keeps showing it, though its handle has run out.
                val shown = app.screen?.blocks.orEmpty().filterIsInstance<Block.Messages>().flatMap { it.items }.flatMap { it.attachments }
                val screen = parseScreen(args.getOrNull(0), thumb = { handle ->
                    val id = ((handle as? JsonObject)?.get("id") as? JsonPrimitive)?.content
                    shown.firstOrNull { it.id != null && it.id == id }?.media ?: getMedia(appId, handle, "image")
                }) { handle -> getMedia(appId, handle, "image") }
                if (screen.interactive && "ui.action" !in app.manifest.events) fail(ErrorCode.PERMISSION_DENIED, "Screens with buttons or choices need \"ui.action\" in the manifest's events")
                app.screen = screen
                changed(); null
            }
            "ui.show" -> { // the older card API, drawn as a simple screen
                val actions = (a0["actions"] as? JsonArray).orEmpty().take(6).mapNotNull { (it as? JsonObject)?.let { o -> Block.Action((o.text("id") ?: return@mapNotNull null).take(40), (o.text("label") ?: "").take(40), true) } }
                if (actions.isNotEmpty() && "ui.action" !in app.manifest.events) fail(ErrorCode.PERMISSION_DENIED, "Cards with actions need \"ui.action\" in the manifest's events")
                app.screen = Screen(
                    null,
                    listOfNotNull(
                        Block.Camera,
                        Block.Text(str(a0.text("title"), "title", 100), "title"),
                        a0.text("body")?.let { Block.Text(it.take(2000), "body") },
                        (a0["items"] as? JsonArray).orEmpty().take(20).map { Block.Item(((it as? JsonPrimitive)?.content ?: it.toString()).take(300), null) }.takeIf { it.isNotEmpty() }?.let(Block::Items),
                        actions.takeIf { it.isNotEmpty() }?.let(Block::Actions),
                        Block.Trigger(null, emptyList()),
                    ),
                )
                changed(); null
            }
            "settings.get" -> setting(app.manifest, arg0("key", 40))
            "settings.all" -> buildJsonObject { app.manifest.settings.forEach { put(it.key, setting(app.manifest, it.key)) } }
            "settings.set" -> { writeSetting(app, arg0("key", 40), args.getOrNull(1) ?: JsonNull); null }
            "code.run" -> buildJsonObject { put("result", code.run(arg0("source", 20_000))) }
            "web.search" -> {
                need("network")
                if (ai.offlineMode) fail(ErrorCode.OFFLINE_REQUIRED, "BugOS is in offline mode")
                val base = searchUrl.ifEmpty { localSearch?.invoke() ?: fail(ErrorCode.CAPABILITY_UNAVAILABLE, "Web search is not set up") }
                val query = arg0("query", 300)
                val data = try {
                    val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        searchWeb.fetch(WebRequest("$base/search?format=json&q=" + java.net.URLEncoder.encode(query, "UTF-8"), headers = mapOf("Accept" to "application/json")))
                    }
                    if (r.status != 200) error(r.status.toString())
                    Json.parseToJsonElement(r.body) as JsonObject
                } catch (e: Exception) {
                    fail(ErrorCode.CAPABILITY_UNAVAILABLE, "The search service did not answer (${e.message})")
                }
                note(ActivityEntry(now(), appId, "search", detail = query.take(80)))
                fun clean(v: JsonElement?, max: Int) = ((v as? JsonPrimitive)?.takeIf { it.isString }?.content ?: "").replace(Regex("<[^>]*>"), "").replace(Regex("\\s+"), " ").trim().take(max)
                buildJsonArray {
                    (data["results"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                        .map { Triple(clean(it["title"], 200), clean(it["url"], 500), clean(it["content"], 600)) }
                        .filter { (title, url) -> title.isNotEmpty() && Regex("^https?://").containsMatchIn(url) }
                        .take(6).forEach { (title, url, text) -> add(buildJsonObject { put("title", title); put("url", url); put("text", text) }) }
                }
            }
            "network.fetch" -> {
                need("network") // SEC-006: default-deny
                if (ai.offlineMode) fail(ErrorCode.OFFLINE_REQUIRED, "BugOS is in offline mode")
                val url = arg0("url", 2000)
                val init = args.getOrNull(1) as? JsonObject ?: JsonObject(emptyMap())
                val method = (init.text("method") ?: "GET").uppercase()
                if (method != "GET" && method != "POST") fail(ErrorCode.INVALID_REQUEST, "Only GET and POST requests are allowed")
                val headers = (init["headers"] as? JsonObject).orEmpty().entries.take(20).mapNotNull { (k, v) -> (v as? JsonPrimitive)?.takeIf { it.isString }?.let { k to it.content } }.toMap()
                val body = init.text("body")?.also { if (it.length > 100_000) fail(ErrorCode.INVALID_REQUEST, "The request body is too large") }
                val response = try {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { web.fetch(WebRequest(url, method, headers, body)) }
                } catch (e: BugOSException) {
                    throw e
                } catch (e: Exception) {
                    fail(ErrorCode.CAPABILITY_UNAVAILABLE, "Could not reach ${runCatching { java.net.URI(url).host }.getOrNull() ?: "the website"}")
                }
                note(ActivityEntry(now(), appId, "network", detail = runCatching { java.net.URI(url).host }.getOrNull()))
                buildJsonObject { put("status", response.status); put("body", response.body.take(PublicWeb.MAX_BODY)) }
            }
            else -> fail(ErrorCode.INVALID_REQUEST, "Unknown API \"$method\"")
        }
    }

    companion object { const val MEDIA_TTL_MS = 2 * 60 * 1000L }
}
