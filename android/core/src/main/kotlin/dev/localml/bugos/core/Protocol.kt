package dev.localml.bugos.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement

const val SDK_VERSION = "0.1.0"
const val PROTOCOL_VERSION = "1.0"

enum class ErrorCode {
    PERMISSION_DENIED, DEVICE_DISCONNECTED, CAPABILITY_UNAVAILABLE, MODEL_NOT_INSTALLED, RESOURCE_LIMIT,
    INFERENCE_FAILED, TIMEOUT, OFFLINE_REQUIRED, CANCELLED, INVALID_REQUEST, INVALID_PACKAGE,
}

class BugOSException(val code: ErrorCode, message: String) : Exception(message)

val PERMISSIONS = setOf(
    "camera.capture", "microphone.record", "ai.text", "ai.vision", "ai.speech", "ai.embed",
    "audio.speak", "storage.private", "notifications", "haptics", "network",
)
val EVENTS = setOf(
    "device.connected", "device.disconnected", "device.battery.low", "button.pressed",
    "motion.detected", "ui.action", "settings.changed", "permission.revoked",
)

/** Events routed only to the active (foreground) app. */
val INPUT_EVENTS = setOf("button.pressed", "ui.action")
val AI_CAPABILITIES = setOf("text.chat", "text.translate", "text.embed", "vision.analyze", "vision.ocr", "speech.transcribe")

/** Devices advertise what they can do, not what they are. */
typealias Capabilities = Map<String, Map<String, Boolean>>

/** `"camera.capture"` means the camera is available and supports capture; `"speaker"` means a speaker is available. */
fun Capabilities.provides(capability: String): Boolean {
    val parts = capability.split(".", limit = 2)
    val group = this[parts[0]] ?: return false
    if (group["available"] != true) return false
    return parts.size == 1 || group[parts[1]] == true
}

@Serializable
data class Battery(val level: Int, val charging: Boolean = false)

@Serializable
data class DeviceInfo(
    val deviceId: String,
    val deviceType: String,
    val name: String,
    val model: String,
    val firmwareVersion: String,
    val protocolVersion: String = PROTOCOL_VERSION,
    val capabilities: Capabilities,
    val battery: Battery,
)

@Serializable
data class Requirements(val capabilities: List<String>, val ai: List<String>, val optionalAi: List<String> = emptyList())

val ICON_SYMBOLS = setOf("eye", "translate", "leaf", "mic", "chat", "camera", "book", "spark", "bug")

@Serializable
data class AppIcon(val symbol: String, val color: String)

@Serializable
data class Highlight(val title: String, val text: String)

@Serializable
data class Setup(val highlights: List<Highlight> = emptyList())

@Serializable
data class Option(val value: String, val label: String)

/** One of the app's own settings. BugOS renders it, stores it and tells the app when it changes. */
@Serializable
data class SettingSpec(
    val key: String,
    val label: String,
    val type: String, // toggle | choice | text
    val default: JsonElement,
    val description: String? = null,
    val options: List<Option> = emptyList(),
    val placeholder: String? = null,
) {
    /** The reason a value is not valid for this setting, or null. */
    fun problem(value: JsonElement?): String? {
        val p = value as? kotlinx.serialization.json.JsonPrimitive
        return when (type) {
            "toggle" -> if (p != null && !p.isString && (p.content == "true" || p.content == "false")) null else "must be true or false"
            "choice" -> if (p != null && p.isString && options.any { it.value == p.content }) null else "is not one of the options"
            else -> if (p != null && p.isString && p.content.length <= 500) null else "must be text of at most 500 characters"
        }
    }
}

@Serializable
data class Resources(val memoryMB: Int, val backgroundExecution: Boolean, val networkAccess: Boolean)

@Serializable
data class AppManifest(
    val id: String,
    val name: String,
    val description: String,
    val version: String,
    val sdkVersion: String,
    val entry: String,
    val author: String,
    val permissions: List<String>,
    val events: List<String>,
    val requirements: Requirements,
    val resources: Resources,
    val icon: AppIcon? = null,
    val setup: Setup? = null,
    val settings: List<SettingSpec> = emptyList(),
)

internal val LenientJson = Json { ignoreUnknownKeys = true }
private val SEMVER = Regex("""^\d+\.\d+\.\d+$""")
private val APP_ID = Regex("""^[a-z][a-z0-9]*(\.[a-z][a-z0-9-]*)+$""")

/** Pre-1.0: the minor version must match. */
fun sdkCompatible(appSdk: String, hostSdk: String = SDK_VERSION): Boolean {
    val (aMaj, aMin) = appSdk.split(".").map { it.toInt() }
    val (hMaj, hMin) = hostSdk.split(".").map { it.toInt() }
    return aMaj == hMaj && if (aMaj > 0) aMin <= hMin else aMin == hMin
}

/** Parses and validates a manifest. Throws INVALID_PACKAGE listing every problem. */
fun parseManifest(json: JsonElement): AppManifest {
    val m = try {
        LenientJson.decodeFromJsonElement<AppManifest>(json)
    } catch (e: Exception) {
        throw BugOSException(ErrorCode.INVALID_PACKAGE, "invalid manifest: ${e.message?.lineSequence()?.firstOrNull()}")
    }
    val errors = mutableListOf<String>()
    fun text(name: String, value: String, max: Int) {
        if (value.isEmpty() || value.length > max) errors += "\"$name\" must be a non-empty string of at most $max characters"
    }
    if (!APP_ID.matches(m.id) || m.id.length > 100) errors += "\"id\" must be a reverse-DNS identifier such as com.example.app"
    text("name", m.name, 40); text("description", m.description, 200); text("author", m.author, 80)
    if (!SEMVER.matches(m.version)) errors += "\"version\" must be semantic (1.2.3)"
    if (!SEMVER.matches(m.sdkVersion)) errors += "\"sdkVersion\" must be semantic (1.2.3)"
    else if (!sdkCompatible(m.sdkVersion)) errors += "sdkVersion ${m.sdkVersion} is not compatible with this BugOS (SDK $SDK_VERSION)"
    if (m.entry != "main.js") errors += "\"entry\" must be \"main.js\""
    fun list(name: String, values: List<String>, allowed: Set<String>?) {
        if (values.toSet().size != values.size) errors += "\"$name\" has duplicates"
        if (allowed != null) values.filter { it !in allowed }.forEach { errors += "\"$name\" has unknown entry \"$it\"" }
    }
    list("permissions", m.permissions, PERMISSIONS); list("events", m.events, EVENTS)
    list("requirements.capabilities", m.requirements.capabilities, null); list("requirements.ai", m.requirements.ai, AI_CAPABILITIES)
    list("requirements.optionalAi", m.requirements.optionalAi, AI_CAPABILITIES)
    m.icon?.let {
        if (it.symbol !in ICON_SYMBOLS) errors += "\"icon.symbol\" must be one of ${ICON_SYMBOLS.joinToString()}"
        if (!Regex("^#[0-9a-fA-F]{6}$").matches(it.color)) errors += "\"icon.color\" must be a colour such as #C6F36B"
    }
    m.setup?.let { s ->
        if (s.highlights.size > 4 || s.highlights.any { it.title.isEmpty() || it.title.length > 60 || it.text.isEmpty() || it.text.length > 200 })
            errors += "\"setup.highlights\" must be up to four { title, text } entries"
    }
    if (m.settings.size > 20) errors += "\"settings\" must be an array of at most 20 settings"
    val keys = HashSet<String>()
    for (st in m.settings) {
        if (!Regex("^[a-z][a-zA-Z0-9]{0,39}$").matches(st.key)) { errors += "each setting needs a camelCase \"key\""; continue }
        if (!keys.add(st.key)) errors += "setting \"${st.key}\" is declared twice"
        if (st.label.isEmpty() || st.label.length > 60) errors += "setting \"${st.key}\" needs a label"
        if ((st.description?.length ?: 0) > 200) errors += "setting \"${st.key}\" has an invalid description"
        if (st.type !in setOf("toggle", "choice", "text")) { errors += "setting \"${st.key}\" has unknown type \"${st.type}\""; continue }
        if (st.type == "choice" && (st.options.size !in 2..12 || st.options.any { it.value.isEmpty() || it.label.isEmpty() })) { errors += "setting \"${st.key}\" needs two to twelve options"; continue }
        st.problem(st.default)?.let { errors += "setting \"${st.key}\": default $it" }
    }
    if (m.resources.memoryMB !in 16..256) errors += "\"resources.memoryMB\" must be between 16 and 256"
    if (("network" in m.permissions) != m.resources.networkAccess) errors += "the \"network\" permission and \"resources.networkAccess\" must be declared together"
    if (errors.isNotEmpty()) throw BugOSException(ErrorCode.INVALID_PACKAGE, "invalid manifest: ${errors.joinToString("; ")}")
    return m
}
