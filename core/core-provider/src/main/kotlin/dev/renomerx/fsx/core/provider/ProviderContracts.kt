/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.provider

import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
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
    data class SupportedMediaUrl(val url: String, val platform: String) : ExternalTrackIdentifier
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

    /** Optional durable metadata for providers that must redo a bounded search after process death. */
    suspend fun fetchFreshDownloadUrl(trackId: String, refreshQuery: String?): FsxResult<String> =
        fetchFreshDownloadUrl(trackId)
}

/** Receives provider-scoped Media3 playback evidence without attributing it to yt-dlp. */
interface ProviderPlaybackDiagnosticsSink {
    fun recordPlaybackOutcome(provider: ProviderType, success: Boolean, detail: String)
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

enum class RuntimeInitState {
    UNINITIALIZED,
    INITIALIZING,
    INITIALIZED,
    READY,
    CHECKING,
    DEGRADED,
    UPDATING,
    UNAVAILABLE,
    FAILED;

    val canAttemptExtraction: Boolean
        get() = this == INITIALIZED || this == READY || this == CHECKING || this == DEGRADED
}

enum class RuntimeHealthState {
    NOT_INITIALIZED,
    INITIALIZING,
    INITIALIZED,
    CHECKING,
    OPERATIONAL,
    DEGRADED,
    FAILED,
}

enum class DiagnosticComponent {
    PYTHON_EXECUTION,
    YTDLP_EXECUTION,
    MEDIA_INFO_RETRIEVAL,
    DETAILED_MEDIA_INSPECTION,
    STRUCTURED_OUTPUT_PARSING,
    AUTHORIZED_AUDIO_ACQUISITION,
    FFMPEG_PROCESSING,
    FFPROBE_VERIFICATION,
    METADATA_EMBEDDING,
    MEDIA3_PLAYBACK,
    OFFLINE_LIBRARY_PUBLICATION,
}

data class ProbedMediaInfo(
    val containerFormat: String,
    val audioCodec: String,
    val hasVideoStream: Boolean,
    val sampleRateHz: Int? = null,
    val channelCount: Int? = null,
    val bitrateKbps: Int? = null,
    val durationMs: Long? = null,
    val fileSizeBytes: Long = 0L,
)

enum class ComponentCheckStatus {
    NOT_CHECKED,
    CHECKING,
    PASSED,
    DEGRADED,
    FAILED,
}

data class DiagnosticCheckResult(
    val component: DiagnosticComponent,
    val label: String,
    val status: ComponentCheckStatus,
    val summary: String,
    val durationMs: Long? = null,
    val checkedAtMs: Long? = null,
    val detail: String? = null,
)

data class ExtractionInvocationMetric(
    val correlationId: String,
    val processId: String,
    val operationType: String,
    val startedAtMs: Long,
    val queueWaitMs: Long,
    val startupDurationMs: Long,
    val executionDurationMs: Long,
    val totalDurationMs: Long,
    val exitCode: Int?,
    val stdoutBytes: Int,
    val stderrBytes: Int,
    val parserOutcome: String,
    val rawCandidateCount: Int = 0,
    val filteredCandidateCount: Int = 0,
    val cancellationOrigin: String? = null,
    val timeoutOrigin: String? = null,
    val outcomeCode: ErrorCode? = null,
    val summary: String = "",
    val stdoutComplete: Boolean = true,
    val stderrComplete: Boolean = true,
    val stdoutTruncated: Boolean = false,
    val stderrTruncated: Boolean = false,
    val boundedStderrTail: String = "",
)

data class ExtractionRuntimeDiagnostics(
    val initState: RuntimeInitState,
    val ytdlpVersion: String? = null,
    val ffmpegAvailable: Boolean = false,
    val ffmpegVersion: String? = null,
    val supportedAbis: List<String> = emptyList(),
    val lastUpdatedAtMs: Long? = null,
    val statusMessage: String = "",
    val recoveryHint: String? = null,
    val healthState: RuntimeHealthState = when (initState) {
        RuntimeInitState.UNINITIALIZED -> RuntimeHealthState.NOT_INITIALIZED
        RuntimeInitState.INITIALIZING, RuntimeInitState.UPDATING -> RuntimeHealthState.INITIALIZING
        RuntimeInitState.INITIALIZED -> RuntimeHealthState.INITIALIZED
        RuntimeInitState.CHECKING -> RuntimeHealthState.CHECKING
        RuntimeInitState.READY -> RuntimeHealthState.OPERATIONAL
        RuntimeInitState.DEGRADED -> RuntimeHealthState.DEGRADED
        RuntimeInitState.UNAVAILABLE, RuntimeInitState.FAILED -> RuntimeHealthState.FAILED
    },
    val pythonVersion: String? = null,
    val ffprobeAvailable: Boolean = false,
    val componentChecks: List<DiagnosticCheckResult> = emptyList(),
    val lastSuccessfulTestAtMs: Long? = null,
    val lastFailureReason: String? = null,
    val lastFailureAtMs: Long? = null,
    val networkDiagnosticSummary: String? = null,
    val recentMetrics: List<ExtractionInvocationMetric> = emptyList(),
)

data class ExtractedStreamResult(
    val streamUrl: String,
    val canonicalId: String,
    val formatId: String? = null,
    val formatExt: String? = null,
    val codec: String? = null,
    val bitrateKbps: Int? = null,
    val mimeType: String? = null,
    val durationMs: Long? = null,
    val httpHeaders: Map<String, String> = emptyMap(),
    val artworkUrl: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val sourcePlatform: String? = null,
)

data class ExtractedDownloadResult(
    val outputFilePath: String,
    val extension: String,
    val mimeType: String,
    val fileSizeBytes: Long,
    val durationMs: Long? = null,
    val formatId: String? = null,
    val bitrateKbps: Int? = null,
    val codec: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
)

/**
 * Isolated internal contract for the Android extraction runtime (backed in production by
 * youtubedl-android + FFmpeg inside `:core:core-extractor`, and [NoBundledExtractionRuntime]
 * only for unit tests or explicitly unsupported environments).
 */
sealed interface ExtractionCapabilityStatus {
    data class Available(
        val engineName: String,
        val version: String,
        val isOperationalVerified: Boolean = false,
        val isDegraded: Boolean = false,
    ) : ExtractionCapabilityStatus
    data class Unavailable(
        val componentName: String,
        val reason: String,
        val details: String,
    ) : ExtractionCapabilityStatus
}

interface PermittedExtractionAdapter {
    fun capabilityStatus(): ExtractionCapabilityStatus

    fun runtimeDiagnostics(): ExtractionRuntimeDiagnostics = when (val st = capabilityStatus()) {
        is ExtractionCapabilityStatus.Available -> ExtractionRuntimeDiagnostics(
            initState = if (st.isDegraded) RuntimeInitState.DEGRADED else RuntimeInitState.READY,
            ytdlpVersion = st.version,
            ffmpegAvailable = false,
            statusMessage = "${st.engineName} ready (${st.version})",
            healthState = when {
                st.isDegraded -> RuntimeHealthState.DEGRADED
                st.isOperationalVerified -> RuntimeHealthState.OPERATIONAL
                else -> RuntimeHealthState.INITIALIZED
            },
        )
        is ExtractionCapabilityStatus.Unavailable -> ExtractionRuntimeDiagnostics(
            initState = RuntimeInitState.UNAVAILABLE,
            statusMessage = st.reason,
            recoveryHint = st.details,
            healthState = RuntimeHealthState.FAILED,
        )
    }

    fun observeRuntimeState(): Flow<ExtractionRuntimeDiagnostics> = flowOf(runtimeDiagnostics())

    suspend fun ensureInitialized(): ExtractionRuntimeDiagnostics = runtimeDiagnostics()

    suspend fun runDiagnostics(includeNetworkProbe: Boolean = true): ExtractionRuntimeDiagnostics =
        runtimeDiagnostics()

    suspend fun runFullEndToEndDiagnostics(permittedTestUrl: String? = null): ExtractionRuntimeDiagnostics =
        runDiagnostics(includeNetworkProbe = true)

    fun recordPlaybackOutcome(verified: Boolean, detail: String) = Unit

    fun recordAcquisitionOutcome(verified: Boolean, detail: String) = Unit

    fun recordMetadataOutcome(verified: Boolean, detail: String) = Unit

    fun recordLibraryPublicationOutcome(verified: Boolean, detail: String) = Unit

    suspend fun probeAudioFile(filePath: String): ProbedMediaInfo? = null

    suspend fun remuxAudioWithFfmpeg(
        jobId: String,
        inputPath: String,
        outputPath: String,
    ): FsxResult<Unit> = FsxResult.Error(
        message = "FFmpeg remuxing is unavailable.",
        code = ErrorCode.PROCESSING_FAILED,
    )

    fun exportSanitizedDiagnosticsReport(): String = runtimeDiagnostics().statusMessage

    fun recentInvocationMetrics(): List<ExtractionInvocationMetric> = emptyList()

    suspend fun updateRuntime(): FsxResult<String> = FsxResult.Error(
        message = "Runtime update unsupported by this adapter.",
        code = ErrorCode.RUNTIME_UPDATE_FAILED,
    )

    suspend fun rollbackRuntime(): FsxResult<String> = FsxResult.Error(
        message = "Runtime rollback unsupported by this adapter.",
        code = ErrorCode.RUNTIME_UPDATE_FAILED,
    )

    suspend fun searchPermittedMedia(query: String, limit: Int = 8): FsxResult<List<RemoteTrack>> =
        FsxResult.Success(emptyList())

    suspend fun resolveMediaUrl(url: String): FsxResult<RemoteTrack> =
        FsxResult.Error(
            message = "URL extraction is unavailable.",
            code = ErrorCode.PROVIDER_UNAVAILABLE,
        )

    suspend fun resolvePermittedTrack(canonical: CanonicalRecording): FsxResult<List<RemoteTrack>>

    suspend fun resolvePlayableStream(
        targetUrl: String,
        canonicalId: String,
        preferredFormatId: String? = null,
        preferLowBitrate: Boolean = false,
    ): FsxResult<ExtractedStreamResult> = FsxResult.Error(
        message = "Online stream extraction is unavailable.",
        code = ErrorCode.PROVIDER_UNAVAILABLE,
    )

    suspend fun downloadExtractedAudio(
        jobId: String,
        targetUrl: String,
        stagingDirPath: String,
        preferredFormatId: String? = null,
        convertToMp3: Boolean = false,
        targetMp3BitrateKbps: Int = 192,
        preferredContainer: String = "ORIGINAL_BEST",
        onProgress: (
            progressFraction: Float,
            downloadedBytes: Long?,
            totalBytes: Long?,
            speedBps: Long?,
            etaSeconds: Int?,
            statusLine: String,
        ) -> Unit = { _, _, _, _, _, _ -> },
    ): FsxResult<ExtractedDownloadResult> = FsxResult.Error(
        message = "Extraction download is unavailable.",
        code = ErrorCode.PROVIDER_UNAVAILABLE,
    )

    fun cancelExtraction(jobId: String): Boolean = false

    suspend fun transcodeAudioWithFfmpeg(
        jobId: String,
        inputPath: String,
        outputPath: String,
        targetExtension: String,
        targetBitrateKbps: Int,
    ): FsxResult<Unit> = FsxResult.Error(
        message = "FFmpeg runtime is unavailable.",
        code = ErrorCode.PROCESSING_FAILED,
    )
}

object NoBundledExtractionRuntime : PermittedExtractionAdapter {
    override fun capabilityStatus(): ExtractionCapabilityStatus = ExtractionCapabilityStatus.Unavailable(
        componentName = "Extraction Runtime (yt-dlp)",
        reason = "Not available in this test or fallback environment",
        details = "Test/fallback stub runtime active; FSX production builds bind the native Android extractor.",
    )

    override suspend fun resolvePermittedTrack(canonical: CanonicalRecording): FsxResult<List<RemoteTrack>> =
        FsxResult.Error(
            message = "Extraction runtime is not installed.",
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
        Regex("https://[^\\s\"'<>]+", RegexOption.IGNORE_CASE).find(trimmed)?.value?.let { httpsUrl ->
            parseDirectToken(httpsUrl)?.let { return it }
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
            if (trimmed.startsWith("https://", ignoreCase = true)) {
                detectSupportedMediaPlatform(host, uri.path.orEmpty())?.let { platform ->
                    return ExternalTrackIdentifier.SupportedMediaUrl(trimmed, platform)
                }
            }
        }

        return null
    }

    fun detectSupportedMediaPlatform(host: String, path: String = ""): String? {
        val h = host.lowercase().removePrefix("www.")
        return when {
            h == "music.youtube.com" -> "YouTube Music"
            h == "youtube.com" || h == "m.youtube.com" || h == "youtu.be" -> "YouTube"
            h == "soundcloud.com" || h == "on.soundcloud.com" || h == "m.soundcloud.com" -> "SoundCloud"
            h == "bandcamp.com" || h.endsWith(".bandcamp.com") -> "Bandcamp"
            h == "audius.co" -> "Audius"
            h == "mixcloud.com" -> "Mixcloud"
            h == "vimeo.com" || h == "player.vimeo.com" -> "Vimeo"
            h == "dailymotion.com" || h == "dai.ly" -> "Dailymotion"
            h == "archive.org" && path.startsWith("/details/", ignoreCase = true) -> "Internet Archive"
            else -> null
        }
    }
}
