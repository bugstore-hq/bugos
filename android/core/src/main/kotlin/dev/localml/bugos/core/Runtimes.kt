package dev.localml.bugos.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

// Runtimes: the engines that run models. One is built in. The others are not part of the app: the
// user installs each from its publisher's official release, on request, and can remove it again.

data class RuntimeSpec(
    val id: String,
    val name: String,
    val publisher: String,
    val summary: String,
    /** What installing it adds, in the user's words. */
    val adds: String,
    val version: String,
    val license: String,
    val url: String,
    val size: Long,
    val sha256: String,
    /** "zip" or "tar.gz". */
    val archive: String,
    /** Which archive entries to keep. Everything is stored flat, by file name. */
    val keep: (String) -> Boolean,
    val installedSize: Long,
    val abi: String = "arm64-v8a",
    /** Which build of the runtime this is. A runtime can be published in several, each for different hardware. */
    val variant: String = "general",
    val variantName: String = "General build",
    /** Whether this build can run models on the GPU. */
    val gpu: Boolean = false,
    /** Whether this build is right for a device. The first suitable build in [RUNTIMES] is the one offered. */
    val suits: (DeviceProfile) -> Boolean = { true },
    /** A "tar.gz" whose folders are kept as they are, for a runtime that is a tree of files rather than a few libraries. */
    val tree: Boolean = false,
)

/** What a device is made of, as far as choosing a build goes. */
data class DeviceProfile(val abi: String = "arm64-v8a", val socMaker: String = "", val gpu: String = "") {
    val adreno get() = socMaker.lowercase().let { it == "qti" || "qualcomm" in it } && "adreno" in gpu.lowercase()
}

/** The best build of each runtime for [device]. */
fun runtimesFor(device: DeviceProfile, all: List<RuntimeSpec> = RUNTIMES): List<RuntimeSpec> =
    all.groupBy { it.id }.map { (_, builds) -> builds.firstOrNull { it.abi == device.abi && it.suits(device) } ?: builds.last() }

val RUNTIMES = listOf(
    RuntimeSpec(
        id = "llamacpp", name = "llama.cpp", publisher = "ggml-org",
        summary = "Runs GGUF models, the most widely published format for open language models.",
        adds = "GGUF models from Hugging Face and ModelScope",
        version = "b13550", license = "MIT",
        url = "https://github.com/ggml-org/llama.cpp/releases/download/b13550/llama-b13550-bin-android-arm64-snapdragon.tar.gz",
        size = 76_380_585, sha256 = "2b59f6231357ba6f0af7345505850b4fd037f6cc92a0e26057dedcaa1faea759", archive = "tar.gz",
        keep = { n -> n == "llama-server" || n.startsWith("LICENSE") || (n.endsWith(".so") && (LLAMA_LIBS + "libadreno-opencl-kernels").any { n.startsWith(it) } && SNAPDRAGON_SKIP.none { n.startsWith(it) }) },
        installedSize = 45_000_000,
        variant = "adreno", variantName = "Snapdragon build, uses the Adreno GPU", gpu = true, suits = { it.adreno },
    ),
    RuntimeSpec(
        id = "llamacpp", name = "llama.cpp", publisher = "ggml-org",
        summary = "Runs GGUF models, the most widely published format for open language models.",
        adds = "GGUF models from Hugging Face and ModelScope",
        version = "b13550", license = "MIT",
        url = "https://github.com/ggml-org/llama.cpp/releases/download/b13550/llama-b13550-bin-android-arm64.tar.gz",
        size = 88_883_105, sha256 = "d03888fcb088c886dbbbbd23fe9cbaca9b1fd1f2fe69c6d17c2c40728d89a961", archive = "tar.gz",
        keep = { n -> n == "llama-server" || n == "LICENSE" || (n.endsWith(".so") && LLAMA_LIBS.any { n.startsWith(it) }) },
        installedSize = 60_000_000, // after debug data is stripped; about 25 MB once unused processor variants go
        variantName = "General build, CPU",
    ),
    RuntimeSpec(
        id = "onnx", name = "ONNX Runtime", publisher = "Microsoft",
        summary = "Runs ONNX models, used for speech recognition and other small specialised models.",
        adds = "Speech-to-text with Whisper",
        version = "1.32.0", license = "MIT",
        url = "https://repo1.maven.org/maven2/com/microsoft/onnxruntime/onnxruntime-android/1.32.0/onnxruntime-android-1.32.0.aar",
        size = 59_335_382, sha256 = "8e8dbb412ed4939675a157702f0c1e3621b436a645af7f7244536ac20bfad628", archive = "zip",
        keep = { n -> n.startsWith("jni/arm64-v8a/") && n.endsWith(".so") },
        installedSize = 37_000_000,
    ),
    RuntimeSpec(
        id = SEARCH_RUNTIME, name = "On-device search", publisher = "SearXNG, packaged for Bug",
        summary = "Runs the SearXNG search engine on this phone. It asks public search sites directly and says honestly what it is, so sites that only answer web browsers will not answer it.",
        adds = "Web search for apps, with no server or account",
        version = "2026.12.20-1", license = "AGPL-3.0",
        url = "https://github.com/bugstore-hq/bugos/releases/download/search-2026.12.20-1/bug-search-2026.12.20-1-android-arm64.tar.gz",
        size = 21_360_506, sha256 = "a28d0e1d9f443b7050277f3f0e44ad5043d6809582630679746587f15445dcae", archive = "tar.gz", tree = true,
        keep = { true }, installedSize = 62_000_000,
        variantName = "Python 3.14 for arm64",
    ),
)
const val SEARCH_RUNTIME = "search"
private val LLAMA_LIBS = listOf("libllama-server-impl", "libllama-common", "libllama.so", "libmtmd", "libggml")
private val SNAPDRAGON_SKIP = listOf("libggml-htp") // code for the NPU itself; the rest is linked in and must be present

/**
 * [specs] holds one build per runtime: the one chosen for this device. A different build of the
 * same version that is already installed keeps working; [upgradable] says a better one exists.
 */
class RuntimeStore(private val dir: File, private val scope: CoroutineScope, val specs: List<RuntimeSpec> = runtimesFor(DeviceProfile()), private val abi: String = "arm64-v8a") {
    private val jobs = HashMap<String, Job>()
    private val _installed = MutableStateFlow<Set<String>>(emptySet())
    /** Ids of the optional runtimes that are installed, at the version this build expects. */
    val installed: StateFlow<Set<String>> = _installed
    private val _downloads = MutableStateFlow<Map<String, Download>>(emptyMap())
    val downloads: StateFlow<Map<String, Download>> = _downloads
    private val _changed = MutableStateFlow(0)
    /** Ticks whenever a runtime is installed or replaced. */
    val changed: StateFlow<Int> = _changed
    /** Called just before an installed runtime's files are replaced. */
    var onReplace: (String) -> Unit = {}
    /** Tries a freshly unpacked runtime in [folder] before it is put in place; throws if it does not work on this device. */
    var verify: suspend (id: String, folder: File) -> Unit = { _, _ -> }

    init {
        dir.mkdirs()
        _installed.value = specs.filter { variant(it.id) != null }.map { it.id }.toSet()
    }

    /** The build of a runtime that is installed, or null. */
    fun variant(id: String): String? {
        val spec = spec(id) ?: return null
        val prefix = ".installed-${spec.version}"
        val marker = home(id).list()?.firstOrNull { it == prefix || it.startsWith("$prefix-") } ?: return null
        return marker.removePrefix(prefix).removePrefix("-").ifEmpty { "general" }
    }
    /** True when the installed build is not the best one for this device. */
    fun upgradable(id: String) = variant(id)?.let { it != spec(id)?.variant } ?: false

    fun spec(id: String) = specs.firstOrNull { it.id == id }
    fun supported(spec: RuntimeSpec) = spec.abi == abi
    fun home(id: String) = File(dir, id)
    private fun marker(spec: RuntimeSpec) = File(home(spec.id), ".installed-${spec.version}-${spec.variant}")
    fun usedBytes(id: String) = home(id).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** Only ever called because the user asked for this runtime. */
    fun install(id: String) = synchronized(jobs) {
        val spec = spec(id) ?: return@synchronized
        if (jobs[id]?.isActive == true || (id in _installed.value && !upgradable(id))) return@synchronized
        val part = File(dir, "$id.part")
        fun set(have: Long, status: DownloadStatus, error: String? = null) = _downloads.update { it + (id to Download(id, spec.name, have, spec.size, status, error)) }
        set(part.length(), DownloadStatus.Downloading)
        jobs[id] = scope.launch(Dispatchers.IO) {
            try {
                if (!supported(spec)) throw HubException("${spec.name} is not available for this device's processor.")
                if (dir.usableSpace < spec.size - part.length() + spec.installedSize + 200_000_000)
                    throw HubException("Not enough free space: ${spec.name} needs about ${ModelStore.gb(spec.size + spec.installedSize)} while installing.")
                transfer(ModelFile(spec.url.substringAfterLast('/'), spec.size, spec.sha256, spec.url), part, { emptyMap() }, spec.publisher) { have, verifying ->
                    set(have, if (verifying) DownloadStatus.Verifying else DownloadStatus.Downloading)
                }
                val staging = File(dir, "$id.new")
                staging.deleteRecursively(); staging.mkdirs()
                part.inputStream().buffered().use { unpack(it, spec, staging) }
                part.delete()
                if (staging.listFiles().isNullOrEmpty()) throw IOException("the archive had none of the expected files")
                File(staging, marker(spec).name).writeText(spec.sha256)
                try { verify(id, staging) } catch (e: Exception) {
                    staging.deleteRecursively()
                    throw HubException("${spec.name} was downloaded but does not run on this device, so nothing was changed. ${e.message.orEmpty()}".trim())
                }
                onReplace(id) // anything running from the old build is stopped first
                home(id).deleteRecursively()
                if (!staging.renameTo(home(id))) throw IOException("could not put the runtime in place")
                _installed.update { it + id }
                _changed.value += 1
                _downloads.update { it - id }
            } catch (e: CancellationException) {
                _downloads.update { it - id }
                throw e
            } catch (e: Exception) {
                File(dir, "$id.new").deleteRecursively() // a build that was already installed stays as it was
                set(part.length(), DownloadStatus.Failed, when (e) {
                    is HubException -> e.message!!
                    is IOException -> "The download was interrupted. Check your connection and try again; it will resume where it stopped."
                    else -> e.message ?: "The install failed."
                })
            }
        }
    }

    fun cancel(id: String) = synchronized(jobs) { jobs.remove(id)?.cancel(); _downloads.update { it - id }; File(dir, "$id.part").delete() }

    /** Clears a failed attempt but keeps what was downloaded, so the next install resumes. */
    fun cancel0(id: String) = synchronized(jobs) { jobs.remove(id)?.cancel(); _downloads.update { it - id } }

    fun remove(id: String) {
        onReplace(id) // nothing keeps running from files that are about to go
        _installed.update { it - id }
        home(id).deleteRecursively()
    }

    private fun unpack(input: InputStream, spec: RuntimeSpec, home: File) {
        fun write(name: String, data: InputStream, size: Long) {
            val out = File(home, name.substringAfterLast('/'))
            out.outputStream().use { o -> copy(data, o, size) }
            runCatching { ElfStrip.strip(out) } // published builds can be mostly debug data
            out.setReadable(true); out.setExecutable(true); out.setWritable(false) // loaded code is never left writable
        }
        if (spec.tree) return unpackTree(input, home)
        if (spec.archive == "zip") ZipInputStream(input).use { zip ->
            while (true) { val e = zip.nextEntry ?: break; if (!e.isDirectory && spec.keep(e.name)) write(e.name, zip, -1) }
        } else GZIPInputStream(input).let { tar ->
            val header = ByteArray(512)
            while (true) {
                if (!readFully(tar, header) || header.all { it == 0.toByte() }) break
                val name = String(header, 0, 100).trimEnd('\u0000').substringAfter('/') // drop the top folder
                val size = String(header, 124, 12).trim('\u0000', ' ').toLongOrNull(8) ?: 0
                val regular = header[156] == '0'.code.toByte() || header[156] == 0.toByte()
                val folder = name.substringBeforeLast('/', "")
                if (regular && folder in TAR_FOLDERS && spec.keep(name.substringAfterLast('/'))) write(name, tar, size) else skip(tar, size)
                skip(tar, (512 - size % 512) % 512)
            }
        }
    }

    /**
     * Unpacks a tar.gz keeping its folders, minus the top one. Only plain files are written, and only
     * inside [home]: an entry that is a link, or whose path climbs out, stops the install.
     */
    private fun unpackTree(input: InputStream, home: File) {
        val root = home.canonicalFile
        val tar = GZIPInputStream(input)
        val header = ByteArray(512)
        fun field(off: Int, len: Int) = String(header, off, len, Charsets.UTF_8).substringBefore('\u0000')
        while (true) {
            if (!readFully(tar, header) || header.all { it == 0.toByte() }) break
            val prefix = if (field(257, 5) == "ustar") field(345, 155) else ""
            val full = (if (prefix.isEmpty()) "" else "$prefix/") + field(0, 100)
            val size = field(124, 12).trim().toLongOrNull(8) ?: 0
            val type = header[156].toInt().toChar()
            val name = full.substringAfter('/', "")
            when {
                type == '5' || name.isEmpty() -> skip(tar, size)
                type != '0' && type != '\u0000' -> throw IOException("the archive has something other than files and folders: $full")
                else -> {
                    if (name.startsWith("/") || name.split('/').any { it == ".." || it.isEmpty() }) throw IOException("the archive has an unsafe path: $full")
                    val out = File(root, name).canonicalFile
                    if (!out.path.startsWith(root.path + File.separator)) throw IOException("the archive has an unsafe path: $full")
                    out.parentFile?.mkdirs()
                    out.outputStream().use { o -> copy(tar, o, size) }
                    out.setReadable(true); out.setWritable(false)
                    if (name.startsWith("bin/") || name.startsWith("lib/") && '/' !in name.removePrefix("lib/") || name.endsWith(".so")) out.setExecutable(true)
                }
            }
            skip(tar, (512 - size % 512) % 512)
        }
    }

    private companion object { val TAR_FOLDERS = setOf("", "bin", "lib") }

    private fun copy(input: InputStream, out: java.io.OutputStream, size: Long) {
        val buffer = ByteArray(256 * 1024)
        var left = size
        while (size < 0 || left > 0) {
            val n = input.read(buffer, 0, if (size < 0) buffer.size else minOf(buffer.size.toLong(), left).toInt())
            if (n < 0) { if (size < 0) break else throw IOException("the archive is cut short") }
            out.write(buffer, 0, n); left -= n
        }
    }
    private fun skip(input: InputStream, n: Long) { var left = n; val b = ByteArray(64 * 1024); while (left > 0) { val r = input.read(b, 0, minOf(b.size.toLong(), left).toInt()); if (r < 0) throw IOException("the archive is cut short"); left -= r } }
    private fun readFully(input: InputStream, b: ByteArray): Boolean { var off = 0; while (off < b.size) { val r = input.read(b, off, b.size - off); if (r < 0) return false; off += r }; return true }
}
