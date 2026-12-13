package dev.renomerx.fsx.provider.spotifymeta

import com.google.common.truth.Truth.assertThat
import dev.renomerx.fsx.core.provider.ProviderType
import org.junit.jupiter.api.Test

class SpotifyEmbedParsingTest {

    @Test
    fun `parses Spotify embed NEXT_DATA with full artists, duration, release date, and artwork`() {
        val html = """
            <html><body>
            <script id="__NEXT_DATA__" type="application/json">
            {"props":{"pageProps":{"state":{"data":{"entity":{"type":"track","id":"4cOdK2wGLETKBW3PvgPWqT","title":"Never Gonna Give You Up","artists":[{"name":"Rick Astley"}],"releaseDate":{"isoString":"1987-11-12T00:00:00Z"},"duration":213560,"isExplicit":false,"audioPreview":{"url":"https://p.scdn.co/mp3-preview/abc"},"visualIdentity":{"image":[{"url":"https://image-cdn-ak.spotifycdn.com/image/small","maxWidth":300},{"url":"https://image-cdn-ak.spotifycdn.com/image/large","maxWidth":640}]}}}}}}}
            </script>
            </body></html>
        """.trimIndent()

        val provider = SpotifyMetadataProvider()
        val parsed = provider.parseEmbedHtml(
            cleanId = "4cOdK2wGLETKBW3PvgPWqT",
            canonicalUrl = "https://open.spotify.com/track/4cOdK2wGLETKBW3PvgPWqT",
            html = html,
        )

        assertThat(parsed).isNotNull()
        assertThat(parsed!!.title).isEqualTo("Never Gonna Give You Up")
        assertThat(parsed.artist).isEqualTo("Rick Astley")
        assertThat(parsed.duration).isEqualTo(213_560L)
        assertThat(parsed.year).isEqualTo(1987)
        assertThat(parsed.releaseDate).isEqualTo("1987-11-12")
        assertThat(parsed.artworkUrl).isEqualTo("https://image-cdn-ak.spotifycdn.com/image/large")
        assertThat(parsed.canDownload).isFalse()
        assertThat(parsed.canStream).isFalse()
        assertThat(parsed.provider).isEqualTo(ProviderType.SPOTIFY)
        provider.close()
    }
}
