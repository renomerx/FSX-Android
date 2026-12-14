/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.extractor

import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.provider.AudioFormatOption
import dev.renomerx.fsx.core.provider.AudioQuality
import dev.renomerx.fsx.core.provider.ExtractedStreamResult
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.provider.RemoteTrack
import dev.renomerx.fsx.core.provider.TrackResolutionState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.net.InetAddress
import java.net.URI
import kotlin.math.roundToInt

/**
 * Pure JVM parser for `yt-dlp --dump-single-json` outputs, format lists,
 * transfer progress lines, and typed extraction errors.
 */
object YtDlpOutputParser {

    private val jsonParser = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val PROGRESS_SIZE_REGEX = Regex(
        """\[download\]\s+(\d+(?:\.\d+)?)%\s+of\s+~?\s*([\d.]+)\s*(KiB|MiB|GiB|KB|MB|GB|B)(?:\s+at\s+([\d.]+)\s*(KiB|MiB|KB|MB|B)/s)?(?:\s+ETA\s+(\d{1,2}):(\d{2})(?::(\d{2}))?)?""",
        RegexOption.IGNORE_CASE,
    )

    data class ParsedProgress(
        val fraction: Float,
        val downloadedBytes: Long?,
        val totalBytes: Long?,
        val speedBps: Long?,
        val etaSeconds: Int?,
    )

    fun validateSafeHttpsUrl(rawUrl: String): String? {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (!uri.rawUserInfo.isNullOrBlank()) return null
        val host = uri.host?.lowercase()?.trim() ?: return null
        val bare = host.removeSurrounding("[", "]")
        if (bare == "localhost" || bare.endsWith(".localhost") || bare.endsWith(".local")) return null
        if (bare.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")) || bare.contains(':')) {
            val addr = runCatching { InetAddress.getByName(bare) }.getOrNull() ?: return null
            if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
                addr.isSiteLocalAddress || addr.isMulticastAddress
            ) {
                return null
            }
        }
        return uri.toString()
    }

    fun parseSingleOrPlaylistJson(
        rawJson: String,
        fallbackPlatform: String? = null,
    ): List<RemoteTrack> {
        val clean = rawJson.trim()
        if (clean.isEmpty()) return emptyList()
        val root = runCatching { jsonParser.parseToJsonElement(clean) as? JsonObject }.getOrNull() ?: return emptyList()

        val entries = root["entries"] as? JsonArray
        return if (entries != null) {
            entries.mapNotNull { entry ->
                (entry as? JsonObject)?.let { parseEntryNode(it, fallbackPlatform) }
            }
        } else {
            listOfNotNull(parseEntryNode(root, fallbackPlatform))
        }
    }

    fun parseEntryNode(
        node: JsonObject,
        fallbackPlatform: String? = null,
    ): RemoteTrack? {
        val id = node.str("id")?.takeIf { it.isNotBlank() } ?: return null
        val title = (node.str("track")?.takeIf { it.isNotBlank() }
            ?: node.str("title")?.takeIf { it.isNotBlank() }
            ?: return null)
            .trim()
        val uploader = node.str("artist")?.takeIf { it.isNotBlank() }
            ?: node.str("creator")?.takeIf { it.isNotBlank() }
            ?: node.str("uploader")?.takeIf { it.isNotBlank() }
            ?: node.str("channel")?.takeIf { it.isNotBlank() }
            ?: ""
        val cleanArtist = uploader
            .removeSuffix(" - Topic")
            .trim()

        val album = node.str("album")?.takeIf { it.isNotBlank() }
        val durationSec = node.dbl("duration") ?: -1.0
        val durationMs = if (durationSec > 0.0) (durationSec * 1000.0).toLong() else null
        val releaseYear = node.int("release_year")?.takeIf { it > 1900 }
            ?: node.str("upload_date")?.take(4)?.toIntOrNull()?.takeIf { it > 1900 }
        val releaseDate = node.str("release_date")?.takeIf { it.isNotBlank() }
            ?: formatUploadDate(node.str("upload_date"))
        val categoriesArr = node["categories"] as? JsonArray
        val genre = node.str("genre")?.takeIf { it.isNotBlank() }
            ?: (categoriesArr?.firstOrNull() as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val webpageUrl = node.str("webpage_url")?.takeIf { it.startsWith("https://", true) }
            ?: node.str("original_url")?.takeIf { it.startsWith("https://", true) }
            ?: buildCanonicalWebUrl(node.str("extractor_key"), id)
        val rawThumb = node.str("thumbnail")?.takeIf { it.startsWith("https://", true) }
            ?: selectBestThumbnail(node["thumbnails"])
        val extractorKey = node.str("extractor_key")
            ?: node.str("extractor")
            ?: fallbackPlatform
        val platformName = humanPlatformName(extractorKey)

        val audioFormats = parseAudioFormats(node["formats"])
        val directBest = audioFormats.firstOrNull()
        val hasTarget = !webpageUrl.isNullOrBlank()
        val isPlayable = audioFormats.isNotEmpty() || hasTarget

        val isDrmProtected = node.bool("drm") == true ||
            (node.str("availability")?.lowercase() in setOf("subscriber_only", "premium_only", "needs_auth"))

        if (isDrmProtected) {
            return RemoteTrack(
                id = "ytdlp:$id",
                title = title,
                artist = cleanArtist,
                album = album,
                albumArtist = null,
                artworkUrl = rawThumb,
                duration = durationMs,
                year = releaseYear,
                genre = genre,
                isrc = null,
                externalUrl = webpageUrl,
                provider = ProviderType.EXTRACTOR,
                canStream = false,
                canDownload = false,
                streamUrl = null,
                downloadUrl = null,
                quality = AudioQuality.UNKNOWN,
                fileFormat = null,
                attribution = "$platformName (Restricted)",
                releaseDate = releaseDate,
                availableFormats = emptyList(),
                resolutionState = TrackResolutionState.UNAVAILABLE,
                sourcePlatform = platformName,
                supportsOnlinePlayback = false,
                extractorTargetUrl = webpageUrl,
            )
        }

        val label = directBest?.let { fmt ->
            val kb = fmt.bitrateKbps?.let { " $it kbps" }.orEmpty()
            "${fmt.format.uppercase()}$kb"
        }

        return RemoteTrack(
            id = "ytdlp:$id",
            title = title,
            artist = cleanArtist,
            album = album,
            albumArtist = node.str("album_artist")?.takeIf { it.isNotBlank() },
            artworkUrl = rawThumb,
            duration = durationMs,
            year = releaseYear,
            genre = genre,
            isrc = node.str("isrc")?.takeIf { it.isNotBlank() },
            externalUrl = webpageUrl,
            provider = ProviderType.EXTRACTOR,
            canStream = isPlayable,
            canDownload = isPlayable,
            streamUrl = directBest?.downloadUrl,
            downloadUrl = webpageUrl,
            quality = directBest?.quality ?: AudioQuality.HIGH,
            fileFormat = directBest?.format ?: "m4a",
            attribution = "$platformName via yt-dlp",
            releaseDate = releaseDate,
            availableFormats = audioFormats,
            bitrateKbps = directBest?.bitrateKbps,
            fileSizeBytes = directBest?.fileSizeBytes,
            resolutionState = if (audioFormats.isNotEmpty()) TrackResolutionState.DOWNLOAD_READY else TrackResolutionState.STREAM_READY,
            sourcePlatform = platformName,
            streamFormatLabel = label,
            supportsOnlinePlayback = isPlayable,
            extractorTargetUrl = webpageUrl,
            preferredFormatId = directBest?.formatId,
        )
    }

    fun selectBestStreamFromJson(
        rawJson: String,
        canonicalId: String,
        preferredFormatId: String? = null,
        preferLowBitrate: Boolean = false,
    ): ExtractedStreamResult? {
        val root = runCatching { jsonParser.parseToJsonElement(rawJson.trim()) as? JsonObject }.getOrNull() ?: return null
        val entries = root["entries"] as? JsonArray
        val targetNode = if (entries != null) {
            entries.firstOrNull() as? JsonObject ?: return null
        } else {
            root
        }

        val formats = parseAudioFormats(targetNode["formats"])
        if (formats.isEmpty()) {
            val topUrl = targetNode.str("url")?.takeIf { it.startsWith("https://", true) } ?: return null
            val ext = targetNode.str("ext")?.lowercase() ?: "m4a"
            return ExtractedStreamResult(
                streamUrl = topUrl,
                canonicalId = canonicalId,
                formatId = targetNode.str("format_id"),
                formatExt = ext,
                codec = targetNode.str("acodec"),
                bitrateKbps = targetNode.dbl("abr")?.takeIf { it > 0 }?.roundToInt(),
                mimeType = extensionToMimeType(ext),
                durationMs = targetNode.dbl("duration")?.takeIf { it > 0 }?.let { (it * 1000).toLong() },
                artworkUrl = targetNode.str("thumbnail")?.takeIf { it.startsWith("https://", true) },
                title = targetNode.str("track")?.takeIf { it.isNotBlank() } ?: targetNode.str("title"),
                artist = targetNode.str("artist")?.takeIf { it.isNotBlank() } ?: targetNode.str("uploader"),
                sourcePlatform = humanPlatformName(targetNode.str("extractor_key")),
            )
        }

        val chosen = preferredFormatId?.let { id -> formats.firstOrNull { it.formatId == id } }
            ?: if (preferLowBitrate) {
                formats.filter { it.isAudioOnly }.minByOrNull { it.bitrateKbps ?: Int.MAX_VALUE }
                    ?: formats.last()
            } else {
                formats.firstOrNull { it.isAudioOnly && it.format in setOf("m4a", "opus", "webm", "mp3", "ogg") }
                    ?: formats.first()
            }

        val headersMap = mutableMapOf<String, String>()
        val rawFormatNode = (targetNode["formats"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.firstOrNull { it.str("format_id") == chosen.formatId }
        (rawFormatNode?.get("http_headers") as? JsonObject)?.forEach { (k, v) ->
            val value = (v as? JsonPrimitive)?.contentOrNull
            if (!value.isNullOrBlank()) headersMap[k] = value
        }

        return ExtractedStreamResult(
            streamUrl = chosen.downloadUrl,
            canonicalId = canonicalId,
            formatId = chosen.formatId,
            formatExt = chosen.format,
            codec = chosen.codec,
            bitrateKbps = chosen.bitrateKbps,
            mimeType = extensionToMimeType(chosen.format),
            durationMs = targetNode.dbl("duration")?.takeIf { it > 0 }?.let { (it * 1000).toLong() },
            httpHeaders = headersMap,
            artworkUrl = targetNode.str("thumbnail")?.takeIf { it.startsWith("https://", true) }
                ?: selectBestThumbnail(targetNode["thumbnails"]),
            title = targetNode.str("track")?.takeIf { it.isNotBlank() } ?: targetNode.str("title"),
            artist = (targetNode.str("artist")?.takeIf { it.isNotBlank() }
                ?: targetNode.str("uploader"))?.removeSuffix(" - Topic")?.trim(),
            sourcePlatform = humanPlatformName(targetNode.str("extractor_key")),
        )
    }

    fun parseAudioFormats(formatsElement: JsonElement?): List<AudioFormatOption> {
        val formatsArray = formatsElement as? JsonArray ?: return emptyList()
        val parsed = mutableListOf<AudioFormatOption>()
        for (el in formatsArray) {
            val fmt = el as? JsonObject ?: continue
            val url = fmt.str("url")?.takeIf { it.startsWith("https://", true) } ?: continue
            val ext = fmt.str("ext")?.lowercase()?.trim() ?: continue
            if (ext in setOf("mhtml", "jpg", "png", "webp", "vtt", "ttml", "srv3")) continue
            val acodec = fmt.str("acodec")?.lowercase()?.trim().orEmpty()
            val vcodec = fmt.str("vcodec")?.lowercase()?.trim().orEmpty()
            if (acodec == "none") continue
            val protocol = fmt.str("protocol")?.lowercase().orEmpty()
            if ("m3u8" in protocol && vcodec != "none" && acodec.isBlank()) continue
            if (fmt.bool("has_drm") == true) continue

            val isAudioOnly = vcodec == "none" || vcodec.isBlank() || ext in setOf("m4a", "mp3", "opus", "ogg", "flac", "wav", "aac")
            if (!isAudioOnly) continue

            val abr = fmt.dbl("abr")?.takeIf { it > 0.0 }?.roundToInt()
                ?: fmt.dbl("tbr")?.takeIf { it > 0.0 }?.roundToInt()
            val asr = fmt.int("asr")?.takeIf { it > 0 }
            val size = fmt.lng("filesize")?.takeIf { it > 0L }
                ?: fmt.lng("filesize_approx")?.takeIf { it > 0L }
            val normalizedExt = if (ext == "webm" && "opus" in acodec) "opus" else ext
            val quality = when {
                normalizedExt == "flac" || normalizedExt == "wav" -> AudioQuality.LOSSLESS
                (abr ?: 0) >= 128 -> AudioQuality.HIGH
                (abr ?: 0) >= 64 -> AudioQuality.MEDIUM
                abr != null -> AudioQuality.LOW
                else -> AudioQuality.UNKNOWN
            }

            parsed += AudioFormatOption(
                format = normalizedExt,
                quality = quality,
                bitrateKbps = abr,
                fileSizeBytes = size,
                downloadUrl = url,
                formatId = fmt.str("format_id"),
                codec = acodec.ifBlank { null },
                sampleRateHz = asr,
                isAudioOnly = true,
            )
        }

        return parsed.sortedWith(
            compareByDescending<AudioFormatOption> { it.format in setOf("m4a", "mp3", "flac", "opus") }
                .thenByDescending { it.bitrateKbps ?: 0 }
        )
    }

    fun parseProgressLine(line: String, fallbackPercent: Float, fallbackEta: Long): ParsedProgress? {
        val m = PROGRESS_SIZE_REGEX.find(line)
        if (m != null) {
            val pct = (m.groupValues[1].toFloatOrNull() ?: fallbackPercent).coerceIn(0f, 100f)
            val totalVal = m.groupValues[2].toDoubleOrNull()
            val totalUnit = m.groupValues[3]
            val totalBytes = if (totalVal != null) scaleUnitToBytes(totalVal, totalUnit) else null
            val dlBytes = if (totalBytes != null) ((pct / 100f) * totalBytes).toLong() else null
            val speedVal = m.groupValues[4].toDoubleOrNull()
            val speedUnit = m.groupValues[5]
            val speedBps = if (speedVal != null && speedUnit.isNotBlank()) scaleUnitToBytes(speedVal, speedUnit) else null
            val etaMin = m.groupValues[6].toIntOrNull()
            val etaSec = m.groupValues[7].toIntOrNull()
            val etaHour = m.groupValues[8].toIntOrNull()
            val etaTotalSec = when {
                etaMin != null && etaSec != null && etaHour != null -> etaMin * 3600 + etaSec * 60 + etaHour
                etaMin != null && etaSec != null -> etaMin * 60 + etaSec
                fallbackEta >= 0L -> fallbackEta.toInt()
                else -> null
            }
            return ParsedProgress(
                fraction = (pct / 100f).coerceIn(0f, 1f),
                downloadedBytes = dlBytes,
                totalBytes = totalBytes,
                speedBps = speedBps,
                etaSeconds = etaTotalSec,
            )
        }
        if (fallbackPercent in 0f..100f) {
            return ParsedProgress(
                fraction = (fallbackPercent / 100f).coerceIn(0f, 1f),
                downloadedBytes = null,
                totalBytes = null,
                speedBps = null,
                etaSeconds = fallbackEta.takeIf { it >= 0L }?.toInt(),
            )
        }
        return null
    }

    fun classifyYtDlpError(stderr: String?): Pair<ErrorCode, String> {
        val msg = stderr?.trim().orEmpty()
        val low = msg.lowercase()
        return when {
            "sign in to confirm" in low || "not a bot" in low || "captcha" in low ->
                ErrorCode.CHALLENGE_REQUIRED to "Source requested interactive verification / bot check."
            "429" in low || "too many requests" in low || "rate limit" in low ->
                ErrorCode.RATE_LIMITED to "Source rate limit reached; try again shortly."
            "403" in low || "forbidden" in low || "private video" in low || "members-only" in low ->
                ErrorCode.UNAUTHORIZED to "Source denied access (private, gated, or forbidden)."
            "drm" in low ->
                ErrorCode.UNSUPPORTED_TRACK to "DRM-protected streams cannot be extracted."
            "video unavailable" in low || "does not exist" in low || "404" in low || "removed" in low ->
                ErrorCode.FILE_NOT_FOUND to "Media entry is unavailable or removed at source."
            "timed out" in low || "timeout" in low ->
                ErrorCode.TIMEOUT to "Media extractor timed out while contacting source."
            "unable to resolve" in low || "network" in low || "connection reset" in low || "ssl" in low ->
                ErrorCode.NETWORK_ERROR to "Network error during media extraction."
            "no space left" in low ->
                ErrorCode.INSUFFICIENT_STORAGE to "Insufficient device storage during extraction."
            "ffmpeg" in low || "postprocessing" in low ->
                ErrorCode.PROCESSING_FAILED to "FFmpeg post-processing failed during extraction."
            else ->
                ErrorCode.EXTRACTION_FAILED to (msg.lineSequence().lastOrNull { it.isNotBlank() }?.take(160)
                    ?: "Media extractor failed to acquire track.")
        }
    }

    fun extensionToMimeType(ext: String?): String = when (ext?.lowercase()?.trim('.')) {
        "mp3" -> "audio/mpeg"
        "m4a", "aac", "mp4" -> "audio/mp4"
        "opus" -> "audio/opus"
        "ogg" -> "audio/ogg"
        "webm" -> "audio/webm"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        else -> "audio/mp4"
    }

    private fun scaleUnitToBytes(value: Double, unit: String): Long = when (unit.lowercase()) {
        "gib" -> (value * 1024.0 * 1024.0 * 1024.0).toLong()
        "mib" -> (value * 1024.0 * 1024.0).toLong()
        "kib" -> (value * 1024.0).toLong()
        "gb" -> (value * 1_000_000_000.0).toLong()
        "mb" -> (value * 1_000_000.0).toLong()
        "kb" -> (value * 1_000.0).toLong()
        else -> value.toLong()
    }

    private fun selectBestThumbnail(element: JsonElement?): String? {
        val arr = element as? JsonArray ?: return null
        return arr
            .mapNotNull { (it as? JsonObject)?.str("url")?.takeIf { u -> u.startsWith("https://", true) } }
            .lastOrNull()
    }

    private fun formatUploadDate(raw: String?): String? {
        val clean = raw?.trim() ?: return null
        if (clean.length == 8 && clean.all { it.isDigit() }) {
            return "${clean.substring(0, 4)}-${clean.substring(4, 6)}-${clean.substring(6, 8)}"
        }
        return clean.takeIf { it.length >= 4 }
    }

    private fun buildCanonicalWebUrl(extractorKey: String?, id: String): String? = when (extractorKey?.lowercase()) {
        "youtube", "youtubemusic" -> "https://www.youtube.com/watch?v=$id"
        else -> null
    }

    private fun humanPlatformName(extractorKey: String?): String = when {
        extractorKey == null -> "Media Source"
        extractorKey.contains("youtube", ignoreCase = true) -> "YouTube"
        extractorKey.contains("soundcloud", ignoreCase = true) -> "SoundCloud"
        extractorKey.contains("bandcamp", ignoreCase = true) -> "Bandcamp"
        extractorKey.contains("archive", ignoreCase = true) -> "Internet Archive"
        extractorKey.contains("audius", ignoreCase = true) -> "Audius"
        else -> extractorKey
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.lng(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.dbl(key: String): Double? =
        (this[key] as? JsonPrimitive)?.doubleOrNull

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull
}
