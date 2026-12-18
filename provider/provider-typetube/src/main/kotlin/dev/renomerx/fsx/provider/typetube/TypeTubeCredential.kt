/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.provider.typetube

/**
 * API-key authentication modeled without exposing the key through generated data-class
 * methods. SDK bearer-token exchange is intentionally not implemented in Phase 1A.6.
 */
sealed class TypeTubeCredential protected constructor() {
    internal abstract fun authorizationHeader(): Pair<String, String>
    internal abstract fun secretForRedaction(): String

    class ByokApiKey private constructor(private val value: String) : TypeTubeCredential() {
        override fun authorizationHeader(): Pair<String, String> = "x-api-key" to value
        override fun secretForRedaction(): String = value
        override fun toString(): String = "TypeTubeCredential.ByokApiKey(<redacted>)"

        companion object {
            fun create(raw: String): ByokApiKey {
                val normalized = TypeTubeCredentialRules.normalizeApiKey(raw)
                    ?: throw IllegalArgumentException("Enter a valid TypeTube API key.")
                return ByokApiKey(normalized)
            }
        }
    }
}

/** Read-only source used by REST calls. */
interface TypeTubeCredentialSource {
    fun hasCredentialHint(): Boolean
    suspend fun activeCredential(): TypeTubeCredential?
}

/** BYOK persistence operations are separate from the provider's credential abstraction. */
interface TypeTubeCredentialStore : TypeTubeCredentialSource {
    suspend fun saveByokApiKey(raw: String)
    suspend fun removeCredential()
}

object TypeTubeCredentialRules {
    /**
     * Do not assume an undocumented key format. Trim copy/paste whitespace, reject
     * embedded whitespace/control characters, and bound input size before encryption.
     */
    fun normalizeApiKey(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty() || value.length > MAX_CREDENTIAL_CHARS) return null
        if (value.any { it.isWhitespace() || it.isISOControl() }) return null
        return value
    }

    const val MAX_CREDENTIAL_CHARS = 4_096
}

/** Redacts credentials, signed URL queries, and complete remote URLs before diagnostics. */
object TypeTubeRedactor {
    private val apiHeader = Regex("(?i)(x-api-key\\s*[:=]\\s*)[^\\s,;]+")
    private val bearerHeader = Regex("(?i)(authorization\\s*[:=]\\s*bearer\\s+)[^\\s,;]+")
    private val sensitiveQuery = Regex("(?i)([?&](?:x-api-key|api[_-]?key|user[_-]?key|key|token|srt|auth|authorization|access_token|sig|signature)=)[^&#\\s]+")
    private val remoteUrl = Regex("(?i)https?://[^\\s\\\"'<>]+")
    private val lineBreaks = Regex("[\\r\\n]+")

    fun redact(text: String, credential: TypeTubeCredential? = null): String {
        var safe = text
        credential?.secretForRedaction()?.takeIf { it.isNotEmpty() }?.let { secret ->
            safe = safe.replace(secret, "<redacted>")
        }
        safe = apiHeader.replace(safe) { "${it.groupValues[1]}<redacted>" }
        safe = bearerHeader.replace(safe) { "${it.groupValues[1]}<redacted>" }
        safe = sensitiveQuery.replace(safe) { "${it.groupValues[1]}<redacted>" }
        safe = remoteUrl.replace(safe, "<remote-url>")
        return safe.replace(lineBreaks, " ").take(MAX_DIAGNOSTIC_CHARS)
    }

    private const val MAX_DIAGNOSTIC_CHARS = 320
}
