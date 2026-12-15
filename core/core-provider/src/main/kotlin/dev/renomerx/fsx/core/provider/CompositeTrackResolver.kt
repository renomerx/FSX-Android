/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.provider

import dev.renomerx.fsx.core.common.result.FsxResult
import kotlinx.coroutines.flow.Flow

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
 * Coordinates track discovery, identification, catalog enrichment, and download-candidate matching
 * via the unified [FsxPrecisionMusicEngine].
 */
class CompositeTrackResolver(
    val registry: ProviderRegistry,
    catalogSource: CatalogMetadataSource? = null,
    extractionAdapter: PermittedExtractionAdapter = NoBundledExtractionRuntime,
) {
    constructor(providers: List<MusicProvider>) : this(ProviderRegistry(providers))

    val engine: FsxPrecisionMusicEngine = FsxPrecisionMusicEngine(
        registry = registry,
        catalogSource = catalogSource,
        extractionAdapter = extractionAdapter,
    )

    suspend fun search(
        query: String,
        providerFilter: List<ProviderType> = emptyList(),
        mode: FsxEngineMode = FsxEngineMode.SMART_DEFAULT,
        includeExtractor: Boolean = true,
    ): CompositeSearchResults = engine.discover(
        rawQuery = query,
        mode = mode,
        providerFilter = providerFilter,
        includeExtractor = includeExtractor,
    )

    fun searchIncremental(
        query: String,
        providerFilter: List<ProviderType> = emptyList(),
        mode: FsxEngineMode = FsxEngineMode.SMART_DEFAULT,
        includeExtractor: Boolean = true,
    ): Flow<CompositeSearchResults> = engine.discoverIncremental(
        rawQuery = query,
        mode = mode,
        providerFilter = providerFilter,
        includeExtractor = includeExtractor,
    )

    suspend fun inspectExtractorCandidate(
        track: RemoteTrack,
        catalogReference: RemoteTrack? = null,
    ): FsxResult<RemoteTrack> = engine.inspectExtractorCandidate(track, catalogReference)

    suspend fun resolveSpotifyTrack(
        identifier: ExternalTrackIdentifier.SpotifyTrack,
        findAuthorizedCandidates: Boolean = true,
        providerFilter: List<ProviderType> = emptyList(),
    ): ResolvedLinkResult {
        val result = engine.resolveSpotifyLink(identifier, providerFilter)
        return result.resolvedLink ?: ResolvedLinkResult(
            identifier = identifier,
            primaryTrack = result.tracks.firstOrNull(),
            providerErrors = result.providerErrors,
            message = result.queryError?.userMessage(),
        )
    }

    suspend fun enrichTrackMetadata(track: RemoteTrack): RemoteTrack =
        engine.enrichFromCatalog(track)

    suspend fun findDownloadAlternatives(track: RemoteTrack): List<TrackMatchResult> =
        engine.findDownloadAlternatives(track)

    suspend fun getBestDownloadProvider(): MusicProvider? =
        registry.resolveDownloadProviders().firstOrNull()

    suspend fun providerStatuses(): List<ProviderStatusEntry> =
        registry.statusSnapshot()

    suspend fun diagnostics(): EngineDiagnosticSnapshot =
        engine.diagnosticSnapshot()
}
