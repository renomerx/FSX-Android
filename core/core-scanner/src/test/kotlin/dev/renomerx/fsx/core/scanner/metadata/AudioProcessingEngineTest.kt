package dev.renomerx.fsx.core.scanner.metadata

import com.google.common.truth.Truth.assertThat
import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

class AudioProcessingEngineTest {

    @TempDir
    lateinit var tempDir: File

    private fun createSineWav(file: File, sampleRate: Int = 44100, channels: Int = 2, durationSec: Double = 0.35) {
        val totalSamples = (sampleRate * durationSec).toInt()
        val dataSize = totalSamples * channels * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray())
            putInt(36 + dataSize)
            put("WAVE".toByteArray())
            put("fmt ".toByteArray())
            putInt(16)
            putShort(1) // PCM
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(sampleRate * channels * 2)
            putShort((channels * 2).toShort())
            putShort(16)
            put("data".toByteArray())
            putInt(dataSize)
        }
        val pcm = ByteArray(dataSize)
        val pcmBb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until totalSamples) {
            val sample = (sin(2.0 * PI * 440.0 * i / sampleRate) * 16000.0).toInt().toShort()
            pcmBb.putShort(sample)
            if (channels == 2) pcmBb.putShort(sample)
        }
        file.outputStream().use { out ->
            out.write(header.array())
            out.write(pcm)
        }
    }

    private fun sampleJpeg(): ByteArray {
        val baos = ByteArrayOutputStream()
        baos.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()))
        baos.write(ByteArray(128) { 0x42 })
        baos.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
        return baos.toByteArray()
    }

    @Test
    fun `PreserveOriginal leaves WAV container untouched`() = runBlocking {
        val wav = File(tempDir, "source.wav")
        createSineWav(wav)
        val res = AudioProcessingEngine.processAudio(
            jobId = "job1",
            inputFile = wav,
            inputExtension = "wav",
            inputMimeType = "audio/wav",
            mode = AudioProcessingMode.PreserveOriginal,
        )
        assertThat(res).isInstanceOf(FsxResult.Success::class.java)
        val out = (res as FsxResult.Success).data
        assertThat(out.converted).isFalse()
        assertThat(out.outputFile.absolutePath).isEqualTo(wav.absolutePath)
        assertThat(out.outputExtension).isEqualTo("wav")
    }

    @Test
    fun `ConvertToMp3 encodes WAV into valid MP3 at 192kbps and supports ID3 artwork embedding`() = runBlocking {
        val wav = File(tempDir, "song.wav")
        createSineWav(wav, durationSec = 0.45)

        val procRes = AudioProcessingEngine.processAudio(
            jobId = "job2",
            inputFile = wav,
            inputExtension = "wav",
            inputMimeType = "audio/wav",
            mode = AudioProcessingMode.ConvertToMp3(targetBitrateKbps = 192),
        )
        assertThat(procRes).isInstanceOf(FsxResult.Success::class.java)
        val processed = (procRes as FsxResult.Success).data
        assertThat(processed.converted).isTrue()
        assertThat(processed.outputExtension).isEqualTo("mp3")
        assertThat(processed.outputFile.exists()).isTrue()
        assertThat(processed.processingSummary).contains("192kbps CBR")

        val tags = AudioTagData(
            title = "तुम ही हो",
            artist = "Arijit Singh",
            album = "Aashiqui 2",
            year = 2013,
            artwork = EmbeddedArtwork(sampleJpeg(), "image/jpeg"),
        )
        assertThat(AudioMetadataEngine.writeTagsAndVerify(processed.outputFile, "mp3", tags)).isTrue()

        val reRead = AudioMetadataEngine.inspectFile(processed.outputFile, "mp3")
        assertThat(reRead.tags.title).isEqualTo("तुम ही हो")
        assertThat(reRead.tags.artist).isEqualTo("Arijit Singh")
        assertThat(reRead.tags.artwork).isNotNull()
        assertThat(reRead.technical.isPlayableStream).isTrue()
    }

    @Test
    fun `prevents deceptive upscaling of existing lower-bitrate MP3 and rejects insufficient storage`() = runBlocking {
        val mp3 = File(tempDir, "low.mp3")
        // Minimal valid MPEG-1 Layer III 128kbps 44.1kHz frames
        val frame = ByteArray(417).apply {
            this[0] = 0xFF.toByte()
            this[1] = 0xFB.toByte()
            this[2] = 0x90.toByte()
            this[3] = 0x00.toByte()
        }
        mp3.outputStream().use { out -> repeat(6) { out.write(frame) } }

        val upscaleRes = AudioProcessingEngine.processAudio(
            jobId = "job3",
            inputFile = mp3,
            inputExtension = "mp3",
            inputMimeType = "audio/mpeg",
            mode = AudioProcessingMode.ConvertToMp3(targetBitrateKbps = 320),
        )
        assertThat(upscaleRes).isInstanceOf(FsxResult.Success::class.java)
        val preserved = (upscaleRes as FsxResult.Success).data
        assertThat(preserved.converted).isFalse()
        assertThat(preserved.processingSummary).contains("cannot improve fidelity")

        val wav = File(tempDir, "space.wav")
        createSineWav(wav)
        val lowSpaceRes = AudioProcessingEngine.processAudio(
            jobId = "job4",
            inputFile = wav,
            inputExtension = "wav",
            inputMimeType = "audio/wav",
            mode = AudioProcessingMode.ConvertToMp3(192),
            availableFreeBytesProvider = { 1024L },
        )
        assertThat(lowSpaceRes).isInstanceOf(FsxResult.Error::class.java)
        assertThat((lowSpaceRes as FsxResult.Error).code).isEqualTo(ErrorCode.INSUFFICIENT_STORAGE)
    }

    @Test
    fun `cancellation during conversion cleans temporary processed file`() = runBlocking {
        val wav = File(tempDir, "long.wav")
        createSineWav(wav, durationSec = 1.0)
        val job = launch {
            try {
                cancel(CancellationException("User cancelled"))
                AudioProcessingEngine.processAudio(
                    jobId = "job5",
                    inputFile = wav,
                    inputExtension = "wav",
                    inputMimeType = "audio/wav",
                    mode = AudioProcessingMode.ConvertToMp3(256),
                )
            } catch (_: CancellationException) {
            }
        }
        job.join()
        assertThat(File(tempDir, "job5_processed.mp3").exists()).isFalse()
    }

    @Test
    fun `ConvertToMp3 prioritizes FFmpeg over Android fallback for compressed input without double lossy pass`() = runBlocking {
        val wav = File(tempDir, "fixture.wav")
        createSineWav(wav, durationSec = 0.25)
        // Generate valid MP3 bytes to mimic FFmpeg producing a valid output container
        val validMp3Res = AudioProcessingEngine.processAudio(
            jobId = "prep",
            inputFile = wav,
            inputExtension = "wav",
            inputMimeType = "audio/wav",
            mode = AudioProcessingMode.ConvertToMp3(192),
        )
        val validMp3Bytes = (validMp3Res as FsxResult.Success).data.outputFile.readBytes()

        val webmStub = File(tempDir, "source.webm").apply { writeBytes(validMp3Bytes) }
        var ffmpegInvocations = 0
        val res = AudioProcessingEngine.processAudio(
            jobId = "job_ffmpeg",
            inputFile = webmStub,
            inputExtension = "webm",
            inputMimeType = "audio/webm",
            mode = AudioProcessingMode.ConvertToMp3(192),
            ffmpegTranscoder = { _, out, targetExt, br ->
                ffmpegInvocations++
                assertThat(targetExt).isEqualTo("mp3")
                assertThat(br).isEqualTo(192)
                out.writeBytes(validMp3Bytes)
                FsxResult.Success(Unit)
            },
        )
        assertThat(res).isInstanceOf(FsxResult.Success::class.java)
        val processed = (res as FsxResult.Success).data
        assertThat(ffmpegInvocations).isEqualTo(1)
        assertThat(processed.converted).isTrue()
        assertThat(processed.processingSummary).contains("FFmpeg")
    }

    @Test
    fun `ConvertContainer remuxes compatible AAC mp4 to m4a without lossy re-encoding`() = runBlocking {
        val wav = File(tempDir, "remux_src.wav")
        createSineWav(wav, durationSec = 0.25)
        val validMp3Res = AudioProcessingEngine.processAudio(
            jobId = "prep2",
            inputFile = wav,
            inputExtension = "wav",
            inputMimeType = "audio/wav",
            mode = AudioProcessingMode.ConvertToMp3(192),
        )
        val validBytes = (validMp3Res as FsxResult.Success).data.outputFile.readBytes()
        val mp4Stub = File(tempDir, "audio_only.mp4").apply { writeBytes(validBytes) }

        var remuxCount = 0
        var transcodeCount = 0
        val res = AudioProcessingEngine.processAudio(
            jobId = "job_remux",
            inputFile = mp4Stub,
            inputExtension = "mp4",
            inputMimeType = "audio/mp4",
            mode = AudioProcessingMode.ConvertContainer("m4a", 192),
            ffmpegTranscoder = { _, _, _, _ ->
                transcodeCount++
                FsxResult.Success(Unit)
            },
            ffmpegRemuxer = { _, out, ext ->
                remuxCount++
                assertThat(ext).isEqualTo("m4a")
                out.writeBytes(validBytes)
                FsxResult.Success(Unit)
            },
        )
        assertThat(res).isInstanceOf(FsxResult.Success::class.java)
        val data = (res as FsxResult.Success).data
        assertThat(remuxCount).isEqualTo(1)
        assertThat(transcodeCount).isEqualTo(0)
        assertThat(data.outputExtension).isEqualTo("m4a")
        assertThat(data.outputMimeType).isEqualTo("audio/mp4")
        assertThat(data.processingSummary).contains("Remuxed")
    }
}
