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
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import kotlin.math.roundToInt

sealed interface YtDlpParseOutcome {
    data class Parsed(
        val tracks: List<RemoteTrack>,
        val rawEntryCount: Int,
        val skippedNullEntries: Int = 0,
        val skippedInvalidEntries: Int = 0,
    ) : YtDlpParseOutcome

    data class EmptySearch(
        val rawEntryCount: Int = 0,
        val skippedNullEntries: Int = 0,
    ) : YtDlpParseOutcome

    data class EmptyOutput(val reason: String) : YtDlpParseOutcome

    data class MalformedOutput(val reason: String) : YtDlpParseOutcome
}

/**
 * Pure JVM parser for `yt-dlp` JSON outputs (`--dump-single-json`, playlist `entries`,
 * NDJSON line-oriented JSON), format lists, transfer progress lines, and typed extraction errors.
 */
object YtDlpOutputParser {

    private const val MAX_JSON_CHARS = 12 * 1024 * 1024
    private val RESTRICTED_AVAILABILITY = setOf(
        "subscriber_only",
        "premium_only",
        "needs_auth",
        "registered_only",
        "private",
    )
    private val NON_AUDIO_EXTS = setOf(
        "mhtml", "jpg", "jpeg", "png", "webp", "gif",
        "vtt", "ttml", "srv1", "srv2", "srv3", "srt", "ass", "lrc",
    )
    private val AUDIO_ONLY_EXTS = setOf("m4a", "mp3", "opus", "ogg", "flac", "wav", "aac", "oga", "weba")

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
            if (addr is Inet4Address) {
                val first = addr.address[0].toInt() and 0xFF
                val second = addr.address[1].toInt() and 0xFF
                if (first == 0 || (first == 100 && second in 64..127)) return null
            }
            if (addr is Inet6Address) {
                val first = addr.address[0].toInt() and 0xFF
                if ((first and 0xFE) == 0xFC) return null
            }
        }
        return uri.toString()
    }

    fun parseSingleOrPlaylistJson(
        rawJson: String,
        fallbackPlatform: String? = null,
    ): List<RemoteTrack> = when (val outcome = parseStructuredOutput(rawJson, fallbackPlatform)) {
        is YtDlpParseOutcome.Parsed -> outcome.tracks
        else -> emptyList()
    }

    fun parseStructuredOutput(
        rawOutput: String,
        fallbackPlatform: String? = null,
    ): YtDlpParseOutcome {
        val clean = rawOutput.trim()
        if (clean.isEmpty()) {
            return YtDlpParseOutcome.EmptyOutput("Extractor produced empty stdout.")
        }
        if (clean.length > MAX_JSON_CHARS) {
            return YtDlpParseOutcome.MalformedOutput("Extractor output exceeded bounded parser limit (${clean.length} chars).")
        }

        // 1. Try single JSON document (single media or playlist with `entries`)
        val singleRoot = runCatching { jsonParser.parseToJsonElement(clean) }.getOrNull()
        if (singleRoot != null) {
            return when (singleRoot) {
                is JsonObject -> parseRootObject(singleRoot, fallbackPlatform)
                is JsonArray -> parseEntriesArray(singleRoot, fallbackPlatform)
                else -> YtDlpParseOutcome.MalformedOutput("Unexpected top-level JSON primitive.")
            }
        }

        // 2. Try line-oriented NDJSON objects (e.g. `--dump-json` or line-delimited playlist entries)
        val lines = clean.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("{") }
            .toList()
        if (lines.isEmpty()) {
            return YtDlpParseOutcome.MalformedOutput("Output is not valid yt-dlp JSON or NDJSON.")
        }

        val collected = mutableListOf<RemoteTrack>()
        var skippedInvalid = 0
        var parsedJsonLines = 0
        for (line in lines) {
            val obj = runCatching { jsonParser.parseToJsonElement(line) as? JsonObject }.getOrNull()
            if (obj == null) {
                skippedInvalid++
                continue
            }
            parsedJsonLines++
            when (val lineOutcome = parseRootObject(obj, fallbackPlatform)) {
                is YtDlpParseOutcome.Parsed -> {
                    collected += lineOutcome.tracks
                    skippedInvalid += lineOutcome.skippedInvalidEntries
                }
                is YtDlpParseOutcome.EmptySearch -> Unit
                else -> skippedInvalid++
            }
        }

        if (parsedJsonLines == 0) {
            return YtDlpParseOutcome.MalformedOutput("Failed to parse any valid JSON object from line-oriented output.")
        }
        return if (collected.isNotEmpty()) {
            YtDlpParseOutcome.Parsed(
                tracks = collected,
                rawEntryCount = parsedJsonLines,
                skippedInvalidEntries = skippedInvalid,
            )
        } else {
            YtDlpParseOutcome.EmptySearch(rawEntryCount = parsedJsonLines)
        }
    }

    private fun parseRootObject(
        root: JsonObject,
        fallbackPlatform: String?,
    ): YtDlpParseOutcome {
        val entriesEl = root["entries"]
        if (entriesEl is JsonArray) {
            return parseEntriesArray(entriesEl, fallbackPlatform)
        }
        if (entriesEl is JsonNull) {
            return YtDlpParseOutcome.EmptySearch(rawEntryCount = 0)
        }
        val single = parseEntryNode(root, fallbackPlatform)
        return if (single != null) {
            YtDlpParseOutcome.Parsed(tracks = listOf(single), rawEntryCount = 1)
        } else {
            // Check if this was a playlist wrapper with _type=playlist and no entries
            if (root.str("_type") == "playlist") {
                YtDlpParseOutcome.EmptySearch(rawEntryCount = 0)
            } else {
                YtDlpParseOutcome.MalformedOutput("Media JSON node missing required id or title.")
            }
        }
    }

    private fun parseEntriesArray(
        entries: JsonArray,
        fallbackPlatform: String?,
    ): YtDlpParseOutcome {
        if (entries.isEmpty()) {
            return YtDlpParseOutcome.EmptySearch(rawEntryCount = 0)
        }
        val parsed = mutableListOf<RemoteTrack>()
        var skippedNull = 0
        var skippedInvalid = 0
        for (el in entries) {
            when (el) {
                is JsonNull -> skippedNull++
                is JsonObject -> {
                    val track = parseEntryNode(el, fallbackPlatform)
                    if (track != null) parsed += track else skippedInvalid++
                }
                else -> skippedInvalid++
            }
        }
        return if (parsed.isNotEmpty()) {
            YtDlpParseOutcome.Parsed(
                tracks = parsed,
                rawEntryCount = entries.size,
                skippedNullEntries = skippedNull,
                skippedInvalidEntries = skippedInvalid,
            )
        } else {
            YtDlpParseOutcome.EmptySearch(
                rawEntryCount = entries.size,
                skippedNullEntries = skippedNull,
            )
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

        val verifiedArtist = node.str("artist")?.takeIf { it.isNotBlank() }
            ?: node.str("creator")?.takeIf { it.isNotBlank() }
        val rawUploader = node.str("uploader")?.takeIf { it.isNotBlank() }
            ?: node.str("channel")?.takeIf { it.isNotBlank() }
        val cleanUploader = rawUploader?.removeSuffix(" - Topic")?.trim()?.takeIf { it.isNotBlank() }
        val cleanArtist = (verifiedArtist ?: cleanUploader ?: "")
            .removeSuffix(" - Topic")
            .trim()
        val metadataSource = when {
            verifiedArtist != null -> "verified_artist"
            cleanUploader != null -> "uploader_channel"
            else -> "none"
        }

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

        val rawPageUrl = node.str("webpage_url")
            ?: node.str("original_url")
            ?: node.str("url")?.takeIf { !hasDirectAudioDescriptor(node) }
            ?: buildCanonicalWebUrl(node.str("extractor_key") ?: node.str("ie_key"), id)
        val webpageUrl = rawPageUrl?.let { validateSafeHttpsUrl(it) }

        val rawThumb = node.str("thumbnail")?.let { validateSafeHttpsUrl(it) }
            ?: selectBestThumbnail(node["thumbnails"])
        val extractorKey = node.str("extractor_key")
            ?: node.str("ie_key")
            ?: node.str("extractor")
            ?: fallbackPlatform
        val platformName = humanPlatformName(extractorKey)

        val availability = node.str("availability")?.lowercase()
        val isDrmProtected = node.bool("drm") == true ||
            node.bool("has_drm") == true ||
            availability in RESTRICTED_AVAILABILITY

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
                attribution = "$platformName (Restricted / Auth Required)",
                releaseDate = releaseDate,
                availableFormats = emptyList(),
                resolutionState = TrackResolutionState.UNAVAILABLE,
                sourcePlatform = platformName,
                supportsOnlinePlayback = false,
                extractorTargetUrl = webpageUrl,
                uploaderName = cleanUploader,
                metadataSource = metadataSource,
            )
        }

        val audioFormats = parseAudioFormats(node["formats"])
        val topDirectStream = if (audioFormats.isEmpty()) parseTopLevelAudioOption(node) else null
        val resolvedFormats = if (audioFormats.isNotEmpty()) audioFormats else listOfNotNull(topDirectStream)
        val directBest = resolvedFormats.firstOrNull()

        // Never treat a webpage URL alone as proof of stream/download availability.
        val hasVerifiedStream = directBest != null
        val resolutionState = when {
            hasVerifiedStream -> TrackResolutionState.DOWNLOAD_READY
            !webpageUrl.isNullOrBlank() -> TrackResolutionState.UNINSPECTED_CANDIDATE
            else -> TrackResolutionState.IDENTIFIED_METADATA_ONLY
        }

        val label = directBest?.let { fmt ->
            val kb = fmt.bitrateKbps?.let { " $it kbps" }.orEmpty()
            "${fmt.format.uppercase()}$kb"
        }

        val attribution = if (hasVerifiedStream) {
            "$platformName via yt-dlp"
        } else {
            "$platformName candidate (inspect media to verify stream)"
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
            canStream = hasVerifiedStream,
            canDownload = hasVerifiedStream,
            streamUrl = directBest?.downloadUrl,
            downloadUrl = if (hasVerifiedStream) (webpageUrl ?: directBest?.downloadUrl) else null,
            quality = directBest?.quality ?: AudioQuality.UNKNOWN,
            fileFormat = directBest?.format,
            attribution = attribution,
            releaseDate = releaseDate,
            availableFormats = resolvedFormats,
            bitrateKbps = directBest?.bitrateKbps,
            fileSizeBytes = directBest?.fileSizeBytes,
            resolutionState = resolutionState,
            sourcePlatform = platformName,
            streamFormatLabel = label,
            supportsOnlinePlayback = hasVerifiedStream,
            extractorTargetUrl = webpageUrl,
            preferredFormatId = directBest?.formatId,
            uploaderName = cleanUploader,
            metadataSource = metadataSource,
        )
    }

    private fun hasDirectAudioDescriptor(node: JsonObject): Boolean {
        val ext = node.str("ext")?.lowercase()?.trim()
        val acodec = node.str("acodec")?.lowercase()?.trim()
        return (ext != null && ext in AUDIO_ONLY_EXTS) || (!acodec.isNullOrBlank() && acodec != "none")
    }

    private fun parseTopLevelAudioOption(node: JsonObject): AudioFormatOption? {
        if (node.bool("drm") == true || node.bool("has_drm") == true) return null
        val url = node.str("url")?.let { validateSafeHttpsUrl(it) } ?: return null
        val ext = node.str("ext")?.lowercase()?.trim() ?: return null
        if (ext in NON_AUDIO_EXTS) return null
        val acodec = node.str("acodec")?.lowercase()?.trim().orEmpty()
        val vcodec = node.str("vcodec")?.lowercase()?.trim().orEmpty()
        if (acodec == "none") return null
        val isAudioOnly = vcodec == "none" || (vcodec.isBlank() && ext in AUDIO_ONLY_EXTS)
        if (!isAudioOnly) return null

        val abr = node.dbl("abr")?.takeIf { it > 0.0 }?.roundToInt()
            ?: node.dbl("tbr")?.takeIf { it > 0.0 }?.roundToInt()
        val normalizedExt = if (ext == "webm" && "opus" in acodec) "opus" else ext
        val quality = qualityFromParams(normalizedExt, abr)
        return AudioFormatOption(
            format = normalizedExt,
            quality = quality,
            bitrateKbps = abr,
            fileSizeBytes = node.lng("filesize") ?: node.lng("filesize_approx"),
            downloadUrl = url,
            formatId = node.str("format_id"),
            codec = acodec.ifBlank { null },
            sampleRateHz = node.int("asr")?.takeIf { it > 0 },
            isAudioOnly = true,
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
            entries.firstNotNullOfOrNull { it as? JsonObject } ?: return null
        } else {
            root
        }

        if (targetNode.bool("drm") == true ||
            targetNode.bool("has_drm") == true ||
            targetNode.str("availability")?.lowercase() in RESTRICTED_AVAILABILITY
        ) {
            return null
        }

        val formats = parseAudioFormats(targetNode["formats"])
        if (formats.isEmpty()) {
            val topOpt = parseTopLevelAudioOption(targetNode) ?: return null
            val headersMap = extractHeaders(targetNode["http_headers"])
            return ExtractedStreamResult(
                streamUrl = topOpt.downloadUrl,
                canonicalId = canonicalId,
                formatId = topOpt.formatId,
                formatExt = topOpt.format,
                codec = topOpt.codec,
                bitrateKbps = topOpt.bitrateKbps,
                mimeType = extensionToMimeType(topOpt.format),
                durationMs = targetNode.dbl("duration")?.takeIf { it > 0 }?.let { (it * 1000).toLong() },
                httpHeaders = headersMap,
                artworkUrl = targetNode.str("thumbnail")?.let { validateSafeHttpsUrl(it) }
                    ?: selectBestThumbnail(targetNode["thumbnails"]),
                title = targetNode.str("track")?.takeIf { it.isNotBlank() } ?: targetNode.str("title"),
                artist = (targetNode.str("artist")?.takeIf { it.isNotBlank() }
                    ?: targetNode.str("uploader"))?.removeSuffix(" - Topic")?.trim(),
                sourcePlatform = humanPlatformName(targetNode.str("extractor_key") ?: targetNode.str("extractor")),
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

        val rawFormatNode = (targetNode["formats"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.firstOrNull { it.str("format_id") == chosen.formatId }
        val headersMap = extractHeaders(rawFormatNode?.get("http_headers") ?: targetNode["http_headers"])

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
            artworkUrl = targetNode.str("thumbnail")?.let { validateSafeHttpsUrl(it) }
                ?: selectBestThumbnail(targetNode["thumbnails"]),
            title = targetNode.str("track")?.takeIf { it.isNotBlank() } ?: targetNode.str("title"),
            artist = (targetNode.str("artist")?.takeIf { it.isNotBlank() }
                ?: targetNode.str("uploader"))?.removeSuffix(" - Topic")?.trim(),
            sourcePlatform = humanPlatformName(targetNode.str("extractor_key") ?: targetNode.str("extractor")),
        )
    }

    fun parseAudioFormats(formatsElement: JsonElement?): List<AudioFormatOption> {
        val formatsArray = formatsElement as? JsonArray ?: return emptyList()
        val parsed = mutableListOf<AudioFormatOption>()
        for (el in formatsArray) {
            val fmt = el as? JsonObject ?: continue
            val url = fmt.str("url")?.let { validateSafeHttpsUrl(it) } ?: continue
            val ext = fmt.str("ext")?.lowercase()?.trim() ?: continue
            if (ext in NON_AUDIO_EXTS) continue
            val acodec = fmt.str("acodec")?.lowercase()?.trim().orEmpty()
            val vcodec = fmt.str("vcodec")?.lowercase()?.trim().orEmpty()
            if (acodec == "none") continue
            val protocol = fmt.str("protocol")?.lowercase().orEmpty()
            if ("m3u8" in protocol && vcodec != "none" && acodec.isBlank()) continue
            if (fmt.bool("has_drm") == true || fmt.bool("drm") == true) continue

            val isAudioOnly = vcodec == "none" || (vcodec.isBlank() && ext in AUDIO_ONLY_EXTS)
            if (!isAudioOnly) continue

            val abr = fmt.dbl("abr")?.takeIf { it > 0.0 }?.roundToInt()
                ?: fmt.dbl("tbr")?.takeIf { it > 0.0 }?.roundToInt()
            val asr = fmt.int("asr")?.takeIf { it > 0 }
            val size = fmt.lng("filesize")?.takeIf { it > 0L }
                ?: fmt.lng("filesize_approx")?.takeIf { it > 0L }
            val normalizedExt = if (ext == "webm" && "opus" in acodec) "opus" else ext

            parsed += AudioFormatOption(
                format = normalizedExt,
                quality = qualityFromParams(normalizedExt, abr),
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

    fun classifyYtDlpError(stderr: String?, exitCode: Int? = null): Pair<ErrorCode, String> {
        val msg = stderr?.trim().orEmpty()
        val low = msg.lowercase()
        return when {
            "sign in to confirm" in low || "not a bot" in low || "captcha" in low || "cookies" in low && "required" in low ->
                ErrorCode.CHALLENGE_REQUIRED to "Source requested interactive verification or bot check."
            "429" in low || "too many requests" in low || "rate limit" in low ->
                ErrorCode.RATE_LIMITED to "Source rate limit reached; try again shortly."
            "403" in low || "forbidden" in low || "private video" in low || "members-only" in low ||
                "join this channel" in low || "age-restricted" in low || "login required" in low ->
                ErrorCode.UNAUTHORIZED to "Source denied access (private, age-gated, members-only, or forbidden)."
            "drm" in low || "widevine" in low || "fairplay" in low ->
                ErrorCode.UNSUPPORTED_TRACK to "DRM-protected streams cannot be extracted."
            "unsupported url" in low || "no suitable extractor" in low ->
                ErrorCode.UNSUPPORTED_TRACK to "This media URL is not supported by the extractor runtime."
            "video unavailable" in low || "does not exist" in low || "404" in low || "removed" in low ||
                "account associated with this video has been terminated" in low ->
                ErrorCode.FILE_NOT_FOUND to "Media entry is unavailable or removed at source."
            "timed out" in low || "timeout" in low ->
                ErrorCode.TIMEOUT to "Media extractor timed out while contacting source."
            isDnsResolutionError(msg) -> {
                val host = extractFailingHostname(msg)
                val hostNote = host?.let { " for $it" }.orEmpty()
                ErrorCode.NETWORK_ERROR to "DNS lookup failed$hostNote (hostname could not be resolved). Verify DNS, Private DNS, or network connection."
            }
            "certificate" in low || "ssl" in low ->
                ErrorCode.NETWORK_ERROR to "TLS certificate validation failed during media extraction."
            "network is unreachable" in low || "connection reset" in low || "connection refused" in low ||
                "urlopen error" in low ->
                ErrorCode.NETWORK_ERROR to "Network connection error during media extraction."
            "no space left" in low ->
                ErrorCode.INSUFFICIENT_STORAGE to "Insufficient device storage during extraction."
            "ffmpeg" in low || "postprocessing" in low ->
                ErrorCode.PROCESSING_FAILED to "FFmpeg post-processing failed during extraction."
            msg.isNotBlank() -> {
                val tail = ManagedSubprocessRunner.sanitizeForLogs(
                    msg.lineSequence().lastOrNull { it.isNotBlank() }?.take(180).orEmpty()
                )
                ErrorCode.EXTRACTION_FAILED to (tail.ifBlank { "Media extractor failed (exit ${exitCode ?: -1})." })
            }
            else ->
                ErrorCode.EXTRACTION_FAILED to "Media extractor exited with status ${exitCode ?: -1} without error output."
        }
    }

    fun extensionToMimeType(ext: String?): String = when (ext?.lowercase()?.trim('.')) {
        "mp3" -> "audio/mpeg"
        "m4a", "aac", "mp4" -> "audio/mp4"
        "opus" -> "audio/opus"
        "ogg", "oga" -> "audio/ogg"
        "webm", "weba" -> "audio/webm"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        else -> "audio/mp4"
    }

    private val DNS_HOST_REGEX = Regex(
        """(?:Failed to resolve\s+['"]?|host(?:name)?=\s*['"]?|https?://)([A-Za-z0-9.-]+\.[A-Za-z]{2,})""",
        RegexOption.IGNORE_CASE,
    )

    fun isDnsResolutionError(stderr: String?): Boolean {
        val low = stderr?.lowercase().orEmpty()
        if (low.isBlank()) return false
        return "errno 7" in low ||
            "no address associated with hostname" in low ||
            "nameresolutionerror" in low ||
            "temporary failure in name resolution" in low ||
            "name or service not known" in low ||
            "getaddrinfo failed" in low ||
            "failed to resolve" in low ||
            "unable to resolve" in low
    }

    fun extractFailingHostname(stderr: String?): String? {
        val raw = stderr.orEmpty()
        val explicit = DNS_HOST_REGEX.find(raw)?.groupValues?.getOrNull(1)?.lowercase()
        if (!explicit.isNullOrBlank()) return explicit
        val urlMatch = Regex("https?://([A-Za-z0-9.-]+)").find(raw)?.groupValues?.getOrNull(1)?.lowercase()
        return urlMatch?.takeIf { '.' in it }
    }

    fun parseFfprobeJson(rawJson: String, fileSizeBytes: Long = 0L): dev.renomerx.fsx.core.provider.ProbedMediaInfo? {
        val clean = rawJson.trim()
        if (clean.isEmpty()) return null
        val root = runCatching { jsonParser.parseToJsonElement(clean) as? JsonObject }.getOrNull() ?: return null
        val formatObj = root["format"] as? JsonObject
        val streamsArr = root["streams"] as? JsonArray ?: return null

        var hasAudio = false
        var hasVideo = false
        var audioCodec = ""
        var sampleRate: Int? = null
        var channels: Int? = null
        var streamBitrate: Int? = null
        var streamDurationSec: Double? = null

        for (elem in streamsArr) {
            val s = elem as? JsonObject ?: continue
            val codecType = s.str("codec_type")?.lowercase()
            when (codecType) {
                "video" -> {
                    val disp = s["disposition"] as? JsonObject
                    val attachedPic = disp?.int("attached_pic") == 1
                    if (!attachedPic) hasVideo = true
                }
                "audio" -> if (!hasAudio) {
                    hasAudio = true
                    audioCodec = s.str("codec_name")?.lowercase().orEmpty()
                    sampleRate = s.str("sample_rate")?.toIntOrNull() ?: s.int("sample_rate")
                    channels = s.int("channels")
                    streamBitrate = s.str("bit_rate")?.toLongOrNull()?.div(1000L)?.toInt()
                        ?: s.lng("bit_rate")?.div(1000L)?.toInt()
                    streamDurationSec = s.str("duration")?.toDoubleOrNull() ?: s.dbl("duration")
                }
            }
        }
        if (!hasAudio) return null

        val fmtName = formatObj?.str("format_name")?.lowercase().orEmpty()
        val fmtDurationSec = formatObj?.str("duration")?.toDoubleOrNull() ?: formatObj?.dbl("duration")
        val fmtBitrate = formatObj?.str("bit_rate")?.toLongOrNull()?.div(1000L)?.toInt()
            ?: formatObj?.lng("bit_rate")?.div(1000L)?.toInt()
        val fmtSize = formatObj?.str("size")?.toLongOrNull() ?: formatObj?.lng("size") ?: fileSizeBytes

        val normalizedContainer = when {
            "mp3" in fmtName -> "mp3"
            "flac" in fmtName -> "flac"
            "webm" in fmtName || "matroska" in fmtName -> if (audioCodec == "opus") "opus" else "webm"
            "ogg" in fmtName -> if (audioCodec == "opus") "opus" else "ogg"
            "mp4" in fmtName || "m4a" in fmtName || "mov" in fmtName -> "m4a"
            "wav" in fmtName -> "wav"
            else -> audioCodec.ifBlank { "m4a" }
        }
        val finalDurationMs = (fmtDurationSec ?: streamDurationSec)?.takeIf { it > 0.0 }?.times(1000.0)?.toLong()

        return dev.renomerx.fsx.core.provider.ProbedMediaInfo(
            containerFormat = normalizedContainer,
            audioCodec = audioCodec.ifBlank { normalizedContainer },
            hasVideoStream = hasVideo,
            sampleRateHz = sampleRate,
            channelCount = channels,
            bitrateKbps = streamBitrate ?: fmtBitrate,
            durationMs = finalDurationMs,
            fileSizeBytes = fmtSize,
        )
    }

    private fun qualityFromParams(ext: String, abr: Int?): AudioQuality = when {
        ext == "flac" || ext == "wav" -> AudioQuality.LOSSLESS
        (abr ?: 0) >= 128 -> AudioQuality.HIGH
        (abr ?: 0) >= 64 -> AudioQuality.MEDIUM
        abr != null -> AudioQuality.LOW
        else -> AudioQuality.UNKNOWN
    }

    private fun extractHeaders(element: JsonElement?): Map<String, String> {
        val obj = element as? JsonObject ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        obj.forEach { (k, v) ->
            val value = (v as? JsonPrimitive)?.contentOrNull
            if (!value.isNullOrBlank()) out[k] = value
        }
        return out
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
            .mapNotNull { (it as? JsonObject)?.str("url")?.let { u -> validateSafeHttpsUrl(u) } }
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
        "youtube", "youtubemusic", "youtubetab" -> "https://www.youtube.com/watch?v=$id"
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
