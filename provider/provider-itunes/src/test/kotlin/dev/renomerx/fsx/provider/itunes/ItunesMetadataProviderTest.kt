package dev.renomerx.fsx.provider.itunes

import com.google.common.truth.Truth.assertThat
import dev.renomerx.fsx.core.provider.ProviderType
import org.junit.jupiter.api.Test

class ItunesMetadataProviderTest {

    @Test
    fun `parses multilingual catalog JSON with 600x600 artwork and excludes preview audio completely`() {
        val json = """
            {
              "resultCount": 1,
              "results": [
                {
                  "trackId": 123456,
                  "trackName": "तुम ही हो",
                  "artistName": "Arijit Singh",
                  "collectionName": "Aashiqui 2",
                  "collectionArtistName": "Mithoon & Arijit Singh",
                  "artworkUrl100": "https://is1-ssl.mzstatic.com/image/thumb/100x100bb.jpg",
                  "previewUrl": "https://audio-ssl.itunes.apple.com/preview.m4a",
                  "trackViewUrl": "https://music.apple.com/track/123456",
                  "releaseDate": "2013-04-06T07:00:00Z",
                  "trackExplicitness": "notExplicit",
                  "discNumber": 1,
                  "trackNumber": 1,
                  "trackTimeMillis": 262000,
                  "primaryGenreName": "Bollywood"
                }
              ]
            }
        """.trimIndent()

        val provider = ItunesMetadataProvider()
        val tracks = provider.parseSearchResponseJson(json)
        assertThat(tracks).hasSize(1)
        val t = tracks.first()
        assertThat(t.title).isEqualTo("तुम ही हो")
        assertThat(t.artist).isEqualTo("Arijit Singh")
        assertThat(t.album).isEqualTo("Aashiqui 2")
        assertThat(t.albumArtist).isEqualTo("Mithoon & Arijit Singh")
        assertThat(t.year).isEqualTo(2013)
        assertThat(t.genre).isEqualTo("Bollywood")
        assertThat(t.trackNumber).isEqualTo(1)
        assertThat(t.itunesTrackId).isEqualTo("123456")
        assertThat(t.artworkUrl).isEqualTo("https://is1-ssl.mzstatic.com/image/thumb/600x600bb.jpg")
        assertThat(t.previewUrl).isNull()
        assertThat(t.streamUrl).isNull()
        assertThat(t.downloadUrl).isNull()
        assertThat(t.canDownload).isFalse()
        assertThat(t.canStream).isFalse()
        assertThat(t.provider).isEqualTo(ProviderType.ITUNES_CATALOG)
        provider.close()
    }
}
