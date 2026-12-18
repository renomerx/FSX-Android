/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.provider

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.util.Locale

/**
 * Strict URL policy for direct TypeTube media streams, shared by response parsing and the
 * Media3 hand-off boundary. It performs no DNS lookups and accepts only HTTPS on port 443.
 */
object TypeTubeSourceUrlPolicy {
    fun validateHttpsPublic(raw: String): String? {
        if (raw.isBlank() || raw.length > MAX_URL_CHARS || raw.any(Char::isISOControl)) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        if (!uri.isAbsolute || !uri.scheme.equals("https", ignoreCase = true) || uri.rawUserInfo != null) return null
        if (uri.port != -1 && uri.port != 443) return null

        val host = uri.host?.trim('[', ']')?.trimEnd('.')?.lowercase(Locale.ROOT) ?: return null
        if (host.isBlank() || '%' in host || host.length > MAX_HOST_CHARS || host == "localhost" ||
            host.endsWith(".localhost") || host == "local" || host.endsWith(".local") ||
            host == "internal" || host.endsWith(".internal") || host.endsWith(".lan") ||
            host.endsWith(".home") || host.endsWith(".intranet")
        ) return null

        if (!host.all { it.isDigit() || it == '.' } && NON_CANONICAL_IP_CANDIDATE.matches(host)) return null
        val ipv4Literal = parseIpv4Literal(host)
        if (ipv4Literal == InvalidAddress) return null
        val address = when {
            ipv4Literal is InetAddress -> ipv4Literal
            ':' in host -> runCatching { InetAddress.getByName(host) }.getOrNull() ?: return null
            else -> null
        }
        if (address != null && !isPublicAddress(address)) return null
        if (address == null && !isPublicDnsHost(host)) return null
        return uri.toASCIIString().takeIf { it.length <= MAX_URL_CHARS }
    }

    private fun isPublicAddress(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) return false
        return when (address) {
            is Inet4Address -> isPublicIpv4(address.address)
            is Inet6Address -> isPublicIpv6(address.address)
            else -> false
        }
    }

    private fun isPublicIpv4(bytes: ByteArray): Boolean {
        if (bytes.size != 4) return false
        val first = bytes[0].toInt() and 0xFF
        val second = bytes[1].toInt() and 0xFF
        val third = bytes[2].toInt() and 0xFF
        return when {
            first == 0 || first == 10 || first == 127 || first >= 224 -> false
            first == 100 && second in 64..127 -> false // Carrier-grade NAT.
            first == 169 && second == 254 -> false // Link-local.
            first == 172 && second in 16..31 -> false
            first == 192 && (second == 0 && (third == 0 || third == 2) || second == 168 || second == 88 && third == 99) -> false
            first == 198 && (second in 18..19 || second == 51 && third == 100) -> false
            first == 203 && second == 0 && third == 113 -> false
            else -> true
        }
    }

    private fun isPublicIpv6(bytes: ByteArray): Boolean {
        if (bytes.size != 16) return false
        val first = bytes[0].toInt() and 0xFF
        val second = bytes[1].toInt() and 0xFF
        val third = bytes[2].toInt() and 0xFF
        val fourth = bytes[3].toInt() and 0xFF
        if ((first and 0xE0) != 0x20) return false // Global unicast 2000::/3 only.
        if (first == 0x20 && second == 0x01 && third <= 0x01) return false // IETF special-purpose 2001::/23 (incl. Teredo/ORCHID).
        if (first == 0x20 && second == 0x01 && third == 0x0D && fourth == 0xB8) return false // Documentation.
        if (first == 0x20 && second == 0x02) return false // 6to4 embeds an IPv4 address.
        if (first == 0x3F && second == 0xFF && (third and 0xF0) == 0x00) return false // Documentation 3fff::/20.
        return true
    }

    private fun isPublicDnsHost(host: String): Boolean {
        if (host.length !in 1..MAX_HOST_CHARS || '.' !in host) return false
        val labels = host.split('.')
        return labels.size >= 2 && labels.all { label ->
            label.length in 1..MAX_DNS_LABEL_CHARS &&
                isAsciiAlphaNumeric(label.first()) &&
                isAsciiAlphaNumeric(label.last()) &&
                label.all { isAsciiAlphaNumeric(it) || it == '-' }
        }
    }

    private fun isAsciiAlphaNumeric(char: Char): Boolean =
        char in 'a'..'z' || char in '0'..'9'

    private fun parseIpv4Literal(host: String): Any? {
        if (!host.all { it.isDigit() || it == '.' }) return null
        val parts = host.split('.')
        if (parts.size != 4) return InvalidAddress
        val octets = parts.map { part ->
            if (part.isEmpty() || (part.length > 1 && part.startsWith('0'))) return InvalidAddress
            part.toIntOrNull()?.takeIf { it in 0..255 } ?: return InvalidAddress
        }
        return runCatching { InetAddress.getByAddress(octets.map { it.toByte() }.toByteArray()) }
            .getOrElse { InvalidAddress }
    }

    private data object InvalidAddress

    private val NON_CANONICAL_IP_CANDIDATE = Regex("(?i)^(?:0x[0-9a-f]+|[0-9]+)(?:\\.(?:0x[0-9a-f]+|[0-9]+))*$")
    private const val MAX_URL_CHARS = 8_192
    private const val MAX_HOST_CHARS = 253
    private const val MAX_DNS_LABEL_CHARS = 63
}
