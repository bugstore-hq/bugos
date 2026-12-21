package dev.localml.bugos.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Runs the real search runtime on this computer. It needs a runtime folder whose bin/python works here
 * (BUG_SEARCH_TEST_HOME, see runtimes/search/README.md) and the internet, so it is skipped without one.
 */
class SearchServerTest {
    private val home = System.getenv("BUG_SEARCH_TEST_HOME")?.let(::File)?.takeIf { File(it, "bin/python").canExecute() }
    private fun get(url: String): Pair<Int, String> = (URL(url).openConnection() as HttpURLConnection).run {
        connectTimeout = 3000; readTimeout = 30000
        try { responseCode to (if (responseCode < 400) inputStream else errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty() } finally { disconnect() }
    }

    @Test fun `the search runtime starts on demand, answers only with its secret, and stops`() = test {
        if (home == null) { println("skipped: BUG_SEARCH_TEST_HOME is not set"); return@test }
        val data = Files.createTempDirectory("bugos-search").toFile()
        val logs = mutableListOf<String>()
        val server = SearchServer(home, data, log = { logs += it })
        assertTrue(server.check().startsWith("python 3."))
        assertFalse(server.running)

        val base = server.url()
        assertTrue(server.running); assertTrue(logs.any { "ready" in it })
        assertEquals(base, server.url()) // already running: same place, no second start
        assertEquals(1, logs.size)
        val (status, body) = get("$base/search?format=json&q=tallest+mountain+in+south+america")
        assertEquals(200, status)
        val results = Json.parseToJsonElement(body).jsonObject.getValue("results").jsonArray
        assertTrue(results.size >= 5, "only ${results.size} results")
        assertTrue(results.any { "Aconcagua" in it.toString() })
        // Without the secret path there is nothing there, whatever is asked.
        val port = base.substringAfter("127.0.0.1:").substringBefore("/")
        assertEquals(404, get("http://127.0.0.1:$port/search?format=json&q=x").first)
        assertEquals(404, get("http://127.0.0.1:$port/${"0".repeat(48)}/search?format=json&q=x").first)
        assertEquals(404, get("http://127.0.0.1:$port/healthz").first)

        server.stop()
        assertFalse(server.running)
        assertFailsWith<java.io.IOException> { get("$base/healthz") }
        val again = server.url() // a new start gets a new port or at least a new secret
        assertNotEquals(base, again)
        assertEquals(200, get("$again/healthz").first)
        server.kill()
        assertFailsWith<BugOSException> { SearchServer(File(data, "nothing-here"), data).url() }
    }
}
