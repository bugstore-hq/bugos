package dev.localml.bugos

import dev.localml.bugos.core.AiInput
import dev.localml.bugos.core.Backend
import dev.localml.bugos.core.BugOSException
import dev.localml.bugos.core.ErrorCode
import dev.localml.bugos.core.InstalledModel
import dev.localml.bugos.core.LlamaServer
import dev.localml.bugos.core.ModelInfo
import dev.localml.bugos.core.ModelStore
import dev.localml.bugos.core.Pcm
import dev.localml.bugos.core.RuntimeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

// Backends for the optional runtimes. Neither runtime is inside the app: each is used only after
// the user has installed it from Models → Runtimes, and stops being used the moment it is removed.

private fun missing(what: String) = BugOSException(ErrorCode.MODEL_NOT_INSTALLED, "$what isn't installed. Add it in Models → Runtimes.")

/** GGUF models on llama.cpp, run as a local server process from the installed runtime. */
class LlamaBackend(private val runtimes: RuntimeStore) : Backend {
    override val id = BACKEND
    // Android will not execute a downloaded file directly, so the system linker is asked to run it.
    // Only a build with a GPU engine is asked to use the GPU; it falls back to the CPU if that fails.
    private val server = server(runtimes.home(RUNTIME)) { runtimes.variant(RUNTIME) != null && runtimes.variant(RUNTIME) != "general" }
    val accelerator get() = server.accelerator
    /** The GPUs llama.cpp found on this phone. */
    suspend fun devices() = runCatching { server.devices() }.getOrDefault(emptyList())

    override suspend fun run(model: ModelInfo, capability: String, input: AiInput): JsonObject {
        if (RUNTIME !in runtimes.installed.value) throw missing("llama.cpp")
        return server.run(model.id, model.name, File(model.options.getValue("path")), model.options["mmproj"]?.let(::File), capability, input)
    }

    val loadedModel get() = server.loaded
    /** Returns llama.cpp's version if this phone will run it. */
    suspend fun check() = server.check()
    suspend fun unload() = server.stop()
    fun unloadIfIdle() = server.stopIfIdle()
    fun kill() = server.kill()

    companion object {
        const val BACKEND = "llamacpp"
        const val RUNTIME = "llamacpp"
        fun server(home: File, gpu: () -> Boolean) = LlamaServer(
            home, listOf("/system/bin/linker64"), threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 6), gpu = gpu,
            libraryPath = listOf("/vendor/lib64", "/system/vendor/lib64"), // where the phone's own GPU driver lives
        ) { if ("model ready" in it || "falling back" in it) BugLog.write("llama.cpp", it) else android.util.Log.d("BugOS", "[llama.cpp] $it") }
        fun info(model: InstalledModel, store: ModelStore) = ModelInfo(
            model.id, model.name, model.capabilities, BACKEND, offline = true, license = model.license ?: "See the model's page",
            options = buildMap { put("path", store.file(model).path); store.extra(model, "mmproj")?.let { put("mmproj", it.path) } },
        )
    }
}

/** Speech-to-text with Whisper on ONNX Runtime. */
class WhisperBackend(private val app: android.app.Application, private val runtimes: RuntimeStore) : Backend {
    override val id = BACKEND
    private val lock = Mutex()
    private var whisper: Any? = null
    private var loaded: String? = null
    private var loader: ClassLoader? = null

    /** Everything that touches ONNX Runtime is loaded through here; see [RuntimeClassLoader]. */
    private fun loader(): ClassLoader = loader ?: run {
        val home = runtimes.home(RUNTIME)
        if (!File(home, "libonnxruntime.so").exists()) throw IllegalStateException("ONNX Runtime isn't installed")
        RuntimeClassLoader(app.applicationInfo.sourceDir, home.path, WhisperBackend::class.java.classLoader!!).also { loader = it }
    }

    private inline fun <T> unwrap(block: () -> T): T = try { block() } catch (e: java.lang.reflect.InvocationTargetException) { throw e.targetException }

    override suspend fun run(model: ModelInfo, capability: String, input: AiInput): JsonObject = withContext(Dispatchers.Default) {
        if (capability != "speech.transcribe") throw BugOSException(ErrorCode.MODEL_NOT_INSTALLED, "${model.name} does not provide $capability")
        if (RUNTIME !in runtimes.installed.value) throw missing("ONNX Runtime")
        val audio = input.audio ?: throw BugOSException(ErrorCode.INFERENCE_FAILED, "There was no recording to transcribe.")
        lock.withLock {
            val type = try { loader().loadClass("dev.localml.bugos.core.Whisper") } catch (e: Throwable) { throw BugOSException(ErrorCode.INFERENCE_FAILED, "ONNX Runtime did not load: ${e.message}") }
            if (loaded != model.id) {
                unloadLocked()
                val o = model.options
                val started = System.currentTimeMillis()
                whisper = try {
                    unwrap {
                        type.getConstructor(File::class.java, File::class.java, File::class.java, File::class.java, Int::class.javaPrimitiveType)
                            .newInstance(File(o.getValue("path")), File(o.getValue("decoder")), File(o.getValue("vocab")), File(o.getValue("added")), (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4))
                    }
                } catch (e: Throwable) {
                    throw BugOSException(ErrorCode.INFERENCE_FAILED, "${model.name} could not be loaded: ${e.message}")
                }
                loaded = model.id
                BugLog.write("models", "${model.name} loaded on ONNX Runtime in ${System.currentTimeMillis() - started} ms")
            }
            val language = (input.json["language"] as? JsonPrimitive)?.content?.takeIf { it != "auto" }?.substringBefore('-')
            val result = try {
                unwrap { type.getMethod("transcribe", Pcm::class.java, String::class.java, Int::class.javaPrimitiveType).invoke(whisper, Pcm.fromWav(audio.bytes), language, 200)!! }
            } catch (e: IllegalArgumentException) { throw BugOSException(ErrorCode.INFERENCE_FAILED, "The recording couldn't be read: ${e.message}") }
            fun field(name: String) = result.javaClass.getMethod(name).invoke(result) as String
            buildJsonObject { put("text", field("getText")); put("language", field("getLanguage")) }
        }
    }

    /** Returns ONNX Runtime's version if its native library loads on this phone. */
    suspend fun check(): String = withContext(Dispatchers.Default) {
        try {
            unwrap {
                val env = loader().loadClass("ai.onnxruntime.OrtEnvironment")
                env.getMethod("getVersion").invoke(env.getMethod("getEnvironment").invoke(null)) as String
            }
        } catch (e: Throwable) { loader = null; throw BugOSException(ErrorCode.INFERENCE_FAILED, "ONNX Runtime did not load: ${e.message}") }
    }

    private fun unloadLocked() { runCatching { (whisper as? AutoCloseable)?.close() }; whisper = null; loaded = null }
    val loadedModel get() = loaded
    suspend fun unload() = lock.withLock { unloadLocked() }
    fun unloadIfIdle() { if (lock.tryLock()) try { unloadLocked() } finally { lock.unlock() } }

    companion object {
        const val BACKEND = "onnx"
        const val RUNTIME = "onnx"
        fun info(model: InstalledModel, store: ModelStore) = ModelInfo(
            model.id, model.name, model.capabilities, BACKEND, offline = true, license = model.license ?: "See the model's page",
            options = buildMap { put("path", store.file(model).path); for (role in model.extras.keys) store.extra(model, role)?.let { put(role, it.path) } },
        )
    }
}

/**
 * Loads ONNX Runtime's Java classes, and the code that calls them, a second time in a class loader
 * whose native library folder is the installed runtime.
 *
 * Android resolves a native library through the class loader of the code asking for it, and the
 * app's own loader only looks inside the app, where the library deliberately is not. The classes
 * come from the app's own (read-only) APK; only where their native code is found changes.
 */
class RuntimeClassLoader(apk: String, libraries: String, parent: ClassLoader) : dalvik.system.PathClassLoader(apk, libraries, parent) {
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        if (!name.startsWith("ai.onnxruntime.") && !name.startsWith("dev.localml.bugos.core.Whisper")) return super.loadClass(name, resolve)
        return synchronized(this) { findLoadedClass(name) ?: findClass(name) }
    }
}
