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
    fun `Unicode TrackMatcher preserves Hindi, Punjabi, Urdu, and Bengali scripts`() {
        val hindiQuery = TrackQuery(title = "तुम ही हो", artist = "अरिजीत सिंह", durationMs = 262_000L)
        val hindiMatch = TrackMatcher.evaluate(hindiQuery, track(title = "तुम ही हो", artist = "अरिजीत सिंह", duration = 262_500L))
        assertThat(hindiMatch.confidence).isEqualTo(MatchConfidence.HIGH)

        val punjabiQuery = TrackQuery(title = "295", artist = "Sidhu Moose Wala")
        val punjabiAlias = TrackMatcher.evaluate(punjabiQuery, track(title = "295 (Official Audio)", artist = "Sidhu Moosewala"))
        assertThat(punjabiAlias.confidence).isEqualTo(MatchConfidence.HIGH)

        val urduQuery = TrackQuery(title = "آفرین آفرین", artist = "راحت فتح علی خان")
        val urduMatch = TrackMatcher.evaluate(urduQuery, track(title = "آفرین آفرین", artist = "راحت فتح علی خان"))
        assertThat(urduMatch.confidence).isEqualTo(MatchConfidence.HIGH)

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
    fun `SpotifyLinkParser extracts embedded share links and rejects invalid Spotify URLs`() {
        val shareText = "Check out this song on Spotify! https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT?si=xyz123"
        val parsed = SpotifyLinkParser.parseStrict(shareText)
        assertThat(parsed).isInstanceOf(FsxResult.Success::class.java)
        val id = (parsed as FsxResult.Success).data as ExternalTrackIdentifier.SpotifyTrack
        assertThat(id.trackId).isEqualTo("4cOdK2wGLETKBW3PvgPWqT")

        val badSpotify = SpotifyLinkParser.parseStrict("https://open.spotify.com/track/invalid")
        assertThat(badSpotify).isInstanceOf(FsxResult.Error::class.java)
        assertThat((badSpotify as FsxResult.Error).code).isEqualTo(ErrorCode.INVALID_LINK)

        val empty = SpotifyLinkParser.parseStrict("   ")
        assertThat((empty as FsxResult.Error).code).isEqualTo(ErrorCode.INVALID_QUERY)
    }

    @Test
    fun `SpotiDown challenge required state surfaces honestly and CompositeTrackResolver still returns metadata`() = runBlocking {
        val challengeGateway = object : SpotiDownGateway {
            override suspend fun checkAvailability(config: SpotiDownCandidateConfig) =
                ProviderAvailability.ChallengeRequired("Turnstile CAPTCHA gate active")

            override suspend fun resolveSpotifyTrackUrl(spotifyUrlOrId: String) =
                FsxResult.Error("Turnstile CAPTCHA gate active", code = ErrorCode.CHALLENGE_REQUIRED)

            override suspend fun fetchDownloadUrl(trackId: String) =
                FsxResult.Error("Turnstile CAPTCHA gate active", code = ErrorCode.CHALLENGE_REQUIRED)
        }

        val spotiDown = SpotiDownCandidateProvider(
            config = SpotiDownCandidateConfig(enabled = true, probePublicSiteWhenNoGateway = true),
            gateway = challengeGateway,
        )

        val spotifyMeta = object : AudioSourceProvider {
            override val providerType = ProviderType.SPOTIFY
            override val displayName = "Spotify"
            override val isConfigured = true
            override val supportsSearch = false
            override val supportsStream = false
            override val supportsDownload = false
            override val capabilities = ProviderCapabilities(setOf(ProviderCapability.LINK_RESOLUTION))
            override suspend fun availability() = ProviderAvailability.Available
            override suspend fun search(query: String, offset: Int, limit: Int) =
                FsxResult.Error("No search", code = ErrorCode.UNAUTHORIZED)
            override suspend fun resolveTrack(trackId: String) =
                FsxResult.Success(track(id = trackId, title = "Never Gonna Give You Up", artist = "Rick Astley", provider = ProviderType.SPOTIFY, canDownload = false))
            override suspend fun getStreamUrl(trackId: String) = FsxResult.Error("No", code = ErrorCode.UNSUPPORTED_TRACK)
            override suspend fun getDownloadUrl(trackId: String) = FsxResult.Error("No", code = ErrorCode.UNSUPPORTED_TRACK)
        }

        val resolver = CompositeTrackResolver(listOf(spotiDown, spotifyMeta))
        val result = resolver.search("https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT")

        assertThat(result.tracks).hasSize(1)
        assertThat(result.tracks.first().title).isEqualTo("Never Gonna Give You Up")
        assertThat(result.tracks.first().canDownload).isFalse()
        assertThat(result.providerErrors[ProviderType.SPOTIDOWN]?.code).isEqualTo(ErrorCode.CHALLENGE_REQUIRED)
    }
}
