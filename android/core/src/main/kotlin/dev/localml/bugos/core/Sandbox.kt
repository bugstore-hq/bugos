package dev.localml.bugos.core

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsException
import com.dokar.quickjs.QuickJsInterruptedException
import com.dokar.quickjs.binding.asyncFunction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Plugin Runtime: one QuickJS engine per app on its own thread, with a memory limit, a limit on
 * JavaScript execution time, and a single bridge function for host calls.
 *
 * QuickJS alone is not a security boundary. Untrusted apps additionally need the process-level
 * isolation the PRD specifies (an isolated Android service per app); this class is written so the
 * same engine can be hosted there.
 */
class Sandbox(
    private val info: AppInfo,
    private val code: String,
    private val memoryMB: Int,
    /** Every host API call an app makes arrives here as (method, JSON array of arguments) and returns a JSON envelope. */
    private val onCall: suspend (method: String, argsJson: String) -> String,
    /** Called exactly once. `reason` is null for a clean stop. */
    private val onExit: (reason: String?) -> Unit,
    private val executionLimitMs: Long = 2000,
) {
    data class AppInfo(val id: String, val name: String, val version: String)

    private val thread: ExecutorCoroutineDispatcher = Executors.newSingleThreadExecutor { r -> Thread(r, "bugos-app-${info.id}").apply { isDaemon = true } }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + thread)
    private var js: QuickJs? = null
    private val watchdog = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val exited = AtomicBoolean(false)
    private val inflight = AtomicInteger(0)

    suspend fun start(timeoutMs: Long = 5000) {
        try {
            withContext(thread) {
                val engine = QuickJs.create(thread)
                js = engine
                engine.memoryLimit = memoryMB.coerceIn(16, 128) * 1024L * 1024L
                engine.maxStackSize = 512 * 1024L
                // The engine's own timeout counts wall-clock time, including time spent awaiting the host
                // (a download, a recording, a model), so it is effectively off and watch() does the job.
                engine.evaluationTimeoutMillis = 24 * 60 * 60 * 1000L
                engine.asyncFunction("__bugosHostCall") { args -> onCall(args[0] as String, args[1] as String) }
                engine.asyncFunction("__bugosSleep") { args -> delay((args[0] as Number).toLong()) }
                engine.evaluate<Any?>(BOOTSTRAP, "bugos-bootstrap.js")
                engine.evaluate<Any?>(code, "main.js")
                val infoJson = buildJsonObject { put("id", info.id); put("name", info.name); put("version", info.version) }
                withTimeoutOrNull(timeoutMs) { engine.evaluate<Any?>("await __bugos.start($infoJson)", "start.js"); true }
                    ?: throw BugOSException(ErrorCode.TIMEOUT, "onStart did not finish in time")
            }
            watch()
        } catch (e: Throwable) {
            val reason = describe(e)
            exit(reason)
            if (e is CancellationException) throw e
            throw BugOSException(ErrorCode.RESOURCE_LIMIT, reason)
        }
    }

    /**
     * The app's thread is free whenever its JavaScript is awaiting something. If a no-op posted to
     * that thread has not run within the limit, the app's own code is stuck, and it is stopped.
     */
    private fun watch() {
        watchdog.launch {
            while (!exited.get()) {
                delay(200)
                val ping = CompletableDeferred<Boolean>()
                try { thread.executor.execute { ping.complete(true) } } catch (_: Throwable) { return@launch }
                val alive = withTimeoutOrNull(executionLimitMs) { ping.await() }
                if (alive == null && !exited.get()) exit("unresponsive: execution time limit exceeded")
            }
        }
    }

    /** Returns false if the app is not keeping up and the event was dropped (backpressure). */
    fun deliver(name: String, payload: JsonElement): Boolean {
        val engine = js
        if (exited.get() || engine == null) return false
        if (inflight.incrementAndGet() > MAX_INFLIGHT_EVENTS) { inflight.decrementAndGet(); return false }
        scope.launch {
            try {
                engine.evaluate<Any?>("await __bugos.event(${JsonPrimitive(name)}, $payload)", "event.js")
            } catch (e: CancellationException) {
                throw e
            } catch (e: QuickJsException) {
                // A handler that overruns its limits takes the app down; a stray rejected promise does not.
                if (isFatal(e)) exit(describe(e))
            } catch (e: Throwable) {
                exit(describe(e))
            } finally {
                inflight.decrementAndGet()
            }
        }
        return true
    }

    /** Lets onStop run, then tears the engine down. */
    suspend fun stop(timeoutMs: Long = 2000) {
        val engine = js
        if (exited.get() || engine == null) return
        withTimeoutOrNull(timeoutMs) {
            try { withContext(thread) { engine.evaluate<Any?>("await __bugos.stop()", "stop.js") } } catch (_: Throwable) {}
        }
        exit(null)
    }

    fun kill(reason: String?) = exit(reason)

    private fun exit(reason: String?) {
        if (!exited.compareAndSet(false, true)) return
        val engine = js
        js = null
        try { engine?.interruptEvaluation() } catch (_: Throwable) {}
        scope.cancel()
        watchdog.cancel()
        // Closing waits for the engine to go idle, so do it off the caller's thread.
        Thread({
            try { engine?.close() } catch (_: Throwable) {}
            thread.close()
        }, "bugos-app-close").apply { isDaemon = true }.start()
        onExit(reason)
    }

    private fun isFatal(e: Throwable) = e is QuickJsInterruptedException || OOM.containsMatchIn(e.message.orEmpty())

    private fun describe(e: Throwable): String = when {
        e is QuickJsInterruptedException -> "unresponsive: execution time limit exceeded"
        OOM.containsMatchIn(e.message.orEmpty()) -> "memory limit exceeded"
        e is BugOSException -> e.message ?: e.code.name
        else -> "crashed: ${e.message?.lineSequence()?.firstOrNull() ?: e::class.simpleName}"
    }

    companion object {
        const val MAX_INFLIGHT_EVENTS = 8
        private val OOM = Regex("out of memory|stack overflow", RegexOption.IGNORE_CASE)
        private val BOOTSTRAP: String by lazy {
            Sandbox::class.java.getResourceAsStream("/bugos-bootstrap.js")!!.bufferedReader().use { it.readText() }
        }
    }
}
