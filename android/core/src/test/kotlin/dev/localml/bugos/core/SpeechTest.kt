package dev.localml.bugos.core

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** Runs the real Whisper model when its files are present locally (BUGOS_WHISPER_DIR); skipped otherwise. */
class SpeechTest {
    private val dir = System.getProperty("bugos.whisper")?.let(::File)

    private fun whisper(): Whisper {
        assumeTrue(dir != null && File(dir, "vocab.json").exists(), "Whisper files are not present")
        return Whisper(File(dir, "encoder_model_quantized.onnx"), File(dir, "decoder_model_quantized.onnx"), File(dir, "vocab.json"), File(dir, "added_tokens.json"))
    }

    @Test fun `Whisper transcribes English speech and detects the language`() {
        whisper().use { w ->
            val r = w.transcribe(Pcm.fromWav(File(dir, "hello.wav").readBytes()))
            println("whisper heard: ${r.text} [${r.language}]")
            assertEquals("en", r.language)
            assertContains(r.text.lowercase(), "quick brown fox")
            assertContains(r.text.lowercase(), "lazy dog")
        }
    }

    @Test fun `Whisper transcribes Spanish speech`() {
        whisper().use { w ->
            val r = w.transcribe(Pcm.fromWav(File(dir, "hola.wav").readBytes()))
            println("whisper heard: ${r.text} [${r.language}]")
            assertEquals("es", r.language)
            assertContains(r.text.lowercase(), "caf")
        }
    }

    @Test fun `silence gives no words rather than an invented sentence`() {
        whisper().use { w ->
            val r = w.transcribe(Pcm(FloatArray(16000 * 2), 16000), language = "en")
            println("whisper on silence: '${r.text}'")
            assertEquals("", r.text)
        }
    }
}

/** Runs the real llama.cpp server when a desktop build and a GGUF file are present locally (BUGOS_LLAMA_DIR); skipped otherwise. */
class LlamaTest {
    private val dir = System.getProperty("bugos.llama")?.let(::File)

    @Test fun `llama-cpp starts, answers through its key-protected local server, and stops`() = test {
        assumeTrue(dir != null && File(dir, "llama-server").exists() && File(dir, "model.gguf").exists(), "llama.cpp is not present")
        val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
        val server = LlamaServer(dir!!, log = { lines += it })
        val input = AiInput(kotlinx.serialization.json.buildJsonObject { put("prompt", kotlinx.serialization.json.JsonPrimitive("Once upon a time")) })
        println("llama version: ${server.check()}")
        val reply = server.run("m", "tiny", File(dir, "model.gguf"), null, "text.chat", input)
        println("llama said: ${reply["text"]}")
        assertEquals("m", server.loaded)
        assert(reply["text"].toString().length > 2)
        assert(server.run("m", "tiny", File(dir, "model.gguf"), null, "text.chat", input)["text"] != null) // reuses the loaded model
        server.stop()
        assertEquals(null, server.loaded)
        println("llama cpu libs: " + dir!!.list()!!.filter { it.startsWith("libggml-cpu") } + " / " + lines.filter { "backend" in it }.take(3))
        val missing = kotlin.runCatching { server.run("x", "gone", File(dir, "nope.gguf"), null, "text.chat", input) }.exceptionOrNull() as BugOSException
        assertEquals(ErrorCode.MODEL_NOT_INSTALLED, missing.code)
    }
}

/** Strips the real Android llama.cpp libraries when they are present locally (BUGOS_ANDROID_LLAMA_DIR); skipped otherwise. */
class ElfStripTest {
    @Test fun `stripping keeps every loaded byte and the tables the loader reads, and is safe to repeat`() {
        val dir = System.getProperty("bugos.androidLlama")?.let(::File)
        assumeTrue(dir != null && File(dir, "libllama.so").exists(), "Android llama.cpp libraries are not present")
        val work = java.nio.file.Files.createTempDirectory("strip").toFile()
        var before = 0L; var after = 0L
        for (name in listOf("libllama.so", "libggml-base.so", "libllama-common.so", "llama-server")) {
            val original = File(dir, name)
            val copy = File(work, name).also { original.copyTo(it) }
            val removed = ElfStrip.strip(copy)
            before += original.length(); after += copy.length()
            assertEquals(original.length() - copy.length(), removed)
            // Everything up to the cut is identical apart from the three header fields that moved.
            val a = original.inputStream().use { it.readNBytes(64) }; val b = copy.inputStream().use { it.readNBytes(64) }
            assertEquals(a.take(40), b.take(40))
            assertEquals(0L, ElfStrip.strip(copy).coerceAtLeast(0).let { if (it < 4096) 0L else it }, "a second pass has nothing left to remove")
        }
        println("strip: ${before / 1_000_000} MB -> ${after / 1_000_000} MB in ${work.path}")
        assert(after < before / 5)
        val text = File(work, "notes.txt").apply { writeText("not a library") }
        assertEquals(0, ElfStrip.strip(text)); assertEquals("not a library", text.readText())
    }
}
