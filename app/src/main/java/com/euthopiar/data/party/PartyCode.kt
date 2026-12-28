package com.euthopiar.data.party

import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.random.Random

/**
 * Generates 3-digit Watch Party room codes (e.g. `482`) for LAN/Wi-Fi P2P discovery,
 * and also parses direct `ip:port` endpoints for cross-network/VPN connections.
 */
object PartyCode {
    fun generateThreeDigitCode(): String = Random.nextInt(100, 1000).toString()

    fun normalize(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.contains('.') || trimmed.contains(':')) {
            return trimmed
        }
        return trimmed.filter { it.isDigit() }.take(3)
    }

    fun isThreeDigitCode(raw: String): Boolean {
        val digits = raw.trim().filter { it.isDigit() }
        return digits.length == 3 && !raw.contains('.') && !raw.contains(':')
    }

    fun decodeDirectEndpoint(input: String): Pair<String, Int>? {
        val trimmed = input.trim()
        if (!trimmed.contains('.')) return null
        val colonIdx = trimmed.lastIndexOf(':')
        if (colonIdx > 0) {
            val host = trimmed.substring(0, colonIdx).trim()
            val port = trimmed.substring(colonIdx + 1).trim().toIntOrNull()
            if (host.isNotBlank() && port != null && port in 1..65535) {
                return host to port
            }
        }
        return trimmed to PartyP2pServer.DEFAULT_PORT
    }

    fun findLocalIpv4Address(): String? {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val candidates = mutableListOf<Pair<Int, String>>()
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val name = iface.name.lowercase()
                val priority = when {
                    name.startsWith("wlan") || name.startsWith("eth") -> 0
                    name.startsWith("ap") || name.startsWith("softap") -> 1
                    name.startsWith("tun") || name.startsWith("tap") || name.startsWith("tailscale") -> 2
                    else -> 3
                }
                for (addr in iface.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress ?: continue
                        if (!host.startsWith("169.254.")) {
                            candidates += priority to host
                        }
                    }
                }
            }
            candidates.minByOrNull { it.first }?.second
        }.getOrNull()
    }
}
