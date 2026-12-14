/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.provider

import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import java.net.URI

enum class ProviderCapability {
    SEARCH_TRACKS,
    SEARCH_ALBUMS,
    SEARCH_ARTISTS,
    LINK_RESOLUTION,
    STREAM,
    DOWNLOAD,
    METADATA_ENRICHMENT,
    ISRC_LOOKUP,
    DIRECT_URL_IMPORT,
    ARTWORK_RETRIEVAL,
}

data class ProviderCapabilities(
    val capabilities: Set<ProviderCapability>,
    val requiresAuthentication: Boolean = false,
    val requiresUserAuthorization: Boolean = false,
    val notes: String? = null,
) {
    fun supports(capability: ProviderCapability): Boolean = capability in capabilities
}

sealed interface ProviderAvailability {
    data object Available : ProviderAvailability

    data class Unconfigured(val reason: String) : ProviderAvailability

    data class Disabled(val reason: String) : ProviderAvailability

    data class FeatureFlaggedOff(
        val flagName: String,
        val reason: String,
    ) : ProviderAvailability

    data class RateLimited(
        val retryAfterSeconds: Long,
        val reason: String,
    ) : ProviderAvailability

    data class ChallengeRequired(val reason: String) : ProviderAvailability

    data class AuthRequired(val reason: String) : ProviderAvailability

    data class Unavailable(
        val reason: String,
        val errorCode: ErrorCode = ErrorCode.PROVIDER_UNAVAILABLE,
    ) : ProviderAvailability

    val isUsable: Boolean get() = this is Available
}

data class ProviderHealth(
    val provider: ProviderType,
    val consecutiveFailures: Int = 0,
    val lastFailureAtMs: Long? = null,
    val rateLimitedUntilMs: Long? = null,
    val lastError: String? = null,
    val lastErrorCode: ErrorCode? = null,
)

/**
 * Strongly typed identifier parsed from user queries, shared links, or URIs.
 */
sealed interface ExternalTrackIdentifier {
    data class SpotifyTrack(val trackId: String, val rawUrl: String) : ExternalTrackIdentifier
    data class SpotifyShortLink(val rawUrl: String) : ExternalTrackIdentifier
    data class SpotifyAlbum(val albumId: String, val rawUrl: String) : ExternalTrackIdentifier
    data class SpotifyPlaylist(val playlistId: String, val rawUrl: String) : ExternalTrackIdentifier
    data class Isrc(val code: String) : ExternalTrackIdentifier
    data class DirectAudioUrl(val url: String) : ExternalTrackIdentifier
    data class FreeTextQuery(val query: String) : ExternalTrackIdentifier
}

/**
 * Extended provider contract built on top of [MusicProvider] that exposes
 * explicit capability flags, runtime availability diagnostics, and structured
 * identifier resolution (Spotify links, ISRCs, direct audio URLs, provider track IDs).
 */
interface AudioSourceProvider : MusicProvider {
    val capabilities: ProviderCapabilities

    suspend fun availability(): ProviderAvailability

    suspend fun resolveIdentifier(identifier: ExternalTrackIdentifier): FsxResult<RemoteTrack> =
        when (identifier) {
            is ExternalTrackIdentifier.SpotifyTrack -> resolveTrack(identifier.trackId)
            else -> FsxResult.Error(
                message = "$displayName cannot directly resolve $identifier",
                code = ErrorCode.UNSUPPORTED_TRACK,
            )
        }

    suspend fun fetchFreshDownloadUrl(trackId: String): FsxResult<String> = getDownloadUrl(trackId)
}

/**
 * Internal catalog metadata service (such as iTunes Search + MusicBrainz WS/2).
 * Catalog sources provide canonical track metadata and artwork ONLY — they never
 * act as downloadable audio providers and never expose 30s previews as downloads.
 */
data class CatalogEnrichmentHit(
    val mbid: String,
    val isrc: String?,
    val releaseDate: String?,
    val albumTitle: String?,
)

interface CatalogMetadataSource {
    val sourceName: String
    suspend fun searchCatalog(query: String, limit: Int = 15): FsxResult<List<RemoteTrack>>
    suspend fun lookupById(catalogTrackId: String): FsxResult<RemoteTrack>
    suspend fun lookupIsrcMetadata(title: String, artist: String): CatalogEnrichmentHit? = null
}

/**
 * Isolated internal contract for optional permitted extraction runtimes (e.g. yt-dlp
 * compatibility evaluation). Default Android builds bind [NoBundledExtractionRuntime]
 * so zero heavyweight Python runtimes or non-permitted client spoofing are shipped.
 */
sealed interface ExtractionCapabilityStatus {
    data class Available(val engineName: String, val version: String) : ExtractionCapabilityStatus
    data class Unavailable(
        val componentName: String,
        val reason: String,
        val details: String,
    ) : ExtractionCapabilityStatus
}

interface PermittedExtractionAdapter {
    fun capabilityStatus(): ExtractionCapabilityStatus
    suspend fun resolvePermittedTrack(canonical: CanonicalRecording): FsxResult<List<RemoteTrack>>
}

object NoBundledExtractionRuntime : PermittedExtractionAdapter {
    override fun capabilityStatus(): ExtractionCapabilityStatus = ExtractionCapabilityStatus.Unavailable(
        componentName = "Optional Extraction Runtime (yt-dlp)",
        reason = "Not bundled in base Android APK",
        details = "Embedding Python/yt-dlp across 4 Android ABIs adds ~70-130 MB native runtime overhead and is omitted; FSX uses native Internet Archive, Direct HTTPS Audio, and SAF Local Imports cleanly.",
    )

    override suspend fun resolvePermittedTrack(canonical: CanonicalRecording): FsxResult<List<RemoteTrack>> =
        FsxResult.Error(
            message = "Optional extraction runtime is not installed.",
            code = ErrorCode.PROVIDER_UNAVAILABLE,
        )
}

/**
 * Parses Spotify links and URIs (including share-sheet snippets & spotify.link shorteners),
 * ISRC strings, and direct HTTPS audio URLs without making network requests.
 */
object SpotifyLinkParser {
    private val SPOTIFY_ID_REGEX = Regex("^[A-Za-z0-9]{22}$")
    private val SPOTIFY_URI_REGEX = Regex("^spotify:(track|album|playlist):([A-Za-z0-9]{22})(?:\\?.*)?$", RegexOption.IGNORE_CASE)
    private val EMBEDDED_SPOTIFY_URL_REGEX = Regex("https?://(?:open|play|spotify\\.link|spoti\\.fi)(?:\\.spotify\\.com)?/[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
    private val EMBEDDED_SPOTIFY_URI_REGEX = Regex("spotify:(?:track|album|playlist):[A-Za-z0-9]{22}", RegexOption.IGNORE_CASE)
    private val ISRC_REGEX = Regex("^(?:isrc:)?([A-Z]{2}[A-Z0-9]{3}\\d{7})$", RegexOption.IGNORE_CASE)
    private val DIRECT_AUDIO_EXT_REGEX = Regex("\\.(mp3|flac|m4a|ogg|opus|wav|aac)(?:\\?.*|#.*)?$", RegexOption.IGNORE_CASE)

    fun parse(input: String): ExternalTrackIdentifier? {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return null

        parseDirectToken(trimmed)?.let { return it }

        // Handle Android share-sheet messages like: "Song Title https://open.spotify.com/track/..."
        EMBEDDED_SPOTIFY_URL_REGEX.find(trimmed)?.value?.let { foundUrl ->
            parseDirectToken(foundUrl)?.let { return it }
        }
        EMBEDDED_SPOTIFY_URI_REGEX.find(trimmed)?.value?.let { foundUri ->
            parseDirectToken(foundUri)?.let { return it }
        }

        return null
    }

    fun parseStrict(input: String): FsxResult<ExternalTrackIdentifier> {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) {
            return FsxResult.Error("Enter a song title, artist, Spotify link, or direct HTTPS audio URL.", code = ErrorCode.INVALID_QUERY)
        }
        parse(trimmed)?.let { return FsxResult.Success(it) }

        val looksLikeSpotify = trimmed.contains("spotify.com", ignoreCase = true) ||
            trimmed.startsWith("spotify:", ignoreCase = true) ||
            trimmed.contains("spotify.link", ignoreCase = true) ||
            trimmed.contains("spoti.fi", ignoreCase = true)
        if (looksLikeSpotify) {
            return FsxResult.Error(
                message = "Invalid or unsupported Spotify link. Paste a valid Spotify track URL (open.spotify.com/track/...) or spotify:track: URI.",
                code = ErrorCode.INVALID_LINK,
            )
        }

        if (trimmed.startsWith("http://", ignoreCase = true)) {
            return FsxResult.Error(
                message = "Only HTTPS URLs are permitted for security.",
                code = ErrorCode.INVALID_URL,
            )
        }

        if (trimmed.startsWith("https://", ignoreCase = true)) {
            val uri = runCatching { URI(trimmed) }.getOrNull()
            if (uri?.host.isNullOrBlank()) {
                return FsxResult.Error("Malformed HTTPS URL.", code = ErrorCode.INVALID_URL)
            }
            return FsxResult.Success(ExternalTrackIdentifier.DirectAudioUrl(trimmed))
        }

        return FsxResult.Success(ExternalTrackIdentifier.FreeTextQuery(trimmed))
    }

    fun parseOrQuery(input: String): ExternalTrackIdentifier {
        return parse(input) ?: ExternalTrackIdentifier.FreeTextQuery(input.trim())
    }

    private fun parseDirectToken(trimmed: String): ExternalTrackIdentifier? {
        SPOTIFY_URI_REGEX.matchEntire(trimmed)?.let { match ->
            val kind = match.groupValues[1].lowercase()
            val id = match.groupValues[2]
            return when (kind) {
                "track" -> ExternalTrackIdentifier.SpotifyTrack(id, trimmed)
                "album" -> ExternalTrackIdentifier.SpotifyAlbum(id, trimmed)
                "playlist" -> ExternalTrackIdentifier.SpotifyPlaylist(id, trimmed)
                else -> null
            }
        }

        ISRC_REGEX.matchEntire(trimmed)?.let { match ->
            return ExternalTrackIdentifier.Isrc(match.groupValues[1].uppercase())
        }

        if (trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true)) {
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            val host = uri.host?.lowercase() ?: return null
            if (host == "spotify.link" || host == "spoti.fi") {
                val path = (uri.path ?: "").trim('/')
                if (path.isNotBlank()) {
                    return ExternalTrackIdentifier.SpotifyShortLink(trimmed)
                }
                return null
            }
            if (host == "open.spotify.com" || host == "play.spotify.com") {
                val segments = (uri.path ?: "")
                    .split('/')
                    .filter { it.isNotBlank() }
                    .let { parts ->
                        if (parts.firstOrNull()?.startsWith("intl-") == true) parts.drop(1) else parts
                    }
                if (segments.size >= 2) {
                    val kind = segments[0].lowercase()
                    val id = segments[1]
                    if (SPOTIFY_ID_REGEX.matches(id)) {
                        return when (kind) {
                            "track" -> ExternalTrackIdentifier.SpotifyTrack(id, trimmed)
                            "album" -> ExternalTrackIdentifier.SpotifyAlbum(id, trimmed)
                            "playlist" -> ExternalTrackIdentifier.SpotifyPlaylist(id, trimmed)
                            else -> null
                        }
                    }
                }
                return null
            }

            if (trimmed.startsWith("https://", ignoreCase = true) && DIRECT_AUDIO_EXT_REGEX.containsMatchIn(uri.path.orEmpty())) {
                return ExternalTrackIdentifier.DirectAudioUrl(trimmed)
            }
        }

        return null
    }
}
