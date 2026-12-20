package dev.localml.bugos.core

import kotlinx.serialization.json.JsonObject

/**
 * Anything BugOS can sense or act through: the phone itself, a Beetle, any compatible hardware.
 * Actions and payloads follow the Device Protocol (camera.capture, microphone.record, audio.play …).
 */
interface Device {
    val info: DeviceInfo
    val connected: Boolean
    /** True while a camera or microphone is live. Driven by the device, never by apps. */
    val recording: Boolean
    suspend fun request(action: String, payload: JsonObject = JsonObject(emptyMap())): JsonObject
}

/** OS-001 Device Manager and OS-002 Hardware Abstraction: apps ask for a capability, this picks the device. */
class DeviceManager {
    val devices = LinkedHashMap<String, Device>()

    /** Order: the device the app named, the device the user just used, any wearable, then the phone. */
    fun resolve(capability: String, preferred: String? = null, focus: String? = null): Device {
        if (preferred != null) {
            val d = devices[preferred]
            if (d == null || !d.info.capabilities.provides(capability))
                throw BugOSException(ErrorCode.CAPABILITY_UNAVAILABLE, "Device \"$preferred\" does not provide $capability")
            if (!d.connected) throw BugOSException(ErrorCode.DEVICE_DISCONNECTED, "${d.info.name} is not connected")
            return d
        }
        val all = devices.values
        val ordered = all.filter { it.info.deviceId == focus } + all.filter { it.info.deviceType != "phone" } + all.filter { it.info.deviceType == "phone" }
        val capable = ordered.filter { it.info.capabilities.provides(capability) }
        capable.firstOrNull { it.connected }?.let { return it }
        if (capable.isNotEmpty()) throw BugOSException(ErrorCode.DEVICE_DISCONNECTED, "No connected device provides $capability")
        throw BugOSException(ErrorCode.CAPABILITY_UNAVAILABLE, "No device provides $capability")
    }

    fun provides(capability: String) = devices.values.any { it.connected && it.info.capabilities.provides(capability) }
}
