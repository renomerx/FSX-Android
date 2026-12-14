package dev.renomerx.fsx.core.provider

import com.google.common.truth.Truth.assertThat
import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class Phase1AProviderTests {

    private fun track(
        id: String = "t1",
        title: String,
        artist: String,
        album: String? = null,
        duration: Long? = 220_000L,
        provider: ProviderType = ProviderType.ARCHIVE_ORG,
        canDownload: Boolean = true,
        explicit: Boolean = false,
        downloadUrl: String? = if (canDownload) "https://archive.org/download/test/$id.mp3" else null,
    ) = RemoteTrack(
        id = id,
        title = title,
        artist = artist,
        album = album,
        albumArtist = artist,
        artworkUrl = "https://archive.org/services/img/$id",
        duration = duration,
        year = 2023,
        genre = "Pop",
        isrc = null,
        externalUrl = "https://archive.org/details/$id",
        provider = provider,
        canStream = canDownload,
        canDownload = canDownload,
        streamUrl = downloadUrl,
        downloadUrl = downloadUrl,
        quality = AudioQuality.HIGH,
        fileFormat = "mp3",
        explicit = explicit,
        attribution = "Test",
    )

    @Test
    fun `Unicode TrackMatcher preserves Hindi, Punjabi, Urdu, and Bengali scripts and folds diacritics`() {
        val hindiQuery = TrackQuery(title = "तुम ही हो", artist = "अरिजीत सिंह", durationMs = 262_000L)
        val hindiMatch = TrackMatcher.evaluate(hindiQuery, track(title = "तुम ही हो", artist = "अरिजीत सिंह", duration = 262_500L))
        assertThat(hindiMatch.confidence).isEqualTo(MatchConfidence.HIGH)

        val punjabiQuery = TrackQuery(title = "295", artist = "Sidhu Moose Wala")
        val punjabiAlias = TrackMatcher.evaluate(punjabiQuery, track(title = "295 (Official Audio)", artist = "Sidhu Moosewala"))
        assertThat(punjabiAlias.confidence).isEqualTo(MatchConfidence.HIGH)

        val latinAccentQuery = TrackQuery(title = "Deja Vu", artist = "Beyonce")
        val latinAccentCand = track(title = "Déjà Vu", artist = "Beyoncé")
        assertThat(TrackMatcher.evaluate(latinAccentQuery, latinAccentCand).confidence).isEqualTo(MatchConfidence.HIGH)

        val bengaliQuery = TrackQuery(title = "তুমি রবে নীরবে", artist = "রবীন্দ্রনাথ ঠাকুর")
        val bengaliMatch = TrackMatcher.evaluate(bengaliQuery, track(title = "তুমি রবে নীরবে", artist = "রবীন্দ্রনাথ ঠাকুর"))
        assertThat(bengaliMatch.confidence).isEqualTo(MatchConfidence.HIGH)
    }

    @Test
    fun `TrackMatcher differentiates clean vs explicit and separates uncertain matches`() {
        val cleanQuery = TrackQuery(title = "Starboy (Clean)", artist = "The Weeknd", durationMs = 230_000L, preferExplicit = false)
        val explicitCandidate = track(title = "Starboy", artist = "The Weeknd", duration = 230_000L, explicit = true)
        val result = TrackMatcher.evaluate(cleanQuery, explicitCandidate)
        assertThat(result.confidence).isEqualTo(MatchConfidence.CANDIDATE_UNCERTAIN)

        val remasteredQuery = TrackQuery(title = "Dreams", artist = "Fleetwood Mac", durationMs = 257_000L)
        val remastered = track(title = "Dreams - 2004 Remaster", artist = "Fleetwood Mac", duration = 257_000L)
        val remResult = TrackMatcher.evaluate(remasteredQuery, remastered)
        assertThat(remResult.confidence).isNotEqualTo(MatchConfidence.REJECTED)
        assertThat(remResult.candidate.recordingVersion).isEqualTo("Remastered")
    }

    @Test
    fun `UniversalInputResolver separates title and artist hints cleanly`() {
        val parsed = UniversalInputResolver.classify("  Tum Hi Ho - Arijit Singh  ")
        assertThat(parsed).isInstanceOf(FsxResult.Success::class.java)
        val p = (parsed as FsxResult.Success).data
        assertThat(p.raw).isEqualTo("  Tum Hi Ho - Arijit Singh  ")
        assertThat(p.titleHint).isEqualTo("Tum Hi Ho")
        assertThat(p.artistHint).isEqualTo("Arijit Singh")

        val badSpotify = SpotifyLinkParser.parseStrict("https://open.spotify.com/track/invalid")
        assertThat(badSpotify).isInstanceOf(FsxResult.Error::class.java)
        assertThat((badSpotify as FsxResult.Error).code).isEqualTo(ErrorCode.INVALID_LINK)

        val empty = SpotifyLinkParser.parseStrict("   ")
        assertThat((empty as FsxResult.Error).code).isEqualTo(ErrorCode.INVALID_QUERY)
    }

    @Test
    fun `Precision Engine coordinates Spotify link identification with internal catalog enrichment and Archive match`() = runBlocking {
        val spotifyId = "4cOdK2wGLETKBW3PvgPWqT"
        val spotifyMock = object : AudioSourceProvider {
            override val providerType = ProviderType.SPOTIFY
            override val displayName = "Spotify"
            override val isConfigured = true
            override val supportsSearch = false
            override val supportsStream = false
            override val supportsDownload = false
            override val capabilities = ProviderCapabilities(setOf(ProviderCapability.LINK_RESOLUTION))
            override suspend fun availability() = ProviderAvailability.Available
            override suspend fun search(query: String, offset: Int, limit: Int) =
                FsxResult.Error("Unsupported", code = ErrorCode.UNSUPPORTED_TRACK)
            override suspend fun resolveTrack(trackId: String) = FsxResult.Success(
                track(
                    id = spotifyId,
                    title = "Never Gonna Give You Up",
                    artist = "Rick Astley",
                    album = null,
                    provider = ProviderType.SPOTIFY,
                    canDownload = false,
                ).copy(spotifyTrackId = spotifyId)
            )
            override suspend fun getStreamUrl(trackId: String) = FsxResult.Error("No", code = ErrorCode.UNSUPPORTED_TRACK)
            override suspend fun getDownloadUrl(trackId: String) = FsxResult.Error("No", code = ErrorCode.UNSUPPORTED_TRACK)
        }

        val catalogMock = object : CatalogMetadataSource {
            override val sourceName = "iTunes Catalog"
            override suspend fun searchCatalog(query: String, limit: Int) = FsxResult.Success(
                listOf(
                    track(
                        id = "cat-1",
                        title = "Never Gonna Give You Up",
                        artist = "Rick Astley",
                        album = "Whenever You Need Somebody",
                        duration = 213_000L,
                        provider = ProviderType.ITUNES_CATALOG,
                        canDownload = false,
                    ).copy(itunesTrackId = "1440933849", trackNumber = 1, genre = "Pop")
                )
            )
            override suspend fun lookupById(catalogTrackId: String) = FsxResult.Error("Unused")
        }

        val archiveMock = object : AudioSourceProvider {
            override val providerType = ProviderType.ARCHIVE_ORG
            override val displayName = "Archive.org"
            override val isConfigured = true
            override val supportsSearch = true
            override val supportsStream = true
            override val supportsDownload = true
            override val capabilities = ProviderCapabilities(setOf(ProviderCapability.SEARCH_TRACKS, ProviderCapability.DOWNLOAD))
            override suspend fun availability() = ProviderAvailability.Available
            override suspend fun search(query: String, offset: Int, limit: Int) = FsxResult.Success(
                RemoteSearchResults(
                    tracks = listOf(
                        track(
                            id = "arch-1",
                            title = "Never Gonna Give You Up",
                            artist = "Rick Astley",
                            duration = 213_500L,
                            provider = ProviderType.ARCHIVE_ORG,
                            canDownload = true,
                        )
                    ),
                    provider = ProviderType.ARCHIVE_ORG,
                    query = query,
                )
            )
            override suspend fun resolveTrack(trackId: String) = FsxResult.Error("Unused")
            override suspend fun getStreamUrl(trackId: String) = FsxResult.Error("Unused")
            override suspend fun getDownloadUrl(trackId: String) = FsxResult.Success("https://archive.org/download/test/a1.mp3")
        }

        val engine = FsxPrecisionMusicEngine(
            registry = ProviderRegistry(listOf(spotifyMock, archiveMock)),
            catalogSource = catalogMock,
        )
        val res = engine.discover("https://open.spotify.com/track/$spotifyId")

        assertThat(res.tracks.any { it.provider == ProviderType.ARCHIVE_ORG && it.canDownload }).isTrue()
        assertThat(res.resolvedLink?.primaryTrack?.album).isEqualTo("Whenever You Need Somebody")
        assertThat(res.resolvedLink?.primaryTrack?.genre).isEqualTo("Pop")
    }
}
