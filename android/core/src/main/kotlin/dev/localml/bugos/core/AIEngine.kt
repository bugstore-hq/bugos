package dev.localml.bugos.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

data class ModelInfo(
    val id: String,
    val name: String,
    val capabilities: Set<String>,
    val backend: String,
    /** True when inference never leaves this device. */
    val offline: Boolean,
    val license: String,
    val options: Map<String, String> = emptyMap(),
)

class Media(val bytes: ByteArray, val mime: String)

/** [onText], when set, is called with the answer so far by backends that can stream; from any thread. */
class AiInput(val json: JsonObject = JsonObject(emptyMap()), val image: Media? = null, val audio: Media? = null, val onText: ((String) -> Unit)? = null)

interface Backend {
    val id: String
    suspend fun run(model: ModelInfo, capability: String, input: AiInput): JsonObject
}

data class InferenceRecord(val owner: String, val capability: String, val model: String, val ms: Long, val ok: Boolean, val error: String? = null)

/**
 * AI Engine, Model Manager and the inference half of the Scheduler (OS-006): one shared queue for
 * every app, so models are reused, requests are prioritised, timed out and cancellable.
 */
class AIEngine(private val scope: CoroutineScope) {
    private class Ticket(val owner: String, val priority: Int, val seq: Long) {
        val go = CompletableDeferred<Unit>()
        var granted = false
    }

    private val lock = Any()
    private val waiting = mutableListOf<Ticket>()
    private var busy = false
    private var seq = 0L
    private val running = HashMap<Deferred<*>, String>()
    private val backends = HashMap<String, Backend>()

    @Volatile var models: List<ModelInfo> = emptyList()
        private set

    /** When true, only models that run on this device may be used. Never falls back silently. */
    @Volatile var offlineMode = true
    var onInference: (InferenceRecord) -> Unit = {}

    fun registerBackend(b: Backend) { backends[b.id] = b }

    /** With [prefer], this model wins for the capabilities it provides. */
    fun registerModel(m: ModelInfo, prefer: Boolean = false) {
        val rest = models.filter { it.id != m.id }
        models = if (prefer) listOf(m) + rest else rest + m
    }

    fun removeModel(id: String) { models = models.filter { it.id != id } }
    /** Every usable model for a capability, preferred first. */
    fun modelsFor(capability: String) = models.filter { capability in it.capabilities && it.backend in backends }
    fun modelFor(capability: String, id: String? = null) = modelsFor(capability).let { usable -> if (id == null) usable.firstOrNull() else usable.firstOrNull { it.id == id } }
    fun supports(capability: String) = modelFor(capability) != null

    suspend fun request(capability: String, input: AiInput, owner: String, priority: Int = 0, timeoutMs: Long = 60_000, model: String? = null): JsonObject {
        val wanted = model
        val ticket = synchronized(lock) {
            if (waiting.size >= 32) throw BugOSException(ErrorCode.RESOURCE_LIMIT, "Inference queue is full")
            Ticket(owner, priority, seq++).also {
                if (!busy) { busy = true; it.granted = true; it.go.complete(Unit) } else waiting += it
            }
        }
        try {
            try {
                ticket.go.await()
            } catch (e: CancellationException) {
                if (currentCoroutineContext().isActive) throw BugOSException(ErrorCode.CANCELLED, "Inference cancelled") else throw e
            }
            val started = System.currentTimeMillis()
            var modelId = "none"
            val work = scope.async {
                val model = modelFor(capability, wanted) ?: throw BugOSException(ErrorCode.MODEL_NOT_INSTALLED, if (wanted != null) "The model $wanted is not installed, or cannot do $capability" else "No installed model provides $capability")
                if (offlineMode && !model.offline) throw BugOSException(ErrorCode.OFFLINE_REQUIRED, "${model.name} is a remote model and BugOS is in offline mode")
                modelId = model.id
                withTimeoutOrNull(timeoutMs) { backends.getValue(model.backend).run(model, capability, input) }
                    ?: throw BugOSException(ErrorCode.TIMEOUT, "$capability timed out")
            }
            synchronized(lock) { running[work] = owner }
            try {
                return work.await().also { onInference(InferenceRecord(owner, capability, modelId, System.currentTimeMillis() - started, true)) }
            } catch (e: Throwable) {
                onInference(InferenceRecord(owner, capability, modelId, System.currentTimeMillis() - started, false, (e as? BugOSException)?.message ?: e.message))
                when {
                    e is BugOSException -> throw e
                    e is CancellationException && currentCoroutineContext().isActive -> throw BugOSException(ErrorCode.CANCELLED, "Inference cancelled")
                    e is CancellationException -> { work.cancel(); throw e }
                    else -> throw BugOSException(ErrorCode.INFERENCE_FAILED, e.message ?: e.toString())
                }
            } finally {
                synchronized(lock) { running.remove(work) }
            }
        } finally {
            synchronized(lock) {
                waiting.remove(ticket)
                if (ticket.granted) {
                    val next = waiting.sortedWith(compareByDescending<Ticket> { it.priority }.thenBy { it.seq }).firstOrNull()
                    if (next != null) { waiting.remove(next); next.granted = true; next.go.complete(Unit) } else busy = false
                }
            }
        }
    }

    /** Cancel everything an app has queued or running. */
    fun cancelOwner(owner: String) {
        val (queued, active) = synchronized(lock) { waiting.filter { it.owner == owner } to running.filterValues { it == owner }.keys.toList() }
        queued.forEach { it.go.cancel() }
        active.forEach { it.cancel() }
    }

    fun cancelAll() {
        val owners = synchronized(lock) { (waiting.map { it.owner } + running.values).toSet() }
        owners.forEach(::cancelOwner)
    }
}
