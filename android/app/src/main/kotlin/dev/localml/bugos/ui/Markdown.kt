package dev.localml.bugos.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** The parts of Markdown that language models actually write. Anything else is shown as it came. */
sealed interface Md {
    data class Para(val text: String) : Md
    data class Heading(val level: Int, val text: String) : Md
    data class Item(val marker: String, val text: String, val depth: Int) : Md
    data class Code(val text: String) : Md
    data class Quote(val text: String) : Md
    data class Table(val rows: List<List<String>>) : Md
    data object Rule : Md
}

private val HEADING = Regex("""^(#{1,6})\s+(.*?)\s*#*$""")
private val ITEM = Regex("""^(\s*)([-*+•]|\d{1,3}[.)])\s+(.*)$""")
private val RULE = Regex("""^\s*([-*_])(\s*\1){2,}\s*$""")
private val TABLE_RULE = Regex("""^\s*\|?\s*:?-{2,}:?\s*(\|\s*:?-{2,}:?\s*)*\|?\s*$""")

fun parseMarkdown(source: String): List<Md> {
    val out = ArrayList<Md>()
    val para = StringBuilder()
    fun flush() { if (para.isNotBlank()) out += Md.Para(para.toString().trim()); para.clear() }
    val lines = source.replace("\r\n", "\n").split('\n')
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val t = line.trim()
        when {
            t.startsWith("```") || t.startsWith("~~~") -> {
                flush()
                val fence = t.take(3)
                val code = ArrayList<String>()
                i++
                while (i < lines.size && !lines[i].trim().startsWith(fence)) code += lines[i++]
                out += Md.Code(code.joinToString("\n").trimEnd())
            }
            t.isEmpty() -> flush()
            RULE.matches(line) -> { flush(); out += Md.Rule }
            HEADING.matches(t) -> { flush(); val m = HEADING.find(t)!!; out += Md.Heading(m.groupValues[1].length, m.groupValues[2]) }
            t.startsWith("|") && t.count { it == '|' } >= 2 -> {
                flush()
                val rows = ArrayList<List<String>>()
                while (i < lines.size && lines[i].trim().startsWith("|")) {
                    val row = lines[i].trim()
                    if (!TABLE_RULE.matches(row)) rows += row.trim('|').split('|').map { it.trim() }
                    i++
                }
                i--
                out += Md.Table(rows)
            }
            t.startsWith(">") -> { flush(); out += Md.Quote(t.removePrefix(">").trim()) }
            ITEM.matches(line) -> {
                flush()
                val m = ITEM.find(line)!!
                val marker = m.groupValues[2].let { if (it[0].isDigit()) it.dropLast(1) + "." else "•" }
                out += Md.Item(marker, m.groupValues[3], (m.groupValues[1].replace("\t", "  ").length / 2).coerceAtMost(3))
            }
            else -> { if (para.isNotEmpty()) para.append('\n'); para.append(t) }
        }
        i++
    }
    flush()
    return out
}

private val INLINE = Regex("""`([^`\n]+)`|\*\*(.+?)\*\*|__(.+?)__|(?<![\w*])\*(?!\s)([^*\n]+?)(?<!\s)\*(?![\w*])|(?<!\w)_(?!\s)([^_\n]+?)(?<!\s)_(?!\w)|\[([^\]\n]+)]\((https?://[^\s)]+)\)|(https?://[^\s<>)\]]+[^\s<>)\].,;:!?'"])""")

/** Bold, italic, code and links inside a line. */
fun inlineMarkdown(text: String, link: Color = Ink.Lime): AnnotatedString = buildAnnotatedString {
    val linkStyle = TextLinkStyles(SpanStyle(color = link, textDecoration = TextDecoration.Underline))
    var at = 0
    for (m in INLINE.findAll(text)) {
        append(text, at, m.range.first)
        val g = m.groupValues
        when {
            g[1].isNotEmpty() -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, fontSize = 13.5.sp, background = Ink.Raised)) { append(g[1]) }
            g[2].isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(inlineMarkdown(g[2], link)) }
            g[3].isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { append(inlineMarkdown(g[3], link)) }
            g[4].isNotEmpty() -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(g[4]) }
            g[5].isNotEmpty() -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(g[5]) }
            g[6].isNotEmpty() -> withLink(LinkAnnotation.Url(g[7], linkStyle)) { append(g[6]) }
            // Only https links open; anything else stays as text.
            g[8].startsWith("https://") -> withLink(LinkAnnotation.Url(g[8], linkStyle)) { append(g[8]) }
            else -> append(m.value)
        }
        at = m.range.last + 1
    }
    append(text, at, text.length)
}

/** A model's answer, laid out as text rather than shown as raw Markdown. */
@Composable
fun Markdown(text: String, modifier: Modifier = Modifier) {
    val blocks = remember(text) { parseMarkdown(text) }
    val body = Type.Body.copy(fontSize = 16.sp, lineHeight = 25.sp)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        for (b in blocks) when (b) {
            is Md.Para -> Text(inlineMarkdown(b.text), style = body)
            is Md.Heading -> Text(
                inlineMarkdown(b.text), Modifier.padding(top = if (b.level <= 2) 6.dp else 2.dp),
                style = body.copy(fontWeight = FontWeight.SemiBold, fontSize = when (b.level) { 1 -> 22.sp; 2 -> 19.sp; else -> 17.sp }, lineHeight = 27.sp),
            )
            is Md.Item -> Row(Modifier.padding(start = (4 + b.depth * 16).dp)) {
                Text(b.marker, Modifier.width(if (b.marker == "•") 16.dp else 26.dp), style = body.copy(color = Ink.Dim))
                Text(inlineMarkdown(b.text), Modifier.weight(1f), style = body)
            }
            is Md.Code -> Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Ink.Surface).horizontalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 12.dp)) {
                Text(b.text, style = Type.Mono.copy(fontSize = 13.sp, lineHeight = 19.sp, color = Ink.Text), softWrap = false)
            }
            is Md.Quote -> Row {
                Box(Modifier.padding(end = 12.dp).width(3.dp).height(22.dp).clip(RoundedCornerShape(2.dp)).background(Ink.Line))
                Text(inlineMarkdown(b.text), Modifier.weight(1f), style = body.copy(color = Ink.Dim))
            }
            is Md.Table -> Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Ink.Surface).padding(vertical = 4.dp)) {
                b.rows.forEachIndexed { r, row ->
                    if (r > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(Ink.Line.copy(alpha = 0.6f)))
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        for (cell in row) Text(inlineMarkdown(cell), Modifier.weight(1f), style = Type.Small.copy(fontSize = 13.5.sp, lineHeight = 19.sp, color = if (r == 0) Ink.Text else Ink.Dim, fontWeight = if (r == 0) FontWeight.SemiBold else FontWeight.Normal))
                    }
                }
            }
            Md.Rule -> Box(Modifier.fillMaxWidth().height(1.dp).background(Ink.Line))
        }
    }
}
