/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.scanner.download

import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import java.io.File

data class ValidatedAudioFormat(
    val extension: String,
    val mimeType: String,
)

/**
 * Inspects HTTP Content-Type and actual container header bytes so FSX never
 * saves HTML error pages, JSON payloads, archives, or executables as .mp3 files.
 */
object AudioFormatValidator {

    private val HTML_OR_TEXT_SNIPPETS = listOf(
        "<!doctype",
        "<html",
        "<head",
        "<body",
        "<script",
        "<?xml",
    )

    private val BLOCKED_MIME_PREFIXES = listOf(
        "text/",
        "application/json",
        "application/xml",
        "application/xhtml",
        "application/zip",
        "application/octet-stream", // Require magic-byte verification if server claims generic octet-stream
        "image/",
        "video/mp4",
    )

    fun inspectBytes(
        headerBytes: ByteArray,
        reportedMimeType: String? = null,
        urlHint: String? = null,
    ): FsxResult<ValidatedAudioFormat> {
        if (headerBytes.size < 4) {
            return FsxResult.Error(
                message = "Downloaded file is too small or empty to be valid audio.",
                code = ErrorCode.CORRUPT_MEDIA,
            )
        }

        val cleanMime = reportedMimeType?.substringBefore(';')?.trim()?.lowercase()
        if (cleanMime != null && (cleanMime.startsWith("text/") || cleanMime.contains("html") || cleanMime.contains("json") || cleanMime.contains("xml"))) {
            return FsxResult.Error(
                message = "Server returned non-audio content type ($cleanMime).",
                code = ErrorCode.INVALID_FORMAT,
            )
        }

        // Check for HTML / XML / JSON payloads disguised with audio URLs
        val asciiPrefix = headerBytes.copyOfRange(0, minOf(headerBytes.size, 64))
            .decodeToString()
            .trimStart()
            .lowercase()
        if (HTML_OR_TEXT_SNIPPETS.any { asciiPrefix.startsWith(it) } ||
            asciiPrefix.startsWith("{") ||
            asciiPrefix.startsWith("[")
        ) {
            return FsxResult.Error(
                message = "Downloaded payload appears to be text/HTML/JSON rather than audio.",
                code = ErrorCode.CORRUPT_MEDIA,
            )
        }

        // Reject ZIP / APK / ELF / PE binaries
        if ((headerBytes[0] == 0x50.toByte() && headerBytes[1] == 0x4B.toByte() && headerBytes[2] == 0x03.toByte()) ||
            (headerBytes[0] == 0x7F.toByte() && headerBytes[1] == 'E'.code.toByte() && headerBytes[2] == 'L'.code.toByte() && headerBytes[3] == 'F'.code.toByte()) ||
            (headerBytes[0] == 'M'.code.toByte() && headerBytes[1] == 'Z'.code.toByte())
        ) {
            return FsxResult.Error(
                message = "Rejected non-audio binary container.",
                code = ErrorCode.CORRUPT_MEDIA,
            )
        }

        // Signature detection
        detectBySignature(headerBytes)?.let { return FsxResult.Success(it) }

        // If header isn't recognized by signature and server sent a known blocked MIME type
        if (cleanMime != null && BLOCKED_MIME_PREFIXES.any { cleanMime.startsWith(it) }) {
            return FsxResult.Error(
                message = "Unrecognized audio container for content type $cleanMime.",
                code = ErrorCode.CORRUPT_MEDIA,
            )
        }

        // Fallback to strict explicit audio/* MIME match if header wasn't decisive (e.g. VBR MP3 without ID3 at offset 0)
        mimeToFormat(cleanMime)?.let { return FsxResult.Success(it) }

        val extHint = urlHint?.substringBefore('?')?.substringBefore('#')?.substringAfterLast('.', "")?.lowercase()
        if (extHint in setOf("mp3", "flac", "m4a", "ogg", "opus", "wav", "aac", "webm")) {
            return mimeToFormat(extensionToMime(extHint!!))?.let { FsxResult.Success(it) }
                ?: FsxResult.Error("Unsupported audio format", code = ErrorCode.INVALID_FORMAT)
        }

        return FsxResult.Error(
            message = "Could not verify audio container format.",
            code = ErrorCode.CORRUPT_MEDIA,
        )
    }

    fun inspectFile(
        file: File,
        reportedMimeType: String? = null,
        urlHint: String? = null,
    ): FsxResult<ValidatedAudioFormat> {
        if (!file.exists() || file.length() < 1024L) {
            return FsxResult.Error(
                message = "Downloaded file is missing or incomplete (${file.length()} bytes).",
                code = ErrorCode.CORRUPT_MEDIA,
            )
        }
        val header = ByteArray(128)
        val readCount = file.inputStream().use { it.read(header) }
        if (readCount <= 0) {
            return FsxResult.Error("Downloaded file is unreadable.", code = ErrorCode.CORRUPT_MEDIA)
        }
        return inspectBytes(header.copyOf(readCount), reportedMimeType, urlHint)
    }

    private fun detectBySignature(b: ByteArray): ValidatedAudioFormat? {
        // FLAC: "fLaC"
        if (b.size >= 4 && b[0] == 'f'.code.toByte() && b[1] == 'L'.code.toByte() &&
            b[2] == 'a'.code.toByte() && b[3] == 'C'.code.toByte()
        ) {
            return ValidatedAudioFormat("flac", "audio/flac")
        }

        // Ogg: "OggS" (distinguish OpusHead vs Vorbis)
        if (b.size >= 4 && b[0] == 'O'.code.toByte() && b[1] == 'g'.code.toByte() &&
            b[2] == 'g'.code.toByte() && b[3] == 'S'.code.toByte()
        ) {
            val preview = b.decodeToString()
            return if ("OpusHead" in preview) {
                ValidatedAudioFormat("opus", "audio/opus")
            } else {
                ValidatedAudioFormat("ogg", "audio/ogg")
            }
        }

        // MP4 / M4A: bytes 4..7 == "ftyp"
        if (b.size >= 12 && b[4] == 'f'.code.toByte() && b[5] == 't'.code.toByte() &&
            b[6] == 'y'.code.toByte() && b[7] == 'p'.code.toByte()
        ) {
            return ValidatedAudioFormat("m4a", "audio/mp4")
        }

        // WAV: "RIFF" ... "WAVE"
        if (b.size >= 12 && b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() &&
            b[8] == 'W'.code.toByte() && b[9] == 'A'.code.toByte() &&
            b[10] == 'V'.code.toByte() && b[11] == 'E'.code.toByte()
        ) {
            return ValidatedAudioFormat("wav", "audio/wav")
        }

        // WebM / Matroska (EBML header: 1A 45 DF A3)
        if (b.size >= 4 &&
            b[0] == 0x1A.toByte() && b[1] == 0x45.toByte() &&
            b[2] == 0xDF.toByte() && b[3] == 0xA3.toByte()
        ) {
            return ValidatedAudioFormat("webm", "audio/webm")
        }

        // MP3 with ID3v2 header
        if (b.size >= 3 && b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() && b[2] == '3'.code.toByte()) {
            return ValidatedAudioFormat("mp3", "audio/mpeg")
        }

        // Raw ADTS AAC vs MPEG frame sync
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        if (b0 == 0xFF && (b1 and 0xF6) == 0xF0) {
            return ValidatedAudioFormat("aac", "audio/aac")
        }
        if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) {
            return ValidatedAudioFormat("mp3", "audio/mpeg")
        }

        return null
    }

    private fun mimeToFormat(mime: String?): ValidatedAudioFormat? = when (mime) {
        "audio/mpeg", "audio/mp3" -> ValidatedAudioFormat("mp3", "audio/mpeg")
        "audio/flac", "audio/x-flac" -> ValidatedAudioFormat("flac", "audio/flac")
        "audio/mp4", "audio/m4a", "audio/x-m4a" -> ValidatedAudioFormat("m4a", "audio/mp4")
        "audio/ogg", "application/ogg" -> ValidatedAudioFormat("ogg", "audio/ogg")
        "audio/opus" -> ValidatedAudioFormat("opus", "audio/opus")
        "audio/wav", "audio/x-wav", "audio/wave" -> ValidatedAudioFormat("wav", "audio/wav")
        "audio/aac", "audio/aacp" -> ValidatedAudioFormat("aac", "audio/aac")
        "audio/webm", "video/webm" -> ValidatedAudioFormat("webm", "audio/webm")
        else -> null
    }

    internal fun extensionToMime(ext: String): String = when (ext.lowercase()) {
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "m4a", "mp4" -> "audio/mp4"
        "ogg" -> "audio/ogg"
        "opus" -> "audio/opus"
        "wav" -> "audio/wav"
        "aac" -> "audio/aac"
        "webm" -> "audio/webm"
        else -> ""
    }
}
