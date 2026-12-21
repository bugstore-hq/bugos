package dev.localml.bugos.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.localml.bugos.core.AppIcon
import kotlin.math.cos
import kotlin.math.sin

/** Line icons drawn on a 24×24 grid. Apps pick one by name in their manifest; the system uses the rest. */
@Composable
fun Symbol(name: String, color: Color, size: Dp = 22.dp, modifier: Modifier = Modifier, weight: Float = 1.8f) {
    Canvas(modifier.size(size)) {
        scale(this.size.width / 24f, pivot = Offset.Zero) { draw(name, color, Stroke(weight, cap = StrokeCap.Round, join = StrokeJoin.Round)) }
    }
}

private fun DrawScope.draw(name: String, c: Color, s: Stroke) {
    fun line(x1: Float, y1: Float, x2: Float, y2: Float) = drawLine(c, Offset(x1, y1), Offset(x2, y2), s.width, StrokeCap.Round)
    fun path(build: Path.() -> Unit) = drawPath(Path().apply(build), c, style = s)
    when (name) {
        "eye" -> { path { moveTo(2f, 12f); quadraticTo(12f, 2.5f, 22f, 12f); quadraticTo(12f, 21.5f, 2f, 12f); close() }; drawCircle(c, 3.2f, Offset(12f, 12f), style = s) }
        "translate" -> {
            path { moveTo(3f, 19f); lineTo(7.5f, 7f); lineTo(12f, 19f) }; line(4.6f, 15f, 10.4f, 15f)
            line(14f, 6f, 21f, 6f); line(17.5f, 4f, 17.5f, 6f); path { moveTo(20f, 6f); quadraticTo(18.5f, 11f, 14f, 13f) }; path { moveTo(15.5f, 8.5f); quadraticTo(17f, 11.5f, 21f, 13f) }
        }
        "leaf" -> { path { moveTo(5f, 19f); cubicTo(4f, 9f, 11f, 4f, 20f, 4f); cubicTo(20f, 13f, 15f, 20f, 5f, 19f); close() }; line(5f, 19f, 13.5f, 10.5f) }
        "mic" -> { drawRoundRect(c, Offset(9f, 3f), Size(6f, 11f), CornerRadius(3f), style = s); path { moveTo(5.5f, 11f); cubicTo(5.5f, 19.5f, 18.5f, 19.5f, 18.5f, 11f) }; line(12f, 17.5f, 12f, 21f) }
        "chat" -> path { moveTo(6f, 4f); lineTo(18f, 4f); quadraticTo(21f, 4f, 21f, 7f); lineTo(21f, 13f); quadraticTo(21f, 16f, 18f, 16f); lineTo(12f, 16f); lineTo(7.5f, 20f); lineTo(7.5f, 16f); lineTo(6f, 16f); quadraticTo(3f, 16f, 3f, 13f); lineTo(3f, 7f); quadraticTo(3f, 4f, 6f, 4f); close() }
        "camera" -> { drawRoundRect(c, Offset(3f, 7f), Size(18f, 13f), CornerRadius(3f), style = s); drawCircle(c, 3.4f, Offset(12f, 13.5f), style = s); path { moveTo(8.5f, 7f); lineTo(10f, 4.5f); lineTo(14f, 4.5f); lineTo(15.5f, 7f) } }
        "book" -> { path { moveTo(12f, 6.5f); quadraticTo(8f, 3.5f, 3f, 5f); lineTo(3f, 18.5f); quadraticTo(8f, 17f, 12f, 20f); quadraticTo(16f, 17f, 21f, 18.5f); lineTo(21f, 5f); quadraticTo(16f, 3.5f, 12f, 6.5f); close() }; line(12f, 6.5f, 12f, 20f) }
        "spark" -> path { moveTo(12f, 2.5f); quadraticTo(13f, 11f, 21.5f, 12f); quadraticTo(13f, 13f, 12f, 21.5f); quadraticTo(11f, 13f, 2.5f, 12f); quadraticTo(11f, 11f, 12f, 2.5f); close() }
        "bug" -> {
            drawOval(c, Offset(7f, 7f), Size(10f, 13f), style = s); line(12f, 7f, 12f, 20f); line(9.5f, 4f, 11f, 7f); line(14.5f, 4f, 13f, 7f)
            line(3.5f, 10.5f, 7f, 12f); line(20.5f, 10.5f, 17f, 12f); line(3.5f, 18f, 7.2f, 16.5f); line(20.5f, 18f, 16.8f, 16.5f)
        }
        "gear" -> {
            drawCircle(c, 3f, Offset(12f, 12f), style = s); drawCircle(c, 6.8f, Offset(12f, 12f), style = s)
            for (i in 0 until 8) { val a = i * Math.PI / 4; line(12f + 6.8f * cos(a).toFloat(), 12f + 6.8f * sin(a).toFloat(), 12f + 9.6f * cos(a).toFloat(), 12f + 9.6f * sin(a).toFloat()) }
        }
        "cube" -> { path { moveTo(12f, 2.5f); lineTo(20.5f, 7.2f); lineTo(20.5f, 16.8f); lineTo(12f, 21.5f); lineTo(3.5f, 16.8f); lineTo(3.5f, 7.2f); close() }; line(12f, 12f, 12f, 21.5f); line(12f, 12f, 3.5f, 7.2f); line(12f, 12f, 20.5f, 7.2f) }
        "shield" -> path { moveTo(12f, 2.5f); lineTo(20f, 5.5f); lineTo(20f, 12f); cubicTo(20f, 17f, 16f, 20f, 12f, 21.5f); cubicTo(8f, 20f, 4f, 17f, 4f, 12f); lineTo(4f, 5.5f); close() }
        "phone" -> { drawRoundRect(c, Offset(6.5f, 2.5f), Size(11f, 19f), CornerRadius(2.5f), style = s); line(10.5f, 18.5f, 13.5f, 18.5f) }
        "code" -> { path { moveTo(8.5f, 7f); lineTo(3.5f, 12f); lineTo(8.5f, 17f) }; path { moveTo(15.5f, 7f); lineTo(20.5f, 12f); lineTo(15.5f, 17f) } }
        "info" -> { drawCircle(c, 9f, Offset(12f, 12f), style = s); line(12f, 11f, 12f, 16.5f); drawCircle(c, 1.1f, Offset(12f, 7.6f)) }
        "wifi-off" -> { drawCircle(c, 9f, Offset(12f, 12f), style = s); line(5.8f, 5.8f, 18.2f, 18.2f) }
        "chevron" -> path { moveTo(9f, 5f); lineTo(16f, 12f); lineTo(9f, 19f) }
        "arrow-up" -> { line(12f, 19f, 12f, 5.5f); path { moveTo(6f, 11f); lineTo(12f, 5f); lineTo(18f, 11f) } }
        "plus" -> { line(12f, 5f, 12f, 19f); line(5f, 12f, 19f, 12f) }
        "list" -> { line(4f, 7f, 20f, 7f); line(4f, 12f, 20f, 12f); line(4f, 17f, 14f, 17f) }
        "edit" -> { path { moveTo(11f, 5f); lineTo(6f, 5f); quadraticTo(4f, 5f, 4f, 7f); lineTo(4f, 18f); quadraticTo(4f, 20f, 6f, 20f); lineTo(17f, 20f); quadraticTo(19f, 20f, 19f, 18f); lineTo(19f, 13f) }; path { moveTo(9.5f, 14.5f); lineTo(10.3f, 11.2f); lineTo(18.2f, 3.3f); lineTo(20.7f, 5.8f); lineTo(12.8f, 13.7f); close() } }
        "copy" -> { drawRoundRect(c, Offset(8.5f, 8.5f), Size(11.5f, 11.5f), CornerRadius(2.5f), style = s); path { moveTo(15.5f, 5.5f); quadraticTo(15.5f, 4f, 14f, 4f); lineTo(5.5f, 4f); quadraticTo(4f, 4f, 4f, 5.5f); lineTo(4f, 14f); quadraticTo(4f, 15.5f, 5.5f, 15.5f) } }
        "refresh" -> { path { moveTo(19.5f, 12f); cubicTo(19.5f, 21.5f, 5f, 21.5f, 4.5f, 12f); cubicTo(4.5f, 3.5f, 15f, 2f, 18.5f, 8f) }; path { moveTo(19f, 3.5f); lineTo(19f, 8.5f); lineTo(14f, 8.5f) } }
        "doc" -> { path { moveTo(13.5f, 3f); lineTo(7f, 3f); quadraticTo(5.5f, 3f, 5.5f, 4.5f); lineTo(5.5f, 19.5f); quadraticTo(5.5f, 21f, 7f, 21f); lineTo(17f, 21f); quadraticTo(18.5f, 21f, 18.5f, 19.5f); lineTo(18.5f, 8f); close() }; path { moveTo(13.5f, 3f); lineTo(13.5f, 8f); lineTo(18.5f, 8f) }; line(8.5f, 13f, 15.5f, 13f); line(8.5f, 16.5f, 13.5f, 16.5f) }
        "back" -> path { moveTo(15f, 5f); lineTo(8f, 12f); lineTo(15f, 19f) }
        "more" -> for (x in listOf(5.5f, 12f, 18.5f)) drawCircle(c, 1.7f, Offset(x, 12f))
        "check" -> path { moveTo(4.5f, 12.5f); lineTo(10f, 18f); lineTo(19.5f, 6.5f) }
        "close" -> { line(6f, 6f, 18f, 18f); line(18f, 6f, 6f, 18f) }
        "bag" -> { path { moveTo(4.5f, 8f); lineTo(19.5f, 8f); lineTo(18.5f, 20.5f); lineTo(5.5f, 20.5f); close() }; path { moveTo(8.5f, 11f); lineTo(8.5f, 7f); cubicTo(8.5f, 2.3f, 15.5f, 2.3f, 15.5f, 7f); lineTo(15.5f, 11f) } }
        "download" -> { line(12f, 3.5f, 12f, 15f); path { moveTo(7f, 10.5f); lineTo(12f, 15.5f); lineTo(17f, 10.5f) }; line(5f, 20f, 19f, 20f) }
        "search" -> { drawCircle(c, 6.5f, Offset(10.5f, 10.5f), style = s); line(15.5f, 15.5f, 20.5f, 20.5f) }
        "trash" -> { line(4f, 6.5f, 20f, 6.5f); path { moveTo(6.5f, 6.5f); lineTo(7.5f, 20.5f); lineTo(16.5f, 20.5f); lineTo(17.5f, 6.5f) }; path { moveTo(9.5f, 6.5f); lineTo(10f, 3.5f); lineTo(14f, 3.5f); lineTo(14.5f, 6.5f) } }
        else -> drawCircle(c, 4f, Offset(12f, 12f), style = s)
    }
}

fun parseColor(hex: String?, fallback: Color): Color = runCatching { Color(android.graphics.Color.parseColor(hex)) }.getOrDefault(fallback)

/** A home-screen icon: a rounded tile in the app's colour with its symbol. */
@Composable
fun IconTile(symbol: String, color: Color, size: Dp, modifier: Modifier = Modifier) {
    Box(
        modifier.size(size).clip(RoundedCornerShape(size * 0.285f)).background(Brush.linearGradient(listOf(lerpTo(color, Color.White, 0.18f), lerpTo(color, Color.Black, 0.22f)))),
        contentAlignment = Alignment.Center,
    ) { Symbol(symbol, Color(0xE6101408), size * 0.52f, weight = 1.9f) }
}

@Composable
fun AppIconTile(icon: AppIcon?, id: String, size: Dp, modifier: Modifier = Modifier) = IconTile(icon?.symbol ?: "spark", parseColor(icon?.color, tint(id)), size, modifier)

private fun lerpTo(a: Color, b: Color, t: Float) = androidx.compose.ui.graphics.lerp(a, b, t)
