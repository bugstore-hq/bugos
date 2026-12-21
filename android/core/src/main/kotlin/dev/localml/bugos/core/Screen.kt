package dev.localml.bugos.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * An app describes its screen as a list of blocks and BugOS draws them natively, so every app
 * looks at home on the device and no app code runs in the UI.
 */
sealed interface Block {
    /** Live viewfinder of the camera the app would capture from. */
    data object Camera : Block
    /** The action button. Tap, double-tap and hold arrive as `button.pressed`. */
    data class Trigger(val label: String?, val hints: List<String>) : Block
    data class Text(val text: String, val style: String) : Block
    data class Status(val text: String, val busy: Boolean) : Block
    /** A captured image. The bytes are held by the host, never by the app. */
    class Image(val media: Media) : Block
    data class Items(val items: List<Item>) : Block
    data class Actions(val items: List<Action>) : Block
    data class Choice(val id: String, val label: String?, val value: String, val options: List<Option>) : Block

    /** A conversation, drawn as bubbles. */
    data class Messages(val items: List<Message>) : Block
    /** A box to type in. Sending arrives as `ui.action` with the text as its value. */
    data class Input(val id: String, val placeholder: String?, val label: String?, val busy: Boolean, val attach: Boolean = false) : Block

    /** An assistant's text is Markdown. [sources] can be opened; [actions] are small buttons under it; [pending] means still being written. */
    data class Message(val fromUser: Boolean, val text: String, val note: String?, val sources: List<Source> = emptyList(), val actions: List<Action> = emptyList(), val pending: Boolean = false, val attachments: List<Attached> = emptyList(), val streaming: Boolean = false)
    /** Something the user attached to a message. [media] is its picture, when it is one and the app still shows it. */
    class Attached(val name: String, val id: String?, val media: Media?)
    data class Source(val title: String, val url: String)
    /** A row. With an [id] it can be tapped; [remove] is the action its delete control sends. */
    data class Item(val title: String, val subtitle: String?, val id: String? = null, val trailing: String? = null, val remove: String? = null)
    data class Tool(val id: String, val icon: String, val label: String)
    data class Action(val id: String, val label: String, val primary: Boolean)
}

data class Screen(val title: String?, val blocks: List<Block>, val toolbar: List<Block.Tool> = emptyList(), val back: String? = null) {
    val interactive get() = back != null || toolbar.isNotEmpty() || blocks.any {
        it is Block.Actions || it is Block.Choice || it is Block.Input || (it is Block.Items && it.items.any { i -> i.id != null || i.remove != null }) || (it is Block.Messages && it.items.any { m -> m.actions.isNotEmpty() })
    }

    /** Whether a `ui.action` with this id and value could have come from this screen. */
    fun accepts(actionId: String, value: String?, attachments: Int = 0): Boolean = (value == null && (back == actionId || toolbar.any { it.id == actionId })) || blocks.any { b ->
        when (b) {
            is Block.Actions -> value == null && b.items.any { it.id == actionId }
            is Block.Items -> value == null && b.items.any { it.id == actionId || it.remove == actionId }
            is Block.Messages -> value == null && b.items.any { m -> m.actions.any { it.id == actionId } }
            is Block.Choice -> b.id == actionId && b.options.any { it.value == value }
            is Block.Input -> b.id == actionId && value != null && value.length <= MAX_INPUT && (value.isNotBlank() || attachments > 0) && (attachments == 0 || (b.attach && attachments <= MAX_ATTACHMENTS))
            else -> false
        }
    }
}

/** The longest text an input may send. */
const val MAX_INPUT = 4000
const val MAX_ATTACHMENTS = 4
const val MAX_ATTACHMENT_BYTES = 8_000_000
const val MAX_ATTACHMENT_TEXT = 20_000

/** A file the user picked in an input, before the host turns it into what the app receives. */
class Picked(val name: String, val mime: String, val bytes: ByteArray)

private fun bad(message: String): Nothing = throw BugOSException(ErrorCode.INVALID_REQUEST, "Invalid screen: $message")

/** Validates and parses what an app passed to `ui.render`. [image] resolves an image handle the app owns. */
fun parseScreen(json: JsonElement?, thumb: (handle: JsonElement?) -> Media = { bad("no images here") }, image: (handle: JsonElement?) -> Media): Screen {
    val o = json as? JsonObject ?: bad("a screen needs a list of blocks")
    fun JsonObject.str(key: String, max: Int, required: Boolean = true): String? {
        val v = this[key] ?: return if (required) bad("\"$key\" is required") else null
        val p = v as? JsonPrimitive
        if (p == null || !p.isString || p.content.isEmpty() || p.content.length > max) bad("\"$key\" must be text of at most $max characters")
        return p.content
    }
    fun JsonObject.list(key: String, max: Int): List<JsonObject> {
        val a = this[key] as? JsonArray ?: bad("\"$key\" must be a list")
        if (a.size > max) bad("\"$key\" has more than $max entries")
        return a.map { it as? JsonObject ?: bad("\"$key\" entries must be objects") }
    }
    val blocks = o["blocks"] as? JsonArray ?: bad("a screen needs a list of blocks")
    if (blocks.size > 30) bad("a screen can have at most 30 blocks")
    if (blocks.count { ((it as? JsonObject)?.get("type") as? JsonPrimitive)?.content == "input" } > 1) bad("a screen can have one input")
    return Screen(
        o.str("title", 80, required = false),
        blocks.map { el ->
            val b = el as? JsonObject ?: bad("a block must be an object")
            when (val type = (b["type"] as? JsonPrimitive)?.content) {
                "camera" -> Block.Camera
                "trigger" -> {
                    val hints = (b["hints"] as? JsonArray).orEmpty().map { h -> (h as? JsonPrimitive)?.takeIf { it.isString && it.content.length in 1..40 }?.content ?: bad("trigger hints must be short strings") }
                    if (hints.size > 3) bad("a trigger can have at most three hints")
                    Block.Trigger(b.str("label", 80, required = false), hints)
                }
                "text" -> Block.Text(b.str("text", 8000)!!, (b.str("style", 20, required = false) ?: "body").also { if (it !in setOf("title", "body", "caption", "result", "hero")) bad("unknown text style \"$it\"") })
                "status" -> Block.Status(b.str("text", 200)!!, (b["busy"] as? JsonPrimitive)?.content == "true")
                "image" -> Block.Image(image(b["image"]))
                "list" -> Block.Items(b.list("items", 50).map { Block.Item(it.str("title", 500)!!, it.str("subtitle", 500, required = false), it.str("id", 40, required = false), it.str("trailing", 40, required = false), it.str("remove", 40, required = false)) })
                "actions" -> Block.Actions(b.list("items", 6).map { Block.Action(it.str("id", 40)!!, it.str("label", 40)!!, it.str("style", 20, required = false) != "secondary") }.also { if (it.isEmpty()) bad("actions need at least one button") })
                "choice" -> {
                    val options = b.list("options", 12).map { Option(it.str("value", 40)!!, it.str("label", 40)!!) }
                    val value = b.str("value", 40)!!
                    if (options.size < 2 || options.none { it.value == value }) bad("a choice needs two or more options, one of them selected")
                    Block.Choice(b.str("id", 40)!!, b.str("label", 80, required = false), value, options)
                }
                "messages" -> Block.Messages(b.list("items", 50).map {
                    val role = it.str("role", 20)!!
                    if (role != "user" && role != "assistant") bad("a message is from the user or the assistant")
                    val sources = if ("sources" in it) it.list("sources", 8).map { s -> Block.Source(s.str("title", 200)!!, s.str("url", 500)!!.also { u -> if (!u.startsWith("https://")) bad("a source needs an https address") }) } else emptyList()
                    val actions = if ("actions" in it) it.list("actions", 3).map { a -> Block.Action(a.str("id", 40)!!, a.str("label", 40)!!, false) } else emptyList()
                    Block.Message(role == "user", it.str("text", 8000)!!, it.str("note", 200, required = false), sources, actions, (it["pending"] as? JsonPrimitive)?.content == "true",
                        if ("attachments" in it) it.list("attachments", MAX_ATTACHMENTS).map { a -> Block.Attached(a.str("name", 120)!!, ((a["image"] as? JsonObject)?.get("id") as? JsonPrimitive)?.content, a["image"]?.let { h -> thumb(h) }) } else emptyList(), (it["streaming"] as? JsonPrimitive)?.content == "true")
                })
                "input" -> Block.Input(b.str("id", 40)!!, b.str("placeholder", 80, required = false), b.str("label", 20, required = false), (b["busy"] as? JsonPrimitive)?.content == "true", (b["attach"] as? JsonPrimitive)?.content == "true")
                else -> bad("unknown block type \"$type\"")
            }
        },
        toolbar = if ("toolbar" in o) o.list("toolbar", 3).map { t -> Block.Tool(t.str("id", 40)!!, t.str("icon", 20)!!.also { i -> if (i !in TOOLBAR_ICONS) bad("unknown toolbar icon \"$i\"") }, t.str("label", 40)!!) } else emptyList(),
        back = o.str("back", 40, required = false),
    )
}

val TOOLBAR_ICONS = setOf("plus", "list", "edit", "trash", "search", "spark")
