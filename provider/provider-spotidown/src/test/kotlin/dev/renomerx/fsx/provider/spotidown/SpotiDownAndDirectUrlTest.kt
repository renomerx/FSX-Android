package dev.renomerx.fsx.provider.spotidown

import com.google.common.truth.Truth.assertThat
import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.provider.ExternalTrackIdentifier
import dev.renomerx.fsx.core.provider.ProviderAvailability
import dev.renomerx.fsx.core.provider.SpotiDownCandidateConfig
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class SpotiDownAndDirectUrlTest {

    @Test
    fun `HttpSpotiDownGateway rejects local private gateway URLs as unconfigured`() = runBlocking {
        val gw = HttpSpotiDownGateway(
            configProvider = {
                SpotiDownCandidateConfig(
                    enabled = true,
                    authorizedEndpointBaseUrl = "https://127.0.0.1:8080",
                )
            }
        )
        val avail = gw.checkAvailability(
            SpotiDownCandidateConfig(enabled = true, authorizedEndpointBaseUrl = "https://127.0.0.1:8080")
        )
        assertThat(avail).isInstanceOf(ProviderAvailability.Unconfigured::class.java)
        gw.close()
    }

    @Test
    fun `DirectAudioUrlProvider rejects non-HTTPS and local network URLs`() = runBlocking {
        val provider = DirectAudioUrlProvider()
        val httpRes = provider.resolveIdentifier(ExternalTrackIdentifier.DirectAudioUrl("http://cdn.example.com/song.mp3"))
        assertThat(httpRes).isInstanceOf(FsxResult.Error::class.java)
        assertThat((httpRes as FsxResult.Error).code).isEqualTo(ErrorCode.INVALID_URL)

        val localRes = provider.resolveIdentifier(ExternalTrackIdentifier.DirectAudioUrl("https://192.168.1.50/song.mp3"))
        assertThat(localRes).isInstanceOf(FsxResult.Error::class.java)
        assertThat((localRes as FsxResult.Error).code).isEqualTo(ErrorCode.INVALID_URL)
        provider.close()
    }
}
