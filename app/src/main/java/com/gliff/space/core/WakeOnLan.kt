package com.gliff.space.core

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Wake-on-LAN (WoL) UDP Magic Packet builder and sender for waking sleeping Omarchy desktops
 * directly from Gliff Space's Launch screen.
 */
object WakeOnLan {
    const val DEFAULT_PORT = 9
    private const val MAGIC_PACKET_BYTES = 102

    /**
     * Normalize a MAC address (`AA:BB:CC:DD:EE:FF`, `AA-BB-CC-DD-EE-FF`, or `AABBCCDDEEFF`)
     * to uppercase colon-separated form, returning null if invalid or all-zeros.
     */
    fun normalizeMac(raw: String): String? {
        val hex = raw.trim().replace(":", "").replace("-", "").replace(".", "")
        if (hex.length != 12 || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return null
        }
        val upper = hex.uppercase()
        if (upper == "000000000000" || upper == "FFFFFFFFFFFF") return null
        return buildString(17) {
            for (i in 0 until 12 step 2) {
                if (i > 0) append(':')
                append(upper[i])
                append(upper[i + 1])
            }
        }
    }

    /**
     * Build the standard 102-byte Wake-on-LAN Magic Packet (`6 × 0xFF` + `16 × 6-byte MAC`).
     */
    fun buildMagicPacket(mac: String): ByteArray {
        val norm = normalizeMac(mac) ?: throw IllegalArgumentException("Invalid MAC address: $mac")
        val macBytes = ByteArray(6)
        val parts = norm.split(':')
        for (i in 0 until 6) {
            macBytes[i] = parts[i].toInt(16).toByte()
        }
        val packet = ByteArray(MAGIC_PACKET_BYTES)
        for (i in 0 until 6) {
            packet[i] = 0xFF.toByte()
        }
        for (rep in 0 until 16) {
            System.arraycopy(macBytes, 0, packet, 6 + rep * 6, 6)
        }
        return packet
    }

    /**
     * Derive a `/24` directed broadcast address from a LAN IPv4 host string (e.g. `192.168.10.42`
     * → `192.168.10.255`), returning null if [hostHint] is not an IPv4 literal.
     */
    internal fun directedBroadcastForIpv4(hostHint: String): String? {
        val parts = hostHint.trim().split('.')
        if (parts.size != 4) return null
        val nums = parts.map { it.toIntOrNull() ?: return null }
        if (nums.any { it !in 0..255 }) return null
        if (nums[0] == 127) return null
        return "${nums[0]}.${nums[1]}.${nums[2]}.255"
    }

    /**
     * Broadcast 3 spaced WoL Magic Packets on UDP port 9 (must be invoked off the main thread).
     */
    fun sendMagicPacket(mac: String, hostHint: String = ""): Result<String> = runCatching {
        val norm = normalizeMac(mac) ?: error("Invalid MAC address")
        val payload = buildMagicPacket(norm)
        val targets = buildList {
            add("255.255.255.255")
            directedBroadcastForIpv4(hostHint)?.let { add(it) }
        }.distinct()

        DatagramSocket().use { socket ->
            socket.broadcast = true
            repeat(3) { attempt ->
                for (target in targets) {
                    val addr = InetAddress.getByName(target)
                    socket.send(DatagramPacket(payload, payload.size, addr, DEFAULT_PORT))
                }
                if (attempt < 2) {
                    Thread.sleep(60)
                }
            }
        }
        norm
    }
}
