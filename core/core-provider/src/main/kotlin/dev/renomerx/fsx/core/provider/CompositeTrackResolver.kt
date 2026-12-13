/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.provider

import dev.renomerx.fsx.core.common.extensions.normalizeForSearch
import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

data class CompositeSearchResults(
    val tracks    : List<RemoteTrack>                    = emptyList(),
    val uncertainTracks: List<TrackMatchResult>          = emptyList(),
    val albums    : List<RemoteAlbum>                    = emptyList(),
    val artists   : List<RemoteArtist>                   = emptyList(),
    val byProvider: Map<ProviderType, List<RemoteTrack>> = emptyMap(),
    val providerErrors: Map<ProviderType, FsxResult.Error> = emptyMap(),
    val resolvedLink: ResolvedLinkResult?                = null,
    val queryError: FsxResult.Error?                     = null,
)

data class ResolvedLinkResult(
    val identifier: ExternalTrackIdentifier,
    val primaryTrack: RemoteTrack?,
    val authorizedDownloadCandidates: List<TrackMatchResult> = emptyList(),
    val uncertainCandidates: List<TrackMatchResult> = emptyList(),
    val providerErrors: Map<ProviderType, FsxResult.Error> = emptyMap(),
    val message: String? = null,
)

/**
 * Coordinates universal multi-provider search, Spotify/direct link identification,
 * metadata enrichment, capability-based routing, health tracking, and TrackMatcher
 * deduplication/ranking while separating verified exact matches from uncertain candidates.
 */
class CompositeTrackResolver(
    val registry: ProviderRegistry,
) {
    constructor(providers: List<MusicProvider>) : this(ProviderRegistry(providers))

    suspend fun search(
        query          : String,
        providerFilter : List<ProviderType> = emptyList(),
    ): CompositeSearchResults = coroutineScope {
        when (val parsed = SpotifyLinkParser.parseStrict(query)) {
            is FsxResult.Error -> {
                return@coroutineScope CompositeSearchResults(queryError = parsed)
            }
            is FsxResult.Loading -> {
                return@coroutineScope CompositeSearchResults()
            }
            is FsxResult.Success -> when (val identifier = parsed.data) {
                is ExternalTrackIdentifier.SpotifyTrack -> {
                    val resolved = resolveSpotifyTrack(
                        identifier = identifier,
                        findAuthorizedCandidates = true,
                        providerFilter = providerFilter,
                    )
                    val combinedTracks = buildList {
                        resolved.authorizedDownloadCandidates.forEach { add(it.candidate) }
                        resolved.primaryTrack?.let { primary ->
                            if (none { it.provider == primary.provider && it.id == primary.id }) {
                                add(primary)
                            }
                        }
                    }
                    return@coroutineScope CompositeSearchResults(
                        tracks = combinedTracks,
                        uncertainTracks = resolved.uncertainCandidates,
                        byProvider = combinedTracks.groupBy { it.provider },
                        providerErrors = resolved.providerErrors,
                        resolvedLink = resolved,
                        queryError = if (combinedTracks.isEmpty() && resolved.message != null) {
                            FsxResult.Error(
                                message = resolved.message,
                                code = resolved.providerErrors.values.firstOrNull()?.code
                                    ?: ErrorCode.PROVIDER_UNAVAILABLE,
                            )
                        } else null,
                    )
                }
                is ExternalTrackIdentifier.SpotifyAlbum,
                is ExternalTrackIdentifier.SpotifyPlaylist -> {
                    return@coroutineScope CompositeSearchResults(
                        queryError = FsxResult.Error(
                            message = "Paste an individual Spotify track link (open.spotify.com/track/...) or search by song title.",
                            code = ErrorCode.UNSUPPORTED_TRACK,
                        )
                    )
                }
                is ExternalTrackIdentifier.DirectAudioUrl -> {
                    val directProvider = registry.getProvider(ProviderType.DIRECT_URL) as? AudioSourceProvider
                    if (directProvider == null) {
                        return@coroutineScope CompositeSearchResults(
                            queryError = FsxResult.Error(
                                message = "Direct HTTPS audio import provider is not registered.",
                                code = ErrorCode.PROVIDER_UNAVAILABLE,
                            )
                        )
                    }
                    return@coroutineScope when (val res = directProvider.resolveIdentifier(identifier)) {
                        is FsxResult.Success -> CompositeSearchResults(
                            tracks = listOf(res.data),
                            byProvider = mapOf(res.data.provider to listOf(res.data)),
                        )
                        is FsxResult.Error -> CompositeSearchResults(
                            providerErrors = mapOf(ProviderType.DIRECT_URL to res),
                            queryError = res,
                        )
                        is FsxResult.Loading -> CompositeSearchResults()
                    }
                }
                is ExternalTrackIdentifier.Isrc,
                is ExternalTrackIdentifier.FreeTextQuery -> {
                    executeTextSearch(query.trim(), providerFilter)
                }
            }
        }
    }

    private suspend fun executeTextSearch(
        trimmed: String,
        providerFilter: List<ProviderType>,
    ): CompositeSearchResults = coroutineScope {
        val activeProviders = registry.resolveSearchProviders(providerFilter)
        val errors = mutableMapOf<ProviderType, FsxResult.Error>()

        if (activeProviders.isEmpty()) {
            val snapshot = registry.statusSnapshot()
            snapshot.forEach { entry ->
                if (providerFilter.isEmpty() || entry.providerType in providerFilter) {
                    val reason = when (val av = entry.availability) {
                        is ProviderAvailability.Disabled -> av.reason
                        is ProviderAvailability.Unconfigured -> av.reason
                        is ProviderAvailability.FeatureFlaggedOff -> av.reason
                        is ProviderAvailability.RateLimited -> av.reason
                        is ProviderAvailability.ChallengeRequired -> av.reason
                        is ProviderAvailability.AuthRequired -> av.reason
                        is ProviderAvailability.Unavailable -> av.reason
                        ProviderAvailability.Available -> null
                    }
                    if (reason != null) {
                        errors[entry.providerType] = FsxResult.Error(reason, code = ErrorCode.PROVIDER_UNAVAILABLE)
                    }
                }
            }
            return@coroutineScope CompositeSearchResults(
                providerErrors = errors,
                queryError = FsxResult.Error(
                    message = "No enabled search providers are currently available. Check Provider Settings.",
                    code = ErrorCode.PROVIDER_UNAVAILABLE,
                ),
            )
        }

        val perProviderResults = activeProviders.map { provider ->
            provider.providerType to async { provider.search(trimmed) }
        }.map { (type, deferred) ->
            when (val r = deferred.await()) {
                is FsxResult.Success -> {
                    registry.reportSuccess(type)
                    r.data.warningMessage?.takeIf { it.isNotBlank() }?.let { warn ->
                        errors[type] = FsxResult.Error(warn, code = ErrorCode.RATE_LIMITED)
                    }
                    r.data
                }
                is FsxResult.Error -> {
                    registry.reportFailure(type, r.code, r.message, r.retryAfterSeconds)
                    errors[type] = r
                    RemoteSearchResults(provider = type, query = trimmed)
                }
                is FsxResult.Loading -> RemoteSearchResults(provider = type, query = trimmed)
            }
        }

        val allTracks  = perProviderResults.flatMap { it.tracks }
        val allAlbums  = perProviderResults.flatMap { it.albums }
        val allArtists = perProviderResults.flatMap { it.artists }

        val dedupedTracks = deduplicateTracks(allTracks)
        val rankedTracks  = rankTracks(trimmed, dedupedTracks)
        val byProvider    = rankedTracks.groupBy { it.provider }

        CompositeSearchResults(
            tracks     = rankedTracks,
            albums     = allAlbums.distinctBy { "${it.provider}:${it.id}" },
            artists    = allArtists.distinctBy { "${it.provider}:${it.id}" },
            byProvider = byProvider,
            providerErrors = errors,
        )
    }

    /**
     * Resolves a Spotify track link/URI via link-capable providers (e.g., SpotifyMetadataProvider
     * and SpotiDown if enabled/available), enriches metadata via iTunes/MusicBrainz, and searches
     * authorized downloadable providers using [TrackMatcher] to separate verified matches from
     * uncertain candidates.
     */
    suspend fun resolveSpotifyTrack(
        identifier: ExternalTrackIdentifier.SpotifyTrack,
        findAuthorizedCandidates: Boolean = true,
        providerFilter: List<ProviderType> = emptyList(),
    ): ResolvedLinkResult {
        val providerErrors = mutableMapOf<ProviderType, FsxResult.Error>()

        // 1. Identify canonical track metadata via SpotifyMetadataProvider (or other metadata link resolvers)
        var primaryTrack: RemoteTrack? = null
        val linkProviders = registry.resolveLinkProviders(providerFilter)
        val metadataLinkProviders = linkProviders.filter { it.providerType != ProviderType.SPOTIDOWN }
        val spotiDownProvider = registry.getProvider(ProviderType.SPOTIDOWN) as? AudioSourceProvider

        for (provider in metadataLinkProviders) {
            when (val res = provider.resolveIdentifier(identifier)) {
                is FsxResult.Success -> {
                    registry.reportSuccess(provider.providerType)
                    primaryTrack = res.data.copy(
                        matchConfidence = MatchConfidence.HIGH,
                        spotifyTrackId = identifier.trackId,
                    )
                    break
                }
                is FsxResult.Error -> {
                    registry.reportFailure(provider.providerType, res.code, res.message, res.retryAfterSeconds)
                    providerErrors[provider.providerType] = res
                }
                is FsxResult.Loading -> Unit
            }
        }

        // 2. If SpotiDown is preferred/enabled and usable (or selected), surface its status or resolve via it
        val spotiDownWanted = providerFilter.isEmpty() || ProviderType.SPOTIDOWN in providerFilter
        val spotiDownCandidates = mutableListOf<TrackMatchResult>()
        if (spotiDownProvider != null && spotiDownWanted) {
            when (val avail = registry.getAvailability(ProviderType.SPOTIDOWN)) {
                ProviderAvailability.Available -> {
                    when (val sdRes = spotiDownProvider.resolveIdentifier(identifier)) {
                        is FsxResult.Success -> {
                            registry.reportSuccess(ProviderType.SPOTIDOWN)
                            val sdTrack = sdRes.data.copy(
                                spotifyTrackId = identifier.trackId,
                                matchConfidence = MatchConfidence.HIGH,
                                title = sdRes.data.title.ifBlank { primaryTrack?.title ?: "Spotify Track" },
                                artist = sdRes.data.artist.ifBlank { primaryTrack?.artist ?: "Unknown Artist" },
                                album = sdRes.data.album ?: primaryTrack?.album,
                                artworkUrl = sdRes.data.artworkUrl ?: primaryTrack?.artworkUrl,
                                duration = sdRes.data.duration ?: primaryTrack?.duration,
                                isrc = sdRes.data.isrc ?: primaryTrack?.isrc,
                            )
                            if (primaryTrack == null) primaryTrack = sdTrack
                            if (sdTrack.canDownload) {
                                spotiDownCandidates += TrackMatchResult(
                                    candidate = sdTrack,
                                    confidence = MatchConfidence.HIGH,
                                    score = 1.0f,
                                    reasons = listOf("Resolved directly via SpotiDown"),
                                )
                            }
                        }
                        is FsxResult.Error -> {
                            registry.reportFailure(ProviderType.SPOTIDOWN, sdRes.code, sdRes.message, sdRes.retryAfterSeconds)
                            providerErrors[ProviderType.SPOTIDOWN] = sdRes
                        }
                        is FsxResult.Loading -> Unit
                    }
                }
                is ProviderAvailability.ChallengeRequired -> {
                    providerErrors[ProviderType.SPOTIDOWN] = FsxResult.Error(avail.reason, code = ErrorCode.CHALLENGE_REQUIRED)
                }
                is ProviderAvailability.AuthRequired -> {
                    providerErrors[ProviderType.SPOTIDOWN] = FsxResult.Error(avail.reason, code = ErrorCode.UNAUTHORIZED)
                }
                is ProviderAvailability.RateLimited -> {
                    providerErrors[ProviderType.SPOTIDOWN] = FsxResult.Error(avail.reason, code = ErrorCode.RATE_LIMITED, retryAfterSeconds = avail.retryAfterSeconds)
                }
                is ProviderAvailability.Unconfigured -> {
                    providerErrors[ProviderType.SPOTIDOWN] = FsxResult.Error(avail.reason, code = ErrorCode.PROVIDER_UNAVAILABLE)
                }
                is ProviderAvailability.FeatureFlaggedOff -> {
                    providerErrors[ProviderType.SPOTIDOWN] = FsxResult.Error(avail.reason, code = ErrorCode.PROVIDER_UNAVAILABLE)
                }
                is ProviderAvailability.Disabled -> Unit
                is ProviderAvailability.Unavailable -> {
                    providerErrors[ProviderType.SPOTIDOWN] = FsxResult.Error(avail.reason, code = avail.errorCode)
                }
            }
        }

        if (primaryTrack == null) {
            return ResolvedLinkResult(
                identifier = identifier,
                primaryTrack = null,
                providerErrors = providerErrors,
                message = providerErrors.values.firstOrNull()?.userMessage()
                    ?: "Could not identify Spotify track (${identifier.trackId}). Check your connection.",
            )
        }

        // 3. Enrich identified Spotify track metadata from iTunes/MusicBrainz if album/genre/year/ISRC are missing
        val enrichedPrimary = enrichTrackMetadata(primaryTrack)

        // 4. Find authorized downloadable candidates across permitted download providers
        val verifiedCandidates = mutableListOf<TrackMatchResult>()
        val uncertainCandidates = mutableListOf<TrackMatchResult>()
        verifiedCandidates += spotiDownCandidates

        if (findAuthorizedCandidates && enrichedPrimary.title.isNotBlank()) {
            val dlProviders = registry.resolveDownloadProviders(providerFilter)
                .filter { it.providerType != ProviderType.SPOTIDOWN && it.supportsSearch }
            val queryText = buildString {
                append(enrichedPrimary.title)
                val artist = enrichedPrimary.artist.takeIf {
                    it.isNotBlank() && !it.equals("Spotify Artist", ignoreCase = true)
                }
                if (artist != null) {
                    append(' ')
                    append(artist)
                }
            }.trim()

            val rawCandidates = dlProviders.flatMap { p ->
                when (val s = p.search(queryText, limit = 10)) {
                    is FsxResult.Success -> {
                        registry.reportSuccess(p.providerType)
                        s.data.tracks.filter { it.canDownload }
                    }
                    is FsxResult.Error -> {
                        registry.reportFailure(p.providerType, s.code, s.message, s.retryAfterSeconds)
                        providerErrors[p.providerType] = s
                        emptyList()
                    }
                    is FsxResult.Loading -> emptyList()
                }
            }

            val evaluated = TrackMatcher.rankAndFilter(
                query = TrackQuery(
                    title = enrichedPrimary.title,
                    artist = enrichedPrimary.artist,
                    album = enrichedPrimary.album,
                    durationMs = enrichedPrimary.duration,
                    isrc = enrichedPrimary.isrc,
                    spotifyTrackId = identifier.trackId,
                ),
                candidates = rawCandidates,
                includeUncertain = true,
            )

            for (match in evaluated) {
                if (match.confidence == MatchConfidence.EXACT_ISRC ||
                    match.confidence == MatchConfidence.HIGH ||
                    match.confidence == MatchConfidence.MEDIUM
                ) {
                    verifiedCandidates += match
                } else {
                    uncertainCandidates += match
                }
            }
        }

        val infoMessage = if (verifiedCandidates.isEmpty()) {
            providerErrors[ProviderType.SPOTIDOWN]?.userMessage()
                ?: "Identified '${enrichedPrimary.title}' by ${enrichedPrimary.artist}, but no authorized full-track download source matched."
        } else null

        return ResolvedLinkResult(
            identifier = identifier,
            primaryTrack = enrichedPrimary,
            authorizedDownloadCandidates = verifiedCandidates,
            uncertainCandidates = uncertainCandidates,
            providerErrors = providerErrors,
            message = infoMessage,
        )
    }

    suspend fun enrichTrackMetadata(track: RemoteTrack): RemoteTrack {
        val needsEnrichment = track.album.isNullOrBlank() ||
            track.year == null ||
            track.genre.isNullOrBlank() ||
            track.isrc.isNullOrBlank() ||
            track.duration == null ||
            track.artworkUrl.isNullOrBlank()
        if (!needsEnrichment) return track

        val enrichmentProviders = registry.resolveEnrichmentProviders()
            .filter { it.providerType != track.provider && it.supportsSearch }
        if (enrichmentProviders.isEmpty()) return track

        val queryText = "${track.title} ${track.artist}".trim()
        val tQuery = TrackQuery(
            title = track.title,
            artist = track.artist,
            album = track.album,
            durationMs = track.duration,
            isrc = track.isrc,
        )

        var merged = track
        for (provider in enrichmentProviders) {
            val res = provider.search(queryText, limit = 5)
            if (res is FsxResult.Success) {
                val best = TrackMatcher.rankAndFilter(tQuery, res.data.tracks, includeUncertain = false)
                    .firstOrNull()?.candidate ?: continue
                merged = merged.copy(
                    artist = if (merged.artist.equals("Spotify Artist", ignoreCase = true) && best.artist.isNotBlank()) best.artist else merged.artist,
                    album = merged.album ?: best.album,
                    albumArtist = merged.albumArtist ?: best.albumArtist,
                    artworkUrl = merged.artworkUrl ?: best.artworkUrl,
                    duration = merged.duration ?: best.duration,
                    year = merged.year ?: best.year,
                    releaseDate = merged.releaseDate ?: best.releaseDate,
                    genre = merged.genre ?: best.genre,
                    isrc = merged.isrc ?: best.isrc,
                    trackNumber = merged.trackNumber ?: best.trackNumber,
                    discNumber = merged.discNumber ?: best.discNumber,
                    previewUrl = merged.previewUrl ?: best.previewUrl,
                    musicBrainzId = merged.musicBrainzId ?: best.musicBrainzId,
                )
                if (!merged.album.isNullOrBlank() && !merged.isrc.isNullOrBlank() && !merged.genre.isNullOrBlank()) {
                    break
                }
            }
        }
        return merged
    }

    suspend fun findDownloadAlternatives(track: RemoteTrack): List<TrackMatchResult> {
        val dlProviders = registry.resolveDownloadProviders()
            .filter { it.supportsSearch && it.providerType != track.provider }
        if (dlProviders.isEmpty()) return emptyList()

        val queryText = "${track.title} ${track.artist}".trim()
        val raw = dlProviders.flatMap { p ->
            when (val res = p.search(queryText, limit = 8)) {
                is FsxResult.Success -> res.data.tracks.filter { it.canDownload }
                else -> emptyList()
            }
        }
        return TrackMatcher.rankAndFilter(
            query = TrackQuery(
                title = track.title,
                artist = track.artist,
                album = track.album,
                durationMs = track.duration,
                isrc = track.isrc,
                spotifyTrackId = track.spotifyTrackId,
            ),
            candidates = raw,
            includeUncertain = true,
        )
    }

    suspend fun getBestDownloadProvider(): MusicProvider? =
        registry.resolveDownloadProviders().firstOrNull()

    suspend fun providerStatuses(): List<ProviderStatusEntry> =
        registry.statusSnapshot()

    private fun deduplicateTracks(tracks: List<RemoteTrack>): List<RemoteTrack> {
        val result         = mutableListOf<RemoteTrack>()
        val seenIsrc       = mutableSetOf<String>()
        val seenNormalized = mutableSetOf<String>()

        val sorted = tracks.sortedWith(
            compareByDescending<RemoteTrack> { it.canDownload }
                .thenByDescending { !it.isPreviewOnly && it.canStream }
                .thenByDescending { !it.artworkUrl.isNullOrBlank() }
        )

        for (track in sorted) {
            val isrc = track.isrc?.trim()?.uppercase()
            if (!isrc.isNullOrBlank()) {
                if (seenIsrc.add(isrc)) result.add(track)
            } else {
                val key = "${track.title.normalizeForSearch()}||${track.artist.normalizeForSearch()}||${track.provider}"
                if (seenNormalized.add(key)) result.add(track)
            }
        }
        return result
    }

    private fun rankTracks(query: String, tracks: List<RemoteTrack>): List<RemoteTrack> {
        val q = query.normalizeForSearch()
        val qTokens = q.split(' ').filter { it.isNotBlank() }.toSet()
        return tracks.sortedWith(
            compareByDescending<RemoteTrack> { it.canDownload }
                .thenByDescending {
                    val t = it.title.normalizeForSearch()
                    val a = it.artist.normalizeForSearch()
                    when {
                        t == q -> 1.0f
                        t.startsWith(q) -> 0.85f
                        qTokens.isNotEmpty() && qTokens.all { tok -> t.contains(tok) || a.contains(tok) } -> 0.7f
                        else -> it.score
                    }
                }
                .thenByDescending { !it.isPreviewOnly && it.canStream }
        )
    }
}
