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

    data class Item(val title: String, val subtitle: String?)
    data class Action(val id: String, val label: String, val primary: Boolean)
}

data class Screen(val title: String?, val blocks: List<Block>) {
    val interactive get() = blocks.any { it is Block.Actions || it is Block.Choice }

    /** Whether a `ui.action` with this id and value could have come from this screen. */
    fun accepts(actionId: String, value: String?): Boolean = blocks.any { b ->
        when (b) {
            is Block.Actions -> value == null && b.items.any { it.id == actionId }
            is Block.Choice -> b.id == actionId && b.options.any { it.value == value }
            else -> false
        }
    }
}

private fun bad(message: String): Nothing = throw BugOSException(ErrorCode.INVALID_REQUEST, "Invalid screen: $message")

/** Validates and parses what an app passed to `ui.render`. [image] resolves an image handle the app owns. */
fun parseScreen(json: JsonElement?, image: (handle: JsonElement?) -> Media): Screen {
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
                "text" -> Block.Text(b.str("text", 4000)!!, (b.str("style", 20, required = false) ?: "body").also { if (it !in setOf("title", "body", "caption", "result")) bad("unknown text style \"$it\"") })
                "status" -> Block.Status(b.str("text", 200)!!, (b["busy"] as? JsonPrimitive)?.content == "true")
                "image" -> Block.Image(image(b["image"]))
                "list" -> Block.Items(b.list("items", 50).map { Block.Item(it.str("title", 500)!!, it.str("subtitle", 500, required = false)) })
                "actions" -> Block.Actions(b.list("items", 6).map { Block.Action(it.str("id", 40)!!, it.str("label", 40)!!, it.str("style", 20, required = false) != "secondary") }.also { if (it.isEmpty()) bad("actions need at least one button") })
                "choice" -> {
                    val options = b.list("options", 12).map { Option(it.str("value", 40)!!, it.str("label", 40)!!) }
                    val value = b.str("value", 40)!!
                    if (options.size < 2 || options.none { it.value == value }) bad("a choice needs two or more options, one of them selected")
                    Block.Choice(b.str("id", 40)!!, b.str("label", 80, required = false), value, options)
                }
                else -> bad("unknown block type \"$type\"")
            }
        },
    )
}
