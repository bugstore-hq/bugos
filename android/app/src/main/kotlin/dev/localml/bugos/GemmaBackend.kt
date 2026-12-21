package dev.localml.bugos

import android.app.Application
import com.google.ai.edge.litertlm.Backend as Accelerator
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import dev.localml.bugos.core.AiInput
import dev.localml.bugos.core.Backend
import dev.localml.bugos.core.BugOSException
import dev.localml.bugos.core.ErrorCode
import dev.localml.bugos.core.InstalledModel
import dev.localml.bugos.core.ModelInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

/**
 * Runs models from the shared library on the phone with LiteRT-LM. One model is kept loaded and
 * shared by every app; it is unloaded when the system is short of memory or on emergency stop.
 */
class GemmaBackend(private val app: Application) : Backend {
    override val id = BACKEND
    private val lock = Mutex()
    private var engine: Engine? = null
    private var loaded: String? = null
    @Volatile var accelerator: String? = null
        private set

    private fun open(path: String): Engine {
        val cache = app.cacheDir.path
        // The GPU is several times faster; fall back to the CPU on phones where it cannot run the model.
        runCatching {
            return Engine(EngineConfig(path, Accelerator.GPU(), Accelerator.GPU(), Accelerator.CPU(), null, null, cache)).also { it.initialize(); accelerator = "GPU" }
        }.onFailure { BugLog.write("models", "GPU load failed, using CPU: ${it.message}") }
        return Engine(EngineConfig(path, Accelerator.CPU(), Accelerator.CPU(), Accelerator.CPU(), null, null, cache)).also { it.initialize(); accelerator = "CPU" }
    }

    /** The name of the model being loaded into memory right now, if any. Loading is the slow part of a first request. */
    val loading = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    private fun loadLocked(model: ModelInfo) {
        if (loaded == model.id) return
        val path = model.options.getValue("path")
        unloadLocked()
        if (!File(path).exists()) throw BugOSException(ErrorCode.MODEL_NOT_INSTALLED, "${model.name} is no longer on this phone")
        val started = System.currentTimeMillis()
        loading.value = model.name
        try {
            engine = try { open(path) } catch (e: Throwable) { throw BugOSException(ErrorCode.INFERENCE_FAILED, "${model.name} could not be loaded: ${e.message}") }
            loaded = model.id
            BugLog.write("models", "${model.name} loaded on LiteRT-LM ($accelerator) in ${System.currentTimeMillis() - started} ms")
            warmUp(model)
        } finally { loading.value = null }
    }

    /**
     * The first answer after a load is several seconds slower than the rest, because the GPU prepares
     * its programs on first use. A throwaway request here pays that cost before the user asks anything.
     */
    private fun warmUp(model: ModelInfo) {
        val started = System.currentTimeMillis()
        runCatching {
            val contents = if ("vision.analyze" in model.capabilities) {
                val photo = java.io.ByteArrayOutputStream().also {
                    android.graphics.Bitmap.createBitmap(640, 480, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.GRAY) }.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, it)
                }.toByteArray()
                Contents.of(Content.ImageBytes(photo), Content.Text("Reply with one word."))
            } else Contents.of(Content.Text("Reply with one word."))
            engine!!.createConversation(ConversationConfig()).use { it.sendMessage(contents) }
        }.onFailure { BugLog.write("models", "warm-up skipped: ${it.message}") }
            .onSuccess { BugLog.write("models", "${model.name} warmed up in ${System.currentTimeMillis() - started} ms") }
    }

    /** Loads the model ahead of the first request, so opening an app does the waiting instead of the first press. */
    suspend fun warm(model: ModelInfo) = withContext(Dispatchers.Default) { lock.withLock { runCatching { loadLocked(model) } } }

    override suspend fun run(model: ModelInfo, capability: String, input: AiInput): JsonObject = withContext(Dispatchers.Default) {
        lock.withLock {
            loadLocked(model)
            fun text(key: String) = (input.json[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            var system: String? = null
            val contents = when (capability) {
                "text.chat" -> { system = text("system"); Contents.of(text("prompt").orEmpty()) }
                "text.translate" -> {
                    system = "You are a translator. Translate the user's text${text("from")?.let { " from $it" }.orEmpty()} into the language with code \"${text("to")}\". Reply with the translation only."
                    Contents.of(text("text").orEmpty())
                }
                "vision.analyze" -> Contents.of(Content.ImageBytes(input.image!!.bytes), Content.Text(text("prompt").orEmpty()))
                else -> throw BugOSException(ErrorCode.MODEL_NOT_INSTALLED, "${model.name} does not provide $capability")
            }
            val config = if (system != null) ConversationConfig(Contents.of(system)) else ConversationConfig()
            val began = System.currentTimeMillis()
            val conversation = engine!!.createConversation(config)
            val opened = System.currentTimeMillis()
            fun textOf(m: com.google.ai.edge.litertlm.Message) = m.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
            val onText = input.onText
            val answer = conversation.use {
                if (onText == null || capability != "text.chat") textOf(it.sendMessage(contents))
                else {
                    // Pieces arrive as they are written. Some versions send each piece, some the text so far: handle both.
                    val soFar = StringBuilder()
                    var pieces = 0
                    it.sendMessageStream(contents).collect { m ->
                        val piece = textOf(m)
                        if (pieces++ == 0) BugLog.write("models", "$capability: first words after ${System.currentTimeMillis() - opened} ms")
                        if (piece.length > soFar.length && piece.startsWith(soFar)) { soFar.setLength(0); soFar.append(piece) } else soFar.append(piece)
                        onText(soFar.toString())
                    }
                    soFar.toString()
                }
            }.trim()
            BugLog.write("models", "$capability: conversation ${opened - began} ms, answer ${System.currentTimeMillis() - opened} ms for ${answer.split(Regex("\\s+")).size} words${input.image?.let { ", photo ${it.bytes.size / 1024} KB" }.orEmpty()}")
            buildJsonObject { put("text", answer); if (capability == "text.translate") { put("from", text("from") ?: "auto"); put("to", text("to")) } }
        }
    }

    private fun unloadLocked() { runCatching { engine?.close() }; engine = null; loaded = null }

    /** Frees the model's memory. It is loaded again on the next request. */
    suspend fun unload() = lock.withLock { unloadLocked() }
    fun unloadIfIdle() { if (lock.tryLock()) try { unloadLocked() } finally { lock.unlock() } }
    val loadedModel get() = loaded

    companion object {
        const val BACKEND = "litertlm"
        fun info(model: InstalledModel, file: File) = ModelInfo(model.id, model.name, model.capabilities, BACKEND, offline = true, license = model.license ?: "See the model's page", options = mapOf("path" to file.path))
    }
}
