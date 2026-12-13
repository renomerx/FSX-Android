/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.scanner.metadata

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin ISO BMFF (M4A / MP4) metadata reader & writer for moov/udta/meta/ilst
 * atoms (©nam, ©ART, ©alb, aART, trkn, disk, ©day, ©gen, covr) with mvhd duration
 * inspection and automatic stco/co64 chunk offset adjustment when moov precedes mdat.
 */
object Mp4TagCodec {

    private data class Atom(
        val type: String,
        val start: Int,
        val end: Int,
        val headerSize: Int,
    ) {
        val dataStart: Int get() = start + headerSize
        val size: Int get() = end - start
    }

    fun read(file: File): InspectedAudioFile {
        val fileLen = file.length()
        if (fileLen < 16L || fileLen > 256L * 1024L * 1024L) {
            return InspectedAudioFile(
                AudioTechnicalInfo("m4a", "audio/mp4", "aac", fileSizeBytes = fileLen, isPlayableStream = fileLen >= 1024L),
                AudioTagData(),
            )
        }
        val bytes = file.readBytes()
        val topAtoms = parseAtoms(bytes, 0, bytes.size)
        val moov = topAtoms.firstOrNull { it.type == "moov" }
            ?: return InspectedAudioFile(
                AudioTechnicalInfo("m4a", "audio/mp4", "aac", fileSizeBytes = fileLen, isPlayableStream = false),
                AudioTagData(),
            )

        val moovChildren = parseAtoms(bytes, moov.dataStart, moov.end)
        val durationMs = moovChildren.firstOrNull { it.type == "mvhd" }?.let { parseMvhdDurationMs(bytes, it) }
        val udta = moovChildren.firstOrNull { it.type == "udta" }
        val meta = udta?.let { parseAtoms(bytes, it.dataStart, it.end).firstOrNull { c -> c.type == "meta" } }
        val ilst = meta?.let { parseAtoms(bytes, it.dataStart + 4, it.end).firstOrNull { c -> c.type == "ilst" } }

        val tags = if (ilst != null) parseIlst(bytes, ilst) else AudioTagData()
        val bitrateKbps = if (durationMs != null && durationMs > 0L) {
            ((fileLen * 8L) / durationMs).toInt().takeIf { it > 0 }
        } else null

        return InspectedAudioFile(
            technical = AudioTechnicalInfo(
                containerFormat = "m4a",
                mimeType = "audio/mp4",
                codec = "aac",
                bitrateKbps = bitrateKbps,
                sampleRateHz = null,
                channelCount = null,
                durationMs = durationMs,
                fileSizeBytes = fileLen,
                isPlayableStream = topAtoms.any { it.type == "mdat" },
            ),
            tags = tags,
        )
    }

    fun write(file: File, tags: AudioTagData): Boolean {
        val fileLen = file.length()
        if (fileLen < 16L || fileLen > 256L * 1024L * 1024L) return false
        return try {
            val bytes = file.readBytes()
            val topAtoms = parseAtoms(bytes, 0, bytes.size)
            val moov = topAtoms.firstOrNull { it.type == "moov" } ?: return false
            val mdat = topAtoms.firstOrNull { it.type == "mdat" } ?: return false

            val moovChildren = parseAtoms(bytes, moov.dataStart, moov.end)
            val newUdta = buildUdtaAtom(tags)

            val newMoovBody = ByteArrayOutputStream()
            for (child in moovChildren) {
                if (child.type != "udta") {
                    newMoovBody.write(bytes, child.start, child.size)
                }
            }
            newMoovBody.write(newUdta)
            val moovPayload = newMoovBody.toByteArray()
            val newMoov = wrapAtom("moov", moovPayload)

            val delta = newMoov.size - moov.size
            val moovBeforeMdat = moov.start < mdat.start
            if (moovBeforeMdat && delta != 0) {
                shiftChunkOffsetsInPlace(newMoov, 8, newMoov.size, delta)
            }

            val out = ByteArrayOutputStream(bytes.size + delta)
            out.write(bytes, 0, moov.start)
            out.write(newMoov)
            out.write(bytes, moov.end, bytes.size - moov.end)

            val tempOut = File(file.parentFile, "${file.name}.tagtmp")
            tempOut.writeBytes(out.toByteArray())
            if (!file.delete() || !tempOut.renameTo(file)) {
                tempOut.copyTo(file, overwrite = true)
                tempOut.delete()
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun parseIlst(bytes: ByteArray, ilst: Atom): AudioTagData {
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var albumArtist: String? = null
        var trackNumber: Int? = null
        var discNumber: Int? = null
        var year: Int? = null
        var releaseDate: String? = null
        var genre: String? = null
        var artwork: EmbeddedArtwork? = null

        for (item in parseAtoms(bytes, ilst.dataStart, ilst.end)) {
            val dataAtom = parseAtoms(bytes, item.dataStart, item.end).firstOrNull { it.type == "data" } ?: continue
            if (dataAtom.dataStart + 8 > dataAtom.end) continue
            val typeIndicator = readInt32BE(bytes, dataAtom.dataStart)
            val payloadStart = dataAtom.dataStart + 8
            val payloadLen = dataAtom.end - payloadStart
            if (payloadLen <= 0) continue

            when (item.type) {
                "\u00A9nam" -> title = String(bytes, payloadStart, payloadLen, StandardCharsets.UTF_8).trim()
                "\u00A9ART" -> artist = String(bytes, payloadStart, payloadLen, StandardCharsets.UTF_8).trim()
                "\u00A9alb" -> album = String(bytes, payloadStart, payloadLen, StandardCharsets.UTF_8).trim()
                "aART" -> albumArtist = String(bytes, payloadStart, payloadLen, StandardCharsets.UTF_8).trim()
                "\u00A9day" -> {
                    val raw = String(bytes, payloadStart, payloadLen, StandardCharsets.UTF_8).trim()
                    releaseDate = raw
                    year = raw.take(4).toIntOrNull()
                }
                "\u00A9gen" -> genre = String(bytes, payloadStart, payloadLen, StandardCharsets.UTF_8).trim()
                "trkn" -> if (payloadLen >= 4) {
                    trackNumber = ((bytes[payloadStart + 2].toInt() and 0xFF) shl 8) or
                        (bytes[payloadStart + 3].toInt() and 0xFF)
                }
                "disk" -> if (payloadLen >= 4) {
                    discNumber = ((bytes[payloadStart + 2].toInt() and 0xFF) shl 8) or
                        (bytes[payloadStart + 3].toInt() and 0xFF)
                }
                "covr" -> if (artwork == null) {
                    val mime = if (typeIndicator == 14) "image/png" else "image/jpeg"
                    artwork = EmbeddedArtwork(bytes.copyOfRange(payloadStart, dataAtom.end), mime)
                }
            }
        }

        return AudioTagData(
            title = title,
            artist = artist,
            album = album,
            albumArtist = albumArtist,
            trackNumber = trackNumber?.takeIf { it > 0 },
            discNumber = discNumber?.takeIf { it > 0 },
            year = year,
            releaseDate = releaseDate,
            genre = genre,
            artwork = artwork,
        )
    }

    private fun buildUdtaAtom(tags: AudioTagData): ByteArray {
        val ilstBody = ByteArrayOutputStream()
        fun addTextItem(atomType: String, value: String?) {
            val clean = value?.trim()?.takeIf { it.isNotBlank() } ?: return
            ilstBody.write(wrapIlstData(atomType, 1, clean.toByteArray(StandardCharsets.UTF_8)))
        }

        addTextItem("\u00A9nam", tags.title)
        addTextItem("\u00A9ART", tags.artist)
        addTextItem("\u00A9alb", tags.album)
        addTextItem("aART", tags.albumArtist)
        addTextItem("\u00A9day", tags.releaseDate ?: tags.year?.toString())
        addTextItem("\u00A9gen", tags.genre)
        tags.trackNumber?.let { trk ->
            val buf = byteArrayOf(0, 0, ((trk ushr 8) and 0xFF).toByte(), (trk and 0xFF).toByte(), 0, 0, 0, 0)
            ilstBody.write(wrapIlstData("trkn", 0, buf))
        }
        tags.discNumber?.let { dsk ->
            val buf = byteArrayOf(0, 0, ((dsk ushr 8) and 0xFF).toByte(), (dsk and 0xFF).toByte(), 0, 0)
            ilstBody.write(wrapIlstData("disk", 0, buf))
        }
        tags.artwork?.let { art ->
            val typeInd = if (art.mimeType.contains("png", ignoreCase = true)) 14 else 13
            ilstBody.write(wrapIlstData("covr", typeInd, art.bytes))
        }

        val ilst = wrapAtom("ilst", ilstBody.toByteArray())
        val metaOut = ByteArrayOutputStream(4 + ilst.size)
        metaOut.write(byteArrayOf(0, 0, 0, 0)) // full box version/flags
        metaOut.write(ilst)
        val meta = wrapAtom("meta", metaOut.toByteArray())
        return wrapAtom("udta", meta)
    }

    private fun wrapIlstData(type: String, typeIndicator: Int, payload: ByteArray): ByteArray {
        val dataBody = ByteArrayOutputStream(8 + payload.size)
        writeInt32BE(dataBody, typeIndicator)
        writeInt32BE(dataBody, 0) // locale
        dataBody.write(payload)
        return wrapAtom(type, wrapAtom("data", dataBody.toByteArray()))
    }

    private fun wrapAtom(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(8 + payload.size)
        writeInt32BE(out, 8 + payload.size)
        out.write(type.toByteArray(StandardCharsets.ISO_8859_1), 0, 4)
        out.write(payload)
        return out.toByteArray()
    }

    private fun shiftChunkOffsetsInPlace(buf: ByteArray, start: Int, end: Int, delta: Int) {
        val containerTypes = setOf("moov", "trak", "mdia", "minf", "stbl")
        for (atom in parseAtoms(buf, start, end)) {
            when (atom.type) {
                in containerTypes -> shiftChunkOffsetsInPlace(buf, atom.dataStart, atom.end, delta)
                "stco" -> if (atom.dataStart + 8 <= atom.end) {
                    val count = readInt32BE(buf, atom.dataStart + 4)
                    var pos = atom.dataStart + 8
                    repeat(count.coerceAtLeast(0)) {
                        if (pos + 4 <= atom.end) {
                            val oldVal = readInt32BE(buf, pos)
                            writeInt32BEInPlace(buf, pos, oldVal + delta)
                            pos += 4
                        }
                    }
                }
                "co64" -> if (atom.dataStart + 8 <= atom.end) {
                    val count = readInt32BE(buf, atom.dataStart + 4)
                    var pos = atom.dataStart + 8
                    repeat(count.coerceAtLeast(0)) {
                        if (pos + 8 <= atom.end) {
                            val oldVal = readInt64BE(buf, pos)
                            writeInt64BEInPlace(buf, pos, oldVal + delta.toLong())
                            pos += 8
                        }
                    }
                }
            }
        }
    }

    private fun parseMvhdDurationMs(bytes: ByteArray, mvhd: Atom): Long? {
        val p = mvhd.dataStart
        if (p + 24 > mvhd.end) return null
        val version = bytes[p].toInt() and 0xFF
        return if (version == 0) {
            val timescale = readInt32BE(bytes, p + 12).toLong() and 0xFFFFFFFFL
            val duration = readInt32BE(bytes, p + 16).toLong() and 0xFFFFFFFFL
            if (timescale > 0L && duration > 0L) (duration * 1000L) / timescale else null
        } else if (version == 1 && p + 32 <= mvhd.end) {
            val timescale = readInt32BE(bytes, p + 20).toLong() and 0xFFFFFFFFL
            val duration = readInt64BE(bytes, p + 24)
            if (timescale > 0L && duration > 0L) (duration * 1000L) / timescale else null
        } else null
    }

    private fun parseAtoms(bytes: ByteArray, start: Int, end: Int): List<Atom> {
        val result = mutableListOf<Atom>()
        var pos = start
        while (pos + 8 <= end) {
            val size32 = readInt32BE(bytes, pos).toLong() and 0xFFFFFFFFL
            val type = String(bytes, pos + 4, 4, StandardCharsets.ISO_8859_1)
            val atomSize: Int
            val hdrSize: Int
            if (size32 == 1L && pos + 16 <= end) {
                atomSize = readInt64BE(bytes, pos + 8).toInt().coerceAtMost(end - pos)
                hdrSize = 16
            } else if (size32 == 0L) {
                atomSize = end - pos
                hdrSize = 8
            } else {
                atomSize = size32.toInt()
                hdrSize = 8
            }
            if (atomSize < hdrSize || pos + atomSize > end) break
            result += Atom(type = type, start = pos, end = pos + atomSize, headerSize = hdrSize)
            pos += atomSize
        }
        return result
    }

    private fun readInt32BE(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or
            ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or
            (b[o + 3].toInt() and 0xFF)

    private fun readInt64BE(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xFF) shl 56) or
            ((b[o + 1].toLong() and 0xFF) shl 48) or
            ((b[o + 2].toLong() and 0xFF) shl 40) or
            ((b[o + 3].toLong() and 0xFF) shl 32) or
            ((b[o + 4].toLong() and 0xFF) shl 24) or
            ((b[o + 5].toLong() and 0xFF) shl 16) or
            ((b[o + 6].toLong() and 0xFF) shl 8) or
            (b[o + 7].toLong() and 0xFF)

    private fun writeInt32BE(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeInt32BEInPlace(b: ByteArray, o: Int, v: Int) {
        b[o] = ((v ushr 24) and 0xFF).toByte()
        b[o + 1] = ((v ushr 16) and 0xFF).toByte()
        b[o + 2] = ((v ushr 8) and 0xFF).toByte()
        b[o + 3] = (v and 0xFF).toByte()
    }

    private fun writeInt64BEInPlace(b: ByteArray, o: Int, v: Long) {
        b[o] = ((v ushr 56) and 0xFF).toByte()
        b[o + 1] = ((v ushr 48) and 0xFF).toByte()
        b[o + 2] = ((v ushr 40) and 0xFF).toByte()
        b[o + 3] = ((v ushr 32) and 0xFF).toByte()
        b[o + 4] = ((v ushr 24) and 0xFF).toByte()
        b[o + 5] = ((v ushr 16) and 0xFF).toByte()
        b[o + 6] = ((v ushr 8) and 0xFF).toByte()
        b[o + 7] = (v and 0xFF).toByte()
    }
}
