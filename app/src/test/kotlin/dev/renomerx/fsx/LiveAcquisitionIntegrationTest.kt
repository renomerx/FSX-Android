package dev.renomerx.fsx

import com.google.common.truth.Truth.assertThat
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.provider.CompositeTrackResolver
import dev.renomerx.fsx.core.provider.FsxEngineMode
import dev.renomerx.fsx.core.provider.ProviderRegistry
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.scanner.download.AudioFormatValidator
import dev.renomerx.fsx.core.scanner.metadata.AudioMetadataEngine
import dev.renomerx.fsx.core.scanner.metadata.AudioProcessingEngine
import dev.renomerx.fsx.core.scanner.metadata.AudioProcessingMode
import dev.renomerx.fsx.core.scanner.metadata.AudioTagData
import dev.renomerx.fsx.core.scanner.metadata.EmbeddedArtwork
import dev.renomerx.fsx.core.scanner.metadata.MetadataMerger
import dev.renomerx.fsx.provider.archive.InternetArchiveProvider
import dev.renomerx.fsx.provider.direct.DirectAudioUrlProvider
import dev.renomerx.fsx.provider.itunes.ItunesMetadataProvider
import dev.renomerx.fsx.provider.jamendo.JamendoProvider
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
    fun `live end-to-end Precision Engine Spotify link, Unicode search, Archive download, and metadata verification`() = runBlocking {
        val spotify = SpotifyMetadataProvider()
        val itunesCatalog = ItunesMetadataProvider()
        val archive = InternetArchiveProvider()
        val jamendo = JamendoProvider()
        val direct = DirectAudioUrlProvider()

        val registry = ProviderRegistry(listOf(spotify, archive, jamendo, direct))
        val resolver = CompositeTrackResolver(registry = registry, catalogSource = itunesCatalog)

        // 1. Live Spotify link identification + internal iTunes catalog enrichment (no preview leaked)
        val spotifyResult = resolver.search("https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT")
        assertThat(spotifyResult.tracks).isNotEmpty()
        val identified = spotifyResult.tracks.first()
        assertThat(identified.title).contains("Never Gonna Give You Up")
        assertThat(identified.artist).contains("Rick Astley")
        assertThat(identified.artworkUrl).startsWith("https://")
        assertThat(identified.previewUrl).isNull()
        assertThat(identified.isPreviewOnly).isFalse()

        // 2. Live multilingual Unicode query preservation + multi-word Hindi catalog search
        val unicodeSearch = resolver.search("तुम ही हो")
        assertThat(unicodeSearch.tracks).isNotEmpty()
        assertThat(unicodeSearch.tracks.first().previewUrl).isNull()

        val hindiSearch = resolver.search("Tum Hi Ho Arijit Singh")
        assertThat(hindiSearch.tracks).isNotEmpty()
        assertThat(hindiSearch.tracks.first().artist).contains("Arijit")
        val catalogTracks = hindiSearch.tracks.filter { it.provider == ProviderType.ITUNES_CATALOG }
        assertThat(catalogTracks).isNotEmpty()
        catalogTracks.forEach { catTrack ->
            assertThat(catTrack.canDownload).isFalse()
            assertThat(catTrack.previewUrl).isNull()
            assertThat(catTrack.isPreviewOnly).isFalse()
        }

        // 3. Live Internet Archive search + HTTPS audio download + validation + processing + tagging + re-verification
        val archiveSearch = resolver.search(
            query = "kevin macleod ice flow",
            providerFilter = listOf(ProviderType.ARCHIVE_ORG),
            mode = FsxEngineMode.ARCHIVE_ORG_ONLY,
        )
        assertThat(archiveSearch.tracks).isNotEmpty()
        val dlTrack = archiveSearch.tracks.first { it.canDownload && !it.downloadUrl.isNullOrBlank() }
        val dlUrl = dlTrack.downloadUrl!!
        assertThat(dlUrl).startsWith("https://")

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

        val procRes = AudioProcessingEngine.processAudio(
            jobId = "live-1",
            inputFile = tempAudio,
            inputExtension = fmt.extension,
            inputMimeType = fmt.mimeType,
            mode = AudioProcessingMode.PreserveOriginal,
        )
        assertThat(procRes).isInstanceOf(FsxResult.Success::class.java)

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

        spotify.close()
        itunesCatalog.close()
        archive.close()
        jamendo.close()
        direct.close()
    }
}
