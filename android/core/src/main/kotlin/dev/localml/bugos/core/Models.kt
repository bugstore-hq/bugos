package dev.localml.bugos.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest

// The model library: one shared place on the device where models live. Apps never bundle or
// download models themselves; they ask for a capability and BugOS uses whichever installed model
// provides it, so one download serves every app.

/** The model file format the built-in runtime runs. */
const val MODEL_EXTENSION = ".litertlm"

/** Model file formats, and the runtime that runs each. A format is only offered while its runtime is installed. */
val MODEL_FORMATS = linkedMapOf(".litertlm" to "litert", ".gguf" to "llamacpp")
fun runtimeForFile(name: String): String? = MODEL_FORMATS.entries.firstOrNull { name.endsWith(it.key, ignoreCase = true) }?.value
/** The tag hubs use for a runtime's models. */
fun hubTag(runtime: String) = if (runtime == "llamacpp") "gguf" else "litert-lm"

data class ModelFile(val name: String, val size: Long, val sha256: String?, val url: String)

/** A model as listed by a hub. [files] holds only files this build can run and may be empty in search results. */
data class RemoteModel(
    val source: String,
    val repo: String,
    val license: String?,
    val gated: Boolean,
    val downloads: Long?,
    val files: List<ModelFile> = emptyList(),
    /** Files that go with a model rather than being one: a GGUF vision projector ("mmproj"). */
    val companions: List<ModelFile> = emptyList(),
) {
    val name get() = repo.substringAfterLast('/')
    val author get() = repo.substringBefore('/', "")

    /** The general-purpose build: hubs also list variants compiled for one chip, or for the web, and many quantisations. */
    val defaultFile: ModelFile? get() {
        val gguf = files.filter { it.name.endsWith(".gguf", true) }
        if (gguf.isNotEmpty()) return GGUF_PREFERENCE.firstNotNullOfOrNull { q -> gguf.firstOrNull { q in it.name.uppercase() } } ?: gguf.minByOrNull { it.size }
        return files.filter { f -> VARIANT_MARKERS.none { it in f.name } }.minByOrNull { it.name.length } ?: files.minByOrNull { it.name.length }
    }

    /** The vision projector to fetch alongside [file], if the repository has one. */
    fun companionFor(file: ModelFile): ModelFile? = if (!file.name.endsWith(".gguf", true)) null else
        companions.firstOrNull { "Q8" in it.name.uppercase() } ?: companions.minByOrNull { it.size }

    companion object {
        private val VARIANT_MARKERS = listOf("-web", "_Google_", "_Qualcomm_", "_MediaTek_", "_intel_", "_coreai", "_NPU", "-gpu")
        private val GGUF_PREFERENCE = listOf("Q4_K_M", "Q4_K_S", "Q4_0", "Q5_K_M", "Q8_0")

        /** Sorts a hub's file list into runnable models and companions. Split GGUF parts are left out. */
        fun sort(all: List<ModelFile>): Pair<List<ModelFile>, List<ModelFile>> {
            val runnable = all.filter { runtimeForFile(it.name) != null && !Regex("-\\d{5}-of-\\d{5}").containsMatchIn(it.name) }
            return runnable.partition { "mmproj" !in it.name.lowercase() }
        }
    }
}

@Serializable
data class InstalledModel(
    val id: String,
    val name: String,
    val source: String,
    val repo: String,
    val file: String,
    val size: Long,
    val sha256: String? = null,
    val capabilities: Set<String>,
    val license: String? = null,
    val installedAt: Long = 0,
    /** Which runtime runs this model: litert (built in), llamacpp or onnx. */
    val runtime: String = "litert",
    /** Further files that belong to the model, by role (for example "mmproj", "decoder", "vocab"). */
    val extras: Map<String, String> = emptyMap(),
)

/** What a model can do, judged from its name. Unknown models are treated as text-only chat models. */
fun capabilitiesFor(name: String, vision: Boolean = false): Set<String> {
    val n = name.lowercase()
    return when {
        "embedding" in n -> setOf("text.embed")
        n.endsWith(".gguf") || "gguf" in n -> if (vision) setOf("text.chat", "text.translate", "vision.analyze") else setOf("text.chat", "text.translate")
        Regex("gemma-?(3n|4)").containsMatchIn(n) -> setOf("text.chat", "text.translate", "vision.analyze")
        else -> setOf("text.chat", "text.translate")
    }
}

/** A model BugOS recommends for a capability, so setup can offer one tap instead of a search. */
data class CatalogEntry(
    val title: String,
    val summary: String,
    val source: String,
    val repo: String,
    val file: String,
    val size: Long,
    val sha256: String,
    val license: String,
    val capabilities: Set<String>,
    val minRamGB: Int,
    val runtime: String = "litert",
    /** Further files to fetch with the model: role to (file, size, sha256 or null). */
    val extras: Map<String, Triple<String, Long, String?>> = emptyMap(),
) {
    val id get() = modelId(source, repo, file)
    val totalSize get() = size + extras.values.sumOf { it.second }
}

fun modelId(source: String, repo: String, file: String) = "$source:$repo/$file".replace(Regex("[^A-Za-z0-9._:/-]"), "_")

val CATALOG = listOf(
    CatalogEntry(
        title = "Gemma 4 E2B",
        summary = "Google's small multimodal model. Describes images, answers questions and chats, all on the device.",
        source = "huggingface", repo = "litert-community/gemma-4-E2B-it-litert-lm", file = "gemma-4-E2B-it.litertlm",
        size = 2_481_831_936, sha256 = "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415",
        license = "apache-2.0", capabilities = setOf("text.chat", "text.translate", "vision.analyze"), minRamGB = 6,
    ),
    CatalogEntry(
        title = "Whisper Base",
        summary = "OpenAI's speech recognition model. Turns what you say into text in about a hundred languages, on the device.",
        source = "huggingface", repo = "onnx-community/whisper-base", file = "onnx/encoder_model_quantized.onnx",
        size = 23_201_314, sha256 = "5862993336bf33acd23736071aae2b32261d3b1b2f37780194460d4ef974dd46",
        license = "apache-2.0", capabilities = setOf("speech.transcribe"), minRamGB = 2, runtime = "onnx",
        extras = mapOf(
            "decoder" to Triple("onnx/decoder_model_quantized.onnx", 53_310_178L, "c859636f4463dd5a9ea752546c6c7badeb48ab3e22b340cafef08a15552fcb2e"),
            "vocab" to Triple("vocab.json", 1_036_584L, "50d6a919f0a0601d56a04eb583c780d18553aa388254ba3158eb6a00f13e2c1a"),
            "added" to Triple("added_tokens.json", 34_604L, "9715fd2243b6f06a5858b5e32950d2853f73dd5bc201aafcf76f5082a2d8acd1"),
        ),
    ),
)

/** The recommended model for a capability, preferring one whose runtime is already there. */
fun recommendedFor(capability: String, runtimes: Set<String> = setOf("litert")): CatalogEntry? =
    CATALOG.filter { capability in it.capabilities }.let { all -> all.firstOrNull { it.runtime in runtimes } ?: all.firstOrNull() }

// ----- hubs ---------------------------------------------------------------------------------------

class HubException(message: String) : IOException(message)

interface ModelSource {
    val id: String
    val name: String
    val host: String
    /** Models on the hub for one runtime ("litert" or "llamacpp"). */
    suspend fun search(query: String, runtime: String = "litert"): List<RemoteModel>
    suspend fun details(repo: String): RemoteModel
    /** Headers for a download from [url]; credentials are only ever sent to the hub's own host. */
    fun headers(url: URL): Map<String, String> = emptyMap()
}

private val REPO = Regex("""^[\w.-]+/[\w.-]+$""")
private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
private fun path(s: String) = s.split('/').joinToString("/") { enc(it).replace("+", "%20") }
private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.long(key: String) = (this[key] as? JsonPrimitive)?.content?.toLongOrNull()

internal fun httpJson(url: String, headers: Map<String, String> = emptyMap(), method: String = "GET", body: String? = null): JsonElement {
    val c = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = method; connectTimeout = 10_000; readTimeout = 20_000
        setRequestProperty("accept", "application/json"); setRequestProperty("user-agent", "BugOS")
        headers.forEach(::setRequestProperty)
        if (body != null) { doOutput = true; setRequestProperty("content-type", "application/json"); outputStream.use { it.write(body.toByteArray()) } }
    }
    try {
        when (val code = c.responseCode) {
            in 200..299 -> return Json.parseToJsonElement(c.inputStream.bufferedReader().use { it.readText() })
            401, 403 -> throw HubException("This model needs you to sign in and accept its licence on the hub first.")
            404 -> throw HubException("Not found on this hub.")
            429 -> throw HubException("The hub is rate-limiting requests. Try again in a minute.")
            else -> throw HubException("The hub returned an error ($code).")
        }
    } finally {
        c.disconnect()
    }
}

/** Hugging Face Hub. A token is only needed for gated models. */
class HuggingFaceSource(private val token: () -> String? = { null }, private val base: String = "https://huggingface.co") : ModelSource {
    override val id = "huggingface"
    override val name = "Hugging Face"
    override val host: String = URL(base).host

    override fun headers(url: URL) = token()?.takeIf { it.isNotBlank() && url.host == host }?.let { mapOf("authorization" to "Bearer $it") }.orEmpty()

    private fun model(o: JsonObject): RemoteModel {
        val repo = o.text("id") ?: throw HubException("Unexpected reply from Hugging Face.")
        val tags = (o["tags"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }
        val (files, companions) = RemoteModel.sort((o["siblings"] as? JsonArray).orEmpty().mapNotNull { s ->
            val f = s as? JsonObject ?: return@mapNotNull null
            val file = f.text("rfilename") ?: return@mapNotNull null
            ModelFile(file, f.long("size") ?: (f["lfs"] as? JsonObject)?.long("size") ?: 0, (f["lfs"] as? JsonObject)?.text("sha256"), "$base/${path(repo)}/resolve/main/${path(file)}")
        })
        val gated = (o["gated"] as? JsonPrimitive)?.content?.let { it != "false" } ?: false
        return RemoteModel(id, repo, tags.firstOrNull { it.startsWith("license:") }?.removePrefix("license:"), gated, o.long("downloads"), files, companions)
    }

    override suspend fun search(query: String, runtime: String): List<RemoteModel> = withContext(Dispatchers.IO) {
        val q = if (query.isBlank()) "" else "&search=${enc(query.trim())}"
        httpJson("$base/api/models?filter=${hubTag(runtime)}$q&sort=downloads&direction=-1&limit=30", headers(URL(base))).jsonArray.map { model(it.jsonObject) }
    }

    override suspend fun details(repo: String): RemoteModel = withContext(Dispatchers.IO) {
        if (!REPO.matches(repo)) throw HubException("A model is named like \"owner/model\".")
        model(httpJson("$base/api/models/${path(repo)}?blobs=true", headers(URL(base))).jsonObject)
    }
}

/** ModelScope, which mirrors many of the same models and is often faster from Asia. */
class ModelScopeSource(private val base: String = "https://modelscope.cn") : ModelSource {
    override val id = "modelscope"
    override val name = "ModelScope"
    override val host: String = URL(base).host

    override suspend fun search(query: String, runtime: String): List<RemoteModel> = withContext(Dispatchers.IO) {
        val body = buildJsonObject {
            put("PageSize", 30); put("PageNumber", 1); put("SortBy", "Default"); put("Criterion", buildJsonArray { })
            put("Name", listOf(hubTag(runtime), query.trim()).filter { it.isNotEmpty() }.joinToString(" "))
        }
        val models = httpJson("$base/api/v1/dolphin/models", method = "PUT", body = body.toString()).jsonObject["Data"]?.jsonObject?.get("Model")?.jsonObject?.get("Models") as? JsonArray
        models.orEmpty().mapNotNull { m ->
            val o = m as? JsonObject ?: return@mapNotNull null
            RemoteModel(id, "${o.text("Path") ?: return@mapNotNull null}/${o.text("Name") ?: return@mapNotNull null}", o.text("License"), false, o.long("Downloads"))
        }
    }

    override suspend fun details(repo: String): RemoteModel = withContext(Dispatchers.IO) {
        if (!REPO.matches(repo)) throw HubException("A model is named like \"owner/model\".")
        val files = httpJson("$base/api/v1/models/${path(repo)}/repo/files?Recursive=true").jsonObject["Data"]?.jsonObject?.get("Files") as? JsonArray
        val (runnable, companions) = RemoteModel.sort(files.orEmpty().mapNotNull { f ->
            val o = f as? JsonObject ?: return@mapNotNull null
            val file = o.text("Path") ?: return@mapNotNull null
            ModelFile(file, o.long("Size") ?: 0, o.text("Sha256"), "$base/models/${path(repo)}/resolve/master/${path(file)}")
        })
        RemoteModel(id, repo, null, false, null, runnable, companions)
    }
}

// ----- downloads and the library ------------------------------------------------------------------

enum class DownloadStatus { Downloading, Verifying, Failed }

data class Download(val id: String, val name: String, val received: Long, val total: Long, val status: DownloadStatus, val error: String? = null) {
    val fraction get() = if (total > 0) (received.toDouble() / total).toFloat().coerceIn(0f, 1f) else 0f
}

data class DownloadRequest(
    val source: String, val repo: String, val file: ModelFile, val name: String,
    val capabilities: Set<String>, val license: String?,
    val runtime: String = runtimeForFile(file.name) ?: "litert",
    val extras: Map<String, ModelFile> = emptyMap(),
) {
    val id get() = modelId(source, repo, file.name)
    val totalSize get() = file.size + extras.values.sumOf { it.size }
}

fun CatalogEntry.request(sources: List<ModelSource>): DownloadRequest {
    fun url(f: String) = if (source == "huggingface") "https://huggingface.co/$repo/resolve/main/$f" else "https://modelscope.cn/models/$repo/resolve/master/$f"
    return DownloadRequest(source, repo, ModelFile(file, size, sha256, url(file)), title, capabilities, license, runtime,
        extras.mapValues { (_, e) -> ModelFile(e.first, e.second, e.third, url(e.first)) })
}

class ModelStore(private val dir: File, private val scope: CoroutineScope, private val sources: List<ModelSource>, private val reserveBytes: Long = 500L * 1024 * 1024) {
    private val index = File(dir, "index.json")
    private val jobs = HashMap<String, Job>()
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    private val _installed = MutableStateFlow<List<InstalledModel>>(emptyList())
    val installed: StateFlow<List<InstalledModel>> = _installed
    private val _downloads = MutableStateFlow<Map<String, Download>>(emptyMap())
    val downloads: StateFlow<Map<String, Download>> = _downloads

    init {
        dir.mkdirs()
        if (index.exists()) runCatching { _installed.value = json.decodeFromString<List<InstalledModel>>(index.readText()).filter { file(it).exists() } }
    }

    private fun target(id: String) = File(dir, id.replace(Regex("[:/]"), "_"))
    fun file(model: InstalledModel) = target(model.id)
    /** A further file of the model, by role, or null if it has none. */
    fun extra(model: InstalledModel, role: String): File? = if (role in model.extras) File(target(model.id).path + ".$role") else null
    private fun part(id: String) = File(dir, id.replace(Regex("[:/]"), "_") + ".part")
    fun freeBytes(): Long = dir.usableSpace

    private fun save() = index.writeText(json.encodeToString(_installed.value))
    private fun set(d: Download) = _downloads.update { it + (d.id to d) }

    /** Starts or resumes a download. Progress is in [downloads]; the model appears in [installed] once verified. */
    fun download(request: DownloadRequest) = synchronized(jobs) {
        val id = request.id
        if (jobs[id]?.isActive == true || _installed.value.any { it.id == id }) return@synchronized
        set(Download(id, request.name, part(id).length(), request.totalSize, DownloadStatus.Downloading))
        jobs[id] = scope.launch(Dispatchers.IO) {
            try {
                fetch(request)
                _downloads.update { it - id }
            } catch (e: CancellationException) {
                _downloads.update { it - id } // the partial file stays, so a later download resumes
                throw e
            } catch (e: Exception) {
                val message = when (e) {
                    is HubException -> e.message!!
                    is IOException -> "The download was interrupted. Check your connection and try again; it will resume where it stopped."
                    else -> e.message ?: "The download failed."
                }
                set(Download(id, request.name, part(id).length(), request.totalSize, DownloadStatus.Failed, message))
            }
        }
    }

    fun cancel(id: String) = synchronized(jobs) { jobs.remove(id)?.cancel(); _downloads.update { it - id } }

    /** Cancels and removes the partial file too. */
    fun discard(id: String) { cancel(id); dir.listFiles { f -> f.name.startsWith(part(id).name) }?.forEach { it.delete() } }

    fun delete(id: String) {
        val model = _installed.value.firstOrNull { it.id == id } ?: return
        file(model).delete()
        model.extras.keys.forEach { extra(model, it)?.delete() }
        _installed.update { list -> list.filter { it.id != id } }
        save()
    }

    private suspend fun fetch(request: DownloadRequest) {
        val id = request.id
        val source = sources.firstOrNull { it.id == request.source }
        val total = request.totalSize
        val parts = listOf("" to request.file) + request.extras.map { (role, f) -> ".$role" to f }
        val need = total - parts.sumOf { (suffix, _) -> File(part(id).path + suffix).length() + File(target(id).path + suffix).length() }
        if (need > 0 && freeBytes() < need + reserveBytes)
            throw HubException("Not enough free space: this needs ${gb(need)} and the device has ${gb(freeBytes())} free.")
        var done = 0L
        for ((suffix, f) in parts) {
            val part = File(part(id).path + suffix)
            val base = done
            transfer(f, part, { url -> source?.headers(url).orEmpty() }, source?.name ?: "the hub") { have, verifying ->
                set(Download(id, request.name, base + have, total, if (verifying) DownloadStatus.Verifying else DownloadStatus.Downloading))
            }
            done += part.length()
        }
        val model = InstalledModel(
            id, request.name, request.source, request.repo, request.file.name, done, request.file.sha256, request.capabilities, request.license,
            System.currentTimeMillis(), request.runtime, request.extras.mapValues { it.value.name },
        )
        for ((suffix, _) in parts) {
            val to = File(target(id).path + suffix)
            to.delete()
            if (!File(part(id).path + suffix).renameTo(to)) throw IOException("could not move the model into the library")
        }
        _installed.update { list -> list.filter { it.id != id } + model }
        save()
    }

    companion object {
        fun gb(bytes: Long): String = if (bytes >= 1_000_000_000) "%.1f GB".format(bytes / 1e9) else "${bytes / 1_000_000} MB"
    }
}

/**
 * Downloads [file] into [part], resuming whatever is already there, then checks it against its
 * checksum. Redirects are followed by hand so a hub token is never forwarded to a CDN.
 */
suspend fun transfer(file: ModelFile, part: File, headers: (URL) -> Map<String, String>, from: String, progress: (have: Long, verifying: Boolean) -> Unit) = withContext(Dispatchers.IO) {
    var have = part.length()
    if (file.size in 1 until have) { part.delete(); have = 0 }
    if (file.size <= 0 || have < file.size) {
        var url = URL(file.url)
        var connection: HttpURLConnection
        var redirects = 0
        while (true) {
            connection = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false; connectTimeout = 15_000; readTimeout = 30_000
                setRequestProperty("user-agent", "BugOS")
                headers(url).forEach(::setRequestProperty)
                if (have > 0) setRequestProperty("range", "bytes=$have-")
            }
            val code = connection.responseCode
            if (code in 300..399 && redirects++ < 5) {
                val next = connection.getHeaderField("location") ?: throw HubException("The server sent a redirect without a destination.")
                connection.disconnect()
                url = URL(url, next)
                continue
            }
            when (code) {
                200 -> { have = 0 } // the server ignored the range; start over
                206 -> {}
                401, 403 -> throw HubException("This needs you to accept its licence on $from and add an access token in Models → Sources.")
                404 -> throw HubException("The file is no longer on $from.")
                416 -> { part.delete(); throw HubException("The partial download did not match the file. Try again.") }
                else -> throw HubException("The download failed (${code}).")
            }
            break
        }
        try {
            RandomAccessFile(part, "rw").use { out ->
                out.setLength(have); out.seek(have)
                connection.inputStream.use { input ->
                    val buffer = ByteArray(256 * 1024)
                    var lastReport = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        have += n
                        if (have - lastReport >= 2L * 1024 * 1024) { lastReport = have; progress(have, false) }
                    }
                }
            }
            if (file.size > 0 && have != file.size) throw IOException("short read")
        } finally {
            connection.disconnect()
        }
    }
    progress(have, true)
    file.sha256?.let { expected ->
        val digest = MessageDigest.getInstance("SHA-256")
        part.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) { coroutineContext.ensureActive(); val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        if (!digest.digest().joinToString("") { "%02x".format(it) }.equals(expected, ignoreCase = true)) {
            part.delete()
            throw HubException("The downloaded file did not match its checksum, so it was discarded. Try again.")
        }
    }
}
