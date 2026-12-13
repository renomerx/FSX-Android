/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.scanner.metadata

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin FLAC reader & writer supporting STREAMINFO technical inspection,
 * Vorbis Comment metadata blocks, and FLAC PICTURE (type 3 front cover) blocks.
 */
object FlacTagCodec {

    private const val BLOCK_STREAMINFO = 0
    private const val BLOCK_PADDING = 1
    private const val BLOCK_VORBIS_COMMENT = 4
    private const val BLOCK_PICTURE = 6

    fun read(file: File): InspectedAudioFile {
        val fileLen = file.length()
        RandomAccessFile(file, "r").use { raf ->
            val magic = ByteArray(4)
            raf.readFully(magic)
            if (String(magic, StandardCharsets.ISO_8859_1) != "fLaC") {
                return InspectedAudioFile(
                    AudioTechnicalInfo("flac", "audio/flac", "flac", fileSizeBytes = fileLen, isPlayableStream = false),
                    AudioTagData(),
                )
            }

            var sampleRate: Int? = null
            var channels: Int? = null
            var durationMs: Long? = null
            var tags = AudioTagData()
            var isLast = false

            while (!isLast && raf.filePointer + 4 <= fileLen) {
                val hdr = ByteArray(4)
                raf.readFully(hdr)
                val first = hdr[0].toInt() and 0xFF
                isLast = (first and 0x80) != 0
                val blockType = first and 0x7F
                val blockLen = ((hdr[1].toInt() and 0xFF) shl 16) or
                    ((hdr[2].toInt() and 0xFF) shl 8) or
                    (hdr[3].toInt() and 0xFF)
                if (blockLen < 0 || raf.filePointer + blockLen > fileLen) break

                when (blockType) {
                    BLOCK_STREAMINFO -> {
                        val info = ByteArray(blockLen)
                        raf.readFully(info)
                        if (info.size >= 18) {
                            val b10 = info[10].toInt() and 0xFF
                            val b11 = info[11].toInt() and 0xFF
                            val b12 = info[12].toInt() and 0xFF
                            val b13 = info[13].toInt() and 0xFF
                            val b14 = info[14].toInt() and 0xFF
                            val b15 = info[15].toInt() and 0xFF
                            val b16 = info[16].toInt() and 0xFF
                            val b17 = info[17].toInt() and 0xFF

                            sampleRate = (b10 shl 12) or (b11 shl 4) or (b12 ushr 4)
                            channels = ((b12 ushr 1) and 0x07) + 1
                            val totalSamples = ((b13.toLong() and 0x0F) shl 32) or
                                (b14.toLong() shl 24) or
                                (b15.toLong() shl 16) or
                                (b16.toLong() shl 8) or
                                b17.toLong()
                            if (sampleRate > 0 && totalSamples > 0L) {
                                durationMs = (totalSamples * 1000L) / sampleRate
                            }
                        }
                    }
                    BLOCK_VORBIS_COMMENT -> {
                        val body = ByteArray(blockLen)
                        raf.readFully(body)
                        tags = parseVorbisComment(body, tags)
                    }
                    BLOCK_PICTURE -> {
                        val body = ByteArray(blockLen)
                        raf.readFully(body)
                        val art = parseFlacPicture(body)
                        if (art != null && tags.artwork == null) {
                            tags = tags.copy(artwork = art)
                        }
                    }
                    else -> raf.seek(raf.filePointer + blockLen)
                }
            }

            val audioFramesStart = raf.filePointer
            val audioBytes = (fileLen - audioFramesStart).coerceAtLeast(0L)
            val bitrateKbps = if (durationMs != null && durationMs > 0L) {
                ((audioBytes * 8L) / durationMs).toInt().takeIf { it > 0 }
            } else null

            return InspectedAudioFile(
                technical = AudioTechnicalInfo(
                    containerFormat = "flac",
                    mimeType = "audio/flac",
                    codec = "flac",
                    bitrateKbps = bitrateKbps,
                    sampleRateHz = sampleRate,
                    channelCount = channels,
                    durationMs = durationMs,
                    fileSizeBytes = fileLen,
                    isPlayableStream = (sampleRate ?: 0) > 0 && audioBytes > 0L,
                ),
                tags = tags,
            )
        }
    }

    fun write(file: File, tags: AudioTagData): Boolean {
        val fileLen = file.length()
        if (fileLen < 8L) return false

        val preservedBlocks = mutableListOf<Pair<Int, ByteArray>>()
        var audioOffset = 0L

        RandomAccessFile(file, "r").use { raf ->
            val magic = ByteArray(4)
            raf.readFully(magic)
            if (String(magic, StandardCharsets.ISO_8859_1) != "fLaC") return false

            var isLast = false
            while (!isLast && raf.filePointer + 4 <= fileLen) {
                val hdr = ByteArray(4)
                raf.readFully(hdr)
                val first = hdr[0].toInt() and 0xFF
                isLast = (first and 0x80) != 0
                val blockType = first and 0x7F
                val blockLen = ((hdr[1].toInt() and 0xFF) shl 16) or
                    ((hdr[2].toInt() and 0xFF) shl 8) or
                    (hdr[3].toInt() and 0xFF)
                if (blockLen < 0 || raf.filePointer + blockLen > fileLen) return false

                val body = ByteArray(blockLen)
                raf.readFully(body)
                if (blockType != BLOCK_VORBIS_COMMENT && blockType != BLOCK_PICTURE && blockType != BLOCK_PADDING) {
                    preservedBlocks += blockType to body
                }
            }
            audioOffset = raf.filePointer
        }

        val vorbisBytes = buildVorbisComment(tags)
        val pictureBytes = tags.artwork?.let { buildFlacPicture(it) }

        val allBlocks = buildList {
            addAll(preservedBlocks)
            add(BLOCK_VORBIS_COMMENT to vorbisBytes)
            if (pictureBytes != null) add(BLOCK_PICTURE to pictureBytes)
        }

        val tempOut = File(file.parentFile, "${file.name}.tagtmp")
        return try {
            tempOut.outputStream().use { out ->
                out.write("fLaC".toByteArray(StandardCharsets.ISO_8859_1))
                allBlocks.forEachIndexed { index, (type, body) ->
                    val isLast = index == allBlocks.lastIndex
                    val firstByte = ((if (isLast) 0x80 else 0x00) or (type and 0x7F)).toByte()
                    val len = body.size
                    out.write(
                        byteArrayOf(
                            firstByte,
                            ((len ushr 16) and 0xFF).toByte(),
                            ((len ushr 8) and 0xFF).toByte(),
                            (len and 0xFF).toByte(),
                        )
                    )
                    out.write(body)
                }
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(audioOffset)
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

    private fun parseVorbisComment(body: ByteArray, base: AudioTagData): AudioTagData {
        if (body.size < 8) return base
        var pos = 0
        val vendorLen = readInt32LE(body, pos)
        pos += 4
        if (vendorLen < 0 || pos + vendorLen + 4 > body.size) return base
        pos += vendorLen
        val count = readInt32LE(body, pos)
        pos += 4

        var result = base
        for (i in 0 until count.coerceAtMost(256)) {
            if (pos + 4 > body.size) break
            val len = readInt32LE(body, pos)
            pos += 4
            if (len < 0 || pos + len > body.size) break
            val entry = String(body, pos, len, StandardCharsets.UTF_8)
            pos += len
            val eq = entry.indexOf('=')
            if (eq <= 0) continue
            val key = entry.substring(0, eq).uppercase()
            val value = entry.substring(eq + 1).trim()
            if (value.isBlank()) continue
            result = when (key) {
                "TITLE" -> result.copy(title = value)
                "ARTIST" -> result.copy(artist = value)
                "ALBUM" -> result.copy(album = value)
                "ALBUMARTIST" -> result.copy(albumArtist = value)
                "TRACKNUMBER" -> result.copy(trackNumber = value.substringBefore('/').toIntOrNull())
                "DISCNUMBER" -> result.copy(discNumber = value.substringBefore('/').toIntOrNull())
                "DATE", "YEAR" -> result.copy(
                    releaseDate = result.releaseDate ?: value,
                    year = result.year ?: value.take(4).toIntOrNull(),
                )
                "GENRE" -> result.copy(genre = value)
                "ISRC" -> result.copy(isrc = value)
                "FSX_PROVENANCE" -> result.copy(provenance = value)
                "FSX_VERSION" -> result.copy(recordingVersion = value)
                else -> result
            }
        }
        return result
    }

    private fun parseFlacPicture(body: ByteArray): EmbeddedArtwork? {
        if (body.size < 32) return null
        var pos = 4 // picture type
        val mimeLen = readInt32BE(body, pos); pos += 4
        if (mimeLen < 0 || pos + mimeLen + 4 > body.size) return null
        val mime = String(body, pos, mimeLen, StandardCharsets.ISO_8859_1).ifBlank { "image/jpeg" }
        pos += mimeLen
        val descLen = readInt32BE(body, pos); pos += 4
        if (descLen < 0 || pos + descLen + 20 > body.size) return null
        pos += descLen + 16 // skip width, height, depth, colors
        val dataLen = readInt32BE(body, pos); pos += 4
        if (dataLen <= 0 || pos + dataLen > body.size) return null
        return EmbeddedArtwork(body.copyOfRange(pos, pos + dataLen), mime)
    }

    private fun buildVorbisComment(tags: AudioTagData): ByteArray {
        val entries = mutableListOf<String>()
        tags.title?.takeIf { it.isNotBlank() }?.let { entries += "TITLE=$it" }
        tags.artist?.takeIf { it.isNotBlank() }?.let { entries += "ARTIST=$it" }
        tags.album?.takeIf { it.isNotBlank() }?.let { entries += "ALBUM=$it" }
        tags.albumArtist?.takeIf { it.isNotBlank() }?.let { entries += "ALBUMARTIST=$it" }
        tags.trackNumber?.let { entries += "TRACKNUMBER=$it" }
        tags.discNumber?.let { entries += "DISCNUMBER=$it" }
        (tags.releaseDate ?: tags.year?.toString())?.takeIf { it.isNotBlank() }?.let { entries += "DATE=$it" }
        tags.genre?.takeIf { it.isNotBlank() }?.let { entries += "GENRE=$it" }
        tags.isrc?.takeIf { it.isNotBlank() }?.let { entries += "ISRC=$it" }
        tags.provenance?.takeIf { it.isNotBlank() }?.let { entries += "FSX_PROVENANCE=$it" }
        tags.recordingVersion?.takeIf { it.isNotBlank() }?.let { entries += "FSX_VERSION=$it" }

        val out = ByteArrayOutputStream()
        val vendor = "FSX-Android".toByteArray(StandardCharsets.UTF_8)
        writeInt32LE(out, vendor.size)
        out.write(vendor)
        writeInt32LE(out, entries.size)
        for (entry in entries) {
            val bytes = entry.toByteArray(StandardCharsets.UTF_8)
            writeInt32LE(out, bytes.size)
            out.write(bytes)
        }
        return out.toByteArray()
    }

    private fun buildFlacPicture(artwork: EmbeddedArtwork): ByteArray {
        val out = ByteArrayOutputStream()
        writeInt32BE(out, 3) // Front Cover
        val mimeBytes = artwork.mimeType.toByteArray(StandardCharsets.ISO_8859_1)
        writeInt32BE(out, mimeBytes.size)
        out.write(mimeBytes)
        val descBytes = "Cover".toByteArray(StandardCharsets.UTF_8)
        writeInt32BE(out, descBytes.size)
        out.write(descBytes)
        writeInt32BE(out, 0) // width
        writeInt32BE(out, 0) // height
        writeInt32BE(out, 0) // depth
        writeInt32BE(out, 0) // colors
        writeInt32BE(out, artwork.bytes.size)
        out.write(artwork.bytes)
        return out.toByteArray()
    }

    private fun readInt32LE(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xFF) or
            ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or
            ((b[o + 3].toInt() and 0xFF) shl 24)

    private fun writeInt32LE(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }

    private fun readInt32BE(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or
            ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or
            (b[o + 3].toInt() and 0xFF)

    private fun writeInt32BE(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }
}
