package dev.localml.bugos.core

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Sound as mono samples in -1..1. */
class Pcm(val samples: FloatArray, val rate: Int) {
    companion object {
        /** Reads 16-bit PCM WAV, mixing channels down to mono. */
        fun fromWav(bytes: ByteArray): Pcm {
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            require(bytes.size > 12 && String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE") { "not a WAV recording" }
            var pos = 12; var channels = 1; var rate = 16000; var bits = 16
            while (pos + 8 <= bytes.size) {
                val id = String(bytes, pos, 4); val size = b.getInt(pos + 4); val body = pos + 8
                if (id == "fmt ") { channels = b.getShort(body + 2).toInt(); rate = b.getInt(body + 4); bits = b.getShort(body + 14).toInt() }
                if (id == "data") {
                    require(bits == 16) { "only 16-bit recordings are supported" }
                    val n = min(size.toLong() and 0xffffffffL, (bytes.size - body).toLong()).toInt() / (2 * channels)
                    return Pcm(FloatArray(n) { i -> var sum = 0f; for (c in 0 until channels) sum += b.getShort(body + (i * channels + c) * 2) / 32768f; sum / channels }, rate)
                }
                pos = body + size + (size and 1)
            }
            throw IllegalArgumentException("the recording has no audio in it")
        }
    }

    fun resampled(to: Int): FloatArray {
        if (rate == to) return samples
        val n = (samples.size.toLong() * to / rate).toInt()
        return FloatArray(n) { i -> val x = i.toDouble() * rate / to; val a = x.toInt(); val f = (x - a).toFloat(); samples[a] * (1 - f) + samples[min(a + 1, samples.size - 1)] * f }
    }
}

/**
 * Whisper speech recognition on ONNX Runtime: the encoder and decoder as published by the ONNX
 * community, with the audio front end and greedy decoding done here.
 */
class Whisper(encoder: File, decoder: File, vocab: File, added: File, threads: Int = 4) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val options = OrtSession.SessionOptions().apply { setIntraOpNumThreads(threads) }
    private val enc = env.createSession(encoder.path, options)
    private val dec = env.createSession(decoder.path, options)
    private val tokens: Array<String?>
    private val special: Map<String, Int>
    private val eot: Int
    private val languages: Map<Int, String>

    init {
        val v = Json.parseToJsonElement(vocab.readText()).jsonObject.mapValues { it.value.jsonPrimitive.content.toInt() }
        special = Json.parseToJsonElement(added.readText()).jsonObject.mapValues { it.value.jsonPrimitive.content.toInt() }
        tokens = arrayOfNulls<String>(v.values.max() + 1).also { t -> v.forEach { (k, i) -> t[i] = k } }
        eot = v.getValue("<|endoftext|>")
        languages = special.filter { (k, _) -> Regex("<\\|[a-z]{2,3}\\|>").matches(k) }.entries.associate { it.value to it.key.substring(2, it.key.length - 2) }
    }

    data class Result(val text: String, val language: String)

    /** [language] is a code such as "en"; when null the spoken language is detected. */
    fun transcribe(audio: Pcm, language: String? = null, maxTokens: Int = 200): Result {
        val samples = audio.resampled(RATE)
        // Whisper invents words when given silence, so near-silence is answered without running it.
        if (samples.isEmpty() || samples.maxOf { kotlin.math.abs(it) } < 0.01f) return Result("", language ?: "en")
        val mel = logMel(samples)
        OnnxTensor.createTensor(env, FloatBuffer.wrap(mel), longArrayOf(1, MELS.toLong(), FRAMES.toLong())).use { features ->
            enc.run(mapOf("input_features" to features)).use { encoded ->
                val states = encoded[0] as OnnxTensor
                val sot = special.getValue("<|startoftranscript|>")
                val lang = language?.let { special["<|$it|>"] } ?: next(listOf(sot), states) { it in languages }
                val ids = mutableListOf(sot, lang, special.getValue("<|transcribe|>"), special.getValue("<|notimestamps|>"))
                val prefix = ids.size
                while (ids.size - prefix < maxTokens) {
                    val t = next(ids, states) { it <= eot } // text and end-of-text only
                    if (t == eot) break
                    ids += t
                    if (repeats(ids, prefix)) break
                }
                return Result(decode(ids.drop(prefix)), languages[lang] ?: "en")
            }
        }
    }

    /** The most likely next token among those [allowed]. */
    private fun next(ids: List<Int>, states: OnnxTensor, allowed: (Int) -> Boolean): Int {
        OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(ids.size) { ids[it].toLong() }), longArrayOf(1, ids.size.toLong())).use { input ->
            dec.run(mapOf("input_ids" to input, "encoder_hidden_states" to states)).use { out ->
                val logits = (out[0] as OnnxTensor).floatBuffer
                val vocab = logits.remaining() / ids.size
                val base = (ids.size - 1) * vocab
                var best = -1; var bestValue = Float.NEGATIVE_INFINITY
                for (i in 0 until vocab) { if (!allowed(i)) continue; val x = logits.get(base + i); if (x > bestValue) { bestValue = x; best = i } }
                return best
            }
        }
    }

    /** A small model can fall into repeating itself on silence; stop when the tail is one phrase three times over. */
    private fun repeats(ids: List<Int>, from: Int): Boolean {
        for (n in 2..8) {
            if (ids.size - from < n * 3) continue
            val tail = ids.subList(ids.size - n, ids.size)
            if (tail == ids.subList(ids.size - 2 * n, ids.size - n) && tail == ids.subList(ids.size - 3 * n, ids.size - 2 * n)) return true
        }
        return false
    }

    private fun decode(ids: List<Int>): String {
        val out = java.io.ByteArrayOutputStream()
        for (id in ids) for (c in tokens.getOrNull(id).orEmpty()) BYTES[c]?.let { out.write(it) }
        return out.toString(Charsets.UTF_8).trim()
    }

    override fun close() { runCatching { enc.close() }; runCatching { dec.close() }; runCatching { options.close() } }

    companion object {
        const val RATE = 16000
        private const val FFT = 400
        private const val HOP = 160
        private const val MELS = 80
        private const val FRAMES = 3000
        private const val BINS = FFT / 2 + 1

        /** GPT-2's byte-to-character table, inverted: tokens are stored as printable stand-ins for bytes. */
        private val BYTES: Map<Char, Int> = run {
            val printable = ((33..126) + (161..172) + (174..255)).toMutableList()
            val chars = printable.toMutableList()
            var n = 0
            for (b in 0..255) if (b !in printable) { printable += b; chars += 256 + n++ }
            chars.indices.associate { chars[it].toChar() to printable[it] }
        }

        private val WINDOW = FloatArray(FFT) { (0.5 - 0.5 * cos(2 * PI * it / FFT)).toFloat() }
        private val COS = FloatArray(BINS * FFT) { cos(2 * PI * (it / FFT) * (it % FFT) / FFT).toFloat() }
        private val SIN = FloatArray(BINS * FFT) { sin(2 * PI * (it / FFT) * (it % FFT) / FFT).toFloat() }

        /** Slaney-scale triangular filters, as Whisper was trained with. */
        private val FILTERS: Array<FloatArray> = run {
            fun hzToMel(f: Double) = if (f < 1000) f / (200.0 / 3) else 15.0 + ln(f / 1000) / (ln(6.4) / 27)
            fun melToHz(m: Double) = if (m < 15) m * (200.0 / 3) else 1000 * Math.exp((m - 15) * (ln(6.4) / 27))
            val edges = DoubleArray(MELS + 2) { melToHz(hzToMel(0.0) + (hzToMel(RATE / 2.0) - hzToMel(0.0)) * it / (MELS + 1)) }
            Array(MELS) { m ->
                FloatArray(BINS) { k ->
                    val f = k.toDouble() * RATE / FFT
                    val up = (f - edges[m]) / (edges[m + 1] - edges[m]); val down = (edges[m + 2] - f) / (edges[m + 2] - edges[m + 1])
                    (max(0.0, min(up, down)) * 2.0 / (edges[m + 2] - edges[m])).toFloat()
                }
            }
        }

        /** Whisper's input: 30 seconds of log-mel spectrogram, [MELS] x [FRAMES], row by row. */
        fun logMel(audio: FloatArray): FloatArray {
            val length = FRAMES * HOP
            val used = min(audio.size, length)
            fun sample(i: Int): Float { // reflect at both ends of the padded 30 seconds
                var j = i - FFT / 2
                if (j < 0) j = -j
                if (j >= length) j = 2 * (length - 1) - j
                return if (j in 0 until used) audio[j] else 0f
            }
            val mel = FloatArray(MELS * FRAMES)
            val frame = FloatArray(FFT); val power = FloatArray(BINS)
            val active = min(FRAMES, used / HOP + 3) // frames past the sound are silence and all alike
            var peak = Float.NEGATIVE_INFINITY
            val floor = log10(1e-10f)
            for (t in 0 until FRAMES) {
                if (t < active) {
                    for (n in 0 until FFT) frame[n] = sample(t * HOP + n) * WINDOW[n]
                    for (k in 0 until BINS) {
                        var re = 0f; var im = 0f; val row = k * FFT
                        for (n in 0 until FFT) { re += frame[n] * COS[row + n]; im -= frame[n] * SIN[row + n] }
                        power[k] = re * re + im * im
                    }
                }
                for (m in 0 until MELS) {
                    var x = floor
                    if (t < active) { var sum = 0f; val f = FILTERS[m]; for (k in 0 until BINS) sum += f[k] * power[k]; x = log10(max(sum, 1e-10f)) }
                    mel[m * FRAMES + t] = x
                    if (x > peak) peak = x
                }
            }
            for (i in mel.indices) mel[i] = (max(mel[i], peak - 8f) + 4f) / 4f
            return mel
        }
    }
}
