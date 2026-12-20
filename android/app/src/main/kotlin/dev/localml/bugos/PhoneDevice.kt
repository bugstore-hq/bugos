package dev.localml.bugos

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.BatteryManager
import android.os.Build
import android.os.VibrationEffect
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.ProcessLifecycleOwner
import dev.localml.bugos.core.Battery
import dev.localml.bugos.core.BugOSException
import dev.localml.bugos.core.Device
import dev.localml.bugos.core.DeviceInfo
import dev.localml.bugos.core.ErrorCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The phone BugOS runs on, exposed as a device like any other: its own camera, microphone,
 * speaker and vibration, plus the on-screen action button.
 */
class PhoneDevice(private val app: Application, private val onEvent: (event: String, payload: JsonObject) -> Unit) : Device {
    private val hasCamera = app.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
    private val hasMic = app.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)
    private val live = AtomicInteger(0)
    private val preview = Preview.Builder().build()
    private val imageCapture = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
    private var cameraBound = false
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    override val connected = true
    override val recording get() = live.get() > 0

    override val info: DeviceInfo
        get() = DeviceInfo(
            deviceId = ID,
            deviceType = "phone",
            name = "This phone",
            model = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}",
            firmwareVersion = "Android ${Build.VERSION.RELEASE}",
            capabilities = mapOf(
                "camera" to mapOf("available" to hasCamera, "capture" to hasCamera, "streaming" to false),
                "microphone" to mapOf("available" to hasMic, "record" to hasMic, "streaming" to false),
                "speaker" to mapOf("available" to true),
                "button" to mapOf("available" to true),
                "haptics" to mapOf("available" to true),
                "display" to mapOf("available" to true),
            ),
            battery = (app.getSystemService(Context.BATTERY_SERVICE) as BatteryManager).let {
                Battery(it.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100), it.isCharging)
            },
        )

    fun granted(permission: String) = ContextCompat.checkSelfPermission(app, permission) == PackageManager.PERMISSION_GRANTED

    /** The on-screen action button. */
    fun press(kind: String) = onEvent("button", buildJsonObject { put("kind", kind) })

    /** Connect the on-screen viewfinder. Call on the main thread. */
    fun attachPreview(provider: Preview.SurfaceProvider?) { preview.surfaceProvider = provider }

    suspend fun bindCamera() = withContext(Dispatchers.Main) {
        if (cameraBound || !hasCamera || !granted(Manifest.permission.CAMERA)) return@withContext
        val future = ProcessCameraProvider.getInstance(app)
        val provider = suspendCancellableCoroutine<ProcessCameraProvider> { c ->
            future.addListener({ runCatching { future.get() }.fold({ c.resume(it) }, { c.resumeWithException(it) }) }, ContextCompat.getMainExecutor(app))
        }
        val selector = if (provider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
        provider.unbindAll()
        provider.bindToLifecycle(ProcessLifecycleOwner.get(), selector, preview, imageCapture)
        cameraBound = true
    }

    /** The indicator follows the sensors, not the apps: it is on whenever a capture is in flight. */
    private suspend fun <T> whileRecording(block: suspend () -> T): T {
        live.incrementAndGet(); onEvent("indicator", JsonObject(emptyMap()))
        try { return block() } finally { live.decrementAndGet(); onEvent("indicator", JsonObject(emptyMap())) }
    }

    override suspend fun request(action: String, payload: JsonObject): JsonObject = when (action) {
        "camera.capture" -> {
            if (!hasCamera) unsupported(action)
            if (!granted(Manifest.permission.CAMERA)) throw BugOSException(ErrorCode.PERMISSION_DENIED, "Bug needs Android's camera permission")
            val jpeg = whileRecording { capture() }
            buildJsonObject { put("mime", "image/jpeg"); put("data", Base64.getEncoder().encodeToString(jpeg)) }
        }
        "microphone.record" -> {
            if (!hasMic) unsupported(action)
            if (!granted(Manifest.permission.RECORD_AUDIO)) throw BugOSException(ErrorCode.PERMISSION_DENIED, "Bug needs Android's microphone permission")
            val ms = (payload["durationMs"] as? JsonPrimitive)?.content?.toLongOrNull() ?: 4000
            val wav = whileRecording { record(ms) }
            buildJsonObject { put("mime", "audio/wav"); put("durationMs", ms); put("sampleRate", SAMPLE_RATE); put("data", Base64.getEncoder().encodeToString(wav)) }
        }
        "audio.play" -> { speak((payload["text"] as? JsonPrimitive)?.content.orEmpty()); JsonObject(emptyMap()) }
        "haptic.trigger" -> {
            (app.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator.vibrate(VibrationEffect.createOneShot(40, VibrationEffect.DEFAULT_AMPLITUDE))
            JsonObject(emptyMap())
        }
        "battery.get" -> buildJsonObject { put("level", info.battery.level); put("charging", info.battery.charging) }
        else -> unsupported(action)
    }

    private fun unsupported(action: String): Nothing = throw BugOSException(ErrorCode.CAPABILITY_UNAVAILABLE, "This phone does not support $action")

    private suspend fun capture(): ByteArray {
        bindCamera()
        val image = suspendCancellableCoroutine<ImageProxy> { c ->
            imageCapture.takePicture(ContextCompat.getMainExecutor(app), object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) { if (c.isActive) c.resume(image) else image.close() }
                override fun onError(e: ImageCaptureException) { c.resumeWithException(BugOSException(ErrorCode.CAPABILITY_UNAVAILABLE, "Camera error: ${e.message}")) }
            })
        }
        return withContext(Dispatchers.Default) {
            val rotation = image.imageInfo.rotationDegrees
            val raw = image.use { val b = it.planes[0].buffer; ByteArray(b.remaining()).also(b::get) }
            // Downscale: local vision models work on small images, and it keeps transfers light.
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_EDGE) sample *= 2
            val decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size, BitmapFactory.Options().apply { inSampleSize = sample })
            val scale = MAX_EDGE.toFloat() / maxOf(decoded.width, decoded.height)
            val matrix = Matrix().apply { if (scale < 1f) postScale(scale, scale); postRotate(rotation.toFloat()) }
            val upright = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
            ByteArrayOutputStream().also { upright.compress(Bitmap.CompressFormat.JPEG, 82, it) }.toByteArray()
        }
    }

    @SuppressLint("MissingPermission") // checked by the caller
    private suspend fun record(durationMs: Long): ByteArray = withContext(Dispatchers.IO) {
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val recorder = AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, SAMPLE_RATE))
        val pcm = ByteArray((SAMPLE_RATE * 2 * durationMs / 1000).toInt())
        var filled = 0
        try {
            recorder.startRecording()
            while (filled < pcm.size && isActive) {
                val n = recorder.read(pcm, filled, minOf(4096, pcm.size - filled))
                if (n <= 0) break
                filled += n
            }
        } finally {
            runCatching { recorder.stop() }
            recorder.release()
        }
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + filled); put("WAVEfmt ".toByteArray()); putInt(16); putShort(1); putShort(1)
            putInt(SAMPLE_RATE); putInt(SAMPLE_RATE * 2); putShort(2); putShort(16); put("data".toByteArray()); putInt(filled)
        }.array()
        header + pcm.copyOf(filled)
    }

    private suspend fun speak(text: String) = withContext(Dispatchers.Main) {
        if (tts == null) {
            suspendCancellableCoroutine { c ->
                tts = TextToSpeech(app) { status -> ttsReady = status == TextToSpeech.SUCCESS; if (c.isActive) c.resume(Unit) }
            }
            if (ttsReady) tts?.language = Locale.getDefault()
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) { speaking.value = true }
                override fun onDone(id: String?) { speaking.value = false }
                @Deprecated("Deprecated in Java") override fun onError(id: String?) { speaking.value = false }
                override fun onStop(id: String?, interrupted: Boolean) { speaking.value = false }
            })
        }
        if (!ttsReady) throw BugOSException(ErrorCode.CAPABILITY_UNAVAILABLE, "No text-to-speech engine is available on this phone")
        // Long passages are cut at a sentence so one press never starts minutes of speech.
        val spoken = if (text.length <= MAX_SPEECH) text else text.take(MAX_SPEECH).let { cut -> cut.substring(0, maxOf(cut.lastIndexOfAny(charArrayOf('.', '!', '?', '\n')) + 1, MAX_SPEECH / 2)) }
        speaking.value = true
        tts?.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, "bugos")
        Unit
    }

    /** True while the phone is talking. The system shows a stop control for as long as it is. */
    val speaking = MutableStateFlow(false)

    fun stopSpeaking() { tts?.stop(); speaking.value = false }

    companion object {
        const val ID = "phone_local"
        const val MAX_SPEECH = 600
        const val SAMPLE_RATE = 16_000
        const val MAX_EDGE = 1024
    }
}
