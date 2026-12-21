package dev.localml.bugos.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

val SCENES = mapOf(
    "resistor" to ("A through-hole resistor lying on a green circuit board." to ""),
    "sign" to ("A green sign that reads SALIDA DE EMERGENCIA." to "Salida de emergencia"),
    "mushroom" to ("A red mushroom with white warts." to ""),
)

/** A simulated device. The camera returns the scene id as its "image", which the mock backend understands. */
class FakeDevice(type: String, id: String, name: String, speaker: Boolean) : Device {
    override val info = DeviceInfo(
        deviceId = id, deviceType = type, name = name, model = "fake", firmwareVersion = "test",
        capabilities = mapOf(
            "camera" to mapOf("available" to true, "capture" to true),
            "microphone" to mapOf("available" to true, "record" to true),
            "button" to mapOf("available" to true),
            "speaker" to mapOf("available" to speaker),
        ),
        battery = Battery(80),
    )
    @Volatile override var connected = true
    @Volatile override var recording = false
    @Volatile var scene = "resistor"
    @Volatile var utterance = "Thank you"
    val spoken = java.util.concurrent.CopyOnWriteArrayList<String>()
    val wasRecording = java.util.concurrent.CopyOnWriteArrayList<String>()

    private fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray())

    override suspend fun request(action: String, payload: JsonObject): JsonObject {
        if (!connected) throw BugOSException(ErrorCode.DEVICE_DISCONNECTED, "${info.name} is not connected")
        return when (action) {
            "camera.capture" -> { recording = true; wasRecording += action; delay(5); recording = false; buildJsonObject { put("mime", "image/x-test"); put("data", b64(scene)) } }
            "microphone.record" -> { recording = true; delay(5); recording = false; buildJsonObject { put("mime", "audio/x-test"); put("data", b64(utterance)) } }
            "audio.play" -> {
                if (!info.capabilities.provides("speaker")) throw BugOSException(ErrorCode.CAPABILITY_UNAVAILABLE, "${info.name} has no speaker")
                spoken += payload.getValue("text").jsonPrimitive.content; JsonObject(emptyMap())
            }
            else -> throw BugOSException(ErrorCode.CAPABILITY_UNAVAILABLE, "${info.name} does not support $action")
        }
    }
}

class MockBackend(private val delayMs: Long = 0) : Backend {
    override val id = "mock"
    private val phrases = listOf(
        mapOf("en" to "emergency exit", "es" to "salida de emergencia", "fr" to "sortie de secours"),
        mapOf("en" to "thank you", "es" to "gracias", "fr" to "merci"),
    )

    override suspend fun run(model: ModelInfo, capability: String, input: AiInput): JsonObject {
        if (delayMs > 0) delay(delayMs)
        fun text(key: String) = input.json[key]?.jsonPrimitive?.content.orEmpty()
        return buildJsonObject {
            when (capability) {
                "vision.analyze" -> put("text", SCENES[input.image!!.bytes.decodeToString()]?.first ?: "unknown")
                "vision.ocr" -> put("text", SCENES[input.image!!.bytes.decodeToString()]?.second ?: "")
                "speech.transcribe" -> { put("text", input.audio!!.bytes.decodeToString()); put("language", "en") }
                "text.translate" -> {
                    val row = phrases.firstOrNull { text("text").trim().lowercase() in it.values }
                    put("text", row?.get(text("to")) ?: "[${text("to")}] ${text("text")}"); put("to", text("to"))
                }
                else -> put("text", "mock: ${text("prompt")}")
            }
        }
    }

    companion object {
        val MODEL = ModelInfo("mock", "Mock", AI_CAPABILITIES, "mock", offline = true, license = "test")
    }
}

fun resource(name: String): ByteArray = FakeDevice::class.java.getResourceAsStream("/$name")!!.readBytes()
val TRUSTED: Set<String> = Json.parseToJsonElement(resource("trusted-keys.json").decodeToString()).jsonArray.map { it.jsonPrimitive.content }.toSet()

fun manifestJson(id: String = "com.test.app", permissions: String = """["camera.capture","ai.vision","audio.speak","storage.private"]""", events: String = """["button.pressed"]""", extra: String = "") =
    """{"id":"$id","name":"Test","description":"Test app","version":"1.0.0","sdkVersion":"0.1.0","entry":"main.js","author":"Tests",
       "permissions":$permissions,"events":$events,"requirements":{"capabilities":[],"ai":[]},
       "resources":{"memoryMB":32,"backgroundExecution":false,"networkAccess":false}$extra}"""

fun zipOf(files: Map<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { out ->
    ZipOutputStream(out).use { zip -> for ((name, data) in files) { zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry() } }
}.toByteArray()

/** Packs plain JavaScript as an unsigned app. `body` is the inside of onStart(ctx). */
fun pack(body: String, manifest: String = manifestJson(), extra: Map<String, ByteArray> = emptyMap()): ByteArray =
    zipOf(mapOf("manifest.json" to manifest.toByteArray(), "main.js" to "var __bugosApp = { default: { async onStart(ctx) { $body } } };".toByteArray()) + extra)

const val DESCRIBE = """ctx.events.on("button.pressed", async () => {
  const image = await ctx.camera.capture();
  const r = await ctx.ai.vision.analyze({ image, prompt: "Describe" });
  await ctx.audio.speak(r.text);
});"""

class Rig(dataDir: File = Files.createTempDirectory("bugos-test").toFile(), developerMode: Boolean = true, trusted: Set<String> = emptySet(), web: WebFetcher = PublicWeb, searchWeb: WebFetcher = DirectWeb) {
    val host = BugOSHost(dataDir, developerMode, trusted, executionLimitMs = 500, web = web, searchWeb = searchWeb)
    val phone = FakeDevice("phone", "phone_local", "This phone", speaker = true).apply { scene = "sign" }
    val beetle = FakeDevice("wearable", "beetle_001", "Beetle", speaker = false)

    init {
        host.ai.registerBackend(MockBackend())
        host.ai.registerModel(MockBackend.MODEL)
        runBlocking { host.addDevice(phone); host.addDevice(beetle) }
    }

    /** Install, grant everything, make active and start. */
    suspend fun run(bytes: ByteArray): String {
        val m = host.installApp(bytes)
        host.grant(m.id); host.setActiveApp(m.id); host.startApp(m.id)
        return m.id
    }

    fun press(device: FakeDevice, kind: String = "single") = host.deviceEvent(device.info.deviceId, "button", buildJsonObject { put("kind", kind) })
    fun app(id: String = "com.test.app") = host.state.value.apps.first { it.id == id }
}

suspend fun until(what: String = "condition", ms: Long = 5000, check: () -> Boolean) = withTimeout(ms) {
    while (!check()) delay(10)
}.let { }

fun test(block: suspend () -> Unit) = runBlocking { withTimeout(30_000) { block() } }
