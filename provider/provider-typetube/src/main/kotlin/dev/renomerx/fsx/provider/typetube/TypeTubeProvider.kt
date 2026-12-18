/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.provider.typetube

import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.provider.AudioQuality
import dev.renomerx.fsx.core.provider.AudioSourceProvider
import dev.renomerx.fsx.core.provider.ExternalTrackIdentifier
import dev.renomerx.fsx.core.provider.MatchConfidence
import dev.renomerx.fsx.core.provider.ProviderAvailability
import dev.renomerx.fsx.core.provider.ProviderCapabilities
import dev.renomerx.fsx.core.provider.ProviderCapability
import dev.renomerx.fsx.core.provider.ProviderPlaybackDiagnosticsSink
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.provider.RemoteSearchResults
import dev.renomerx.fsx.core.provider.RemoteTrack
import dev.renomerx.fsx.core.provider.TrackMatcher
import dev.renomerx.fsx.core.provider.TrackQuery
import dev.renomerx.fsx.core.provider.TrackResolutionState
import dev.renomerx.fsx.core.provider.UniversalInputResolver
import dev.renomerx.fsx.core.common.result.FsxResult.Success
import dev.renomerx.fsx.core.common.result.FsxResult.Error
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Experimental TypeTube music resolution provider. Search yields at most the single
 * SDK `MediaResult` returned by `/youtube/music`; no undocumented list/ID route is used.
 * User-initiated HTTP downloads use only the direct HTTPS audio URL returned by that result;
 * FSX does not use an extractor fallback or claim that the source is authorized.
 */
@Singleton
class TypeTubeProvider @Inject constructor(
    private val credentialStore: TypeTubeCredentialStore,
    private val restClient: TypeTubeRestClient,
    private val requestBudget: TypeTubeRequestBudget,
) : AudioSourceProvider, ProviderPlaybackDiagnosticsSink {

    @Volatile
    private var featureEnabled: Boolean = false

    private val resolvedTracks = ConcurrentHashMap<String, CachedRemoteTrack>()
    private val _playbackDiagnostics = MutableStateFlow(TypeTubePlaybackDiagnostics())
    val playbackDiagnostics: StateFlow<TypeTubePlaybackDiagnostics> = _playbackDiagnostics.asStateFlow()

    override val providerType: ProviderType = ProviderType.TYPE_TUBE
    override val displayName: String = "TypeTube (experimental)"
    override val isConfigured: Boolean get() = credentialStore.hasCredentialHint()
    override val supportsSearch: Boolean = true
    override val supportsStream: Boolean = true
    override val supportsDownload: Boolean = true

    override val capabilities = ProviderCapabilities(
        capabilities = setOf(
            ProviderCapability.SEARCH_TRACKS,
            ProviderCapability.STREAM,
            ProviderCapability.DOWNLOAD,
        ),
        requiresAuthentication = true,
        requiresUserAuthorization = true,
        notes = "Experimental and disabled by default. User-initiated downloads save the direct HTTPS audio URL; FSX does not verify source rights.",
    )

    fun setFeatureEnabled(enabled: Boolean) {
        featureEnabled = enabled
    }

    fun isFeatureEnabled(): Boolean = featureEnabled

    override suspend fun availability(): ProviderAvailability = when {
        !featureEnabled -> ProviderAvailability.FeatureFlaggedOff(
            flagName = "typeTubeEnabled",
            reason = "TypeTube discovery is experimental and remains off until live contract and authorized-device checks pass.",
        )
        !isConfigured -> ProviderAvailability.Unconfigured("Add a TypeTube API key in Settings.")
        else -> ProviderAvailability.Available
    }

    override suspend fun search(query: String, offset: Int, limit: Int): FsxResult<RemoteSearchResults> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) {
            return Success(RemoteSearchResults(provider = providerType, query = query))
        }
        if (offset > 0) {
            return Error(
                message = "TypeTube's documented REST resolution returns one media result; pagination is not implemented.",
                code = ErrorCode.UNSUPPORTED_TRACK,
            )
        }
        when (val available = availability()) {
            ProviderAvailability.Available -> Unit
            is ProviderAvailability.FeatureFlaggedOff -> return Error(available.reason, code = ErrorCode.PROVIDER_UNAVAILABLE)
            is ProviderAvailability.Unconfigured -> return Error(available.reason, code = ErrorCode.UNAUTHORIZED)
            is ProviderAvailability.Disabled -> return Error(available.reason, code = ErrorCode.PROVIDER_UNAVAILABLE)
            is ProviderAvailability.RateLimited -> return Error(
                available.reason,
                code = ErrorCode.RATE_LIMITED,
                retryAfterSeconds = available.retryAfterSeconds,
            )
            is ProviderAvailability.AuthRequired -> return Error(available.reason, code = ErrorCode.UNAUTHORIZED)
            is ProviderAvailability.ChallengeRequired -> return Error(available.reason, code = ErrorCode.CHALLENGE_REQUIRED)
            is ProviderAvailability.Unavailable -> return Error(available.reason, code = available.errorCode)
        }

        val item = when (val result = restClient.searchMusic(cleanQuery)) {
            is TypeTubeApiResult.Failure -> return result.error.toFsxError()
            is TypeTubeApiResult.Success -> result.value
        }
        val track = when (val mapped = mapItemToTrack(item, cleanQuery)) {
            is Success -> mapped.data
            is Error -> return mapped
            is FsxResult.Loading -> return Error("TypeTube resolution is pending.", code = ErrorCode.UNKNOWN)
        }
        resolvedTracks[track.id] = CachedRemoteTrack(
            track = track,
            cachedAtMs = System.currentTimeMillis(),
            searchQuery = cleanQuery,
        )
        pruneExpiredTracks()

        return Success(
            RemoteSearchResults(
                tracks = listOf(track),
                provider = providerType,
                query = query,
                hasMore = false,
                nextOffset = 1,
            ),
        )
    }

    private fun mapItemToTrack(item: TypeTubeMusicItem, query: String): FsxResult<RemoteTrack> {
        val stream = item.audioStreams.firstOrNull { fileExtensionFromMime(it.mimeType) != null }
            ?: return Error(
                message = "TypeTube returned no supported direct HTTPS audio format. FSX will not queue an unverified file type.",
                code = ErrorCode.NO_AUDIO_AVAILABLE,
            )
        val fileFormat = fileExtensionFromMime(stream.mimeType)
            ?: return Error("TypeTube returned an unsupported audio MIME type.", code = ErrorCode.INVALID_FORMAT)
        val trackId = "${providerType.name.lowercase(Locale.ROOT)}:${item.platform.lowercase(Locale.ROOT)}:${item.id}"
        val baseTrack = RemoteTrack(
            id = trackId,
            title = item.title,
            artist = item.artist?.takeIf(String::isNotBlank) ?: "Unknown Artist",
            album = item.album,
            albumArtist = null,
            artworkUrl = item.thumbnailUrl,
            duration = null,
            year = null,
            genre = null,
            isrc = null,
            externalUrl = item.externalUrl,
            provider = providerType,
            canStream = true,
            canDownload = true,
            streamUrl = stream.url,
            downloadUrl = stream.url,
            quality = AudioQuality.UNKNOWN,
            fileFormat = fileFormat,
            attribution = "TypeTube direct audio URL; download only if you have the rights to save this media. FSX does not verify licensing.",
            matchConfidence = MatchConfidence.UNVERIFIED,
            contributingArtists = item.artists,
            resolutionState = TrackResolutionState.DOWNLOAD_READY,
            sourcePlatform = item.platform,
            streamFormatLabel = stream.qualityLabel ?: stream.mimeType,
            supportsOnlinePlayback = true,
            preferredFormatId = stream.formatId,
            uploaderName = item.uploader,
            metadataSource = "TypeTube",
        )
        val parsed = (UniversalInputResolver.classify(query) as? Success)?.data
        val match = TrackMatcher.evaluate(
            query = TrackQuery(
                title = parsed?.titleHint?.takeIf(String::isNotBlank) ?: query,
                artist = parsed?.artistHint.orEmpty(),
            ),
            candidate = baseTrack,
        )
        if (match.confidence == MatchConfidence.REJECTED) {
            return Error(
                message = "TypeTube's single-result match did not meet FSX precision checks; no playback or download was started.",
                code = ErrorCode.UNCERTAIN_MATCH,
            )
        }
        return Success(match.candidate)
    }

    override suspend fun resolveTrack(trackId: String): FsxResult<RemoteTrack> {
        val cached = resolvedTracks[trackId] ?: return Error(
            message = "TypeTube's SDK does not document an ID-refresh route; run a text search again for a fresh stream URL.",
            code = ErrorCode.EXPIRED_URL,
        )
        if (System.currentTimeMillis() - cached.cachedAtMs > STREAM_CACHE_TTL_MS) {
            return Error(
                message = "The in-memory TypeTube stream result is stale. Repeat the search for playback; FSX will not guess an ID-resolution route.",
                code = ErrorCode.EXPIRED_URL,
            )
        }
        return Success(cached.track)
    }

    override suspend fun fetchFreshDownloadUrl(trackId: String): FsxResult<String> =
        fetchFreshDownloadUrl(trackId, refreshQuery = null)

    /**
     * Refresh for a download the user already queued. This deliberately does not depend on the
     * discovery feature flag, so WorkManager can finish that action after a process restart or
     * settings change; a saved credential and exact media-ID match are still required.
     */
    override suspend fun fetchFreshDownloadUrl(trackId: String, refreshQuery: String?): FsxResult<String> {
        if (!isConfigured) {
            return Error("Keep a valid TypeTube API key saved to refresh this download URL.", code = ErrorCode.UNAUTHORIZED)
        }
        val now = System.currentTimeMillis()
        val cached = resolvedTracks[trackId]
        val cachedQuery = cached?.takeIf { now - it.cachedAtMs <= DOWNLOAD_REFRESH_QUERY_TTL_MS }?.searchQuery
        val query = cachedQuery
            ?: refreshQuery?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_REFRESH_QUERY_CHARS && it.none(Char::isISOControl) }
            ?: return Error(
                message = "TypeTube search context is unavailable; search for this track again.",
                code = ErrorCode.EXPIRED_URL,
            )
        val item = when (val result = restClient.searchMusic(query)) {
            is TypeTubeApiResult.Failure -> return result.error.toFsxError()
            is TypeTubeApiResult.Success -> result.value
        }
        val refreshedTrack = when (val mapped = mapItemToTrack(item, query)) {
            is Success -> mapped.data
            is Error -> return mapped
            is FsxResult.Loading -> return Error("TypeTube resolution is pending.", code = ErrorCode.UNKNOWN)
        }
        if (refreshedTrack.id != trackId) {
            return Error(
                "TypeTube refresh returned a different media item; FSX stopped rather than downloading the wrong track.",
                code = ErrorCode.UNCERTAIN_MATCH,
            )
        }
        resolvedTracks[trackId] = CachedRemoteTrack(refreshedTrack, System.currentTimeMillis(), query)
        return refreshedTrack.downloadUrl?.let { Success(it) }
            ?: Error("TypeTube refresh returned no direct audio URL.", code = ErrorCode.NO_AUDIO_AVAILABLE)
    }

    override suspend fun getStreamUrl(trackId: String): FsxResult<String> = when (val track = resolveTrack(trackId)) {
        is Success -> track.data.streamUrl?.let { Success(it) }
            ?: Error("TypeTube result has no stream URL.", code = ErrorCode.NO_AUDIO_AVAILABLE)
        is Error -> track
        is FsxResult.Loading -> Error("TypeTube lookup is pending.", code = ErrorCode.UNKNOWN)
    }

    override suspend fun getDownloadUrl(trackId: String): FsxResult<String> = when (val track = resolveTrack(trackId)) {
        is Success -> track.data.downloadUrl?.let { Success(it) }
            ?: Error("TypeTube result has no direct audio URL available for download.", code = ErrorCode.NO_AUDIO_AVAILABLE)
        is Error -> track
        is FsxResult.Loading -> Error("TypeTube lookup is pending.", code = ErrorCode.UNKNOWN)
    }

    override suspend fun resolveIdentifier(identifier: ExternalTrackIdentifier): FsxResult<RemoteTrack> = Error(
        message = "TypeTube link/ID resolution is disabled until its route contract and platform authorization are verified.",
        code = ErrorCode.UNSUPPORTED_TRACK,
    )

    suspend fun probeQuota(): TypeTubeApiResult<TypeTubeQuotaSnapshot> = restClient.fetchQuota()

    override fun recordPlaybackOutcome(provider: ProviderType, success: Boolean, detail: String) {
        if (provider != ProviderType.TYPE_TUBE) return
        val safeDetail = TypeTubeRedactor.redact(detail)
        _playbackDiagnostics.update { previous ->
            previous.copy(
                successfulCount = previous.successfulCount + if (success) 1 else 0,
                failedCount = previous.failedCount + if (success) 0 else 1,
                lastOutcome = if (success) "Playback verified" else "Playback failed",
                lastDetail = safeDetail,
                lastCheckedAtMs = System.currentTimeMillis(),
            )
        }
    }

    suspend fun localBudgetSnapshot(): TypeTubeBudgetSnapshot = requestBudget.snapshot()

    private fun fileExtensionFromMime(rawMime: String): String? = when (
        rawMime.substringBefore(';').trim().lowercase(Locale.ROOT)
    ) {
        "audio/mpeg", "audio/mp3" -> "mp3"
        "audio/flac", "audio/x-flac" -> "flac"
        "audio/mp4", "audio/m4a", "audio/x-m4a" -> "m4a"
        "audio/ogg" -> "ogg"
        "audio/opus" -> "opus"
        "audio/wav", "audio/x-wav", "audio/wave" -> "wav"
        "audio/aac", "audio/aacp" -> "aac"
        "audio/webm" -> "webm"
        else -> null
    }

    private fun pruneExpiredTracks() {
        val cutoff = System.currentTimeMillis() - DOWNLOAD_REFRESH_QUERY_TTL_MS
        resolvedTracks.entries.removeIf { it.value.cachedAtMs < cutoff }
        if (resolvedTracks.size > MAX_CACHED_TRACKS) {
            resolvedTracks.entries.sortedBy { it.value.cachedAtMs }
                .take(resolvedTracks.size - MAX_CACHED_TRACKS)
                .forEach { resolvedTracks.remove(it.key) }
        }
    }

    private data class CachedRemoteTrack(
        val track: RemoteTrack,
        val cachedAtMs: Long,
        val searchQuery: String,
    )

    private companion object {
        const val STREAM_CACHE_TTL_MS = 90_000L
        const val DOWNLOAD_REFRESH_QUERY_TTL_MS = 24 * 60 * 60 * 1_000L
        const val MAX_REFRESH_QUERY_CHARS = 1_000
        const val MAX_CACHED_TRACKS = 24
    }
}
