package dev.localml.bugos.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.TimeUnit

/**
 * SearXNG, run on this device from the installed search runtime: a Python process that listens only on
 * the loopback address, on a port picked at start, and only answers under a path made of a secret that
 * never leaves this process. It starts on the first search, and stops by itself after a quiet spell or
 * when Bug goes away (its input closes).
 *
 * [home] is the unpacked runtime and is never written to; [data] is where it may keep its caches.
 * [launcher] is what starts the Python binary: on Android the system linker, as for llama.cpp.
 */
class SearchServer(
    private val home: File, private val data: File, private val launcher: List<String> = emptyList(),
    private val idleSeconds: Int = 600, private val log: (String) -> Unit = {},
) {
    private val lock = Mutex()
    private var process: Process? = null
    private var port = 0
    private var token = ""
    private val tail = ConcurrentLinkedDeque<String>()

    val running get() = process?.isAlive == true

    private fun python(folder: File = home) = File(folder, "bin/python")

    private fun env(b: ProcessBuilder, folder: File = home) = b.directory(folder).redirectErrorStream(true).apply {
        data.mkdirs()
        val e = environment()
        e["HOME"] = data.path; e["TMPDIR"] = data.path
        e["LD_LIBRARY_PATH"] = File(folder, "lib").path
        e["PYTHONHOME"] = folder.path
        e["PYTHONPATH"] = "${File(folder, "site").path}:${folder.path}"
        // Compiled Python is cached outside the runtime's own folder, which stays read-only.
        e["PYTHONPYCACHEPREFIX"] = File(data, "pyc").path
        e["PYTHONUNBUFFERED"] = "1"
        e["SSL_CERT_FILE"] = File(folder, "site/certifi/cacert.pem").path
        e["BUG_SEARCH_IDLE"] = idleSeconds.toString()
    }

    /**
     * Starts Python from [folder] far enough to load every native part SearXNG needs. This proves the
     * device will run a freshly unpacked runtime before it replaces anything. Returns what it found.
     */
    suspend fun check(folder: File = home): String = withContext(Dispatchers.IO) {
        if (!python(folder).exists()) throw BugOSException(ErrorCode.CAPABILITY_UNAVAILABLE, "On-device search isn't installed.")
        val code = "import sys, ssl, sqlite3, lxml.etree, msgspec, yaml, flask, curl_cffi; print('ok python %d.%d.%d' % sys.version_info[:3], open(sys.argv[1]).read().strip())"
        val p = try {
            env(ProcessBuilder(launcher + listOf(python(folder).path, "-c", code, File(folder, "VERSION").path)), folder).start()
        } catch (e: IOException) { throw BugOSException(ErrorCode.CAPABILITY_UNAVAILABLE, "This device refused to start the search runtime: ${e.message}") }
        p.outputStream.close()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        if (!p.waitFor(30, TimeUnit.SECONDS)) { p.destroyForcibly(); throw BugOSException(ErrorCode.TIMEOUT, "The search runtime did not answer.") }
        val ok = out.lineSequence().firstOrNull { it.startsWith("ok ") }
        if (p.exitValue() != 0 || ok == null) throw BugOSException(ErrorCode.CAPABILITY_UNAVAILABLE, "The search runtime did not start: ${out.lineSequence().lastOrNull { it.isNotBlank() }?.take(200) ?: "exit ${p.exitValue()}"}")
        ok.removePrefix("ok ")
    }

    private fun health(): Int = try {
        (URL("http://127.0.0.1:$port/$token/healthz").openConnection() as HttpURLConnection).run { connectTimeout = 1000; readTimeout = 2000; try { responseCode } finally { disconnect() } }
    } catch (_: IOException) { -1 }

    /** The address to send searches to, starting the server if it is not running. */
    suspend fun url(startTimeoutMs: Long = 60_000): String = lock.withLock {
        if (!running || health() != 200) start(startTimeoutMs)
        "http://127.0.0.1:$port/$token"
    }

    private suspend fun start(startTimeoutMs: Long) = withContext(Dispatchers.IO) {
        stopLocked()
        if (!python().exists()) throw BugOSException(ErrorCode.CAPABILITY_UNAVAILABLE, "On-device search isn't installed.")
        port = ServerSocket(0).use { it.localPort }
        token = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        tail.clear()
        val began = System.currentTimeMillis()
        val p = env(ProcessBuilder(launcher + listOf(python().path, File(home, "bug_search.py").path, "$port", token))).start()
        process = p
        Thread({
            runCatching { p.inputStream.bufferedReader().forEachLine { line -> tail.add(line); while (tail.size > 30) tail.poll() } }
        }, "bug-search-log").apply { isDaemon = true }.start()
        val deadline = began + startTimeoutMs
        while (true) {
            if (!p.isAlive) { process = null; throw BugOSException(ErrorCode.CAPABILITY_UNAVAILABLE, "On-device search could not start: ${reason()}") }
            if (health() == 200) break
            if (System.currentTimeMillis() > deadline) { stopLocked(); throw BugOSException(ErrorCode.TIMEOUT, "On-device search took too long to start.") }
            delay(200)
        }
        log("search server ready in ${System.currentTimeMillis() - began} ms")
    }

    private fun reason() = tail.lastOrNull { Regex("Error|error|denied|cannot", RegexOption.IGNORE_CASE).containsMatchIn(it) }?.take(200) ?: tail.lastOrNull()?.take(200) ?: "it exited without saying why"

    private fun stopLocked() {
        process?.let { p -> p.destroy(); if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroyForcibly() }
        process = null
    }

    suspend fun stop() = lock.withLock { stopLocked() }

    /** For when there is no time to wait, such as the runtime being removed. */
    fun kill() { process?.destroyForcibly(); process = null }
}
