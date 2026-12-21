package dev.localml.bugos.core

import com.dokar.quickjs.QuickJs
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.Executors

/**
 * Runs JavaScript nobody reviewed (a model wrote it) and returns the last expression's value as text.
 * The code gets a fresh engine with no network, files, timers or BugOS APIs, a small heap and a deadline.
 */
fun interface CodeRunner {
    suspend fun run(source: String): String
}

/** The default runner: a throwaway QuickJS engine on its own thread, inside this process. */
object QuickJsRunner : CodeRunner {
    const val MAX_RESULT = 4000
    private const val HEAP_BYTES = 16L * 1024 * 1024
    private const val LIMIT_MS = 3000L

    override suspend fun run(source: String): String {
        val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "bugos-code").apply { isDaemon = true } }
        val thread = executor.asCoroutineDispatcher()
        try {
            return withTimeoutOrNull(LIMIT_MS + 2000) {
                withContext(thread) {
                    val engine = QuickJs.create(thread)
                    try {
                        engine.memoryLimit = HEAP_BYTES
                        engine.maxStackSize = 512 * 1024L
                        engine.evaluationTimeoutMillis = LIMIT_MS
                        // The code is passed as a quoted string so that its own quotes and backticks cannot escape it.
                        engine.evaluate<Any?>("String(eval(${JsonPrimitive(source)}))", "code.js")?.toString().orEmpty().take(MAX_RESULT)
                    } catch (e: BugOSException) {
                        throw e
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        throw BugOSException(if (e is com.dokar.quickjs.QuickJsInterruptedException) ErrorCode.TIMEOUT else ErrorCode.INVALID_REQUEST, (e.message ?: "The code failed").take(500))
                    } finally {
                        runCatching { engine.close() }
                    }
                }
            } ?: throw BugOSException(ErrorCode.TIMEOUT, "The code ran for too long")
        } finally {
            executor.shutdownNow()
        }
    }
}
