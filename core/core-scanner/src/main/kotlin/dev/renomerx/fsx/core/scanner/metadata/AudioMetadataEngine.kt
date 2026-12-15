/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.scanner.metadata

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.scanner.download.AudioFormatValidator
import dev.renomerx.fsx.core.scanner.download.UrlSecurityValidator
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/**
 * Format-aware metadata inspection, artwork acquisition/caching, tag writing,
 * and post-write verification engine.
 */
object AudioMetadataEngine {

    private const val MAX_ARTWORK_BYTES = 5 * 1024 * 1024 // 5 MB cap
    private const val MAX_ARTWORK_CACHE_FILES = 200

    fun inspectFile(
        file: File,
        formatHint: String? = null,
        androidContext: Context? = null,
    ): InspectedAudioFile {
        val detected = (AudioFormatValidator.inspectFile(file, urlHint = formatHint) as? FsxResult.Success)?.data
        val ext = detected?.extension ?: formatHint?.lowercase() ?: file.extension.lowercase()

        val pureKotlin = when (ext) {
            "mp3" -> runCatching { Mp3TagCodec.read(file) }.getOrNull()
            "flac" -> runCatching { FlacTagCodec.read(file) }.getOrNull()
            "m4a", "mp4" -> runCatching { Mp4TagCodec.read(file) }.getOrNull()
            else -> null
        }

        val androidTech = if (androidContext != null) {
            runCatching { inspectWithAndroidMediaApis(file, ext) }.getOrNull()
        } else null

        val mergedTech = if (pureKotlin != null) {
            pureKotlin.technical.copy(
                sampleRateHz = pureKotlin.technical.sampleRateHz ?: androidTech?.sampleRateHz,
                channelCount = pureKotlin.technical.channelCount ?: androidTech?.channelCount,
                bitrateKbps = pureKotlin.technical.bitrateKbps ?: androidTech?.bitrateKbps,
                durationMs = pureKotlin.technical.durationMs ?: androidTech?.durationMs,
                isPlayableStream = pureKotlin.technical.isPlayableStream && (androidTech?.isPlayableStream ?: true),
            )
        } else {
            androidTech ?: AudioTechnicalInfo(
                containerFormat = ext.ifBlank { "mp3" },
                mimeType = detected?.mimeType ?: "audio/mpeg",
                codec = ext.ifBlank { "mp3" },
                fileSizeBytes = file.length(),
                isPlayableStream = file.length() >= 1024L,
            )
        }

        return InspectedAudioFile(
            technical = mergedTech,
            tags = pureKotlin?.tags ?: AudioTagData(),
        )
    }

    fun writeTagsAndVerify(
        file: File,
        format: String,
        tags: AudioTagData,
    ): Boolean {
        val ext = format.lowercase()
        val backup = File(file.parentFile, "${file.name}.bak")
        return try {
            file.copyTo(backup, overwrite = true)
            val wrote = when (ext) {
                "mp3" -> Mp3TagCodec.write(file, tags)
                "flac" -> FlacTagCodec.write(file, tags)
                "m4a", "mp4" -> Mp4TagCodec.write(file, tags)
                else -> false
            }
            if (!wrote) {
                restoreBackup(file, backup)
                return false
            }
            // Re-open and verify container integrity + written metadata
            val reVerified = inspectFile(file, formatHint = ext)
            val validStream = reVerified.technical.isPlayableStream
            val validTitle = tags.title.isNullOrBlank() || !reVerified.tags.title.isNullOrBlank()
            if (!validStream || !validTitle) {
                restoreBackup(file, backup)
                return false
            }
            backup.delete()
            true
        } catch (e: Exception) {
            Timber.w(e, "Tag write/re-verify failed for ${file.name}")
            restoreBackup(file, backup)
            false
        }
    }

    suspend fun fetchAndValidateArtwork(
        client: HttpClient,
        artworkUrl: String?,
        cacheDir: File? = null,
        androidContext: Context? = null,
    ): EmbeddedArtwork? {
        val rawUrl = artworkUrl?.trim()?.takeIf { it.isNotBlank() } ?: return null
        if (UrlSecurityValidator.validate(rawUrl) !is FsxResult.Success) return null

        return try {
            val resp = client.get(rawUrl)
            if (!resp.status.isSuccess()) return null
            val contentType = resp.headers[HttpHeaders.ContentType]?.substringBefore(';')?.trim()?.lowercase()
            if (contentType != null && !contentType.startsWith("image/")) return null

            val rawBytes = resp.readRawBytes()
            if (rawBytes.size < 64 || rawBytes.size > MAX_ARTWORK_BYTES) return null

            val validated = validateAndNormalizeImage(rawBytes, contentType, androidContext) ?: return null
            if (cacheDir != null) {
                saveArtworkToBoundedCache(cacheDir, rawUrl, validated.bytes)
            }
            validated
        } catch (e: Exception) {
            Timber.w("Artwork fetch skipped: ${e.message}")
            null
        }
    }

    fun saveArtworkToBoundedCache(
        cacheDir: File,
        key: String,
        bytes: ByteArray,
    ): File? {
        return try {
            val artDir = File(cacheDir, "fsx_offline_artwork").apply { if (!exists()) mkdirs() }
            val existing = artDir.listFiles()?.sortedBy { it.lastModified() }.orEmpty()
            if (existing.size >= MAX_ARTWORK_CACHE_FILES) {
                existing.take(existing.size - MAX_ARTWORK_CACHE_FILES + 1).forEach { it.delete() }
            }
            val hash = sha256Hex(key).take(24)
            val out = File(artDir, "$hash.jpg")
            out.writeBytes(bytes)
            out
        } catch (_: Exception) {
            null
        }
    }

    fun validateAndNormalizeImage(
        rawBytes: ByteArray,
        reportedMime: String?,
        androidContext: Context? = null,
    ): EmbeddedArtwork? {
        val isJpeg = rawBytes.size >= 3 &&
            rawBytes[0] == 0xFF.toByte() && rawBytes[1] == 0xD8.toByte() && rawBytes[2] == 0xFF.toByte()
        val isPng = rawBytes.size >= 8 &&
            rawBytes[0] == 0x89.toByte() && rawBytes[1] == 0x50.toByte() &&
            rawBytes[2] == 0x4E.toByte() && rawBytes[3] == 0x47.toByte()
        val isWebP = rawBytes.size >= 12 &&
            rawBytes[0] == 'R'.code.toByte() && rawBytes[1] == 'I'.code.toByte() &&
            rawBytes[8] == 'W'.code.toByte() && rawBytes[9] == 'E'.code.toByte()

        if (!isJpeg && !isPng && !isWebP) return null

        if (androidContext != null) {
            // Decode safely with bounds check and normalize WebP or oversized images to <= 800x800 JPEG
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null

            if (isWebP || opts.outWidth > 1200 || opts.outHeight > 1200) {
                val sample = calculateInSampleSize(opts.outWidth, opts.outHeight, 800, 800)
                val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
                val bmp = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts) ?: return null
                return try {
                    val baos = ByteArrayOutputStream()
                    bmp.compress(Bitmap.CompressFormat.JPEG, 88, baos)
                    EmbeddedArtwork(baos.toByteArray(), "image/jpeg")
                } finally {
                    bmp.recycle()
                }
            }
        }

        val mime = when {
            isPng -> "image/png"
            isJpeg -> "image/jpeg"
            else -> reportedMime ?: "image/jpeg"
        }
        return EmbeddedArtwork(rawBytes, mime)
    }

    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(16_384)
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun inspectWithAndroidMediaApis(file: File, ext: String): AudioTechnicalInfo {
        val extractor = MediaExtractor()
        var sampleRate: Int? = null
        var channels: Int? = null
        var bitrateKbps: Int? = null
        var durationMs: Long? = null
        var hasAudioTrack = false
        var hasVideoTrack = false
        var containerMimeType = AudioFormatValidator.extensionToMime(ext)
        var audioCodec = ext

        try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    hasVideoTrack = true
                    continue
                }
                if (mime.startsWith("audio/") && !hasAudioTrack) {
                    hasAudioTrack = true
                    audioCodec = when (mime.lowercase()) {
                        "audio/mp4a-latm" -> "aac"
                        "audio/mpeg" -> "mp3"
                        "audio/opus" -> "opus"
                        "audio/vorbis" -> "vorbis"
                        "audio/flac" -> "flac"
                        "audio/raw" -> "pcm"
                        else -> mime.substringAfter('/').ifBlank { ext }
                    }
                    if (containerMimeType.isBlank()) {
                        containerMimeType = when (ext.lowercase()) {
                            "m4a", "mp4", "aac" -> "audio/mp4"
                            "opus" -> "audio/opus"
                            "ogg" -> "audio/ogg"
                            "flac" -> "audio/flac"
                            "wav" -> "audio/wav"
                            else -> "audio/mpeg"
                        }
                    }
                    if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }
                    if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    if (fmt.containsKey(MediaFormat.KEY_BIT_RATE)) {
                        bitrateKbps = fmt.getInteger(MediaFormat.KEY_BIT_RATE) / 1000
                    }
                    if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                        durationMs = fmt.getLong(MediaFormat.KEY_DURATION) / 1000L
                    }
                }
            }
        } finally {
            runCatching { extractor.release() }
        }

        if (durationMs == null || bitrateKbps == null) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                if (durationMs == null) {
                    durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                }
                if (bitrateKbps == null) {
                    bitrateKbps = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
                        ?.toIntOrNull()?.div(1000)
                }
            } catch (_: Exception) {
            } finally {
                runCatching { retriever.release() }
            }
        }

        val normalizedContainer = if (ext.equals("mp4", true) && hasAudioTrack && !hasVideoTrack) "m4a" else ext
        val effectiveContainerMime = if (normalizedContainer == "m4a") "audio/mp4" else containerMimeType

        return AudioTechnicalInfo(
            containerFormat = normalizedContainer,
            mimeType = effectiveContainerMime,
            codec = audioCodec,
            bitrateKbps = bitrateKbps,
            sampleRateHz = sampleRate,
            channelCount = channels,
            durationMs = durationMs,
            fileSizeBytes = file.length(),
            isPlayableStream = hasAudioTrack,
        )
    }

    private fun restoreBackup(file: File, backup: File) {
        if (backup.exists()) {
            runCatching {
                backup.copyTo(file, overwrite = true)
                backup.delete()
            }
        }
    }

    private fun calculateInSampleSize(width: Int, height: Int, reqW: Int, reqH: Int): Int {
        var inSampleSize = 1
        while (width / inSampleSize > reqW * 2 || height / inSampleSize > reqH * 2) {
            inSampleSize *= 2
        }
        return inSampleSize
    }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
