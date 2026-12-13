package dev.renomerx.fsx

import com.google.common.truth.Truth.assertThat
import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.provider.CompositeTrackResolver
import dev.renomerx.fsx.core.provider.ProviderAvailability
import dev.renomerx.fsx.core.provider.ProviderRegistry
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.provider.SpotiDownCandidateConfig
import dev.renomerx.fsx.core.provider.SpotiDownCandidateProvider
import dev.renomerx.fsx.core.scanner.download.AudioFormatValidator
import dev.renomerx.fsx.core.scanner.metadata.AudioMetadataEngine
import dev.renomerx.fsx.core.scanner.metadata.AudioTagData
import dev.renomerx.fsx.core.scanner.metadata.EmbeddedArtwork
import dev.renomerx.fsx.core.scanner.metadata.MetadataMerger
import dev.renomerx.fsx.provider.archive.InternetArchiveProvider
import dev.renomerx.fsx.provider.itunes.ItunesMetadataProvider
import dev.renomerx.fsx.provider.jamendo.JamendoProvider
import dev.renomerx.fsx.provider.spotidown.DirectAudioUrlProvider
import dev.renomerx.fsx.provider.spotidown.HttpSpotiDownGateway
import dev.renomerx.fsx.provider.spotifymeta.SpotifyMetadataProvider
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfSystemProperty
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

class LiveAcquisitionIntegrationTest {

    @TempDir
    lateinit var tempDir: File

    @Test
    @EnabledIfSystemProperty(named = "fsx.live.tests", matches = "true")
    fun `live end-to-end Spotify link resolution, multilingual search, SpotiDown challenge detection, and real Archive download`() = runBlocking {
        val spotiDownGateway = HttpSpotiDownGateway {
            SpotiDownCandidateConfig(enabled = true, probePublicSiteWhenNoGateway = true)
        }
        val spotiDown = SpotiDownCandidateProvider(
            configProvider = { SpotiDownCandidateConfig(enabled = true, probePublicSiteWhenNoGateway = true) },
            gateway = spotiDownGateway,
        )
        val spotify = SpotifyMetadataProvider()
        val itunes = ItunesMetadataProvider()
        val archive = InternetArchiveProvider()
        val jamendo = JamendoProvider()
        val direct = DirectAudioUrlProvider()

        val registry = ProviderRegistry(listOf(spotiDown, spotify, archive, jamendo, itunes, direct))
        val resolver = CompositeTrackResolver(registry)

        // 1. SpotiDown public probe honestly detects Turnstile challenge without bypassing
        val sdAvail = spotiDown.availability()
        assertThat(sdAvail).isInstanceOf(ProviderAvailability.ChallengeRequired::class.java)

        // 2. Live Spotify link identification + iTunes enrichment
        val spotifyResult = resolver.search("https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT")
        assertThat(spotifyResult.tracks).isNotEmpty()
        val identified = spotifyResult.tracks.first()
        assertThat(identified.title).contains("Never Gonna Give You Up")
        assertThat(identified.artist).contains("Rick Astley")
        assertThat(identified.artworkUrl).startsWith("https://")
        assertThat(spotifyResult.providerErrors[ProviderType.SPOTIDOWN]?.code).isEqualTo(ErrorCode.CHALLENGE_REQUIRED)

        // 3. Live multilingual title search (Hindi Unicode) via iTunes catalog
        val hindiSearch = resolver.search("तुम ही हो Arijit Singh", listOf(ProviderType.ITUNES))
        assertThat(hindiSearch.tracks).isNotEmpty()
        assertThat(hindiSearch.tracks.first().artist).contains("Arijit")

        // 4. Live Internet Archive search + real HTTPS audio download + validation + tagging + re-verification
        val archiveSearch = resolver.search("kevin macleod ice flow", listOf(ProviderType.ARCHIVE_ORG))
        assertThat(archiveSearch.tracks).isNotEmpty()
        val dlTrack = archiveSearch.tracks.first { it.canDownload && !it.downloadUrl.isNullOrBlank() }
        val dlUrl = dlTrack.downloadUrl!!
        assertThat(dlUrl).startsWith("https://")

        // Stream first 256 KB or full small track to verify genuine audio bytes & container tagging
        val tempAudio = File(tempDir, "live_track.${dlTrack.fileFormat ?: "mp3"}")
        val conn = (URL(dlUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("Range", "bytes=0-262143")
        }
        conn.inputStream.use { input ->
            tempAudio.outputStream().use { out -> input.copyTo(out) }
        }
        assertThat(tempAudio.length()).isGreaterThan(1024L)

        val validated = AudioFormatValidator.inspectFile(tempAudio, conn.contentType, dlUrl)
        assertThat(validated).isInstanceOf(FsxResult.Success::class.java)
        val fmt = (validated as FsxResult.Success).data

        // Fetch cover artwork if available
        var artBytes: ByteArray? = null
        dlTrack.artworkUrl?.let { artUrl ->
            runCatching {
                val artConn = (URL(artUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 10_000
                }
                artBytes = artConn.inputStream.use { it.readBytes() }
            }
        }

        val inspectedBefore = AudioMetadataEngine.inspectFile(tempAudio, fmt.extension)
        val (mergedTags, _) = MetadataMerger.merge(
            existing = inspectedBefore.tags,
            provider = AudioTagData(
                title = dlTrack.title,
                artist = dlTrack.artist,
                album = dlTrack.album,
                year = dlTrack.year,
                artwork = artBytes?.let { EmbeddedArtwork(it, "image/jpeg") },
            ),
            providerLabel = dlTrack.provider.name,
        )
        val wrote = AudioMetadataEngine.writeTagsAndVerify(tempAudio, fmt.extension, mergedTags)
        assertThat(wrote).isTrue()

        val reInspected = AudioMetadataEngine.inspectFile(tempAudio, fmt.extension)
        assertThat(reInspected.tags.title).isEqualTo(dlTrack.title)
        assertThat(reInspected.tags.artist).isEqualTo(dlTrack.artist)
        assertThat(reInspected.technical.isPlayableStream).isTrue()

        spotiDownGateway.close()
        spotify.close()
        itunes.close()
        archive.close()
        jamendo.close()
        direct.close()
    }
}
