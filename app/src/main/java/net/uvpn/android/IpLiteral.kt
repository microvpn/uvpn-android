// SPDX-License-Identifier: MPL-2.0
/*
 * Copyright (C) 2026 Clavenza Srl
 * Author: Antonio Quartulli <antonio@clavenza.it>
 */
package net.uvpn.android

import java.net.InetAddress

/**
 * Strict IP-literal parsing for server-pushed values (addresses, routes, DNS
 * servers).  Never resolves anything: `InetAddress.getByName` falls back to
 * a DNS lookup for a non-literal, and `InetAddresses.parseNumericAddress`
 * needs API 29 (minSdk is 24).  Returns null for anything that is not a
 * plain dotted-quad IPv4 or an RFC 4291 IPv6 literal (no zone id, no
 * brackets).
 */
object IpLiteral {

    fun parse(s: String): InetAddress? {
        val bytes = (if (s.contains(':')) parseV6(s) else parseV4(s)) ?: return null
        return InetAddress.getByAddress(bytes) // no lookup for raw bytes
    }

    /** Maximum prefix length for @addr's family (32 or 128). */
    fun maxPrefix(addr: InetAddress) = addr.address.size * 8

    /** @addr with the host bits beyond @prefix zeroed. */
    fun masked(addr: InetAddress, prefix: Int): InetAddress {
        val b = addr.address
        for (i in b.indices) {
            val keep = (prefix - i * 8).coerceIn(0, 8)
            b[i] = (b[i].toInt() and (0xFF shl (8 - keep))).toByte()
        }
        return InetAddress.getByAddress(b)
    }

    private fun parseV4(s: String): ByteArray? {
        val parts = s.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for ((i, p) in parts.withIndex()) {
            if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return null
            val v = p.toInt()
            if (v > 255) return null
            out[i] = v.toByte()
        }
        return out
    }

    private fun parseV6(s: String): ByteArray? {
        if (s.isEmpty() || !s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' })
            return null
        val halves = s.split("::")
        if (halves.size > 2) return null
        fun groups(part: String): List<String>? =
            if (part.isEmpty()) emptyList() else part.split(':').takeIf { g -> g.none { it.isEmpty() } }
        val head = groups(halves[0]) ?: return null
        val tail = (if (halves.size == 2) groups(halves[1]) else emptyList()) ?: return null

        val words = mutableListOf<Int>()
        val all = head + tail
        for ((i, g) in all.withIndex()) {
            if (g.contains('.')) {
                // embedded IPv4 (e.g. ::ffff:1.2.3.4): only as the last group
                if (i != all.size - 1) return null
                val v4 = parseV4(g) ?: return null
                words.add(((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF))
                words.add(((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF))
            } else {
                if (g.length > 4) return null
                words.add(g.toInt(16))
            }
        }
        val tailWords = tail.fold(0) { n, g -> n + if (g.contains('.')) 2 else 1 }
        val headWords = words.size - tailWords
        val out = ByteArray(16)
        if (halves.size == 2) {
            if (words.size > 7) return null // "::" stands for at least one group
            for (i in 0 until headWords) put(out, i, words[i])
            for (i in 0 until tailWords) put(out, 8 - tailWords + i, words[headWords + i])
        } else {
            if (words.size != 8) return null
            for (i in 0 until 8) put(out, i, words[i])
        }
        return out
    }

    private fun put(out: ByteArray, word: Int, v: Int) {
        out[word * 2] = (v shr 8).toByte()
        out[word * 2 + 1] = v.toByte()
    }
}
