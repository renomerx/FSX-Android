package dev.renomerx.fsx.core.scanner.download

import com.google.common.truth.Truth.assertThat
import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

class DownloadHardeningTest {

    @Nested
    inner class UrlValidation {
        @Test
        fun `accepts clean HTTPS URLs and rejects HTTP local IPs and userinfo`() {
            assertThat(UrlSecurityValidator.validate("https://prod.jamendo.com/download/track.mp3"))
                .isInstanceOf(FsxResult.Success::class.java)

            val cleartext = UrlSecurityValidator.validate("http://prod.jamendo.com/track.mp3")
            val localhost = UrlSecurityValidator.validate("https://127.0.0.1/audio.mp3")
            val privateLan = UrlSecurityValidator.validate("https://192.168.1.10/audio.mp3")
            val embeddedCreds = UrlSecurityValidator.validate("https://user:secret@cdn.example.com/a.mp3")

            assertThat((cleartext as FsxResult.Error).code).isEqualTo(ErrorCode.INVALID_URL)
            assertThat((localhost as FsxResult.Error).code).isEqualTo(ErrorCode.INVALID_URL)
            assertThat((privateLan as FsxResult.Error).code).isEqualTo(ErrorCode.INVALID_URL)
            assertThat((embeddedCreds as FsxResult.Error).code).isEqualTo(ErrorCode.INVALID_URL)
        }

        @Test
        fun `rejects HTTPS to HTTP downgrade redirect`() {
            val redirect = UrlSecurityValidator.resolveAndValidateRedirect(
                currentUrl = "https://cdn.example.com/start",
                locationHeader = "http://cdn.example.com/file.mp3",
            )
            assertThat(redirect).isInstanceOf(FsxResult.Error::class.java)
            assertThat((redirect as FsxResult.Error).code).isEqualTo(ErrorCode.INVALID_URL)
        }
    }

    @Nested
    inner class AcquisitionRouting {
        @Test
        fun `TypeTube direct downloads stay on HTTP and keep a bounded refresh query`() {
            val mediaPage = "https://music.youtube.com/watch?v=track123"

            assertThat(shouldUseExtractorForDownload("TYPE_TUBE", "HTTP", mediaPage)).isFalse()
            assertThat(shouldUseExtractorForDownload("TYPE_TUBE", "YTDLP_EXTRACTOR", mediaPage)).isFalse()
            assertThat(shouldUseExtractorForDownload("ARCHIVE_ORG", "HTTP", mediaPage)).isTrue()
            assertThat(shouldUseExtractorForDownload("ARCHIVE_ORG", "YTDLP_EXTRACTOR", "https://cdn.example/audio.mp3"))
                .isTrue()
            assertThat(validateDownloadUrlForProvider("TYPE_TUBE", "https://cdn.example/audio.webm?signature=ok"))
                .isInstanceOf(FsxResult.Success::class.java)
            assertThat(validateDownloadUrlForProvider("TYPE_TUBE", "https://cdn.example:8443/audio.webm"))
                .isInstanceOf(FsxResult.Error::class.java)
            assertThat(validateDownloadUrlForProvider("ARCHIVE_ORG", "https://cdn.example:8443/audio.webm"))
                .isInstanceOf(FsxResult.Success::class.java)
            assertThat(validateDownloadUrlForProvider("TYPE_TUBE", "https://127.0.0.1/audio.webm"))
                .isInstanceOf(FsxResult.Error::class.java)
            assertThat(validateDownloadUrlForProvider("TYPE_TUBE", "http://cdn.example/audio.webm"))
                .isInstanceOf(FsxResult.Error::class.java)
            assertThat(typeTubeDownloadRefreshQuery("Tum Hi Ho", "Arijit Singh"))
                .isEqualTo("Tum Hi Ho by Arijit Singh")
            assertThat(typeTubeDownloadRefreshQuery("Tum Hi Ho", "Unknown Artist"))
                .isEqualTo("Tum Hi Ho")
            assertThat(typeTubeDownloadRefreshQuery("\u0000", "Unknown Artist")).isNull()
            assertThat(typeTubeDownloadRefreshQuery("x".repeat(1_200), "Artist")).hasLength(1_000)
        }
    }

    @Nested
    inner class ContainerVerification {
        @Test
        fun `detects valid ID3 MP3 FLAC and Ogg containers`() {
            val mp3Header = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 0x04, 0x00)
            val flacHeader = byteArrayOf('f'.code.toByte(), 'L'.code.toByte(), 'a'.code.toByte(), 'C'.code.toByte(), 0x00)
            val oggHeader = "OggS\u0000\u0002...".encodeToByteArray()
            val webmHeader = byteArrayOf(0x1A.toByte(), 0x45.toByte(), 0xDF.toByte(), 0xA3.toByte())
            val aacHeader = byteArrayOf(0x00.toByte(), 0x00.toByte(), 0x00.toByte(), 0x01.toByte())

            val mp3 = AudioFormatValidator.inspectBytes(mp3Header, "audio/mpeg") as FsxResult.Success
            val flac = AudioFormatValidator.inspectBytes(flacHeader, "application/octet-stream") as FsxResult.Success
            val ogg = AudioFormatValidator.inspectBytes(oggHeader, "audio/ogg") as FsxResult.Success
            val webm = AudioFormatValidator.inspectBytes(webmHeader, "audio/webm") as FsxResult.Success
            val aacp = AudioFormatValidator.inspectBytes(aacHeader, "audio/aacp") as FsxResult.Success

            assertThat(mp3.data.extension).isEqualTo("mp3")
            assertThat(flac.data.extension).isEqualTo("flac")
            assertThat(ogg.data.extension).isEqualTo("ogg")
            assertThat(webm.data.extension).isEqualTo("webm")
            assertThat(aacp.data.extension).isEqualTo("aac")
        }

        @Test
        fun `rejects HTML error page JSON payload and ZIP binary disguised as mp3`() {
            val html = "<!DOCTYPE html><html><body>Error</body></html>".encodeToByteArray()
            val json = """{"error":"rate limited"}""".encodeToByteArray()
            val zip = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00)

            assertThat((AudioFormatValidator.inspectBytes(html, "audio/mpeg", "track.mp3") as FsxResult.Error).code)
                .isEqualTo(ErrorCode.CORRUPT_MEDIA)
            assertThat((AudioFormatValidator.inspectBytes(json, "application/json") as FsxResult.Error).code)
                .isEqualTo(ErrorCode.INVALID_FORMAT)
            assertThat((AudioFormatValidator.inspectBytes(zip, "audio/mpeg", "fake.mp3") as FsxResult.Error).code)
                .isEqualTo(ErrorCode.CORRUPT_MEDIA)
        }
    }

    @Nested
    inner class StateMachineAndMetrics {
        @Test
        fun `enforces legal state transitions and retry policy`() {
            assertThat(DownloadStateMachine.canTransition(DownloadJobState.QUEUED, DownloadJobState.RESOLVING)).isTrue()
            assertThat(DownloadStateMachine.canTransition(DownloadJobState.VERIFYING, DownloadJobState.IMPORTING)).isTrue()
            assertThat(DownloadStateMachine.canTransition(DownloadJobState.COMPLETED, DownloadJobState.DOWNLOADING)).isFalse()

            assertThat(DownloadStateMachine.shouldRetry(ErrorCode.NETWORK_ERROR, 1)).isTrue()
            assertThat(DownloadStateMachine.shouldRetry(ErrorCode.NETWORK_ERROR, 3)).isFalse()
            assertThat(DownloadStateMachine.shouldRetry(ErrorCode.CORRUPT_MEDIA, 1)).isFalse()
        }

        @Test
        fun `computes transfer speed ETA and strict Range resume gate`() {
            val metrics = DownloadStateMachine.computeMetrics(
                bytesDownloaded = 1_000_000L,
                totalBytes = 2_000_000L,
                elapsedMs = 2_000L,
            )
            assertThat(metrics.progress).isWithin(0.01f).of(0.5f)
            assertThat(metrics.speedBytesPerSec).isEqualTo(500_000L)
            assertThat(metrics.etaSeconds).isEqualTo(2)

            assertThat(
                DownloadStateMachine.canResumeDownload(
                    existingTempBytes = 500_000L,
                    acceptRangesHeader = "bytes",
                    previousEtag = "\"abc123\"",
                    currentEtag = "\"abc123\"",
                )
            ).isTrue()

            // Weak ETags or changed ETags must restart from 0
            assertThat(
                DownloadStateMachine.canResumeDownload(
                    existingTempBytes = 500_000L,
                    acceptRangesHeader = "bytes",
                    previousEtag = "W/\"abc123\"",
                    currentEtag = "W/\"abc123\"",
                )
            ).isFalse()
        }
    }
}
