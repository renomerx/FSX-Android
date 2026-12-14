package dev.renomerx.fsx.provider.direct

import com.google.common.truth.Truth.assertThat
import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.provider.ExternalTrackIdentifier
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class DirectAudioUrlProviderTest {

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
