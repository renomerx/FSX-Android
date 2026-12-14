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
import java.security.MessageDigest

enum class FsxEngineMode {
    SMART_DEFAULT,
    MANUAL_SOURCE_SELECTION,
    ARCHIVE_ORG_ONLY,
    DIRECT_URL_ONLY,
}

data class ParsedUserInput(
    val raw: String,
    val identifier: ExternalTrackIdentifier,
    val titleHint: String? = null,
    val artistHint: String? = null,
)

/**
 * Pure input classifier that preserves the exact raw user query while deriving
 * normalized search hints and typed link identifiers.
 */
object UniversalInputResolver {

    fun classify(rawQuery: String): FsxResult<ParsedUserInput> {
        val strict = SpotifyLinkParser.parseStrict(rawQuery)
        return when (strict) {
            is FsxResult.Error -> strict
            is FsxResult.Loading -> FsxResult.Error("Input resolution pending", code = ErrorCode.UNKNOWN)
            is FsxResult.Success -> {
                val id = strict.data
                val (titleHint, artistHint) = if (id is ExternalTrackIdentifier.FreeTextQuery) {
                    extractTitleArtistHints(id.query)
                } else {
                    null to null
                }
                FsxResult.Success(
                    ParsedUserInput(
                        raw = rawQuery,
                        identifier = id,
                        titleHint = titleHint,
                        artistHint = artistHint,
                    )
                )
            }
        }
    }

    private fun extractTitleArtistHints(query: String): Pair<String?, String?> {
        val clean = query.trim()
        if (" - " in clean) {
            val parts = clean.split(" - ", limit = 2)
            val left = parts[0].trim()
            val right = parts[1].trim()
            if (left.isNotEmpty() && right.isNotEmpty()) return left to right
        }
        val byMatch = Regex("^(.+?)\\s+by\\s+(.+)$", RegexOption.IGNORE_CASE).matchEntire(clean)
        if (byMatch != null) {
            val t = byMatch.groupValues[1].trim()
            val a = byMatch.groupValues[2].trim()
            if (t.isNotEmpty() && a.isNotEmpty()) return t to a
        }
        return null to null
    }
}

data class EngineDiagnosticSnapshot(
    val catalogSourceName: String,
    val catalogAvailable: Boolean,
    val extractionStatus: ExtractionCapabilityStatus,
    val activeAudioProviders: List<ProviderStatusEntry>,
)

/**
 * First-party orchestration engine uniting input parsing, Spotify/link identification,
 * internal catalog metadata lookup & caching, Unicode precision recording matching,
 * permitted full-length audio source resolution, and honest unavailability diagnostics.
 */
class FsxPrecisionMusicEngine(
    val registry: ProviderRegistry,
    private val catalogSource: CatalogMetadataSource? = null,
    private val extractionAdapter: PermittedExtractionAdapter = NoBundledExtractionRuntime,
    private val matchWeights: TrackMatchWeights = TrackMatchWeights(),
) {

    suspend fun discover(
        rawQuery: String,
        mode: FsxEngineMode = FsxEngineMode.SMART_DEFAULT,
        providerFilter: List<ProviderType> = emptyList(),
    ): CompositeSearchResults = coroutineScope {
        val classified = when (val c = UniversalInputResolver.classify(rawQuery)) {
            is FsxResult.Success -> c.data
            is FsxResult.Error -> return@coroutineScope CompositeSearchResults(queryError = c)
            is FsxResult.Loading -> return@coroutineScope CompositeSearchResults()
        }

        val effectiveFilter = when {
            providerFilter.isNotEmpty() -> providerFilter
            mode == FsxEngineMode.ARCHIVE_ORG_ONLY -> listOf(ProviderType.ARCHIVE_ORG)
            mode == FsxEngineMode.DIRECT_URL_ONLY -> listOf(ProviderType.DIRECT_URL)
            else -> emptyList()
        }

        when (val id = classified.identifier) {
            is ExternalTrackIdentifier.SpotifyTrack,
            is ExternalTrackIdentifier.SpotifyShortLink -> {
                resolveSpotifyLink(id, effectiveFilter)
            }
            is ExternalTrackIdentifier.SpotifyAlbum,
            is ExternalTrackIdentifier.SpotifyPlaylist -> {
                CompositeSearchResults(
                    queryError = FsxResult.Error(
                        message = "Paste an individual Spotify track link (open.spotify.com/track/...) or search by song title.",
                        code = ErrorCode.UNSUPPORTED_TRACK,
                    )
                )
            }
            is ExternalTrackIdentifier.SupportedMediaUrl -> {
                resolveSupportedMediaUrl(id)
            }
            is ExternalTrackIdentifier.DirectAudioUrl -> {
                resolveDirectAudio(id)
            }
            is ExternalTrackIdentifier.Isrc,
            is ExternalTrackIdentifier.FreeTextQuery -> {
                executePrecisionTextDiscovery(
                    rawQuery = rawQuery.trim(),
                    parsedInput = classified,
                    mode = mode,
                    providerFilter = effectiveFilter,
                )
            }
        }
    }

    private suspend fun resolveDirectAudio(
        id: ExternalTrackIdentifier.DirectAudioUrl,
    ): CompositeSearchResults {
        val directProvider = registry.getProvider(ProviderType.DIRECT_URL) as? AudioSourceProvider
            ?: return CompositeSearchResults(
                queryError = FsxResult.Error(
                    message = "Direct HTTPS audio import provider is not registered.",
                    code = ErrorCode.PROVIDER_UNAVAILABLE,
                )
            )
        return when (val res = directProvider.resolveIdentifier(id)) {
            is FsxResult.Success -> {
                val track = res.data.copy(
                    resolutionState = TrackResolutionState.DOWNLOAD_READY,
                    supportsOnlinePlayback = true,
                    sourcePlatform = "Direct HTTPS",
                )
                CompositeSearchResults(
                    tracks = listOf(track),
                    byProvider = mapOf(track.provider to listOf(track)),
                )
            }
            is FsxResult.Error -> CompositeSearchResults(
                providerErrors = mapOf(ProviderType.DIRECT_URL to res),
                queryError = res,
            )
            is FsxResult.Loading -> CompositeSearchResults()
        }
    }

    private suspend fun resolveSupportedMediaUrl(
        id: ExternalTrackIdentifier.SupportedMediaUrl,
    ): CompositeSearchResults {
        return when (val res = extractionAdapter.resolveMediaUrl(id.url)) {
            is FsxResult.Success -> {
                val base = res.data.copy(
                    sourcePlatform = res.data.sourcePlatform ?: id.platform,
                    extractorTargetUrl = res.data.extractorTargetUrl ?: id.url,
                )
                val enriched = enrichFromCatalogSafely(base)
                CompositeSearchResults(
                    tracks = listOf(enriched),
                    byProvider = mapOf(enriched.provider to listOf(enriched)),
                    resolvedLink = ResolvedLinkResult(
                        identifier = id,
                        primaryTrack = enriched,
                        authorizedDownloadCandidates = listOf(
                            TrackMatchResult(
                                candidate = enriched,
                                confidence = MatchConfidence.EXACT_ID,
                                score = 1.0f,
                                reasons = listOf("Resolved ${id.platform} media URL"),
                            )
                        ),
                    ),
                )
            }
            is FsxResult.Error -> CompositeSearchResults(
                providerErrors = mapOf(ProviderType.EXTRACTOR to res),
                queryError = res,
            )
            is FsxResult.Loading -> CompositeSearchResults()
        }
    }

    suspend fun resolveSpotifyLink(
        identifier: ExternalTrackIdentifier,
        providerFilter: List<ProviderType> = emptyList(),
    ): CompositeSearchResults = coroutineScope {
        val providerErrors = mutableMapOf<ProviderType, FsxResult.Error>()
        val linkProviders = registry.resolveLinkProviders(providerFilter)
            .filter { it.providerType == ProviderType.SPOTIFY }

        var identified: RemoteTrack? = null
        for (provider in linkProviders) {
            when (val res = provider.resolveIdentifier(identifier)) {
                is FsxResult.Success -> {
                    registry.reportSuccess(provider.providerType)
                    identified = res.data.copy(
                        matchConfidence = MatchConfidence.EXACT_ID,
                        previewUrl = null,
                        isPreviewOnly = false,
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

        if (identified == null) {
            val fallbackErr = providerErrors.values.firstOrNull() ?: FsxResult.Error(
                message = "Could not identify Spotify track link. Verify the URL and your network connection.",
                code = ErrorCode.INVALID_LINK,
            )
            return@coroutineScope CompositeSearchResults(
                providerErrors = providerErrors,
                queryError = fallbackErr,
            )
        }

        // Enrich identified Spotify metadata from internal catalog (iTunes + MusicBrainz)
        val enriched = enrichFromCatalog(identified)
        val spotifyId = enriched.spotifyTrackId ?: (identifier as? ExternalTrackIdentifier.SpotifyTrack)?.trackId

        // Locate genuinely downloadable full-length matches across permitted sources
        val candidatesResult = searchDownloadableCandidates(
            canonical = toCanonicalRecording(enriched),
            providerFilter = providerFilter,
        )
        candidatesResult.errors.forEach { (p, err) -> providerErrors[p] = err }

        val verifiedWithMeta = candidatesResult.verified.map { matchRes ->
            val cand = matchRes.candidate
            val updatedCand = cand.copy(
                title = enriched.title.ifBlank { cand.title },
                artist = enriched.artist.ifBlank { cand.artist },
                album = enriched.album ?: cand.album,
                albumArtist = enriched.albumArtist ?: cand.albumArtist,
                artworkUrl = enriched.artworkUrl ?: cand.artworkUrl,
                duration = enriched.duration ?: cand.duration,
                year = enriched.year ?: cand.year,
                releaseDate = enriched.releaseDate ?: cand.releaseDate,
                genre = enriched.genre ?: cand.genre,
                isrc = enriched.isrc ?: cand.isrc,
                trackNumber = enriched.trackNumber ?: cand.trackNumber,
                discNumber = enriched.discNumber ?: cand.discNumber,
                spotifyTrackId = spotifyId ?: cand.spotifyTrackId,
                itunesTrackId = enriched.itunesTrackId ?: cand.itunesTrackId,
                matchConfidence = matchRes.confidence,
                resolutionState = if (cand.canDownload) TrackResolutionState.DOWNLOAD_READY else TrackResolutionState.STREAM_READY,
            )
            matchRes.copy(candidate = updatedCand)
        }

        val combined = buildList {
            verifiedWithMeta.forEach { add(it.candidate) }
            if (verifiedWithMeta.isEmpty() && none { it.provider == enriched.provider && it.id == enriched.id }) {
                add(enriched.copy(spotifyTrackId = spotifyId, resolutionState = TrackResolutionState.IDENTIFIED_METADATA_ONLY))
            }
        }

        val infoMessage = if (verifiedWithMeta.isEmpty()) {
            "Identified '${enriched.title}'${enriched.artist.takeIf { it.isNotBlank() }?.let { " by $it" } ?: ""}. " +
                "Tap Find Playable Audio or attach an authorized HTTPS audio URL."
        } else {
            "Identified '${enriched.title}'${enriched.artist.takeIf { it.isNotBlank() }?.let { " by $it" } ?: ""} — ready to stream or download."
        }

        CompositeSearchResults(
            tracks = combined,
            uncertainTracks = candidatesResult.uncertain,
            byProvider = combined.groupBy { it.provider },
            providerErrors = providerErrors,
            resolvedLink = ResolvedLinkResult(
                identifier = identifier,
                primaryTrack = enriched.copy(spotifyTrackId = spotifyId),
                authorizedDownloadCandidates = verifiedWithMeta,
                uncertainCandidates = candidatesResult.uncertain,
                providerErrors = providerErrors,
                message = infoMessage,
            ),
        )
    }

    private suspend fun executePrecisionTextDiscovery(
        rawQuery: String,
        parsedInput: ParsedUserInput,
        mode: FsxEngineMode,
        providerFilter: List<ProviderType>,
    ): CompositeSearchResults = coroutineScope {
        val errors = mutableMapOf<ProviderType, FsxResult.Error>()
        val searchDownloadableProviders = registry.resolveSearchProviders(providerFilter)
            .filter { it.supportsDownload && it.supportsSearch }

        val shouldQueryCatalog = catalogSource != null &&
            mode != FsxEngineMode.ARCHIVE_ORG_ONLY &&
            mode != FsxEngineMode.DIRECT_URL_ONLY &&
            providerFilter.isEmpty()

        val shouldQueryExtractor = mode != FsxEngineMode.ARCHIVE_ORG_ONLY &&
            mode != FsxEngineMode.DIRECT_URL_ONLY &&
            (providerFilter.isEmpty() || ProviderType.EXTRACTOR in providerFilter) &&
            extractionAdapter.capabilityStatus() is ExtractionCapabilityStatus.Available

        val catalogDeferred = if (shouldQueryCatalog) {
            async { catalogSource!!.searchCatalog(rawQuery, limit = 15) }
        } else null

        val extractorDeferred = if (shouldQueryExtractor) {
            async { extractionAdapter.searchPermittedMedia(rawQuery, limit = 6) }
        } else null

        val downloadableDeferreds = searchDownloadableProviders.map { provider ->
            provider.providerType to async { provider.search(rawQuery, limit = 12) }
        }

        val catalogTracks = when (val cRes = catalogDeferred?.await()) {
            is FsxResult.Success -> cRes.data
            is FsxResult.Error -> {
                errors[ProviderType.ITUNES_CATALOG] = cRes
                emptyList()
            }
            else -> emptyList()
        }

        val extractedTracks = when (val eRes = extractorDeferred?.await()) {
            is FsxResult.Success -> eRes.data.filter { it.canDownload && !it.isPreviewOnly }
            is FsxResult.Error -> {
                errors[ProviderType.EXTRACTOR] = eRes
                emptyList()
            }
            else -> emptyList()
        }

        val downloadableResults = downloadableDeferreds.map { (type, deferred) ->
            when (val r = deferred.await()) {
                is FsxResult.Success -> {
                    registry.reportSuccess(type)
                    r.data.warningMessage?.takeIf { it.isNotBlank() }?.let { warn ->
                        errors[type] = FsxResult.Error(warn, code = ErrorCode.RATE_LIMITED)
                    }
                    r.data.tracks.filter { it.canDownload && !it.isPreviewOnly }
                }
                is FsxResult.Error -> {
                    registry.reportFailure(type, r.code, r.message, r.retryAfterSeconds)
                    errors[type] = r
                    emptyList()
                }
                is FsxResult.Loading -> emptyList()
            }
        }.flatten()

        // Evaluate catalog + downloadable tracks against structured query intent
        val matchQuery = TrackQuery(
            title = parsedInput.titleHint ?: rawQuery,
            artist = parsedInput.artistHint.orEmpty(),
        )

        val matchedCatalog = if (parsedInput.titleHint != null && parsedInput.artistHint != null) {
            TrackMatcher.rankAndFilter(matchQuery, catalogTracks, includeUncertain = true, weights = matchWeights)
        } else {
            // Preserve catalog relevance order while labeling version metadata cleanly
            catalogTracks.map { cand ->
                val norm = TrackMatcher.normalizeTrackTitle(cand.title)
                val confidence = computeQueryRelevanceConfidence(rawQuery, cand)
                TrackMatchResult(
                    candidate = cand.copy(
                        matchConfidence = confidence,
                        recordingVersion = cand.recordingVersion ?: norm.versionLabel,
                        previewUrl = null,
                        isPreviewOnly = false,
                    ),
                    confidence = confidence,
                    score = computeQueryRelevanceScore(rawQuery, cand),
                    reasons = listOf("Catalog match"),
                )
            }
        }

        val allDownloadableResults = downloadableResults + extractedTracks
        val verifiedDownloadables = allDownloadableResults.filter { dl ->
            val topCatalog = matchedCatalog.firstOrNull()?.candidate
            if (dl.provider == ProviderType.EXTRACTOR) {
                val qNorm = parsedInput.titleHint ?: rawQuery
                val tQuery = TrackQuery(
                    title = qNorm,
                    artist = parsedInput.artistHint.orEmpty(),
                    durationMs = topCatalog?.duration,
                )
                val evaluated = TrackMatcher.evaluate(tQuery, dl, matchWeights)
                evaluated.confidence != MatchConfidence.REJECTED
            } else if (topCatalog == null || parsedInput.titleHint != null) {
                true
            } else {
                // Keep directly matching open-access songs even if catalog top track differs
                dl.title.normalizeForSearch().isNotBlank()
            }
        }.map { dl ->
            enrichTrackFromCatalogList(dl, matchedCatalog.map { it.candidate })
        }

        val catalogFallbacks = matchedCatalog.map { it.candidate }.filter { cat ->
            val fCat = TrackMatcher.foldForComparison(cat.title.normalizeForSearch())
            verifiedDownloadables.none { dl ->
                TrackMatcher.foldForComparison(dl.title.normalizeForSearch()) == fCat
            }
        }

        val mergedList = deduplicateTracks(verifiedDownloadables + catalogFallbacks)
        val rankedTracks = rankTracks(rawQuery, mergedList)
        val uncertainMatches = if (parsedInput.titleHint != null && parsedInput.artistHint != null) {
            TrackMatcher.rankAndFilter(matchQuery, allDownloadableResults, includeUncertain = true, weights = matchWeights)
                .filter { it.confidence == MatchConfidence.CANDIDATE_UNCERTAIN || it.confidence == MatchConfidence.LOW }
        } else emptyList()

        val finalError = if (rankedTracks.isEmpty() && uncertainMatches.isEmpty() && errors.isNotEmpty() && catalogTracks.isEmpty()) {
            errors.values.firstOrNull()
        } else null

        CompositeSearchResults(
            tracks = rankedTracks,
            uncertainTracks = uncertainMatches,
            byProvider = rankedTracks.groupBy { it.provider },
            providerErrors = errors,
            queryError = finalError,
        )
    }

    suspend fun enrichFromCatalog(track: RemoteTrack): RemoteTrack {
        val cat = catalogSource ?: return track
        val needsMetadata = track.artist.isBlank() ||
            track.album.isNullOrBlank() ||
            track.year == null ||
            track.genre.isNullOrBlank() ||
            track.duration == null ||
            track.artworkUrl.isNullOrBlank()

        var merged = track
        if (needsMetadata) {
            val term = listOfNotNull(
                track.title.takeIf { it.isNotBlank() },
                track.artist.takeIf { it.isNotBlank() && !it.equals("Unknown Artist", true) },
            ).joinToString(" ").trim()

            if (term.isNotBlank()) {
                val res = cat.searchCatalog(term, limit = 10)
                if (res is FsxResult.Success && res.data.isNotEmpty()) {
                    val tQuery = TrackQuery(
                        title = track.title,
                        artist = track.artist,
                        album = track.album,
                        durationMs = track.duration,
                        isrc = track.isrc,
                    )
                    val bestMatch = TrackMatcher.rankAndFilter(tQuery, res.data, includeUncertain = false, weights = matchWeights)
                        .firstOrNull {
                            it.confidence == MatchConfidence.EXACT_ISRC ||
                                it.confidence == MatchConfidence.EXACT_ID ||
                                it.confidence == MatchConfidence.HIGH
                        }?.candidate

                    if (bestMatch != null) {
                        merged = merged.copy(
                            artist = merged.artist.ifBlank { bestMatch.artist },
                            album = merged.album ?: bestMatch.album,
                            albumArtist = merged.albumArtist ?: bestMatch.albumArtist,
                            artworkUrl = merged.artworkUrl ?: bestMatch.artworkUrl,
                            duration = merged.duration ?: bestMatch.duration,
                            year = merged.year ?: bestMatch.year,
                            releaseDate = merged.releaseDate ?: bestMatch.releaseDate,
                            genre = merged.genre ?: bestMatch.genre,
                            trackNumber = merged.trackNumber ?: bestMatch.trackNumber,
                            discNumber = merged.discNumber ?: bestMatch.discNumber,
                            itunesTrackId = merged.itunesTrackId ?: bestMatch.itunesTrackId,
                            previewUrl = null,
                            isPreviewOnly = false,
                        )
                    }
                }
            }
        }

        if (merged.isrc.isNullOrBlank() && merged.title.isNotBlank() && merged.artist.isNotBlank()) {
            val mb = cat.lookupIsrcMetadata(merged.title, merged.artist)
            if (mb != null) {
                merged = merged.copy(
                    isrc = mb.isrc ?: merged.isrc,
                    musicBrainzId = mb.mbid,
                    album = merged.album ?: mb.albumTitle,
                    releaseDate = merged.releaseDate ?: mb.releaseDate,
                    year = merged.year ?: mb.releaseDate?.take(4)?.toIntOrNull(),
                )
            }
        }
        return merged
    }

    private data class CandidateSearchOutput(
        val verified: List<TrackMatchResult>,
        val uncertain: List<TrackMatchResult>,
        val errors: Map<ProviderType, FsxResult.Error>,
    )

    private suspend fun searchDownloadableCandidates(
        canonical: CanonicalRecording,
        providerFilter: List<ProviderType>,
    ): CandidateSearchOutput {
        val errors = mutableMapOf<ProviderType, FsxResult.Error>()
        val dlProviders = registry.resolveDownloadProviders(providerFilter)
            .filter { it.supportsSearch }

        val queryText = listOfNotNull(
            canonical.title.takeIf { it.isNotBlank() },
            canonical.artist.takeIf { it.isNotBlank() && !it.equals("Unknown Artist", true) },
        ).joinToString(" ").trim()

        val rawCandidates = mutableListOf<RemoteTrack>()
        for (p in dlProviders) {
            when (val s = p.search(queryText, limit = 10)) {
                is FsxResult.Success -> {
                    registry.reportSuccess(p.providerType)
                    rawCandidates += s.data.tracks.filter { it.canDownload && !it.isPreviewOnly }
                }
                is FsxResult.Error -> {
                    registry.reportFailure(p.providerType, s.code, s.message, s.retryAfterSeconds)
                    errors[p.providerType] = s
                }
                is FsxResult.Loading -> Unit
            }
        }

        if (extractionAdapter.capabilityStatus() is ExtractionCapabilityStatus.Available) {
            when (val extRes = extractionAdapter.resolvePermittedTrack(canonical)) {
                is FsxResult.Success -> rawCandidates += extRes.data.filter { it.canDownload && !it.isPreviewOnly }
                is FsxResult.Error -> errors[ProviderType.EXTRACTOR] = extRes
                is FsxResult.Loading -> Unit
            }
        }

        val evaluated = TrackMatcher.rankAndFilter(
            query = TrackQuery(
                title = canonical.title,
                artist = canonical.artist,
                album = canonical.album,
                durationMs = canonical.durationMs,
                releaseYear = canonical.releaseYear,
                isrc = canonical.isrc,
                spotifyTrackId = canonical.spotifyTrackId,
                itunesTrackId = canonical.itunesTrackId,
            ),
            candidates = rawCandidates,
            includeUncertain = true,
            weights = matchWeights,
        )

        val verified = evaluated.filter {
            it.confidence == MatchConfidence.EXACT_ISRC ||
                it.confidence == MatchConfidence.EXACT_ID ||
                it.confidence == MatchConfidence.HIGH ||
                it.confidence == MatchConfidence.MEDIUM
        }
        val uncertain = evaluated.filter {
            it.confidence == MatchConfidence.CANDIDATE_UNCERTAIN ||
                it.confidence == MatchConfidence.LOW
        }
        return CandidateSearchOutput(verified, uncertain, errors)
    }

    suspend fun findDownloadAlternatives(track: RemoteTrack): List<TrackMatchResult> {
        val canonical = toCanonicalRecording(track)
        val out = searchDownloadableCandidates(canonical, emptyList())
        return (out.verified + out.uncertain).filter {
            !(it.candidate.provider == track.provider && it.candidate.id == track.id)
        }
    }

    suspend fun resolveActionableSourceForTrack(track: RemoteTrack): FsxResult<List<TrackMatchResult>> {
        val canonical = toCanonicalRecording(track)
        val out = searchDownloadableCandidates(canonical, emptyList())
        val matches = (out.verified + out.uncertain)
        return if (matches.isNotEmpty()) {
            FsxResult.Success(matches)
        } else {
            out.errors.values.firstOrNull() ?: FsxResult.Error(
                message = "No playable or downloadable audio source found for '${track.title}'.",
                code = ErrorCode.NO_AUDIO_AVAILABLE,
            )
        }
    }

    private suspend fun enrichFromCatalogSafely(track: RemoteTrack): RemoteTrack =
        runCatching { enrichFromCatalog(track) }.getOrDefault(track)

    private fun enrichTrackFromCatalogList(
        dl: RemoteTrack,
        catalogList: List<RemoteTrack>,
    ): RemoteTrack {
        if (catalogList.isEmpty()) return dl
        val query = TrackQuery(
            title = dl.title,
            artist = dl.artist,
            album = dl.album,
            durationMs = dl.duration,
        )
        val match = TrackMatcher.rankAndFilter(query, catalogList, includeUncertain = false, weights = matchWeights)
            .firstOrNull {
                it.confidence == MatchConfidence.EXACT_ISRC ||
                    it.confidence == MatchConfidence.EXACT_ID ||
                    it.confidence == MatchConfidence.HIGH
            }?.candidate ?: return dl

        return dl.copy(
            album = dl.album ?: match.album,
            albumArtist = dl.albumArtist ?: match.albumArtist,
            artworkUrl = dl.artworkUrl ?: match.artworkUrl,
            year = dl.year ?: match.year,
            releaseDate = dl.releaseDate ?: match.releaseDate,
            genre = dl.genre ?: match.genre,
            isrc = dl.isrc ?: match.isrc,
            trackNumber = dl.trackNumber ?: match.trackNumber,
            discNumber = dl.discNumber ?: match.discNumber,
            itunesTrackId = dl.itunesTrackId ?: match.itunesTrackId,
            matchConfidence = if (dl.matchConfidence == MatchConfidence.UNVERIFIED) MatchConfidence.HIGH else dl.matchConfidence,
        )
    }

    suspend fun diagnosticSnapshot(): EngineDiagnosticSnapshot = EngineDiagnosticSnapshot(
        catalogSourceName = catalogSource?.sourceName ?: "Not configured",
        catalogAvailable = catalogSource != null,
        extractionStatus = extractionAdapter.capabilityStatus(),
        activeAudioProviders = registry.statusSnapshot(),
    )

    fun toCanonicalRecording(track: RemoteTrack): CanonicalRecording {
        val idInput = "${track.isrc.orEmpty()}|${track.spotifyTrackId.orEmpty()}|${track.itunesTrackId.orEmpty()}|${track.title}|${track.artist}"
        val sha = MessageDigest.getInstance("SHA-256")
            .digest(idInput.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(16)
        return CanonicalRecording(
            canonicalId = sha,
            title = track.title,
            artist = track.artist,
            contributingArtists = track.contributingArtists,
            album = track.album,
            albumArtist = track.albumArtist,
            durationMs = track.duration,
            trackNumber = track.trackNumber,
            discNumber = track.discNumber,
            releaseYear = track.year,
            releaseDate = track.releaseDate,
            genre = track.genre,
            isrc = track.isrc,
            spotifyTrackId = track.spotifyTrackId,
            itunesTrackId = track.itunesTrackId,
            musicBrainzId = track.musicBrainzId,
            artworkUrl = track.artworkUrl,
            explicit = track.explicit,
            recordingVersion = track.recordingVersion ?: TrackMatcher.normalizeTrackTitle(track.title).versionLabel,
            metadataSources = listOf(track.provider.name),
            matchConfidence = track.matchConfidence,
        )
    }

    private fun computeQueryRelevanceScore(rawQuery: String, candidate: RemoteTrack): Float {
        val q = rawQuery.normalizeForSearch()
        val fq = TrackMatcher.foldForComparison(q)
        val t = candidate.title.normalizeForSearch()
        val ft = TrackMatcher.foldForComparison(t)
        val a = candidate.artist.normalizeForSearch()
        val fa = TrackMatcher.foldForComparison(a)
        val qTokens = fq.split(' ').filter { it.isNotBlank() }.toSet()
        val matchedCount = qTokens.count { tok -> ft.contains(tok) || fa.contains(tok) }
        return when {
            ft == fq || t == q -> 0.98f
            ft.startsWith(fq) -> 0.90f
            qTokens.isNotEmpty() && matchedCount == qTokens.size -> 0.85f
            qTokens.isNotEmpty() && matchedCount > 0 ->
                0.55f + (0.25f * matchedCount.toFloat() / qTokens.size.toFloat())
            else -> 0.45f
        }
    }

    private fun computeQueryRelevanceConfidence(rawQuery: String, candidate: RemoteTrack): MatchConfidence {
        val s = computeQueryRelevanceScore(rawQuery, candidate)
        return when {
            s >= 0.85f -> MatchConfidence.HIGH
            s >= 0.65f -> MatchConfidence.MEDIUM
            else -> MatchConfidence.LOW
        }
    }

    private fun deduplicateTracks(tracks: List<RemoteTrack>): List<RemoteTrack> {
        val result = mutableListOf<RemoteTrack>()
        val seenIsrc = mutableSetOf<String>()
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
        val fq = TrackMatcher.foldForComparison(query.normalizeForSearch())
        val qTokens = fq.split(' ').filter { it.isNotBlank() }.toSet()
        return tracks.sortedWith(
            compareByDescending<RemoteTrack> { it.canDownload }
                .thenByDescending {
                    val ft = TrackMatcher.foldForComparison(it.title.normalizeForSearch())
                    val fa = TrackMatcher.foldForComparison(it.artist.normalizeForSearch())
                    when {
                        ft == fq -> 1.0f
                        ft.startsWith(fq) -> 0.88f
                        qTokens.isNotEmpty() && qTokens.all { tok -> ft.contains(tok) || fa.contains(tok) } -> 0.78f
                        else -> it.score
                    }
                }
                .thenByDescending { !it.artworkUrl.isNullOrBlank() }
        )
    }
}
