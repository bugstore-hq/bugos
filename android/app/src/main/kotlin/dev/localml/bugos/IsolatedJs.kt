package dev.localml.bugos

import android.content.Context
import androidx.javascriptengine.IsolateStartupParameters
import androidx.javascriptengine.JavaScriptSandbox
import dev.localml.bugos.core.BugOSException
import dev.localml.bugos.core.CodeRunner
import dev.localml.bugos.core.ErrorCode
import dev.localml.bugos.core.QuickJsRunner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Runs code for `code.run` in Android's JavaScript sandbox: a V8 isolate in a separate, locked-down
 * system process with no network, files or access to Bug. Each run gets a fresh one, which is closed
 * afterwards. Where the device has no such sandbox, the in-process engine is used instead.
 */
class IsolatedJs(private val context: Context) : CodeRunner {
    override suspend fun run(source: String): String {
        if (!JavaScriptSandbox.isSupported()) return QuickJsRunner.run(source)
        val sandbox = withContext(Dispatchers.IO) { runCatching { JavaScriptSandbox.createConnectedInstanceAsync(context).get(5, TimeUnit.SECONDS) }.getOrNull() }
            ?: return QuickJsRunner.run(source)
        return withContext(Dispatchers.IO) {
            try {
                val params = IsolateStartupParameters()
                if (sandbox.isFeatureSupported(JavaScriptSandbox.JS_FEATURE_ISOLATE_MAX_HEAP_SIZE)) params.maxHeapSizeBytes = 16L * 1024 * 1024
                val isolate = sandbox.createIsolate(params)
                // Only a string comes back from the sandbox, so the last value is turned into one inside it.
                // The code travels as a quoted string, so its own quotes and backticks cannot break out.
                isolate.evaluateJavaScriptAsync("String(eval(${JsonPrimitive(source)}))").get(3, TimeUnit.SECONDS).take(QuickJsRunner.MAX_RESULT)
            } catch (e: TimeoutException) {
                throw BugOSException(ErrorCode.TIMEOUT, "The code ran for too long")
            } catch (e: ExecutionException) {
                throw BugOSException(ErrorCode.INVALID_REQUEST, (e.cause?.message ?: "The code failed").take(500))
            } finally {
                // Closing the sandbox ends its process, which also stops code that is still running.
                runCatching { sandbox.close() }
            }
        }
    }
}
