package dev.renomerx.fsx.provider.archive

import com.google.common.truth.Truth.assertThat
import dev.renomerx.fsx.core.provider.AudioQuality
import dev.renomerx.fsx.core.provider.ProviderType
import org.junit.jupiter.api.Test

class InternetArchiveProviderTest {

    @Test
    fun `parses Archive metadata with multi-format FLAC and MP3 download options`() {
        val json = """
            {
              "metadata": {
                "title": "Cold EP",
                "creator": "Moodsaver",
                "year": "2020"
              },
              "files": [
                {
                  "name": "01_first_season.mp3",
                  "format": "VBR MP3",
                  "size": "7694336",
                  "length": "320.59",
                  "title": "First Season",
                  "artist": "Moodsaver",
                  "album": "Cold EP",
                  "track": "1/4"
                },
                {
                  "name": "01_first_season.flac",
                  "format": "Flac",
                  "size": "28000000",
                  "length": "05:21",
                  "title": "First Season",
                  "artist": "Moodsaver",
                  "album": "Cold EP"
                }
              ]
            }
        """.trimIndent()

        val provider = InternetArchiveProvider()
        val tracks = provider.parseItemMetadata("hc115", ArchiveDoc(identifier = "hc115"), json)
        assertThat(tracks).hasSize(1)
        val t = tracks.first()
        assertThat(t.provider).isEqualTo(ProviderType.ARCHIVE_ORG)
        assertThat(t.canDownload).isTrue()
        assertThat(t.title).isEqualTo("First Season")
        assertThat(t.artist).isEqualTo("Moodsaver")
        assertThat(t.album).isEqualTo("Cold EP")
        assertThat(t.year).isEqualTo(2020)
        assertThat(t.trackNumber).isEqualTo(1)
        assertThat(t.duration).isEqualTo(320_590L)
        assertThat(t.availableFormats).hasSize(2)
        assertThat(t.availableFormats.map { it.format }).containsExactly("flac", "mp3")
        assertThat(t.availableFormats.first().quality).isEqualTo(AudioQuality.LOSSLESS)
        assertThat(t.downloadUrl).isEqualTo("https://archive.org/download/hc115/01_first_season.mp3")
        provider.close()
    }
}
