package dev.localml.bugos.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.TimeUnit

/** One request to an OpenAI-compatible chat endpoint, shaped from a BugOS capability call. */
object OpenAiChat {
    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    suspend fun run(endpoint: String, modelName: String, key: String?, displayName: String, capability: String, input: AiInput, timeoutMs: Int = 170_000): JsonObject = withContext(Dispatchers.IO) {
        fun message(role: String, content: String) = buildJsonObject { put("role", role); put("content", content) }
        fun withImage(prompt: String) = buildJsonObject {
            put("role", "user")
            put("content", buildJsonArray {
                add(buildJsonObject { put("type", "text"); put("text", prompt) })
                add(buildJsonObject { put("type", "image_url"); putJsonObject("image_url") { put("url", "data:${input.image!!.mime};base64,${Base64.getEncoder().encodeToString(input.image!!.bytes)}") } })
            })
        }
        val j = input.json
        val messages = buildJsonArray {
            when (capability) {
                "text.chat" -> { j.text("system")?.let { add(message("system", it)) }; add(message("user", j.text("prompt").orEmpty())) }
                "text.translate" -> {
                    add(message("system", "Translate the user's text${j.text("from")?.let { " from $it" }.orEmpty()} to ${j.text("to")}. Reply with the translation only."))
                    add(message("user", j.text("text").orEmpty()))
                }
                "vision.analyze" -> add(withImage(j.text("prompt").orEmpty()))
                "vision.ocr" -> add(withImage("Transcribe all text visible in this image exactly. Reply with the text only, or an empty reply if there is none."))
                else -> throw BugOSException(ErrorCode.MODEL_NOT_INSTALLED, "$displayName does not provide $capability")
            }
        }
        val streaming = input.onText != null && capability == "text.chat"
        val body = buildJsonObject { put("model", modelName); put("messages", messages); put("stream", streaming); put("max_tokens", 1024) }.toString().toByteArray()
        val connection = (URL("$endpoint/chat/completions").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; doOutput = true; connectTimeout = 8000; readTimeout = timeoutMs
            setRequestProperty("content-type", "application/json")
            if (key != null) setRequestProperty("authorization", "Bearer $key")
        }
        try {
            connection.outputStream.use { it.write(body) }
            if (connection.responseCode !in 200..299) {
                val detail = runCatching { connection.errorStream?.bufferedReader()?.use { it.readText() }?.take(200) }.getOrNull().orEmpty()
                throw BugOSException(ErrorCode.INFERENCE_FAILED, "$displayName returned an error (${connection.responseCode}). $detail".trim())
            }
            val text = if (streaming) {
                // Server-sent events: one "data: {...}" line per piece, then "data: [DONE]".
                val soFar = StringBuilder()
                connection.inputStream.bufferedReader().useLines { lines ->
                    for (line in lines) {
                        val data = line.removePrefix("data:").trim()
                        if (!line.startsWith("data:") || data == "[DONE]" || data.isEmpty()) continue
                        val piece = runCatching { Json.parseToJsonElement(data).jsonObject["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("delta")?.jsonObject?.get("content")?.jsonPrimitive?.takeIf { it.isString }?.content }.getOrNull() ?: continue
                        soFar.append(piece)
                        input.onText?.invoke(soFar.toString())
                    }
                }
                soFar.toString().trim()
            } else {
                val reply = Json.parseToJsonElement(connection.inputStream.bufferedReader().use { it.readText() }).jsonObject
                reply["choices"]?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.content.orEmpty().trim()
            }
            buildJsonObject { put("text", text); if (capability == "text.translate") { put("from", j.text("from") ?: "auto"); put("to", j.text("to")) } }
        } catch (e: IOException) {
            throw BugOSException(ErrorCode.INFERENCE_FAILED, "Couldn't reach $displayName: ${e.message}")
        } finally {
            connection.disconnect()
        }
    }
}

/**
 * llama.cpp, run as its own server process from the installed runtime. It listens only on this
 * device's loopback address, on a port picked at start, and needs a key that never leaves this
 * process, so other apps on the device cannot use it. One model is loaded at a time.
 *
 * [launcher] is what starts the server binary: empty on a desktop; on Android the system linker,
 * because Android does not let an app execute a downloaded file directly.
 */
class LlamaServer(
    private val home: File, private val launcher: List<String> = emptyList(), private val threads: Int = 4,
    /** Whether to put the model on the GPU. Asked at each start, since the installed build can change. */
    private val gpu: () -> Boolean = { false },
    private val libraryPath: List<String> = emptyList(),
    private val log: (String) -> Unit = {},
) {
    private val lock = Mutex()
    private var process: Process? = null
    private var port = 0
    private val key = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
    private val tail = ConcurrentLinkedDeque<String>()
    @Volatile var loaded: String? = null
        private set
    @Volatile private var cpuVariant: String? = null

    /**
     * Starts the binary just far enough to print its version. This proves the device will run it
     * and that all of its libraries load, without needing a model.
     */
    suspend fun check(): String = withContext(Dispatchers.IO) {
        val binary = File(home, "llama-server")
        if (!binary.exists()) throw BugOSException(ErrorCode.MODEL_NOT_INSTALLED, "llama.cpp isn't installed.")
        val p = try {
            env(ProcessBuilder(launcher + listOf(binary.path, "--version"))).start()
        } catch (e: IOException) { throw BugOSException(ErrorCode.INFERENCE_FAILED, "This device refused to start llama.cpp: ${e.message}") }
        val out = p.inputStream.bufferedReader().use { it.readText() }
        if (!p.waitFor(20, TimeUnit.SECONDS)) { p.destroyForcibly(); throw BugOSException(ErrorCode.TIMEOUT, "llama.cpp did not answer.") }
        val version = out.lineSequence().firstOrNull { it.startsWith("version:") }?.removePrefix("version:")?.trim()
        if (p.exitValue() != 0 || version == null) throw BugOSException(ErrorCode.INFERENCE_FAILED, "llama.cpp did not start: ${out.lineSequence().lastOrNull { it.isNotBlank() }?.take(200) ?: "exit ${p.exitValue()}"}")
        version
    }

    /**
     * The download carries a build of the CPU code for every generation of processor, and a device
     * only ever uses one. Once a model has loaded and the server has said which, the rest are deleted.
     */
    private fun trim() {
        val used = cpuVariant ?: return
        val variants = home.listFiles { f -> f.name.startsWith("libggml-cpu") && f.name.endsWith(".so") } ?: return
        if (variants.size > 1 && variants.any { it.name == used }) variants.filter { it.name != used }.forEach { it.delete() }
    }

    private fun health(): Int = try {
        (URL("http://127.0.0.1:$port/health").openConnection() as HttpURLConnection).run { connectTimeout = 1000; readTimeout = 2000; try { responseCode } finally { disconnect() } }
    } catch (_: IOException) { -1 }

    /** Where the model is running: "GPU" or "CPU". */
    @Volatile var accelerator: String? = null
        private set

    private fun env(b: ProcessBuilder) = b.directory(home).redirectErrorStream(true).apply {
        environment()["LD_LIBRARY_PATH"] = (listOf(home.path) + libraryPath).joinToString(":")
        environment()["DYLD_LIBRARY_PATH"] = home.path
    }

    /** The GPUs llama.cpp can use on this device, by name. Empty when it has only the CPU. */
    suspend fun devices(): List<String> = withContext(Dispatchers.IO) {
        val p = env(ProcessBuilder(launcher + listOf(File(home, "llama-server").path, "--list-devices"))).start()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        if (!p.waitFor(20, TimeUnit.SECONDS)) p.destroyForcibly()
        // Only graphics processors: a build may also list an NPU, which needs models prepared for it.
        out.lineSequence().dropWhile { "Available devices" !in it }.drop(1).map { it.trim() }.filter { it.startsWith("GPU") || it.startsWith("Vulkan") }.toList()
    }

    private suspend fun start(id: String, model: File, mmproj: File?, startTimeoutMs: Long) {
        val device = if (gpu()) runCatching { devices().firstOrNull()?.substringBefore(':') }.getOrNull() else null
        if (device != null) {
            try { return start(id, model, mmproj, startTimeoutMs, device) }
            catch (e: BugOSException) { if (e.code == ErrorCode.MODEL_NOT_INSTALLED) throw e; log("GPU start failed, falling back to the CPU: ${e.message}") }
        }
        start(id, model, mmproj, startTimeoutMs, null)
    }

    private suspend fun start(id: String, model: File, mmproj: File?, startTimeoutMs: Long, device: String?) = withContext(Dispatchers.IO) {
        val onGpu = device != null
        stopLocked()
        val binary = File(home, "llama-server")
        if (!binary.exists()) throw BugOSException(ErrorCode.MODEL_NOT_INSTALLED, "llama.cpp isn't installed. Add it in Models → Runtimes.")
        if (!model.exists()) throw BugOSException(ErrorCode.MODEL_NOT_INSTALLED, "The model file is no longer on this device.")
        port = ServerSocket(0).use { it.localPort }
        val command = launcher + listOf(binary.path, "-m", model.path, "--host", "127.0.0.1", "--port", "$port", "--api-key", key, "-c", "4096", "-t", "$threads", "--parallel", "1", "-ngl", if (onGpu) "99" else "0") + (device?.let { listOf("--device", it) } ?: emptyList()) +
            (mmproj?.let { listOf("--mmproj", it.path) } ?: emptyList())
        tail.clear()
        val p = env(ProcessBuilder(command)).start()
        process = p
        Thread({
            runCatching { p.inputStream.bufferedReader().forEachLine { line ->
                tail.add(line); while (tail.size > 30) tail.poll(); log(line)
                if ("loaded" in line && "backend" in line) CPU_LIB.find(line)?.let { cpuVariant = it.value }
            } }
        }, "llama-server-log").apply { isDaemon = true }.start()
        val deadline = System.currentTimeMillis() + startTimeoutMs
        while (true) {
            if (!p.isAlive) { process = null; throw BugOSException(ErrorCode.INFERENCE_FAILED, "llama.cpp could not start: ${reason()}") }
            if (health() == 200) break // 503 while the model is still loading
            if (System.currentTimeMillis() > deadline) { stopLocked(); throw BugOSException(ErrorCode.TIMEOUT, "The model took too long to load.") }
            delay(250)
        }
        loaded = id
        accelerator = if (onGpu) "GPU" else "CPU"
        log("model ready on $accelerator")
        trim()
    }

    private fun reason() = tail.lastOrNull { Regex("error|failed|unable|denied|cannot", RegexOption.IGNORE_CASE).containsMatchIn(it) } ?: tail.lastOrNull() ?: "it exited without saying why"

    suspend fun run(id: String, name: String, model: File, mmproj: File?, capability: String, input: AiInput, startTimeoutMs: Long = 150_000): JsonObject = lock.withLock {
        if (loaded != id || process?.isAlive != true) start(id, model, mmproj, startTimeoutMs)
        OpenAiChat.run("http://127.0.0.1:$port/v1", name, key, name, capability, input)
    }

    private fun stopLocked() {
        loaded = null
        process?.let { p -> p.destroy(); if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroyForcibly() }
        process = null
    }

    /** Stops the server and frees the model's memory. It starts again on the next request. */
    suspend fun stop() = lock.withLock { stopLocked() }
    fun stopIfIdle() { if (lock.tryLock()) try { stopLocked() } finally { lock.unlock() } }
    private companion object { val CPU_LIB = Regex("libggml-cpu[\\w.-]*\\.so") }

    /** For emergency stop: ends the process even in the middle of a request. */
    fun kill() { loaded = null; process?.destroyForcibly() }
}
