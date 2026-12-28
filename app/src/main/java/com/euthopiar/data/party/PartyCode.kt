package com.euthopiar.data.party

import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Encodes and decodes peer-to-peer Watch Party endpoints (IPv4 + port) into
 * compact, human-friendly Base32 room codes (e.g. `4R7K9-M2PQA`), while also
 * accepting raw `ip:port` strings.
 */
object PartyCode {
    private const val ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
    private val CHAR_TO_VAL = IntArray(128) { -1 }.apply {
        ALPHABET.forEachIndexed { idx, ch ->
            this[ch.code] = idx
            this[ch.lowercaseChar().code] = idx
        }
    }

    fun normalize(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.contains('.') || trimmed.contains(':')) {
            return trimmed
        }
        return trimmed.uppercase().filter { it in ALPHABET }
    }

    fun format(code: String): String {
        val clean = code.uppercase().filter { it in ALPHABET }
        return if (clean.length == 10) "${clean.substring(0, 5)}-${clean.substring(5)}" else code
    }

    fun encodeEndpoint(ipv4: String, port: Int): String {
        val parts = ipv4.split('.')
        if (parts.size != 4 || port !in 1..65535) return "$ipv4:$port"
        val bytes = ByteArray(6)
        for (i in 0..3) {
            val octet = parts[i].toIntOrNull()?.takeIf { it in 0..255 } ?: return "$ipv4:$port"
            bytes[i] = octet.toByte()
        }
        bytes[4] = ((port ushr 8) and 0xFF).toByte()
        bytes[5] = (port and 0xFF).toByte()

        // 6 bytes = 48 bits -> 10 Base32 characters (50 bits, 2 zero-padded LSBs)
        var buffer = 0L
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toLong() and 0xFFL)
        }
        buffer = buffer shl 2 // pad to 50 bits
        val chars = CharArray(10)
        for (i in 9 downTo 0) {
            chars[i] = ALPHABET[(buffer and 0x1FL).toInt()]
            buffer = buffer ushr 5
        }
        val raw = String(chars)
        return "${raw.substring(0, 5)}-${raw.substring(5)}"
    }

    fun decodeEndpoint(input: String): Pair<String, Int>? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null

        // Direct ip:port support (also supports Tailscale/ZeroTier/hotspot IPs)
        if (trimmed.contains('.')) {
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

        val clean = trimmed.uppercase().filter { it in ALPHABET }
        if (clean.length != 10) return null

        var buffer = 0L
        for (ch in clean) {
            val code = ch.code
            val value = if (code < CHAR_TO_VAL.size) CHAR_TO_VAL[code] else -1
            if (value < 0) return null
            buffer = (buffer shl 5) or value.toLong()
        }
        buffer = buffer ushr 2 // remove 2 padding bits -> 48 bits

        val b0 = ((buffer ushr 40) and 0xFFL).toInt()
        val b1 = ((buffer ushr 32) and 0xFFL).toInt()
        val b2 = ((buffer ushr 24) and 0xFFL).toInt()
        val b3 = ((buffer ushr 16) and 0xFFL).toInt()
        val port = (buffer and 0xFFFFL).toInt()
        if (port !in 1..65535) return null
        return "$b0.$b1.$b2.$b3" to port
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
