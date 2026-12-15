/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.provider

import com.google.common.truth.Truth.assertThat
import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class PrecisionRecoveryRegressionTest {

    @Test
    fun `discoverIncremental emits fast catalog results before slower archive and extractor sources`() = runBlocking {
        val fastCatalog = object : CatalogMetadataSource {
            override val sourceName: String = "iTunes Catalog"
            override suspend fun searchCatalog(query: String, limit: Int): FsxResult<List<RemoteTrack>> {
                delay(15)
                return FsxResult.Success(
                    listOf(
                        sampleTrack(
                            id = "cat-ruposh",
                            title = "Ruposh",
                            artist = "Haroon Haroon",
                            provider = ProviderType.ITUNES_CATALOG,
                            canDownload = false,
                            resolutionState = TrackResolutionState.IDENTIFIED_METADATA_ONLY,
                        )
                    )
                )
            }

            override suspend fun lookupById(catalogTrackId: String): FsxResult<RemoteTrack> =
                FsxResult.Error("n/a", code = ErrorCode.FILE_NOT_FOUND)
        }

        val slowArchive = object : AudioSourceProvider {
            override val providerType: ProviderType = ProviderType.ARCHIVE_ORG
            override val displayName: String = "Archive.org"
            override val isConfigured: Boolean = true
            override val supportsSearch: Boolean = true
            override val supportsStream: Boolean = true
            override val supportsDownload: Boolean = true
            override val capabilities: ProviderCapabilities = ProviderCapabilities(
                setOf(ProviderCapability.SEARCH_TRACKS, ProviderCapability.STREAM, ProviderCapability.DOWNLOAD)
            )
            override suspend fun availability(): ProviderAvailability = ProviderAvailability.Available
            override suspend fun search(query: String, offset: Int, limit: Int): FsxResult<RemoteSearchResults> {
                delay(180)
                return FsxResult.Success(
                    RemoteSearchResults(
                        tracks = listOf(
                            sampleTrack(
                                id = "arch-noise",
                                title = "Unrelated Recording 1940",
                                artist = "Public Archive",
                                provider = ProviderType.ARCHIVE_ORG,
                                canDownload = true,
                                canStream = true,
                                downloadUrl = "https://archive.org/download/sample/noise.mp3",
                                streamUrl = "https://archive.org/download/sample/noise.mp3",
                                resolutionState = TrackResolutionState.DOWNLOAD_READY,
                            )
                        ),
                        provider = ProviderType.ARCHIVE_ORG,
                        query = query,
                    )
                )
            }
            override suspend fun resolveTrack(trackId: String): FsxResult<RemoteTrack> =
                FsxResult.Error("n/a", code = ErrorCode.FILE_NOT_FOUND)
            override suspend fun getStreamUrl(trackId: String): FsxResult<String> =
                FsxResult.Error("n/a", code = ErrorCode.FILE_NOT_FOUND)
            override suspend fun getDownloadUrl(trackId: String): FsxResult<String> =
                FsxResult.Error("n/a", code = ErrorCode.FILE_NOT_FOUND)
        }

        val slowExtractor = object : PermittedExtractionAdapter {
            override fun capabilityStatus(): ExtractionCapabilityStatus =
                ExtractionCapabilityStatus.Available("FSX Engine", "2025.11.12", isOperationalVerified = true)
            override suspend fun searchPermittedMedia(query: String, limit: Int): FsxResult<List<RemoteTrack>> {
                delay(240)
                return FsxResult.Success(
                    listOf(
                        sampleTrack(
                            id = "ext-ruposh",
                            title = "Ruposh",
                            artist = "Haroon Haroon",
                            provider = ProviderType.EXTRACTOR,
                            canDownload = false,
                            resolutionState = TrackResolutionState.UNINSPECTED_CANDIDATE,
                            extractorTargetUrl = "https://www.youtube.com/watch?v=abcdefghijk",
                        )
                    )
                )
            }
            override suspend fun resolvePermittedTrack(canonical: CanonicalRecording): FsxResult<List<RemoteTrack>> =
                FsxResult.Success(emptyList())
        }

        val engine = FsxPrecisionMusicEngine(
            registry = ProviderRegistry(listOf(slowArchive)),
            catalogSource = fastCatalog,
            extractionAdapter = slowExtractor,
        )

        val emissions = engine.discoverIncremental("Ruposh").toList()
        assertThat(emissions.size).isAtLeast(3)
        // First emission already has iTunes catalog result without waiting for Archive or yt-dlp
        assertThat(emissions.first().tracks.map { it.title }).contains("Ruposh")
        // Final emission keeps exact catalog hit AND uninspected extractor hit ranked above unrelated Archive item
        val finalTitles = emissions.last().tracks.map { it.title }
        assertThat(finalTitles.indexOf("Ruposh")).isLessThan(finalTitles.indexOf("Unrelated Recording 1940"))
    }

    @Test
    fun `matches uploader-only Cheques video without treating label uploader as artist rejection`() {
        val query = TrackQuery(title = "Cheques", artist = "Shubh", durationMs = 183_000L)
        val uploaderOnly = sampleTrack(
            id = "ext-cheques",
            title = "Cheques (Official Music Video)",
            artist = "",
            uploaderName = "Speed Records",
            metadataSource = "uploader_channel",
            provider = ProviderType.EXTRACTOR,
            duration = 184_000L,
            canDownload = false,
            resolutionState = TrackResolutionState.UNINSPECTED_CANDIDATE,
        )
        val evaluated = TrackMatcher.evaluate(query, uploaderOnly)
        assertThat(evaluated.confidence).isEqualTo(MatchConfidence.CANDIDATE_UNCERTAIN)
        assertThat(evaluated.reasons.any { it.contains("uploader-only", ignoreCase = true) }).isTrue()
    }

    @Test
    fun `rejects mismatched version variants like slowed reverb when searching studio Kalyani`() {
        val query = TrackQuery(title = "Kalyani", artist = "Test Artist", durationMs = 240_000L)
        val slowed = sampleTrack(
            id = "ext-kalyani-slowed",
            title = "Kalyani (Slowed + Reverb)",
            artist = "Test Artist",
            provider = ProviderType.EXTRACTOR,
            duration = 285_000L,
            canDownload = true,
            downloadUrl = "https://example.org/slow.m4a",
            resolutionState = TrackResolutionState.DOWNLOAD_READY,
        )
        val evaluated = TrackMatcher.evaluate(query, slowed)
        assertThat(evaluated.confidence).isEqualTo(MatchConfidence.REJECTED)
    }

    private fun sampleTrack(
        id: String,
        title: String,
        artist: String,
        provider: ProviderType,
        duration: Long? = 210_000L,
        canDownload: Boolean = false,
        canStream: Boolean = false,
        downloadUrl: String? = null,
        streamUrl: String? = null,
        extractorTargetUrl: String? = null,
        resolutionState: TrackResolutionState = TrackResolutionState.IDENTIFIED_METADATA_ONLY,
        uploaderName: String? = null,
        metadataSource: String? = null,
    ) = RemoteTrack(
        id = id,
        title = title,
        artist = artist,
        album = "Single",
        albumArtist = artist,
        artworkUrl = "https://example.org/art.jpg",
        duration = duration,
        year = 2024,
        genre = "Pop",
        isrc = null,
        externalUrl = extractorTargetUrl,
        provider = provider,
        canStream = canStream,
        canDownload = canDownload,
        streamUrl = streamUrl,
        downloadUrl = downloadUrl,
        quality = AudioQuality.HIGH,
        fileFormat = if (canDownload) "m4a" else null,
        attribution = provider.name,
        extractorTargetUrl = extractorTargetUrl,
        resolutionState = resolutionState,
        uploaderName = uploaderName,
        metadataSource = metadataSource,
    )
}
