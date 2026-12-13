package dev.renomerx.fsx.core.scanner.metadata

import com.google.common.truth.Truth.assertThat
import dev.renomerx.fsx.core.scanner.download.DownloadJobState
import dev.renomerx.fsx.core.scanner.download.DownloadStateMachine
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets

class AudioMetadataEngineTest {

    @TempDir
    lateinit var tempDir: File

    private val sampleJpeg = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
        0x00, 0x10, 'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0x00,
        0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00,
        0xFF.toByte(), 0xD9.toByte(),
    )

    @Test
    fun `writes and re-verifies Unicode ID3v2 tags and APIC artwork into MP3`() {
        val mp3 = File(tempDir, "sample.mp3")
        // Minimal valid MPEG-1 Layer III 128kbps 44100Hz frame header + payload
        val mpegFrame = ByteArray(2048)
        mpegFrame[0] = 0xFF.toByte()
        mpegFrame[1] = 0xFB.toByte()
        mpegFrame[2] = 0x90.toByte()
        mpegFrame[3] = 0x00.toByte()
        mp3.writeBytes(mpegFrame)

        val tags = AudioTagData(
            title = "तुम ही हो",
            artist = "Arijit Singh",
            album = "Aashiqui 2",
            albumArtist = "Mithoon",
            trackNumber = 1,
            discNumber = 1,
            year = 2013,
            releaseDate = "2013-04-06",
            genre = "Bollywood",
            isrc = "INS181300421",
            recordingVersion = "Original",
            provenance = "Archive + iTunes",
            artwork = EmbeddedArtwork(sampleJpeg, "image/jpeg"),
        )

        val ok = AudioMetadataEngine.writeTagsAndVerify(mp3, "mp3", tags)
        assertThat(ok).isTrue()

        val inspected = AudioMetadataEngine.inspectFile(mp3, formatHint = "mp3")
        assertThat(inspected.technical.containerFormat).isEqualTo("mp3")
        assertThat(inspected.technical.bitrateKbps).isEqualTo(128)
        assertThat(inspected.technical.sampleRateHz).isEqualTo(44100)
        assertThat(inspected.technical.channelCount).isEqualTo(2)
        assertThat(inspected.tags.title).isEqualTo("तुम ही हो")
        assertThat(inspected.tags.artist).isEqualTo("Arijit Singh")
        assertThat(inspected.tags.album).isEqualTo("Aashiqui 2")
        assertThat(inspected.tags.trackNumber).isEqualTo(1)
        assertThat(inspected.tags.year).isEqualTo(2013)
        assertThat(inspected.tags.genre).isEqualTo("Bollywood")
        assertThat(inspected.tags.isrc).isEqualTo("INS181300421")
        assertThat(inspected.tags.artwork?.bytes).isEqualTo(sampleJpeg)
    }

    @Test
    fun `writes and re-verifies Vorbis comments and PICTURE block into FLAC`() {
        val flac = File(tempDir, "sample.flac")
        // Valid fLaC + 34-byte STREAMINFO (last block) + dummy frame bytes
        val streamInfo = ByteArray(34)
        // sampleRate=44100 (0xAC44 -> b10=0x0A, b11=0xC4, b12 upper=0x40), channels=2 ((1 shl 1)=2), bps=16 (15 -> lower nibble + b13)
        streamInfo[10] = 0x0A
        streamInfo[11] = 0xC4.toByte()
        streamInfo[12] = 0x42
        streamInfo[13] = 0xF0.toByte()
        streamInfo[17] = 0x44 // totalSamples > 0

        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(StandardCharsets.ISO_8859_1))
        out.write(byteArrayOf(0x80.toByte(), 0x00, 0x00, 34))
        out.write(streamInfo)
        out.write(ByteArray(1200) { 0x55 })
        flac.writeBytes(out.toByteArray())

        val tags = AudioTagData(
            title = "First Season",
            artist = "Moodsaver",
            album = "this cold e.p.",
            trackNumber = 2,
            year = 2020,
            genre = "Electronic",
            isrc = "USXX12000002",
            artwork = EmbeddedArtwork(sampleJpeg, "image/jpeg"),
        )

        val ok = AudioMetadataEngine.writeTagsAndVerify(flac, "flac", tags)
        assertThat(ok).isTrue()

        val inspected = AudioMetadataEngine.inspectFile(flac, formatHint = "flac")
        assertThat(inspected.technical.containerFormat).isEqualTo("flac")
        assertThat(inspected.technical.sampleRateHz).isEqualTo(44100)
        assertThat(inspected.technical.channelCount).isEqualTo(2)
        assertThat(inspected.tags.title).isEqualTo("First Season")
        assertThat(inspected.tags.artist).isEqualTo("Moodsaver")
        assertThat(inspected.tags.album).isEqualTo("this cold e.p.")
        assertThat(inspected.tags.trackNumber).isEqualTo(2)
        assertThat(inspected.tags.isrc).isEqualTo("USXX12000002")
        assertThat(inspected.tags.artwork?.bytes).isEqualTo(sampleJpeg)
    }

    @Test
    fun `writes M4A ilst metadata and shifts stco chunk offsets when moov precedes mdat`() {
        val m4a = File(tempDir, "sample.m4a")
        fun box(type: String, payload: ByteArray): ByteArray {
            val b = ByteArrayOutputStream(8 + payload.size)
            val sz = 8 + payload.size
            b.write((sz ushr 24) and 0xFF); b.write((sz ushr 16) and 0xFF); b.write((sz ushr 8) and 0xFF); b.write(sz and 0xFF)
            b.write(type.toByteArray(StandardCharsets.ISO_8859_1), 0, 4)
            b.write(payload)
            return b.toByteArray()
        }

        val ftyp = box("ftyp", "M4A \u0000\u0000\u0000\u0000M4A mp42".toByteArray(StandardCharsets.ISO_8859_1))
        val mvhdPayload = ByteArray(100)
        // timescale = 1000, duration = 5000 (5 seconds)
        mvhdPayload[14] = 0x03; mvhdPayload[15] = 0xE8.toByte()
        mvhdPayload[18] = 0x13; mvhdPayload[19] = 0x88.toByte()
        val mvhd = box("mvhd", mvhdPayload)

        val stcoPayload = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 1, 0, 0, 0, 200.toByte())
        val stco = box("stco", stcoPayload)
        val stbl = box("stbl", stco)
        val minf = box("minf", stbl)
        val mdia = box("mdia", minf)
        val trak = box("trak", mdia)
        val moov = box("moov", mvhd + trak)
        val mdat = box("mdat", ByteArray(1024))

        m4a.writeBytes(ftyp + moov + mdat)

        val ok = AudioMetadataEngine.writeTagsAndVerify(
            m4a,
            "m4a",
            AudioTagData(
                title = "Night Drive",
                artist = "Synthwave Artist",
                album = "Midnight",
                trackNumber = 3,
                year = 2024,
                artwork = EmbeddedArtwork(sampleJpeg, "image/jpeg"),
            ),
        )
        assertThat(ok).isTrue()

        val inspected = AudioMetadataEngine.inspectFile(m4a, formatHint = "m4a")
        assertThat(inspected.technical.durationMs).isEqualTo(5_000L)
        assertThat(inspected.tags.title).isEqualTo("Night Drive")
        assertThat(inspected.tags.artist).isEqualTo("Synthwave Artist")
        assertThat(inspected.tags.album).isEqualTo("Midnight")
        assertThat(inspected.tags.trackNumber).isEqualTo(3)
        assertThat(inspected.tags.artwork?.bytes).isEqualTo(sampleJpeg)
    }

    @Test
    fun `MetadataMerger preserves trustworthy existing tags over placeholders`() {
        val existing = AudioTagData(title = "Actual Song", artist = "Unknown Artist", album = null)
        val provider = AudioTagData(title = "Provider Title", artist = "Real Artist", album = "Real Album", year = 2022)
        val (merged, provenance) = MetadataMerger.merge(existing, provider, "Archive.org")

        assertThat(merged.title).isEqualTo("Actual Song")
        assertThat(merged.artist).isEqualTo("Real Artist")
        assertThat(merged.album).isEqualTo("Real Album")
        assertThat(merged.year).isEqualTo(2022)
        assertThat(provenance).contains("Embedded")
        assertThat(provenance).contains("Archive.org")
    }

    @Test
    fun `DownloadStateMachine verifies Content-Range offset and Phase 1A transitions`() {
        assertThat(DownloadStateMachine.canTransition(DownloadJobState.QUEUED, DownloadJobState.RESOLVING_TRACK)).isTrue()
        assertThat(DownloadStateMachine.canTransition(DownloadJobState.DOWNLOADING, DownloadJobState.PAUSED)).isTrue()
        assertThat(DownloadStateMachine.canTransition(DownloadJobState.PAUSED, DownloadJobState.QUEUED)).isTrue()
        assertThat(DownloadStateMachine.canTransition(DownloadJobState.PROCESSING_METADATA, DownloadJobState.SAVING)).isTrue()

        assertThat(
            DownloadStateMachine.canResumeDownload(
                existingTempBytes = 1000L,
                acceptRangesHeader = "bytes",
                previousEtag = "\"v1\"",
                currentEtag = "\"v1\"",
                contentRangeHeader = "bytes 1000-1999/2000",
            )
        ).isTrue()

        // Mismatched Content-Range start offset must reject partial append
        assertThat(
            DownloadStateMachine.canResumeDownload(
                existingTempBytes = 1000L,
                acceptRangesHeader = "bytes",
                previousEtag = "\"v1\"",
                currentEtag = "\"v1\"",
                contentRangeHeader = "bytes 0-1999/2000",
            )
        ).isFalse()
    }
}
