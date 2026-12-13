/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.scanner.metadata

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin MP3 ID3v2.3/v2.4 reader & ID3v2.3 writer with MPEG frame header parser
 * for bitrate, sample rate, channel count, and duration inspection.
 */
object Mp3TagCodec {

    private val BITRATES_V1_L3 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
    private val BITRATES_V2_L3 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0)
    private val SAMPLE_RATES_V1 = intArrayOf(44100, 48000, 32000, 0)
    private val SAMPLE_RATES_V2 = intArrayOf(22050, 24000, 16000, 0)
    private val SAMPLE_RATES_V25 = intArrayOf(11025, 12000, 8000, 0)

    fun read(file: File): InspectedAudioFile {
        val fileLen = file.length()
        RandomAccessFile(file, "r").use { raf ->
            var tagSize = 0
            var tags = AudioTagData()
            if (fileLen >= 10) {
                val hdr = ByteArray(10)
                raf.readFully(hdr)
                if (hdr[0] == 'I'.code.toByte() && hdr[1] == 'D'.code.toByte() && hdr[2] == '3'.code.toByte()) {
                    val major = hdr[3].toInt() and 0xFF
                    val rawSize = decodeSynchsafeInt(hdr, 6)
                    tagSize = (10 + rawSize).coerceAtMost(fileLen.toInt())
                    if (rawSize > 0 && major in 2..4) {
                        val tagBody = ByteArray(rawSize.coerceAtMost((fileLen - 10).toInt()))
                        raf.readFully(tagBody)
                        tags = parseId3v2Body(major, hdr[5].toInt() and 0xFF, tagBody)
                    }
                }
            }

            val tech = inspectMpegFrames(raf, tagSize.toLong(), fileLen)
            return InspectedAudioFile(technical = tech, tags = tags)
        }
    }

    fun write(file: File, tags: AudioTagData): Boolean {
        val fileLen = file.length()
        if (fileLen <= 0L) return false

        val existingTagEnd = RandomAccessFile(file, "r").use { raf ->
            if (fileLen >= 10) {
                val hdr = ByteArray(10)
                raf.readFully(hdr)
                if (hdr[0] == 'I'.code.toByte() && hdr[1] == 'D'.code.toByte() && hdr[2] == '3'.code.toByte()) {
                    (10 + decodeSynchsafeInt(hdr, 6)).toLong().coerceAtMost(fileLen)
                } else 0L
            } else 0L
        }

        val id3Block = buildId3v23Block(tags)
        val tempOut = File(file.parentFile, "${file.name}.tagtmp")
        return try {
            tempOut.outputStream().use { out ->
                out.write(id3Block)
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(existingTagEnd)
                    val buf = ByteArray(16_384)
                    while (true) {
                        val read = raf.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                    }
                }
                out.flush()
            }
            if (!file.delete() || !tempOut.renameTo(file)) {
                tempOut.copyTo(file, overwrite = true)
                tempOut.delete()
            }
            true
        } catch (_: Exception) {
            tempOut.delete()
            false
        }
    }

    private fun parseId3v2Body(major: Int, flags: Int, body: ByteArray): AudioTagData {
        var pos = 0
        if ((flags and 0x40) != 0 && body.size >= 4) {
            // Skip extended header
            val extSize = if (major == 4) decodeSynchsafeInt(body, 0) else readInt32BE(body, 0)
            pos += (extSize + if (major == 4) 0 else 4).coerceAtLeast(0)
        }

        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var albumArtist: String? = null
        var trackNumber: Int? = null
        var discNumber: Int? = null
        var year: Int? = null
        var releaseDate: String? = null
        var genre: String? = null
        var isrc: String? = null
        var version: String? = null
        var provenance: String? = null
        var artwork: EmbeddedArtwork? = null

        val headerSize = if (major == 2) 6 else 10
        while (pos + headerSize <= body.size) {
            if (body[pos] == 0.toByte()) break // padding
            val frameId: String
            val frameSize: Int
            if (major == 2) {
                frameId = String(body, pos, 3, StandardCharsets.ISO_8859_1)
                frameSize = ((body[pos + 3].toInt() and 0xFF) shl 16) or
                    ((body[pos + 4].toInt() and 0xFF) shl 8) or
                    (body[pos + 5].toInt() and 0xFF)
                pos += 6
            } else {
                frameId = String(body, pos, 4, StandardCharsets.ISO_8859_1)
                frameSize = if (major == 4) decodeSynchsafeInt(body, pos + 4) else readInt32BE(body, pos + 4)
                pos += 10
            }
            if (frameSize <= 0 || pos + frameSize > body.size) break
            val payload = body.copyOfRange(pos, pos + frameSize)
            pos += frameSize

            when (frameId) {
                "TIT2", "TT2" -> title = decodeTextFrame(payload)?.takeIf { it.isNotBlank() }
                "TPE1", "TP1" -> artist = decodeTextFrame(payload)?.takeIf { it.isNotBlank() }
                "TALB", "TAL" -> album = decodeTextFrame(payload)?.takeIf { it.isNotBlank() }
                "TPE2", "TP2" -> albumArtist = decodeTextFrame(payload)?.takeIf { it.isNotBlank() }
                "TRCK", "TRK" -> trackNumber = decodeTextFrame(payload)?.substringBefore('/')?.trim()?.toIntOrNull()
                "TPOS", "TPA" -> discNumber = decodeTextFrame(payload)?.substringBefore('/')?.trim()?.toIntOrNull()
                "TDRC", "TYER", "TYE" -> {
                    val rawDate = decodeTextFrame(payload)?.trim()
                    if (!rawDate.isNullOrBlank()) {
                        if (releaseDate == null) releaseDate = rawDate
                        if (year == null) year = rawDate.take(4).toIntOrNull()
                    }
                }
                "TCON", "TCO" -> genre = decodeTextFrame(payload)?.takeIf { it.isNotBlank() }
                "TSRC" -> isrc = decodeTextFrame(payload)?.trim()?.takeIf { it.isNotBlank() }
                "TXXX" -> {
                    val pair = decodeTxxxFrame(payload)
                    if (pair != null) {
                        when (pair.first.uppercase()) {
                            "FSX_PROVENANCE" -> provenance = pair.second
                            "FSX_VERSION", "VERSION" -> version = pair.second
                            "ISRC" -> if (isrc == null) isrc = pair.second
                        }
                    }
                }
                "APIC" -> if (artwork == null) artwork = decodeApicFrame(payload)
            }
        }

        return AudioTagData(
            title = title,
            artist = artist,
            album = album,
            albumArtist = albumArtist,
            trackNumber = trackNumber,
            discNumber = discNumber,
            year = year,
            releaseDate = releaseDate,
            genre = genre,
            isrc = isrc,
            recordingVersion = version,
            provenance = provenance,
            artwork = artwork,
        )
    }

    private fun buildId3v23Block(tags: AudioTagData): ByteArray {
        val framesOut = ByteArrayOutputStream()
        fun writeTextFrame(id: String, value: String?) {
            val clean = value?.trim()?.takeIf { it.isNotBlank() } ?: return
            val encoded = clean.toByteArray(StandardCharsets.UTF_16)
            val payload = ByteArray(1 + encoded.size)
            payload[0] = 0x01 // UTF-16 with BOM (universally supported in ID3v2.3)
            System.arraycopy(encoded, 0, payload, 1, encoded.size)
            writeFrame(framesOut, id, payload)
        }

        fun writeTxxxFrame(desc: String, value: String?) {
            val clean = value?.trim()?.takeIf { it.isNotBlank() } ?: return
            val dBytes = (desc + "\u0000").toByteArray(StandardCharsets.UTF_16)
            val vBytes = clean.toByteArray(StandardCharsets.UTF_16)
            // UTF-16 BOM appears on both strings if we use UTF_16; use UTF_16LE + single BOM
            val dLe = desc.toByteArray(StandardCharsets.UTF_16LE)
            val vLe = clean.toByteArray(StandardCharsets.UTF_16LE)
            val payload = ByteArrayOutputStream()
            payload.write(0x01)
            payload.write(0xFF)
            payload.write(0xFE)
            payload.write(dLe)
            payload.write(0x00)
            payload.write(0x00)
            payload.write(0xFF)
            payload.write(0xFE)
            payload.write(vLe)
            writeFrame(framesOut, "TXXX", payload.toByteArray())
            // suppress unused warning
            @Suppress("UNUSED_VARIABLE") val ignored = dBytes.size + vBytes.size
        }

        writeTextFrame("TIT2", tags.title)
        writeTextFrame("TPE1", tags.artist)
        writeTextFrame("TALB", tags.album)
        writeTextFrame("TPE2", tags.albumArtist)
        tags.trackNumber?.let { writeTextFrame("TRCK", it.toString()) }
        tags.discNumber?.let { writeTextFrame("TPOS", it.toString()) }
        tags.year?.let { writeTextFrame("TYER", it.toString()) }
        tags.releaseDate?.let { writeTextFrame("TDRC", it) }
        writeTextFrame("TCON", tags.genre)
        writeTextFrame("TSRC", tags.isrc)
        writeTxxxFrame("FSX_PROVENANCE", tags.provenance)
        writeTxxxFrame("FSX_VERSION", tags.recordingVersion)

        tags.artwork?.let { art ->
            if (art.bytes.isNotEmpty()) {
                val apic = ByteArrayOutputStream()
                apic.write(0x00) // ISO-8859-1 MIME + desc
                apic.write(art.mimeType.toByteArray(StandardCharsets.ISO_8859_1))
                apic.write(0x00)
                apic.write(0x03) // Front Cover
                apic.write("Cover".toByteArray(StandardCharsets.ISO_8859_1))
                apic.write(0x00)
                apic.write(art.bytes)
                writeFrame(framesOut, "APIC", apic.toByteArray())
            }
        }

        // 128-byte padding for fast future edits
        framesOut.write(ByteArray(128))
        val body = framesOut.toByteArray()

        val result = ByteArrayOutputStream(10 + body.size)
        result.write("ID3".toByteArray(StandardCharsets.ISO_8859_1))
        result.write(3) // v2.3
        result.write(0)
        result.write(0) // flags
        result.write(encodeSynchsafeInt(body.size))
        result.write(body)
        return result.toByteArray()
    }

    private fun writeFrame(out: ByteArrayOutputStream, id: String, payload: ByteArray) {
        out.write(id.toByteArray(StandardCharsets.ISO_8859_1), 0, 4)
        val size = payload.size
        out.write((size ushr 24) and 0xFF)
        out.write((size ushr 16) and 0xFF)
        out.write((size ushr 8) and 0xFF)
        out.write(size and 0xFF)
        out.write(0)
        out.write(0)
        out.write(payload)
    }

    private fun inspectMpegFrames(raf: RandomAccessFile, audioStartOffset: Long, fileLen: Long): AudioTechnicalInfo {
        raf.seek(audioStartOffset)
        val scanLen = minOf(32_768L, (fileLen - audioStartOffset).coerceAtLeast(0L)).toInt()
        if (scanLen < 4) {
            return AudioTechnicalInfo("mp3", "audio/mpeg", "mp3", fileSizeBytes = fileLen, isPlayableStream = false)
        }
        val buf = ByteArray(scanLen)
        raf.readFully(buf)

        for (i in 0 until buf.size - 4) {
            val b0 = buf[i].toInt() and 0xFF
            val b1 = buf[i + 1].toInt() and 0xFF
            if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) {
                val versionBits = (b1 ushr 3) and 0x03
                val layerBits = (b1 ushr 1) and 0x03
                if (versionBits == 1 || layerBits != 1) continue // require Layer III, not reserved version

                val b2 = buf[i + 2].toInt() and 0xFF
                val bitrateIdx = (b2 ushr 4) and 0x0F
                val srIdx = (b2 ushr 2) and 0x03
                if (bitrateIdx == 0 || bitrateIdx == 15 || srIdx == 3) continue

                val b3 = buf[i + 3].toInt() and 0xFF
                val channelMode = (b3 ushr 6) and 0x03
                val channels = if (channelMode == 3) 1 else 2

                val isMpeg1 = versionBits == 3
                val bitrateKbps = if (isMpeg1) BITRATES_V1_L3[bitrateIdx] else BITRATES_V2_L3[bitrateIdx]
                val sampleRate = when (versionBits) {
                    3 -> SAMPLE_RATES_V1[srIdx]
                    2 -> SAMPLE_RATES_V2[srIdx]
                    0 -> SAMPLE_RATES_V25[srIdx]
                    else -> 0
                }
                if (bitrateKbps <= 0 || sampleRate <= 0) continue

                val audioBytes = (fileLen - audioStartOffset - i).coerceAtLeast(0L)
                val durationMs = ((audioBytes * 8L) / bitrateKbps.toLong()).takeIf { it > 0L }

                return AudioTechnicalInfo(
                    containerFormat = "mp3",
                    mimeType = "audio/mpeg",
                    codec = "mp3",
                    bitrateKbps = bitrateKbps,
                    sampleRateHz = sampleRate,
                    channelCount = channels,
                    durationMs = durationMs,
                    fileSizeBytes = fileLen,
                    isPlayableStream = true,
                )
            }
        }
        return AudioTechnicalInfo("mp3", "audio/mpeg", "mp3", fileSizeBytes = fileLen, isPlayableStream = fileLen >= 1024L)
    }

    private fun decodeTextFrame(payload: ByteArray): String? {
        if (payload.isEmpty()) return null
        val encodingByte = payload[0].toInt() and 0xFF
        val data = payload.copyOfRange(1, payload.size)
        val charset = encodingToCharset(encodingByte)
        return String(data, charset).trim('\u0000', ' ', '\uFEFF')
    }

    private fun decodeTxxxFrame(payload: ByteArray): Pair<String, String>? {
        if (payload.size < 2) return null
        val enc = payload[0].toInt() and 0xFF
        val charset = encodingToCharset(enc)
        val raw = payload.copyOfRange(1, payload.size)
        val sepIndex = if (enc == 1 || enc == 2) findDoubleNull(raw) else raw.indexOf(0.toByte())
        if (sepIndex < 0) return null
        val key = String(raw, 0, sepIndex, charset).trim('\u0000', '\uFEFF', ' ')
        val step = if (enc == 1 || enc == 2) 2 else 1
        val valStart = (sepIndex + step).coerceAtMost(raw.size)
        val value = String(raw, valStart, raw.size - valStart, charset).trim('\u0000', '\uFEFF', ' ')
        return key to value
    }

    private fun decodeApicFrame(payload: ByteArray): EmbeddedArtwork? {
        if (payload.size < 8) return null
        val enc = payload[0].toInt() and 0xFF
        var idx = 1
        val mimeEnd = payload.indexOfFrom(0.toByte(), idx) ?: return null
        val mime = String(payload, idx, mimeEnd - idx, StandardCharsets.ISO_8859_1)
            .ifBlank { "image/jpeg" }
        idx = mimeEnd + 1
        if (idx >= payload.size) return null
        idx++ // skip picture type byte
        val descEnd = if (enc == 1 || enc == 2) {
            findDoubleNullFrom(payload, idx) ?: return null
        } else {
            payload.indexOfFrom(0.toByte(), idx) ?: return null
        }
        val step = if (enc == 1 || enc == 2) 2 else 1
        val dataStart = descEnd + step
        if (dataStart >= payload.size) return null
        return EmbeddedArtwork(payload.copyOfRange(dataStart, payload.size), mime)
    }

    private fun encodingToCharset(enc: Int): Charset = when (enc) {
        1 -> StandardCharsets.UTF_16
        2 -> StandardCharsets.UTF_16BE
        3 -> StandardCharsets.UTF_8
        else -> StandardCharsets.ISO_8859_1
    }

    private fun findDoubleNull(arr: ByteArray): Int = findDoubleNullFrom(arr, 0) ?: -1

    private fun findDoubleNullFrom(arr: ByteArray, start: Int): Int? {
        var i = start
        while (i + 1 < arr.size) {
            if (arr[i] == 0.toByte() && arr[i + 1] == 0.toByte()) return i
            i += 2
        }
        return null
    }

    private fun ByteArray.indexOfFrom(target: Byte, start: Int): Int? {
        for (i in start until size) if (this[i] == target) return i
        return null
    }

    private fun decodeSynchsafeInt(b: ByteArray, offset: Int): Int =
        ((b[offset].toInt() and 0x7F) shl 21) or
            ((b[offset + 1].toInt() and 0x7F) shl 14) or
            ((b[offset + 2].toInt() and 0x7F) shl 7) or
            (b[offset + 3].toInt() and 0x7F)

    private fun encodeSynchsafeInt(v: Int): ByteArray = byteArrayOf(
        ((v ushr 21) and 0x7F).toByte(),
        ((v ushr 14) and 0x7F).toByte(),
        ((v ushr 7) and 0x7F).toByte(),
        (v and 0x7F).toByte(),
    )

    private fun readInt32BE(b: ByteArray, offset: Int): Int =
        ((b[offset].toInt() and 0xFF) shl 24) or
            ((b[offset + 1].toInt() and 0xFF) shl 16) or
            ((b[offset + 2].toInt() and 0xFF) shl 8) or
            (b[offset + 3].toInt() and 0xFF)
}
