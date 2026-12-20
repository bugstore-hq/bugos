package dev.localml.bugos

import android.graphics.BitmapFactory
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import dev.localml.bugos.core.AiInput
import dev.localml.bugos.core.Backend
import dev.localml.bugos.core.BugOSException
import dev.localml.bugos.core.ErrorCode
import dev.localml.bugos.core.ModelInfo
import dev.localml.bugos.core.OpenAiChat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { c ->
    addOnSuccessListener { c.resume(it) }
    addOnFailureListener { c.resumeWithException(it) }
}

private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Text recognition that runs entirely on the phone (ML Kit, bundled model). */
class OcrBackend : Backend {
    override val id = "mlkit-ocr"
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }

    override suspend fun run(model: ModelInfo, capability: String, input: AiInput): JsonObject {
        val image = input.image ?: throw BugOSException(ErrorCode.INVALID_REQUEST, "An image is required")
        val bitmap = BitmapFactory.decodeByteArray(image.bytes, 0, image.bytes.size) ?: throw BugOSException(ErrorCode.INFERENCE_FAILED, "The image could not be decoded")
        val result = recognizer.process(InputImage.fromBitmap(bitmap, 0)).await()
        return buildJsonObject { put("text", result.text) }
    }

    companion object {
        val MODEL = ModelInfo("mlkit-ocr", "Text recognition", setOf("vision.ocr"), "mlkit-ocr", offline = true, license = "ML Kit Terms of Service")
    }
}

/**
 * Translation language packs, part of the shared model library. English is built in; every other
 * language is a pack of about 30 MB that downloads once and then works offline.
 */
class LanguagePacks(private val scope: CoroutineScope) {
    private val manager = RemoteModelManager.getInstance()
    val all: List<String> = TranslateLanguage.getAllLanguages().sortedBy { name(it) }
    val installed = MutableStateFlow(setOf(TranslateLanguage.ENGLISH))
    val busy = MutableStateFlow(emptySet<String>())
    /** A language a translation just needed and did not have. The system offers to fetch it. */
    val needed = MutableStateFlow<String?>(null)
    val error = MutableStateFlow<String?>(null)

    init { refresh() }

    fun name(lang: String): String = Locale.forLanguageTag(lang).getDisplayLanguage(Locale.ENGLISH).ifEmpty { lang }
    fun has(lang: String) = lang in installed.value

    fun refresh() {
        scope.launch { runCatching { installed.value = manager.getDownloadedModels(TranslateRemoteModel::class.java).await().map { it.language }.toSet() + TranslateLanguage.ENGLISH } }
    }

    suspend fun fetch(lang: String) {
        busy.update { it + lang }
        try {
            manager.download(TranslateRemoteModel.Builder(lang).build(), DownloadConditions.Builder().build()).await()
            installed.update { it + lang }
            if (needed.value == lang) needed.value = null
        } finally {
            busy.update { it - lang }
        }
    }

    fun download(lang: String) {
        error.value = null
        scope.launch { try { fetch(lang) } catch (e: Exception) { error.value = "Couldn't download ${name(lang)}. Check your connection and try again." } }
    }

    fun delete(lang: String) {
        if (lang == TranslateLanguage.ENGLISH) return
        scope.launch { runCatching { manager.deleteDownloadedModel(TranslateRemoteModel.Builder(lang).build()).await(); installed.update { it - lang } } }
    }
}

/**
 * Translation that runs on the phone (ML Kit). In offline mode a missing language pack is reported,
 * with the language named, rather than downloaded behind the user's back.
 */
class TranslateBackend(private val packs: LanguagePacks, private val offlineMode: () -> Boolean) : Backend {
    override val id = "mlkit-translate"

    override suspend fun run(model: ModelInfo, capability: String, input: AiInput): JsonObject {
        val text = input.json.text("text").orEmpty()
        val to = language(input.json.text("to") ?: "en")
        ensure(to) // the language the user chose comes first
        val from = input.json.text("from")?.let(::language) ?: detect(text, to)
        if (from == to) return buildJsonObject { put("text", text); put("from", from); put("to", to) }
        ensure(from)
        val translator = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(from).setTargetLanguage(to).build())
        try {
            return buildJsonObject { put("text", translator.translate(text).await()); put("from", from); put("to", to) }
        } finally {
            translator.close()
        }
    }

    /**
     * Text read by a camera is often short or partly garbled. A confident guess is taken as it is.
     * An unsure one is only trusted when it is a language already on this phone, so a blurry photo
     * never ends with an offer to download a language the user has nothing to do with.
     */
    private suspend fun detect(text: String, to: String): String {
        val client = LanguageIdentification.getClient(LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.1f).build())
        val guesses = try { client.identifyPossibleLanguages(text).await() } finally { client.close() }
            .mapNotNull { g -> TranslateLanguage.fromLanguageTag(g.languageTag.substringBefore('-'))?.let { it to g.confidence } }
        val top = guesses.firstOrNull()
        if (top != null && top.second >= 0.7f) return top.first
        return guesses.firstOrNull { packs.has(it.first) && it.first != to }?.first
            ?: guesses.firstOrNull { packs.has(it.first) }?.first
            ?: throw BugOSException(ErrorCode.INFERENCE_FAILED, "Couldn't tell which language that text is in. Try moving closer so the text is sharp.")
    }

    private suspend fun ensure(lang: String) {
        if (packs.has(lang)) return
        packs.needed.value = lang
        if (offlineMode()) throw BugOSException(ErrorCode.MODEL_NOT_INSTALLED, "The ${packs.name(lang)} language pack isn't on this phone yet.")
        try { packs.fetch(lang) } catch (e: Exception) {
            throw BugOSException(ErrorCode.MODEL_NOT_INSTALLED, "The ${packs.name(lang)} language pack couldn't be downloaded. Check your connection.")
        }
    }

    private fun language(tag: String) = TranslateLanguage.fromLanguageTag(tag.substringBefore('-').lowercase())
        ?: throw BugOSException(ErrorCode.INFERENCE_FAILED, "Translation doesn't support the language \"$tag\".")

    companion object {
        val MODEL = ModelInfo("mlkit-translate", "Translation", setOf("text.translate"), "mlkit-translate", offline = true, license = "ML Kit Terms of Service")
    }
}

/**
 * Any OpenAI-compatible model server (llama.cpp, Ollama, LM Studio). A server on this phone counts
 * as on-device; anything else is a remote provider and is refused while offline mode is on.
 */
class ModelServerBackend : Backend {
    override val id = BACKEND

    override suspend fun run(model: ModelInfo, capability: String, input: AiInput): JsonObject =
        OpenAiChat.run(model.options.getValue("endpoint"), model.options.getValue("model"), null, "the model server", capability, input)

    companion object {
        const val BACKEND = "model-server"
        const val MODEL_ID = "model-server"

        fun isOnDevice(endpoint: String) = runCatching { URL(endpoint).host in setOf("localhost", "127.0.0.1", "::1", "[::1]") }.getOrDefault(false)

        fun model(endpoint: String, name: String) = ModelInfo(
            MODEL_ID, name, setOf("text.chat", "vision.analyze"), BACKEND, offline = isOnDevice(endpoint),
            license = "Model-specific", options = mapOf("endpoint" to endpoint.trimEnd('/'), "model" to name),
        )
    }
}
