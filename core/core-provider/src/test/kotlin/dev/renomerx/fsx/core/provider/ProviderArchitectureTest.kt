package dev.renomerx.fsx.core.provider

import com.google.common.truth.Truth.assertThat
import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class ProviderArchitectureTest {

    private fun sampleTrack(
        id: String = "t1",
        title: String = "Midnight City",
        artist: String = "M83",
        album: String? = "Hurry Up, We're Dreaming",
        duration: Long? = 243_000L,
        isrc: String? = null,
        provider: ProviderType = ProviderType.ARCHIVE_ORG,
        canDownload: Boolean = true,
        downloadUrl: String? = if (canDownload) "https://cdn.example.com/track.mp3" else null,
    ) = RemoteTrack(
        id = id,
        title = title,
        artist = artist,
        album = album,
        albumArtist = artist,
        artworkUrl = "https://cdn.example.com/cover.jpg",
        duration = duration,
        year = 2011,
        genre = "Synthpop",
        isrc = isrc,
        externalUrl = "https://example.com/$id",
        provider = provider,
        canStream = canDownload,
        canDownload = canDownload,
        streamUrl = downloadUrl,
        downloadUrl = downloadUrl,
        quality = AudioQuality.HIGH,
        fileFormat = "mp3",
        attribution = "Test Attribution",
    )

    private class FakeMusicProvider(
        override val providerType: ProviderType,
        override val displayName: String,
        override val isConfigured: Boolean = true,
        override val supportsSearch: Boolean = true,
        override val supportsStream: Boolean = true,
        override val supportsDownload: Boolean = true,
        override val capabilities: ProviderCapabilities = ProviderCapabilities(
            setOf(
                ProviderCapability.SEARCH_TRACKS,
                ProviderCapability.DOWNLOAD,
                ProviderCapability.LINK_RESOLUTION,
            )
        ),
        private val searchHandler: suspend (String) -> FsxResult<RemoteSearchResults> = {
            FsxResult.Success(RemoteSearchResults(provider = providerType, query = it))
        },
        private val idHandler: suspend (ExternalTrackIdentifier) -> FsxResult<RemoteTrack> = {
            FsxResult.Error("Not found", code = ErrorCode.FILE_NOT_FOUND)
        },
    ) : AudioSourceProvider {
        override suspend fun availability(): ProviderAvailability =
            if (isConfigured) ProviderAvailability.Available
            else ProviderAvailability.Unconfigured("Missing credentials")

        override suspend fun resolveIdentifier(identifier: ExternalTrackIdentifier): FsxResult<RemoteTrack> =
            idHandler(identifier)

        override suspend fun search(query: String, offset: Int, limit: Int): FsxResult<RemoteSearchResults> =
            searchHandler(query)

        override suspend fun resolveTrack(trackId: String): FsxResult<RemoteTrack> =
            FsxResult.Error("Unused", code = ErrorCode.UNSUPPORTED_TRACK)

        override suspend fun getStreamUrl(trackId: String): FsxResult<String> =
            FsxResult.Error("Unused", code = ErrorCode.UNSUPPORTED_TRACK)

        override suspend fun getDownloadUrl(trackId: String): FsxResult<String> =
            FsxResult.Error("Unused", code = ErrorCode.UNSUPPORTED_TRACK)
    }

    @Nested
    inner class SpotifyLinkParserTests {
        @Test
        fun `parses canonical intl short-link and URI formats`() {
            val url1 = SpotifyLinkParser.parse("https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT?si=abc123")
            val url2 = SpotifyLinkParser.parse("https://open.spotify.com/intl-de/track/4cOdK2wGLETKBW3PvgPWqT")
            val uri = SpotifyLinkParser.parse("spotify:track:4cOdK2wGLETKBW3PvgPWqT")
            val shortLink = SpotifyLinkParser.parse("https://spotify.link/abc123XYZ")

            assertThat(url1).isInstanceOf(ExternalTrackIdentifier.SpotifyTrack::class.java)
            assertThat((url1 as ExternalTrackIdentifier.SpotifyTrack).trackId).isEqualTo("4cOdK2wGLETKBW3PvgPWqT")
            assertThat((url2 as ExternalTrackIdentifier.SpotifyTrack).trackId).isEqualTo("4cOdK2wGLETKBW3PvgPWqT")
            assertThat((uri as ExternalTrackIdentifier.SpotifyTrack).trackId).isEqualTo("4cOdK2wGLETKBW3PvgPWqT")
            assertThat(shortLink).isInstanceOf(ExternalTrackIdentifier.SpotifyShortLink::class.java)
        }

        @Test
        fun `parses playlist and album URLs plus ISRC and rejects invalid IDs`() {
            val playlist = SpotifyLinkParser.parse("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M")
            val isrc = SpotifyLinkParser.parse("isrc:USRC17607839")
            val malformed = SpotifyLinkParser.parse("https://open.spotify.com/track/not_a_valid_id")

            assertThat(playlist).isInstanceOf(ExternalTrackIdentifier.SpotifyPlaylist::class.java)
            assertThat((isrc as ExternalTrackIdentifier.Isrc).code).isEqualTo("USRC17607839")
            assertThat(malformed).isNull()
        }
    }

    @Nested
    inner class TrackMatcherTests {
        @Test
        fun `matches exact ISRC as EXACT_ISRC and rejects conflicting ISRC`() {
            val query = TrackQuery(title = "Song", artist = "Artist", isrc = "USRC17607839")
            val exact = TrackMatcher.evaluate(query, sampleTrack(isrc = "usrc17607839"))
            val wrong = TrackMatcher.evaluate(query, sampleTrack(isrc = "GBAYE0601498"))

            assertThat(exact.confidence).isEqualTo(MatchConfidence.EXACT_ISRC)
            assertThat(exact.score).isEqualTo(1.0f)
            assertThat(wrong.confidence).isEqualTo(MatchConfidence.REJECTED)
        }

        @Test
        fun `rejects 30s preview clips and unexpected remix live cover slowed versions`() {
            val query = TrackQuery(title = "Midnight City", artist = "M83", durationMs = 243_000L)
            val previewFlagged = sampleTrack(title = "Midnight City", artist = "M83", duration = 29_000L).copy(isPreviewOnly = true)
            val previewLength = sampleTrack(title = "Midnight City", artist = "M83", duration = 30_000L)
            val remix = sampleTrack(title = "Midnight City (Slowed + Reverb Remix)", artist = "M83")
            val live = sampleTrack(title = "Midnight City (Live at Coachella)", artist = "M83")
            val karaoke = sampleTrack(title = "Midnight City (Karaoke Instrumental)", artist = "Cover Band")
            val official = sampleTrack(title = "Midnight City (Official Audio)", artist = "M83", duration = 244_000L)

            assertThat(TrackMatcher.evaluate(query, previewFlagged).confidence).isEqualTo(MatchConfidence.REJECTED)
            assertThat(TrackMatcher.evaluate(query, previewLength).confidence).isEqualTo(MatchConfidence.REJECTED)
            assertThat(TrackMatcher.evaluate(query, remix).confidence).isEqualTo(MatchConfidence.REJECTED)
            assertThat(TrackMatcher.evaluate(query, live).confidence).isEqualTo(MatchConfidence.REJECTED)
            assertThat(TrackMatcher.evaluate(query, karaoke).confidence).isEqualTo(MatchConfidence.REJECTED)
            assertThat(TrackMatcher.evaluate(query, official).confidence).isEqualTo(MatchConfidence.HIGH)
        }

        @Test
        fun `flags large duration divergence as CANDIDATE_UNCERTAIN`() {
            val query = TrackQuery(title = "Midnight City", artist = "M83", durationMs = 243_000L)
            val longSnippet = sampleTrack(title = "Midnight City", artist = "M83", duration = 60_000L)

            val result = TrackMatcher.evaluate(query, longSnippet)
            assertThat(result.confidence).isEqualTo(MatchConfidence.CANDIDATE_UNCERTAIN)
        }
    }

    @Nested
    inner class RegistryAndPrecisionEngineTests {
        @Test
        fun `respects priority ordering enablement and failure cooldown`() = runBlocking {
            var now = 1_000L
            val archive = FakeMusicProvider(ProviderType.ARCHIVE_ORG, "Archive.org")
            val jamendo = FakeMusicProvider(ProviderType.JAMENDO, "Jamendo")

            val registry = ProviderRegistry(
                providers = listOf(jamendo, archive),
                initialPriorityOrder = listOf(ProviderType.ARCHIVE_ORG, ProviderType.JAMENDO),
                clockMs = { now },
            )

            assertThat(registry.resolveDownloadProviders().map { it.providerType })
                .containsExactly(ProviderType.ARCHIVE_ORG, ProviderType.JAMENDO)
                .inOrder()

            registry.setProviderEnabled(ProviderType.ARCHIVE_ORG, false)
            assertThat(registry.resolveDownloadProviders().map { it.providerType })
                .containsExactly(ProviderType.JAMENDO)

            registry.setProviderEnabled(ProviderType.ARCHIVE_ORG, true)
            registry.reportFailure(ProviderType.JAMENDO, ErrorCode.RATE_LIMITED, "429", retryAfterSeconds = 30)
            val jAvailability = registry.getAvailability(ProviderType.JAMENDO)
            assertThat(jAvailability).isInstanceOf(ProviderAvailability.RateLimited::class.java)

            now += 31_000L
            assertThat(registry.getAvailability(ProviderType.JAMENDO)).isEqualTo(ProviderAvailability.Available)
        }

        @Test
        fun `Precision Engine isolates failing provider and falls back to working open source`() = runBlocking {
            val brokenProvider = FakeMusicProvider(
                providerType = ProviderType.JAMENDO,
                displayName = "Broken",
                searchHandler = { FsxResult.Error("Service down", code = ErrorCode.PROVIDER_UNAVAILABLE) },
            )
            val workingProvider = FakeMusicProvider(
                providerType = ProviderType.ARCHIVE_ORG,
                displayName = "Archive.org",
                searchHandler = {
                    FsxResult.Success(
                        RemoteSearchResults(
                            tracks = listOf(sampleTrack(id = "a1", provider = ProviderType.ARCHIVE_ORG)),
                            provider = ProviderType.ARCHIVE_ORG,
                            query = it,
                        )
                    )
                },
            )
            val engine = FsxPrecisionMusicEngine(ProviderRegistry(listOf(brokenProvider, workingProvider)))
            val result = engine.discover("Midnight City")

            assertThat(result.tracks).hasSize(1)
            assertThat(result.tracks.first().id).isEqualTo("a1")
            assertThat(result.providerErrors).containsKey(ProviderType.JAMENDO)
        }

        @Test
        fun `TypeTube direct audio provider enters discovery and user initiated download routing`() = runBlocking {
            val typeTubeProvider = FakeMusicProvider(
                providerType = ProviderType.TYPE_TUBE,
                displayName = "TypeTube (experimental)",
                supportsStream = true,
                supportsDownload = true,
                capabilities = ProviderCapabilities(setOf(
                    ProviderCapability.SEARCH_TRACKS,
                    ProviderCapability.STREAM,
                    ProviderCapability.DOWNLOAD,
                )),
                searchHandler = { query ->
                    val track = sampleTrack(
                        id = "typetube:youtube-music:123",
                        title = "Midnight City",
                        artist = "M83",
                        provider = ProviderType.TYPE_TUBE,
                        canDownload = true,
                        downloadUrl = "https://cdn.example.com/stream",
                    ).copy(
                        canStream = true,
                        streamUrl = "https://cdn.example.com/stream",
                        supportsOnlinePlayback = true,
                        resolutionState = TrackResolutionState.DOWNLOAD_READY,
                    )
                    FsxResult.Success(RemoteSearchResults(listOf(track), provider = ProviderType.TYPE_TUBE, query = query))
                },
            )
            val archive = FakeMusicProvider(ProviderType.ARCHIVE_ORG, "Archive.org")
            val registry = ProviderRegistry(listOf(archive, typeTubeProvider))
            val engine = FsxPrecisionMusicEngine(registry)

            assertThat(registry.priorityRank(ProviderType.TYPE_TUBE))
                .isLessThan(registry.priorityRank(ProviderType.ARCHIVE_ORG))
            val discovered = engine.discover("Midnight City")
            assertThat(discovered.tracks.map { it.provider }).contains(ProviderType.TYPE_TUBE)
            assertThat(registry.resolveDownloadProviders().map { it.providerType })
                .contains(ProviderType.TYPE_TUBE)
        }

        @Test
        fun `legacy SPOTIDOWN preference migrates cleanly to FSX_PRECISION`() {
            assertThat(ProviderType.fromStoredName("SPOTIDOWN")).isEqualTo(ProviderType.FSX_PRECISION)
            assertThat(ProviderType.fromStoredName("ITUNES")).isEqualTo(ProviderType.ITUNES_CATALOG)
            assertThat(NoBundledExtractionRuntime.capabilityStatus())
                .isInstanceOf(ExtractionCapabilityStatus.Unavailable::class.java)
        }

        @Test
        fun `SupportedMediaUrl routes YouTube and SoundCloud links into extractor adapter rather than direct audio`() = runBlocking {
            val ytUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
            val classified = SpotifyLinkParser.parse(ytUrl)
            assertThat(classified).isInstanceOf(ExternalTrackIdentifier.SupportedMediaUrl::class.java)
            assertThat((classified as ExternalTrackIdentifier.SupportedMediaUrl).platform).isEqualTo("YouTube")

            val fakeExtractor = object : PermittedExtractionAdapter {
                override fun capabilityStatus() = ExtractionCapabilityStatus.Available("yt-dlp", "2026.01.01")
                override suspend fun resolvePermittedTrack(canonical: CanonicalRecording) = FsxResult.Success(emptyList<RemoteTrack>())
                override suspend fun resolveMediaUrl(url: String) = FsxResult.Success(
                    sampleTrack(id = "ytdlp:dQw4w9WgXcQ", provider = ProviderType.EXTRACTOR).copy(
                        title = "Never Gonna Give You Up",
                        artist = "Rick Astley",
                        canStream = true,
                        canDownload = true,
                        supportsOnlinePlayback = true,
                        extractorTargetUrl = url,
                        sourcePlatform = "YouTube",
                        resolutionState = TrackResolutionState.DOWNLOAD_READY,
                    )
                )
            }
            val engine = FsxPrecisionMusicEngine(
                registry = ProviderRegistry(emptyList()),
                extractionAdapter = fakeExtractor,
            )
            val res = engine.discover(ytUrl)
            assertThat(res.tracks).hasSize(1)
            assertThat(res.tracks.first().provider).isEqualTo(ProviderType.EXTRACTOR)
            assertThat(res.tracks.first().supportsOnlinePlayback).isTrue()
            assertThat(res.resolvedLink?.authorizedDownloadCandidates).hasSize(1)
        }
    }
}
