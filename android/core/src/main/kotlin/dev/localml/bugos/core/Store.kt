package dev.localml.bugos.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.Base64

// Bugstore: the catalogue of apps published by the Bugstore organisation.
//
// The catalogue is a folder on a web server (see packages/app-bundler/src/repo.ts and org.ts): a
// signed index.json and the packages it lists. Bug is built with the catalogue's address and the
// organisation's key; every index must carry that key's signature and must not be older than the
// last one seen. Other sources cannot be added yet: the code for them exists (`external`) but is off. A package is installed only if it
// matches the size, SHA-256 and developer key the index gives for it, and it then goes through the
// host's own install checks like any other package.

@Serializable data class RepoRequirements(val capabilities: List<String> = emptyList(), val ai: List<String> = emptyList())
@Serializable data class RepoVersion(
    val version: String, val sdkVersion: String, val file: String, val size: Long, val sha256: String,
    val permissions: List<String> = emptyList(), val requirements: RepoRequirements = RepoRequirements(),
    val added: Long = 0, val changes: String? = null,
)
@Serializable data class RepoIcon(val symbol: String, val color: String? = null)
@Serializable data class RepoApp(
    val id: String, val name: String, val summary: String, val author: String, val icon: RepoIcon? = null,
    val category: String = "Other", val signer: String, val versions: List<RepoVersion>,
) {
    /** The newest version this host can run. */
    val latest: RepoVersion? get() = versions.filter { runCatching { sdkCompatible(it.sdkVersion) }.getOrDefault(false) }.maxWithOrNull { a, b -> compareVersions(a.version, b.version) }
}
@Serializable data class RepoIndex(val format: Int, val name: String, val description: String = "", val updated: Long, val apps: List<RepoApp> = emptyList())
@Serializable private data class IndexSignature(val algorithm: String, val publicKey: String, val digest: String, val signature: String)

/** A repository as this phone knows it. */
@Serializable data class Repo(
    val url: String, val name: String = "", val description: String = "",
    /** The repository key pinned when it was added (base64 SPKI). */
    val key: String = "",
    /** The newest index seen. An older one is refused. */
    val updated: Long = 0,
    val checked: Long = 0, val apps: Int = 0, val error: String? = null,
) {
    val fingerprint get() = BugStore.fingerprint(key)
}

@Serializable data class StoreSettings(
    /** Look for updates in the background. */
    val check: Boolean = true,
    /** Install updates without asking, when they need no new permissions. */
    val auto: Boolean = false,
    /** Versions the user said "later" to: app id to version. */
    val skipped: Map<String, String> = emptyMap(),
)

data class StoreApp(val repo: String, val app: RepoApp)
/** A newer version of an installed app. */
data class AppUpdate(val app: RepoApp, val repo: String, val from: String, val to: RepoVersion, val newPermissions: List<String>) {
    /** An update that asks for nothing new can be installed without the user. */
    val quiet get() = newPermissions.isEmpty()
}
data class StoreState(
    val repos: List<Repo> = emptyList(), val apps: List<StoreApp> = emptyList(), val settings: StoreSettings = StoreSettings(),
    val refreshing: Boolean = false,
    /** What is happening to an app right now: "Downloading", "Installing". */
    val busy: Map<String, String> = emptyMap(),
) {
    val categories get() = apps.map { it.app.category }.distinct().sorted()
    val checked get() = repos.maxOfOrNull { it.checked } ?: 0

    fun find(id: String) = apps.firstOrNull { it.app.id == id }

    fun search(query: String, category: String? = null): List<StoreApp> {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return apps.filter { category == null || it.app.category == category }
            .map { s -> val a = s.app; s to words.sumOf { w -> when { a.name.lowercase().startsWith(w) -> 4; w in a.name.lowercase() -> 3; w in a.category.lowercase() || w in a.author.lowercase() -> 2; w in a.summary.lowercase() || w in a.id -> 1; else -> -100 }.toInt() } }
            .filter { it.second >= 0 }.sortedWith(compareByDescending<Pair<StoreApp, Int>> { it.second }.thenBy { it.first.app.name }).map { it.first }
    }

    /** Installed apps that have a newer version from the publisher they were installed from. */
    fun updates(installed: List<AppSnapshot>): List<AppUpdate> = installed.mapNotNull { have ->
        val listed = find(have.id) ?: return@mapNotNull null
        val latest = listed.app.latest ?: return@mapNotNull null
        if (listed.app.signer != have.signer || compareVersions(latest.version, have.version) <= 0) return@mapNotNull null
        AppUpdate(listed.app, listed.repo, have.version, latest, latest.permissions.filter { p -> have.permissions.none { it.name == p } })
    }

    /** Updates worth interrupting the user for: not ones they already put off. */
    fun prompts(installed: List<AppSnapshot>) = updates(installed).filter { settings.skipped[it.app.id] != it.to.version }
}

class StoreException(message: String) : IOException(message)

/** Where the Bugstore catalogue is, and the organisation key it must be signed with (base64 SPKI). */
data class StoreSource(val url: String, val key: String)

class BugStore(
    private val dir: File, private val host: BugOSHost,
    /** The Bugstore catalogue this build uses, or null if it was built without one. */
    private val source: StoreSource? = null,
    /** Whether the user may add other repositories. Off for now. */
    val external: Boolean = false,
    private val fetch: suspend (url: String, limit: Int) -> ByteArray = ::httpGet,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val lock = Mutex()
    private val indexes = LinkedHashMap<String, RepoIndex>()
    private val _state = MutableStateFlow(StoreState())
    val state: StateFlow<StoreState> = _state

    init {
        dir.mkdirs()
        val stored = runCatching { json.decodeFromString<List<Repo>>(File(dir, "repos.json").readText()) }.getOrDefault(emptyList())
        val official = source?.let { src -> stored.firstOrNull { it.url == src.url && it.key == src.key } ?: Repo(src.url, OFFICIAL, key = src.key) }
        // Bugstore first, so it wins when two sources list the same app. Without `external` it is the only one:
        // anything else remembered from an earlier build is dropped, along with its catalogue.
        val repos = listOfNotNull(official) + if (external) stored.filter { it.url != source?.url } else emptyList()
        for (old in stored) if (repos.none { it.url == old.url && it.key == old.key }) cache(old.url).delete()
        val settings = runCatching { json.decodeFromString<StoreSettings>(File(dir, "settings.json").readText()) }.getOrDefault(StoreSettings())
        // The last index of each repository is kept, so the catalogue can be browsed without a connection.
        for (r in repos) runCatching { indexes[r.url] = json.decodeFromString<RepoIndex>(cache(r.url).readText()) }
        _state.value = StoreState(repos = repos, settings = settings)
        if (repos != stored) save()
        publish()
    }

    private fun cache(url: String) = File(dir, "index-${fingerprint(Base64.getEncoder().encodeToString(url.toByteArray())).take(16)}.json")

    /** Rebuilds the catalogue from the indexes, and tells the host which developer keys the repositories vouch for. */
    private fun publish() {
        val seen = HashSet<String>()
        // An app listed by two repositories comes from the one added first.
        val apps = _state.value.repos.flatMap { r -> indexes[r.url]?.apps.orEmpty().filter { it.latest != null && seen.add(it.id) }.map { StoreApp(r.url, it) } }
        _state.update { it.copy(apps = apps.sortedBy { a -> a.app.name.lowercase() }) }
        host.vouch(apps.map { it.app.signer }.toSet())
    }

    private fun save() {
        File(dir, "repos.json").writeText(json.encodeToString(_state.value.repos))
        File(dir, "settings.json").writeText(json.encodeToString(_state.value.settings))
    }

    fun configure(change: (StoreSettings) -> StoreSettings) { _state.update { it.copy(settings = change(it.settings)) }; save() }
    /** "Later" on an update prompt: do not ask about this version again. */
    fun skip(appId: String, version: String) = configure { it.copy(skipped = it.skipped + (appId to version)) }

    private suspend fun load(url: String, pinned: String?, lastSeen: Long): Pair<RepoIndex, String> {
        val body = fetch("$url/index.json", MAX_INDEX)
        val sig = try { json.decodeFromString<IndexSignature>(fetch("$url/index.sig.json", 16 * 1024).decodeToString()) } catch (e: IOException) { throw e } catch (e: Exception) { throw StoreException("This repository's signature file is not valid") }
        if (sig.algorithm != "ed25519" || sig.digest != sha256(body) || !verify(sig)) throw StoreException("This repository's index does not match its signature, so it was not used")
        if (pinned != null && sig.publicKey != pinned) throw StoreException("This repository is now signed with a different key than when it was added, so it was not used")
        val index = try { json.decodeFromString<RepoIndex>(body.decodeToString()) } catch (e: Exception) { throw StoreException("This repository's index could not be read") }
        if (index.format != FORMAT) throw StoreException("This repository uses a newer format than this version of Bug understands")
        if (index.updated < lastSeen) throw StoreException("This repository sent an older catalogue than the one already seen, so it was not used")
        return index to sig.publicKey
    }

    private fun verify(sig: IndexSignature): Boolean = runCatching {
        val spki = Base64.getDecoder().decode(sig.publicKey)
        require(spki.size == 44)
        Ed25519Signer().run {
            init(false, Ed25519PublicKeyParameters(spki, 12))
            val message = sig.digest.toByteArray(); update(message, 0, message.size)
            verifySignature(Base64.getDecoder().decode(sig.signature))
        }
    }.getOrDefault(false)

    /**
     * Adds a repository by address. The address may end in `?fingerprint=<hex>`, in which case the
     * repository's key must match it; otherwise the key it presents now is the one trusted from here on.
     */
    suspend fun addRepo(address: String): Repo = lock.withLock {
        if (!external) throw StoreException(ONLY_BUGSTORE)
        val (url, expected) = parseAddress(address)
        if (_state.value.repos.any { it.url == url }) throw StoreException("That repository is already added")
        val (index, key) = withContext(Dispatchers.IO) { load(url, null, 0) }
        if (expected != null && fingerprint(key) != expected) throw StoreException("That repository's key does not match the fingerprint in the address, so it was not added")
        val repo = Repo(url, index.name, index.description, key, index.updated, now(), index.apps.size)
        indexes[url] = index
        cache(url).writeText(json.encodeToString(index))
        _state.update { it.copy(repos = it.repos + repo) }
        save(); publish()
        repo
    }

    suspend fun removeRepo(url: String) = lock.withLock {
        if (!external || url == source?.url) throw StoreException(if (external) "Bugstore itself cannot be removed" else ONLY_BUGSTORE)
        indexes.remove(url); cache(url).delete()
        _state.update { it.copy(repos = it.repos.filter { r -> r.url != url }) }
        save(); publish()
    }

    /** Fetches every repository's index. A repository that fails keeps its last catalogue and shows why. */
    suspend fun refresh() = lock.withLock {
        _state.update { it.copy(refreshing = true) }
        try {
            for (repo in _state.value.repos) {
                val next = try {
                    val (index, _) = withContext(Dispatchers.IO) { load(repo.url, repo.key, repo.updated) }
                    indexes[repo.url] = index
                    cache(repo.url).writeText(json.encodeToString(index))
                    repo.copy(name = index.name, description = index.description, updated = index.updated, checked = now(), apps = index.apps.size, error = null)
                } catch (e: Exception) {
                    repo.copy(error = if (e is StoreException) e.message else "Could not reach this repository: ${e.message ?: e.javaClass.simpleName}")
                }
                _state.update { it.copy(repos = it.repos.map { r -> if (r.url == repo.url) next else r }) }
            }
            save(); publish()
        } finally { _state.update { it.copy(refreshing = false) } }
    }

    private fun busy(id: String, what: String?) = _state.update { it.copy(busy = if (what == null) it.busy - id else it.busy + (id to what)) }

    /** Downloads the newest version of an app, checks it against the catalogue and installs or updates it. */
    suspend fun install(appId: String): AppManifest {
        val listed = _state.value.find(appId) ?: throw StoreException("That app is not in any repository you have added")
        val version = listed.app.latest ?: throw StoreException("${listed.app.name} has no version this phone can run")
        if (_state.value.busy.containsKey(appId)) throw StoreException("${listed.app.name} is already being installed")
        busy(appId, "Downloading")
        try {
            if (version.size > BugPackage.MAX_TOTAL_BYTES) throw StoreException("${listed.app.name} is larger than an app may be")
            val bytes = withContext(Dispatchers.IO) { fetch("${listed.repo}/${version.file}", BugPackage.MAX_TOTAL_BYTES) }
            if (bytes.size.toLong() != version.size || sha256(bytes) != version.sha256) throw StoreException("The download of ${listed.app.name} does not match the catalogue, so it was not installed")
            val pkg = BugPackage.read(bytes)
            if (pkg.signer != listed.app.signer || pkg.manifest.id != appId || pkg.manifest.version != version.version)
                throw StoreException("The package for ${listed.app.name} is not the one the catalogue describes, so it was not installed")
            busy(appId, "Installing")
            val manifest = host.installApp(bytes)
            if (_state.value.settings.skipped.containsKey(appId)) configure { it.copy(skipped = it.skipped - appId) }
            return manifest
        } finally { busy(appId, null) }
    }

    /** Installs every update that asks for no new permissions. Returns what was updated, and what failed. */
    suspend fun installQuietUpdates(skip: (AppUpdate) -> Boolean = { false }): List<Result<AppUpdate>> =
        _state.value.updates(host.state.value.apps).filter { it.quiet && !skip(it) }.map { u -> runCatching { install(u.app.id); u } }

    companion object {
        const val FORMAT = 1
        const val OFFICIAL = "Bugstore"
        const val ONLY_BUGSTORE = "Bug only installs from Bugstore for now. Other sources are not supported yet."
        const val MAX_INDEX = 2 * 1024 * 1024

        fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        /** What a person compares before trusting a repository: the SHA-256 of its key. */
        fun fingerprint(key: String) = runCatching { sha256(Base64.getDecoder().decode(key)) }.getOrDefault("")

        /** Splits an address into the repository URL and an optional expected fingerprint. */
        fun parseAddress(address: String): Pair<String, String?> {
            val text = address.trim()
            val uri = try { URI(if ("://" in text) text else "https://$text") } catch (e: Exception) { throw StoreException("That is not a web address") }
            val host = uri.host ?: throw StoreException("That is not a web address")
            val local = host == "localhost" || host == "127.0.0.1" || host == "[::1]"
            // Plain http is only for a repository on this device, such as one a developer is testing.
            if (uri.scheme != "https" && !(uri.scheme == "http" && local)) throw StoreException("A repository address must start with https://")
            val fingerprint = uri.query?.split('&')?.firstOrNull { it.startsWith("fingerprint=") }?.substringAfter('=')?.lowercase()?.filter { it.isLetterOrDigit() }
            if (fingerprint != null && fingerprint.length != 64) throw StoreException("The fingerprint in that address is not complete")
            val base = "${uri.scheme}://$host${if (uri.port > 0) ":${uri.port}" else ""}${uri.path.orEmpty().removeSuffix("index.json").trimEnd('/')}"
            return base to fingerprint
        }

        suspend fun httpGet(url: String, limit: Int): ByteArray = withContext(Dispatchers.IO) {
            val c = (URI(url).toURL().openConnection() as HttpURLConnection).apply { connectTimeout = 15_000; readTimeout = 30_000; setRequestProperty("User-Agent", "Bugstore") }
            try {
                if (c.responseCode != 200) throw StoreException(if (c.responseCode == 404) "Nothing was found at that address" else "The server answered with an error (${c.responseCode})")
                val bytes = c.inputStream.use { it.readNBytes(limit + 1) }
                if (bytes.size > limit) throw StoreException("The server sent more than expected")
                bytes
            } finally { c.disconnect() }
        }
    }
}
