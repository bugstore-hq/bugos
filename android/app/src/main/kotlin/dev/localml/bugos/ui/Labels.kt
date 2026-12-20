package dev.localml.bugos.ui

import androidx.compose.ui.graphics.Color
import dev.localml.bugos.core.AppSnapshot
import dev.localml.bugos.core.AppState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

val PERMISSION_LABELS = mapOf(
    "camera.capture" to ("Camera" to "Take a photo when you press the button"),
    "microphone.record" to ("Microphone" to "Record a short clip when you ask"),
    "audio.speak" to ("Speech" to "Talk to you through the speaker"),
    "ai.text" to ("Language models" to "Use text and translation models on this phone"),
    "ai.vision" to ("Vision models" to "Have models look at photos it has taken"),
    "ai.speech" to ("Speech models" to "Turn recordings into text"),
    "ai.embed" to ("Text search" to "Compare pieces of text"),
    "storage.private" to ("Storage" to "Save its own data on this phone"),
    "notifications" to ("Notifications" to "Show you notifications"),
    "haptics" to ("Vibration" to "Vibrate the phone"),
    "network" to ("Network" to "Reach the internet"),
)

val CAPABILITY_TITLES = mapOf(
    "vision.analyze" to "Describing images",
    "vision.ocr" to "Reading text",
    "text.translate" to "Translation",
    "text.chat" to "Chat",
    "text.embed" to "Text search",
    "speech.transcribe" to "Understanding speech",
)

fun permissionName(p: String) = PERMISSION_LABELS[p]?.first ?: p
fun permissionDetail(p: String) = PERMISSION_LABELS[p]?.second ?: p
fun capabilityTitle(c: String) = CAPABILITY_TITLES[c] ?: c

fun stateLabel(app: AppSnapshot): Pair<String, Color> = when (app.state) {
    AppState.Running -> "Running" to Ink.Lime
    AppState.Starting -> "Starting" to Ink.Lime
    AppState.Crashed -> "Stopped with an error" to Ink.Red
    AppState.Validated -> "Not set up" to Ink.Amber
    AppState.Ready, AppState.Stopped -> "Not running" to Ink.Dim
}

private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)
fun time(ts: Long): String = clock.format(Date(ts))

/** A stable accent per app, used when the app declares no icon colour. */
fun tint(id: String): Color = listOf(Color(0xFFC6F36B), Color(0xFF7FE0C8), Color(0xFFF5C451), Color(0xFFB7A6FF), Color(0xFFFF9E7A))[(id.hashCode() and 0x7fffffff) % 5]
