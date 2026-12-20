package dev.localml.bugos.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File

/** OS-003 Event Bus: per-app subscriptions with a filter hook and a subscription limit. */
class EventBus {
    private val subs = HashMap<String, LinkedHashMap<String, (String, JsonElement) -> Unit>>() // event → appId → deliver
    var filter: (appId: String, event: String) -> Boolean = { _, _ -> true }

    fun subscribe(appId: String, event: String, deliver: (String, JsonElement) -> Unit) {
        if (subs.values.count { appId in it } >= MAX_SUBSCRIPTIONS) throw BugOSException(ErrorCode.RESOURCE_LIMIT, "Too many event subscriptions")
        subs.getOrPut(event) { LinkedHashMap() }[appId] = deliver
    }

    fun unsubscribeAll(appId: String) = subs.values.forEach { it.remove(appId) }

    /** Publishes to every subscriber, or only to [only]. Returns how many apps received it. */
    fun publish(event: String, payload: JsonElement, only: String? = null): Int {
        var n = 0
        for ((appId, deliver) in subs[event]?.toList().orEmpty()) {
            if (only != null && appId != only) continue
            if (!filter(appId, event)) continue
            n++
            deliver(event, payload)
        }
        return n
    }

    companion object { const val MAX_SUBSCRIPTIONS = 32 }
}

data class AuditEntry(val ts: Long, val appId: String, val permission: String, val action: String)

/** OS-005 Permission Manager: grants, runtime checks, revocation, temporary grants and an audit trail. */
class PermissionManager(private val now: () -> Long = System::currentTimeMillis) {
    private val grants = HashMap<String, HashMap<String, Long?>>() // appId → permission → expiry (null = until revoked)
    val audit = ArrayDeque<AuditEntry>()
    var onChange: () -> Unit = {}
    var onRevoke: (appId: String, permission: String) -> Unit = { _, _ -> }

    private fun record(appId: String, permission: String, action: String) {
        audit.addLast(AuditEntry(now(), appId, permission, action))
        if (audit.size > 500) audit.removeFirst()
    }

    fun grant(appId: String, permission: String, temporaryMs: Long? = null) {
        grants.getOrPut(appId) { HashMap() }[permission] = temporaryMs?.let { now() + it }
        record(appId, permission, "granted"); onChange()
    }

    fun revoke(appId: String, permission: String) {
        if (grants[appId]?.containsKey(permission) != true) return
        grants[appId]!!.remove(permission)
        record(appId, permission, "revoked"); onChange(); onRevoke(appId, permission)
    }

    fun revokeAll(appId: String) { grants.remove(appId); onChange() }

    fun has(appId: String, permission: String): Boolean {
        val g = grants[appId] ?: return false
        if (!g.containsKey(permission)) return false
        val expiry = g[permission]
        if (expiry != null && expiry <= now()) {
            g.remove(permission); record(appId, permission, "expired"); onChange(); onRevoke(appId, permission)
            return false
        }
        return true
    }

    /** SEC-005: called on every privileged operation. */
    fun check(appId: String, permission: String) {
        if (has(appId, permission)) return
        record(appId, permission, "denied")
        throw BugOSException(ErrorCode.PERMISSION_DENIED, "$appId does not have the \"$permission\" permission")
    }

    fun list(appId: String): List<String> = grants[appId]?.keys?.toList().orEmpty().filter { has(appId, it) }

    /** Only permanent grants are persisted. */
    fun permanent(): Map<String, List<String>> = grants.mapValues { (_, g) -> g.filterValues { it == null }.keys.toList() }

    fun load(data: Map<String, List<String>>) {
        for ((appId, perms) in data) grants[appId] = HashMap(perms.associateWith { null })
    }
}

/** OS-008 Storage Manager: one private, quota-limited namespace per app. */
class StorageManager(private val dir: File) {
    private val cache = HashMap<String, MutableMap<String, JsonElement>>()

    init { dir.mkdirs() }

    private fun file(appId: String) = File(dir, "$appId.json")

    private fun load(appId: String) = cache.getOrPut(appId) {
        val f = file(appId)
        if (f.exists()) (Json.parseToJsonElement(f.readText()) as JsonObject).toMutableMap() else mutableMapOf()
    }

    fun get(appId: String, key: String): JsonElement? = load(appId)[key]

    fun set(appId: String, key: String, value: JsonElement) {
        if (key.isEmpty() || key.length > 200) throw BugOSException(ErrorCode.INVALID_REQUEST, "Invalid storage key")
        val next = load(appId).toMutableMap().apply { put(key, value) }
        val text = JsonObject(next).toString()
        if (text.toByteArray().size > QUOTA_BYTES) throw BugOSException(ErrorCode.RESOURCE_LIMIT, "Storage quota exceeded")
        cache[appId] = next
        file(appId).writeText(text)
    }

    fun delete(appId: String, key: String) {
        if (load(appId).remove(key) != null) file(appId).writeText(JsonObject(load(appId)).toString())
    }

    fun keys(appId: String): List<String> = load(appId).keys.toList()
    fun bytesUsed(appId: String): Int = JsonObject(load(appId)).toString().toByteArray().size
    fun clear(appId: String) { cache.remove(appId); file(appId).delete() }

    companion object { const val QUOTA_BYTES = 1024 * 1024 }
}
