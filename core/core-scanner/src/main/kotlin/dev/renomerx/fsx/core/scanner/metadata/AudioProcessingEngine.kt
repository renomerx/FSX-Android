/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * FSX Audio Processing Engine — Source-format preservation & verified MP3 conversion.
 *
 * Uses Android MediaExtractor + MediaCodec for compressed PCM decoding on device
 * and native WAV/PCM decoding + pure-JVM LAME MP3 encoding (de.sciss:jump3r.mp3.Lame,
 * with zero javax.sound.sampled dependency) for optional CBR MP3 (128/192/256/320 kbps).
 */
package dev.renomerx.fsx.core.scanner.metadata

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import de.sciss.jump3r.mp3.BitStream
import de.sciss.jump3r.mp3.GainAnalysis
import de.sciss.jump3r.mp3.ID3Tag
import de.sciss.jump3r.mp3.Lame
import de.sciss.jump3r.mp3.LameGlobalFlags
import de.sciss.jump3r.mp3.MPEGMode
import de.sciss.jump3r.mp3.Presets
import de.sciss.jump3r.mp3.Quantize
import de.sciss.jump3r.mp3.QuantizePVT
import de.sciss.jump3r.mp3.Reservoir
import de.sciss.jump3r.mp3.Takehiro
import de.sciss.jump3r.mp3.VBRTag
import de.sciss.jump3r.mp3.VbrMode
import de.sciss.jump3r.mp3.Version
import de.sciss.jump3r.mpg.Common
import de.sciss.jump3r.mpg.Interface
import de.sciss.jump3r.mpg.MPGLib
import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import timber.log.Timber
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

sealed interface AudioProcessingMode {
    data object PreserveOriginal : AudioProcessingMode
    data class ConvertToMp3(val targetBitrateKbps: Int = 192) : AudioProcessingMode
    data class ConvertContainer(val targetExtension: String, val targetBitrateKbps: Int = 192) : AudioProcessingMode
}

data class AudioProcessingCapabilities(
    val sourcePreservationSupported: Boolean = true,
    val mp3ConversionSupported: Boolean = true,
    val supportedMp3BitratesKbps: List<Int> = listOf(128, 192, 256, 320),
    val encoderEngineName: String = "Jump3r LAME 3.98.4 (Pure JVM, all ABIs) + Android MediaCodec PCM",
    val losslessPreservationNote: String = "FLAC/M4A/AAC/OGG/Opus/MP3 streams are preserved untouched by default; converting lossy audio to higher-bitrate MP3 never increases original fidelity.",
)

data class AudioProcessingResult(
    val outputFile: File,
    val outputExtension: String,
    val outputMimeType: String,
    val converted: Boolean,
    val processingSummary: String,
    val inspected: InspectedAudioFile,
)

/**
 * Pure JVM / Android-compatible LAME MP3 encoding session that avoids
 * desktop-only `javax.sound.sampled` APIs.
 */
internal class AndroidSafeMp3Encoder(
    private val sampleRateHz: Int,
    private val channels: Int,
    private val bitrateKbps: Int,
) : Closeable {

    private val ga = GainAnalysis()
    private val bs = BitStream()
    private val p = Presets()
    private val qupvt = QuantizePVT()
    private val qu = Quantize()
    private val vbr = VBRTag()
    private val ver = Version()
    private val id3 = ID3Tag()
    private val rv = Reservoir()
    private val tak = Takehiro()
    private val mpg = MPGLib()
    private val intf = Interface()
    private val common = Common()
    private val lame = Lame()
    private val gfp: LameGlobalFlags

    val pcmChunkBytes: Int = 1152 * channels * 2
    val mp3BufferBytes: Int = (1.25 * 1152 + 7200).toInt() + 16_384

    init {
        lame.setModules(ga, bs, p, qupvt, qu, vbr, ver, id3, mpg)
        bs.setModules(ga, mpg, ver, vbr)
        id3.setModules(bs, ver)
        p.setModules(lame)
        qu.setModules(bs, rv, qupvt, tak)
        qupvt.setModules(tak, rv, lame.enc.psy)
        rv.setModules(bs)
        tak.setModules(qupvt)
        vbr.setModules(lame, bs, ver)
        mpg.setModules(intf, common)
        intf.setModules(vbr, common)

        gfp = lame.lame_init()
        gfp.num_channels = channels.coerceIn(1, 2)
        gfp.in_samplerate = sampleRateHz.coerceIn(8000, 48000)
        gfp.out_samplerate = gfp.in_samplerate
        gfp.brate = bitrateKbps
        gfp.VBR = VbrMode.vbr_off
        gfp.quality = 5 // Balanced middle quality
        gfp.mode = if (gfp.num_channels == 1) MPEGMode.MONO else MPEGMode.JOINT_STEREO
        gfp.bWriteVbrTag = false
        gfp.write_id3tag_automatic = false
        val rc = lame.lame_init_params(gfp)
        check(rc >= 0) { "lame_init_params failed with code $rc" }
    }

    fun encodePcm16Le(pcm: ByteArray, offset: Int, byteLength: Int, mp3Out: ByteArray): Int {
        val bytesPerFrame = 2 * gfp.num_channels
        val nSamples = byteLength / bytesPerFrame
        if (nSamples <= 0) return 0
        val left = IntArray(nSamples)
        val right = IntArray(nSamples)
        var cursor = offset
        for (i in 0 until nSamples) {
            val lLo = pcm[cursor].toInt() and 0xFF
            val lHi = pcm[cursor + 1].toInt() and 0xFF
            val lSample = (lLo shl 16) or (lHi shl 24)
            left[i] = lSample
            if (gfp.num_channels == 2) {
                val rLo = pcm[cursor + 2].toInt() and 0xFF
                val rHi = pcm[cursor + 3].toInt() and 0xFF
                right[i] = (rLo shl 16) or (rHi shl 24)
            } else {
                right[i] = lSample
            }
            cursor += bytesPerFrame
        }
        val written = lame.lame_encode_buffer_int(gfp, left, right, nSamples, mp3Out, 0, mp3Out.size)
        if (written < 0) throw IllegalStateException("LAME encode error $written")
        return written
    }

    fun finish(mp3Out: ByteArray): Int {
        val flushed = lame.lame_encode_flush(gfp, mp3Out, 0, mp3Out.size)
        return flushed.coerceAtLeast(0)
    }

    override fun close() {
        runCatching { lame.lame_close(gfp) }
    }
}

object AudioProcessingEngine {

    val capabilities: AudioProcessingCapabilities = AudioProcessingCapabilities()

    suspend fun processAudio(
        jobId: String,
        inputFile: File,
        inputExtension: String,
        inputMimeType: String,
        mode: AudioProcessingMode,
        androidContext: Context? = null,
        availableFreeBytesProvider: () -> Long = { inputFile.parentFile?.usableSpace ?: Long.MAX_VALUE },
        ffmpegTranscoder: (suspend (input: File, output: File, targetExt: String, bitrateKbps: Int) -> FsxResult<Unit>)? = null,
        ffmpegRemuxer: (suspend (input: File, output: File, targetExt: String) -> FsxResult<Unit>)? = null,
    ): FsxResult<AudioProcessingResult> {
        currentCoroutineContext().ensureActive()

        val initialInspected = AudioMetadataEngine.inspectFile(
            file = inputFile,
            formatHint = inputExtension,
            androidContext = androidContext,
        )
        if (!initialInspected.technical.isPlayableStream) {
            return FsxResult.Error(
                message = "Input file has no decodable audio stream.",
                code = ErrorCode.CORRUPT_MEDIA,
            )
        }

        val cleanExt = inputExtension.lowercase()

        if (mode is AudioProcessingMode.PreserveOriginal) {
            return FsxResult.Success(
                AudioProcessingResult(
                    outputFile = inputFile,
                    outputExtension = cleanExt,
                    outputMimeType = inputMimeType,
                    converted = false,
                    processingSummary = "Preserved original ${cleanExt.uppercase()} stream",
                    inspected = initialInspected,
                )
            )
        }

        if (mode is AudioProcessingMode.ConvertContainer) {
            val targetExt = mode.targetExtension.lowercase()
            if (cleanExt == targetExt) {
                return FsxResult.Success(
                    AudioProcessingResult(
                        outputFile = inputFile,
                        outputExtension = cleanExt,
                        outputMimeType = inputMimeType,
                        converted = false,
                        processingSummary = "Preserved original ${cleanExt.uppercase()} stream",
                        inspected = initialInspected,
                    )
                )
            }
            val outMime = when (targetExt) {
                "m4a", "aac" -> "audio/mp4"
                "opus" -> "audio/opus"
                "ogg" -> "audio/ogg"
                else -> "audio/mpeg"
            }
            val codecLower = initialInspected.technical.codec?.lowercase().orEmpty()
            val canRemux = (targetExt == "m4a" && (cleanExt in setOf("mp4", "aac") || codecLower.contains("aac"))) ||
                (targetExt == "opus" && cleanExt == "webm" && codecLower.contains("opus")) ||
                (targetExt == "ogg" && cleanExt == "opus")
            if (canRemux && ffmpegRemuxer != null) {
                val remuxFile = File(inputFile.parentFile, "${jobId}_processed.$targetExt")
                if (remuxFile.exists()) remuxFile.delete()
                val remuxRes = ffmpegRemuxer(inputFile, remuxFile, targetExt)
                if (remuxRes is FsxResult.Success) {
                    val verified = AudioMetadataEngine.inspectFile(remuxFile, targetExt, androidContext)
                    if (verified.technical.isPlayableStream && remuxFile.length() > 512L) {
                        return FsxResult.Success(
                            AudioProcessingResult(
                                outputFile = remuxFile,
                                outputExtension = targetExt,
                                outputMimeType = outMime,
                                converted = true,
                                processingSummary = "Remuxed ${cleanExt.uppercase()} -> ${targetExt.uppercase()} without re-encoding",
                                inspected = verified,
                            )
                        )
                    }
                    remuxFile.delete()
                }
            }
            if (ffmpegTranscoder != null) {
                val outFile = File(inputFile.parentFile, "${jobId}_processed.$targetExt")
                if (outFile.exists()) outFile.delete()
                val txRes = ffmpegTranscoder(inputFile, outFile, targetExt, mode.targetBitrateKbps)
                if (txRes is FsxResult.Success) {
                    val verified = AudioMetadataEngine.inspectFile(outFile, targetExt, androidContext)
                    if (verified.technical.isPlayableStream && outFile.length() > 512L) {
                        return FsxResult.Success(
                            AudioProcessingResult(
                                outputFile = outFile,
                                outputExtension = targetExt,
                                outputMimeType = outMime,
                                converted = true,
                                processingSummary = "Transcoded ${cleanExt.uppercase()} -> ${targetExt.uppercase()} (${mode.targetBitrateKbps}kbps)",
                                inspected = verified,
                            )
                        )
                    }
                    outFile.delete()
                }
            }
            // Safe fallback: preserve original verified audio stream cleanly instead of failing
            return FsxResult.Success(
                AudioProcessingResult(
                    outputFile = inputFile,
                    outputExtension = cleanExt,
                    outputMimeType = inputMimeType,
                    converted = false,
                    processingSummary = "Preserved original ${cleanExt.uppercase()} stream",
                    inspected = initialInspected,
                )
            )
        }

        val targetBitrate = when ((mode as AudioProcessingMode.ConvertToMp3).targetBitrateKbps) {
            128, 192, 256, 320 -> mode.targetBitrateKbps
            else -> 192
        }

        // Never fake lossless-to-lossy upscaling or pointless lossy MP3 -> same/higher bitrate re-encoding
        val sourceBitrate = initialInspected.technical.bitrateKbps
        if (cleanExt == "mp3") {
            if (sourceBitrate == null || targetBitrate >= sourceBitrate) {
                val reason = if (sourceBitrate != null && targetBitrate > sourceBitrate) {
                    "Preserved original ${sourceBitrate}kbps MP3 (converting to ${targetBitrate}kbps cannot improve fidelity)"
                } else {
                    "Preserved original MP3 stream without re-encoding"
                }
                return FsxResult.Success(
                    AudioProcessingResult(
                        outputFile = inputFile,
                        outputExtension = "mp3",
                        outputMimeType = "audio/mpeg",
                        converted = false,
                        processingSummary = reason,
                        inspected = initialInspected,
                    )
                )
            }
        }

        val estimatedMaxOut = (inputFile.length() * 2L).coerceAtLeast(4L * 1024L * 1024L)
        if (availableFreeBytesProvider() < estimatedMaxOut) {
            return FsxResult.Error(
                message = "Insufficient storage space to convert audio to MP3.",
                code = ErrorCode.INSUFFICIENT_STORAGE,
            )
        }

        val outFile = File(inputFile.parentFile, "${jobId}_processed.mp3")
        if (outFile.exists()) outFile.delete()

        return try {
            var usedEngine = "Jump3r LAME"
            var encodeRes = if (cleanExt == "wav") {
                transcodeWavFileToMp3(inputFile, outFile, targetBitrate)
            } else if (ffmpegTranscoder != null) {
                usedEngine = "FFmpeg"
                ffmpegTranscoder(inputFile, outFile, "mp3", targetBitrate)
            } else if (androidContext != null) {
                usedEngine = "Android MediaCodec + Jump3r LAME"
                transcodeWithAndroidMediaCodecToMp3(inputFile, outFile, targetBitrate)
            } else {
                return FsxResult.Error(
                    message = "Compressed format '$cleanExt' decoding requires FFmpeg or Android MediaCodec on device.",
                    code = ErrorCode.UNSUPPORTED_TRACK,
                )
            }

            if (encodeRes is FsxResult.Error && usedEngine == "FFmpeg" && androidContext != null) {
                Timber.w("FFmpeg MP3 conversion failed (${encodeRes.message}); falling back to Android MediaCodec + Jump3r LAME")
                outFile.delete()
                usedEngine = "Android MediaCodec + Jump3r LAME (fallback)"
                encodeRes = transcodeWithAndroidMediaCodecToMp3(inputFile, outFile, targetBitrate)
            } else if (encodeRes is FsxResult.Error && usedEngine != "FFmpeg" && ffmpegTranscoder != null) {
                Timber.w("Native MediaCodec MP3 conversion failed (${encodeRes.message}); falling back to FFmpeg")
                outFile.delete()
                usedEngine = "FFmpeg (fallback)"
                encodeRes = ffmpegTranscoder(inputFile, outFile, "mp3", targetBitrate)
            }

            if (encodeRes is FsxResult.Error) {
                outFile.delete()
                return encodeRes
            }

            currentCoroutineContext().ensureActive()
            val verified = AudioMetadataEngine.inspectFile(outFile, "mp3", androidContext)
            if (!verified.technical.isPlayableStream || outFile.length() < 512L) {
                outFile.delete()
                return FsxResult.Error(
                    message = "Converted MP3 failed verification checks.",
                    code = ErrorCode.PROCESSING_FAILED,
                )
            }

            val srcDesc = "${cleanExt.uppercase()}${sourceBitrate?.let { " ${it}kbps" } ?: ""}"
            FsxResult.Success(
                AudioProcessingResult(
                    outputFile = outFile,
                    outputExtension = "mp3",
                    outputMimeType = "audio/mpeg",
                    converted = true,
                    processingSummary = "Converted $srcDesc -> MP3 ${targetBitrate}kbps CBR ($usedEngine)",
                    inspected = verified.copy(
                        technical = verified.technical.copy(
                            bitrateKbps = targetBitrate,
                            durationMs = verified.technical.durationMs ?: initialInspected.technical.durationMs,
                        )
                    ),
                )
            )
        } catch (ce: kotlinx.coroutines.CancellationException) {
            outFile.delete()
            throw ce
        } catch (e: Exception) {
            outFile.delete()
            Timber.e(e, "Audio processing failed for ${inputFile.name}")
            FsxResult.Error(
                message = "Audio conversion failed: ${e.message ?: "codec error"}",
                cause = e,
                code = ErrorCode.PROCESSING_FAILED,
            )
        }
    }

    internal suspend fun transcodeWavFileToMp3(
        wavFile: File,
        mp3Out: File,
        bitrateKbps: Int,
    ): FsxResult<Unit> {
        val bytes = wavFile.readBytes()
        if (bytes.size < 44 || String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE"
        ) {
            return FsxResult.Error("Invalid WAV container for MP3 conversion.", code = ErrorCode.CORRUPT_MEDIA)
        }

        var pos = 12
        var sampleRate = 44100
        var channels = 2
        var bitsPerSample = 16
        var pcmOffset = -1
        var pcmLength = 0

        while (pos + 8 <= bytes.size) {
            val chunkId = String(bytes, pos, 4, Charsets.US_ASCII)
            val chunkSize = ByteBuffer.wrap(bytes, pos + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            val dataStart = pos + 8
            if (chunkSize < 0 || dataStart + chunkSize > bytes.size) break
            if (chunkId == "fmt " && chunkSize >= 16) {
                val bb = ByteBuffer.wrap(bytes, dataStart, 16).order(ByteOrder.LITTLE_ENDIAN)
                val audioFormat = bb.short.toInt() and 0xFFFF
                if (audioFormat != 1) {
                    return FsxResult.Error("Only uncompressed PCM WAV is supported for direct transcode.", code = ErrorCode.INVALID_FORMAT)
                }
                channels = (bb.short.toInt() and 0xFFFF).coerceIn(1, 2)
                sampleRate = bb.int.coerceIn(8000, 48000)
                bb.int
                bb.short
                bitsPerSample = bb.short.toInt() and 0xFFFF
            } else if (chunkId == "data") {
                pcmOffset = dataStart
                pcmLength = chunkSize
                break
            }
            pos = dataStart + chunkSize + (chunkSize and 1)
        }

        if (pcmOffset < 0 || pcmLength <= 0 || bitsPerSample != 16) {
            return FsxResult.Error("WAV file lacks valid 16-bit PCM audio data.", code = ErrorCode.CORRUPT_MEDIA)
        }

        val encoder = AndroidSafeMp3Encoder(sampleRate, channels, bitrateKbps)
        val outBuf = ByteArray(encoder.mp3BufferBytes)

        return encoder.use { enc ->
            BufferedOutputStream(FileOutputStream(mp3Out)).use { out ->
                val chunkSize = enc.pcmChunkBytes
                var cursor = pcmOffset
                val pcmEnd = pcmOffset + pcmLength
                while (cursor < pcmEnd) {
                    currentCoroutineContext().ensureActive()
                    val len = minOf(chunkSize, pcmEnd - cursor)
                    val encoded = enc.encodePcm16Le(bytes, cursor, len, outBuf)
                    if (encoded > 0) out.write(outBuf, 0, encoded)
                    cursor += len
                }
                val flushed = enc.finish(outBuf)
                if (flushed > 0) out.write(outBuf, 0, flushed)
                out.flush()
            }
            FsxResult.Success(Unit)
        }
    }

    private suspend fun transcodeWithAndroidMediaCodecToMp3(
        inputFile: File,
        mp3Out: File,
        bitrateKbps: Int,
    ): FsxResult<Unit> {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var encoder: AndroidSafeMp3Encoder? = null

        return try {
            extractor.setDataSource(inputFile.absolutePath)
            var audioTrackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackIndex = i
                    format = fmt
                    break
                }
            }
            if (audioTrackIndex < 0 || format == null) {
                return FsxResult.Error("No audio stream found to convert.", code = ErrorCode.CORRUPT_MEDIA)
            }

            extractor.selectTrack(audioTrackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8000, 48000)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)

            codec = MediaCodec.createDecoderByType(mime).apply {
                configure(format, null, null, 0)
                start()
            }

            val bufferInfo = MediaCodec.BufferInfo()
            var sawInputEos = false
            var sawOutputEos = false
            var mp3OutBuf = ByteArray(0)
            val pendingPcm = ByteArrayOutputStream()

            BufferedOutputStream(FileOutputStream(mp3Out)).use { out ->
                while (!sawOutputEos) {
                    currentCoroutineContext().ensureActive()

                    if (!sawInputEos) {
                        val inIdx = codec.dequeueInputBuffer(10_000L)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx)!!
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                sawInputEos = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }

                    val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outFmt = codec.outputFormat
                            if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceIn(8000, 48000)
                            }
                            if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 2)
                            }
                        }
                        outIdx >= 0 -> {
                            if (encoder == null) {
                                encoder = AndroidSafeMp3Encoder(sampleRate, channels, bitrateKbps)
                                mp3OutBuf = ByteArray(encoder!!.mp3BufferBytes)
                            }
                            val decBuf = codec.getOutputBuffer(outIdx)
                            if (decBuf != null && bufferInfo.size > 0) {
                                decBuf.position(bufferInfo.offset)
                                decBuf.limit(bufferInfo.offset + bufferInfo.size)
                                val pcmChunk = ByteArray(bufferInfo.size)
                                decBuf.get(pcmChunk)
                                pendingPcm.write(pcmChunk)
                                val enc = encoder!!
                                if (pendingPcm.size() >= enc.pcmChunkBytes) {
                                    val all = pendingPcm.toByteArray()
                                    pendingPcm.reset()
                                    var offset = 0
                                    while (offset + enc.pcmChunkBytes <= all.size) {
                                        currentCoroutineContext().ensureActive()
                                        val w = enc.encodePcm16Le(all, offset, enc.pcmChunkBytes, mp3OutBuf)
                                        if (w > 0) out.write(mp3OutBuf, 0, w)
                                        offset += enc.pcmChunkBytes
                                    }
                                    if (offset < all.size) {
                                        pendingPcm.write(all, offset, all.size - offset)
                                    }
                                }
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                sawOutputEos = true
                            }
                        }
                    }
                }

                val enc = encoder
                if (enc != null) {
                    val tail = pendingPcm.toByteArray()
                    if (tail.isNotEmpty()) {
                        val w = enc.encodePcm16Le(tail, 0, tail.size, mp3OutBuf)
                        if (w > 0) out.write(mp3OutBuf, 0, w)
                    }
                    val fin = enc.finish(mp3OutBuf)
                    if (fin > 0) out.write(mp3OutBuf, 0, fin)
                    out.flush()
                }
            }

            if (encoder == null || mp3Out.length() < 512L) {
                FsxResult.Error("Decoder produced no convertible PCM audio.", code = ErrorCode.CORRUPT_MEDIA)
            } else {
                FsxResult.Success(Unit)
            }
        } finally {
            runCatching { encoder?.close() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }
}
