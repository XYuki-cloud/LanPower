package com.mohammask.lanpower.model

import java.util.Locale

const val DEFAULT_AGENT_PORT = 8888

/** Public pairing metadata. The ID refers to an Android Keystore key, never a PIN. */
data class Device(
    val id: String,
    val fingerprint: String,
    val name: String,
    val ip: String,
    val mac: String = "",
) {
    init {
        require(id.matches(Regex("[0-9A-F]{32}")))
        require(fingerprint.matches(Regex("[0-9A-F]{64}")))
        require(NetworkValidation.isValidIpv4(ip))
        require(mac.isEmpty() || NetworkValidation.isValidMac(mac))
    }
}

enum class DeviceStatus {
    Online,
    Offline,
    Checking,
    Booting,
    Sleeping,
    Hibernating,
    ShuttingDown,
    Rebooting;

    val isTransitioning: Boolean get() = this != Online && this != Offline
}

enum class PowerAction(val endpoint: String, val pending: DeviceStatus) {
    Sleep("sleep", DeviceStatus.Sleeping),
    Hibernate("hibernate", DeviceStatus.Hibernating),
    Reboot("reboot", DeviceStatus.Rebooting),
    Shutdown("poweroff", DeviceStatus.ShuttingDown),
}

object NetworkValidation {
    private val MAC_REGEX = Regex("^([0-9A-F]{2}:){5}[0-9A-F]{2}$")

    fun normalizeMac(raw: String): String =
        raw.trim()
            .replace('-', ':')
            .replace(" ", "")
            .uppercase(Locale.US)

    fun isValidMac(raw: String): Boolean = MAC_REGEX.matches(normalizeMac(raw))

    fun isValidIpv4(raw: String): Boolean {
        val trimmed = raw.trim()
        val parts = trimmed.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) {
                false
            } else {
                val value = part.toIntOrNull() ?: return@all false
                value in 0..255 && (part.length == 1 || !part.startsWith('0'))
            }
        }
    }

    fun isValidPort(port: Int?): Boolean = port != null && port in 1..65535

    fun computeBroadcastIp(ip: String, prefixLength: Int = 24): String {
        if (!isValidIpv4(ip)) return ""
        val octets = ip.trim().split('.').map { it.toInt() }
        val ipInt = (octets[0] shl 24) or
            (octets[1] shl 16) or
            (octets[2] shl 8) or
            octets[3]
        val clampedPrefix = prefixLength.coerceIn(0, 32)
        val mask = if (clampedPrefix == 0) 0 else (-1 shl (32 - clampedPrefix))
        val broadcastInt = (ipInt and mask) or mask.inv()
        return "${(broadcastInt ushr 24) and 0xFF}." +
            "${(broadcastInt ushr 16) and 0xFF}." +
            "${(broadcastInt ushr 8) and 0xFF}." +
            "${broadcastInt and 0xFF}"
    }
}
