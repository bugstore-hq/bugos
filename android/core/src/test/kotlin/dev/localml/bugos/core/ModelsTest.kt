package dev.localml.bugos.core

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModelsTest {
    private val payload = ByteArray(5_000_000) { (it * 31 % 251).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
    private val requests = CopyOnWriteArrayList<String>()
    @Volatile private var cutAfter = -1 // bytes to send before dropping the connection once
    private val hub: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/api/models") { x ->
            requests += "${x.requestURI} auth=${x.requestHeaders.getFirst("authorization")}"
            val body = if (x.requestURI.path == "/api/models") """[{"id":"acme/tiny-litert-lm","downloads":12,"gated":false,"tags":["litert-lm","license:apache-2.0"]}]"""
            else """{"id":"acme/tiny-litert-lm","gated":"manual","tags":["license:mit"],"siblings":[
                {"rfilename":"README.md","size":10},
                {"rfilename":"tiny_Qualcomm_SM8650.litertlm","size":9,"lfs":{"sha256":"x"}},
                {"rfilename":"tiny.litertlm","size":${payload.size},"lfs":{"sha256":"$sha"}}]}"""
            x.sendResponseHeaders(200, body.length.toLong()); x.responseBody.use { it.write(body.toByteArray()) }
        }
        createContext("/acme") { x -> // the hub redirects downloads to a CDN on another host name
            requests += "resolve auth=${x.requestHeaders.getFirst("authorization")}"
            x.responseHeaders.add("location", "http://localhost:${address.port}/cdn/tiny"); x.sendResponseHeaders(302, -1); x.close()
        }
        createContext("/cdn") { x ->
            val range = x.requestHeaders.getFirst("range")
            requests += "cdn range=$range auth=${x.requestHeaders.getFirst("authorization")}"
            val from = range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
            x.sendResponseHeaders(if (range == null) 200 else 206, (payload.size - from).toLong())
            val cut = cutAfter.also { cutAfter = -1 }
            if (cut >= 0) { x.responseBody.write(payload, from, cut); x.responseBody.flush(); x.close() }
            else x.responseBody.use { it.write(payload, from, payload.size - from) }
        }
        start()
    }
    private val base = "http://127.0.0.1:${hub.address.port}"
    private val source = HuggingFaceSource({ "secret-token" }, base)
    private val dir = Files.createTempDirectory("bugos-models").toFile()
    private fun store(reserve: Long = 0) = ModelStore(dir, CoroutineScope(SupervisorJob() + Dispatchers.IO), listOf(source), reserve)

    @AfterTest fun stop() = hub.stop(0)

    @Test fun `search and details list only runnable files and pick the general build`() = test {
        val found = source.search("tiny")
        assertEquals("acme/tiny-litert-lm", found.single().repo)
        assertEquals("apache-2.0", found.single().license)
        assertContains(requests.first(), "filter=litert-lm")
        val model = source.details("acme/tiny-litert-lm")
        assertTrue(model.gated)
        assertEquals(listOf("tiny_Qualcomm_SM8650.litertlm", "tiny.litertlm"), model.files.map { it.name })
        assertEquals("tiny.litertlm", model.defaultFile!!.name)
        assertFailsWith<HubException> { source.details("../../etc/passwd") }
    }

    @Test fun `a download resumes after a dropped connection, is verified, and never sends the token to the CDN`() = test {
        val store = store()
        val file = source.details("acme/tiny-litert-lm").defaultFile!!
        val request = DownloadRequest("huggingface", "acme/tiny-litert-lm", file, "Tiny", capabilitiesFor("tiny"), "mit")
        cutAfter = 1_500_000
        store.download(request)
        until("failure") { store.downloads.value[request.id]?.status == DownloadStatus.Failed }
        assertContains(store.downloads.value[request.id]!!.error!!, "resume")
        assertTrue(store.installed.value.isEmpty())
        store.download(request)
        until("installed") { store.installed.value.isNotEmpty() }
        val model = store.installed.value.single()
        assertContentEquals(payload, store.file(model).readBytes())
        assertEquals(setOf("text.chat", "text.translate"), model.capabilities)
        assertTrue(store.downloads.value.isEmpty())
        assertTrue(requests.any { it.startsWith("cdn range=bytes=1500000-") }, requests.toString())
        assertTrue(requests.filter { it.startsWith("resolve") }.all { it.endsWith("auth=Bearer secret-token") })
        assertTrue(requests.filter { it.startsWith("cdn") }.all { it.endsWith("auth=null") }, "token leaked to the CDN")
        // The library survives a restart, and deleting frees the file.
        val reopened = store()
        assertEquals(model, reopened.installed.value.single())
        reopened.delete(model.id)
        assertTrue(reopened.installed.value.isEmpty() && !reopened.file(model).exists())
    }

    @Test fun `a corrupted download and a full disk are refused`() = test {
        val file = source.details("acme/tiny-litert-lm").defaultFile!!
        val bad = DownloadRequest("huggingface", "acme/tiny-litert-lm", file.copy(sha256 = "00".repeat(32)), "Tiny", emptySet(), null)
        val store = store()
        store.download(bad)
        until { store.downloads.value[bad.id]?.status == DownloadStatus.Failed }
        assertContains(store.downloads.value[bad.id]!!.error!!, "checksum")
        assertTrue(store.installed.value.isEmpty())
        val full = store(reserve = Long.MAX_VALUE / 2)
        full.download(bad)
        until { full.downloads.value[bad.id]?.status == DownloadStatus.Failed }
        assertContains(full.downloads.value[bad.id]!!.error!!, "Not enough free space")
        full.cancel(bad.id)
        assertNull(full.downloads.value[bad.id])
    }

    @Test fun `capabilities are judged from the model name and the catalogue covers image description`() {
        assertTrue("vision.analyze" in capabilitiesFor("gemma-4-E2B-it.litertlm"))
        assertTrue("vision.analyze" !in capabilitiesFor("Qwen3-0.6B.litertlm"))
        assertEquals(setOf("text.embed"), capabilitiesFor("embeddinggemma-2-text-270m"))
        assertEquals("Gemma 4 E2B", recommendedFor("vision.analyze")!!.title)
        assertEquals("onnx", recommendedFor("speech.transcribe")!!.runtime)
        assertEquals(setOf("text.chat", "text.translate", "vision.analyze"), capabilitiesFor("gemma-3-4b-it-Q4_K_M.gguf", vision = true))
        assertEquals("llamacpp", runtimeForFile("model-Q4_K_M.gguf"))
        val repo = RemoteModel.sort(listOf("a-Q8_0.gguf", "a-Q4_K_M.gguf", "mmproj-a-f16.gguf", "a-Q4_K_M-00001-of-00002.gguf", "README.md").map { ModelFile(it, 10, null, "u") })
        val model = RemoteModel("huggingface", "o/a", null, false, null, repo.first, repo.second)
        assertEquals("a-Q4_K_M.gguf", model.defaultFile!!.name)
        assertEquals("mmproj-a-f16.gguf", model.companionFor(model.defaultFile!!)!!.name)
        assertEquals(2, model.files.size)
    }
}
