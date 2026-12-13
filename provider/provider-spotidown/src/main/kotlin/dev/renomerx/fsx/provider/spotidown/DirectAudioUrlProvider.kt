/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * Authorized Direct HTTPS Audio URL Provider.
 *
 * Allows users to paste direct HTTPS URLs to authorized audio files
 * (.mp3, .flac, .m4a, .ogg, .opus, .wav, .aac), validates URL security,
 * inspects response headers (Content-Type, Content-Length, filename), and feeds
 * the verified RemoteTrack into the full DownloadManager pipeline.
 */
package dev.renomerx.fsx.provider.spotidown

import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.common.result.runCatchingFsx
import dev.renomerx.fsx.core.provider.AudioFormatOption
import dev.renomerx.fsx.core.provider.AudioQuality
import dev.renomerx.fsx.core.provider.AudioSourceProvider
import dev.renomerx.fsx.core.provider.ExternalTrackIdentifier
import dev.renomerx.fsx.core.provider.ProviderAvailability
import dev.renomerx.fsx.core.provider.ProviderCapabilities
import dev.renomerx.fsx.core.provider.ProviderCapability
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.provider.RemoteSearchResults
import dev.renomerx.fsx.core.provider.RemoteTrack
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.head
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import java.io.Closeable
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DirectAudioUrlProvider internal constructor(
    private val client: HttpClient,
) : AudioSourceProvider, Closeable {

    @Inject
    constructor() : this(createDefaultClient())

    override val providerType: ProviderType = ProviderType.DIRECT_URL
    override val displayName: String = "Direct HTTPS Audio"
    override val isConfigured: Boolean = true
    override val supportsSearch: Boolean = false
    override val supportsStream: Boolean = true
    override val supportsDownload: Boolean = true

    override val capabilities = ProviderCapabilities(
        capabilities = setOf(
            ProviderCapability.LINK_RESOLUTION,
            ProviderCapability.DIRECT_URL_IMPORT,
            ProviderCapability.STREAM,
            ProviderCapability.DOWNLOAD,
        ),
        requiresAuthentication = false,
        requiresUserAuthorization = false,
        notes = "Imports authorized direct HTTPS audio links (.mp3, .flac, .m4a, .ogg, .opus, .wav, .aac).",
    )

    companion object {
        private val AUDIO_MIME_TO_EXT = mapOf(
            "audio/mpeg" to "mp3",
            "audio/mp3" to "mp3",
            "audio/flac" to "flac",
            "audio/x-flac" to "flac",
            "audio/mp4" to "m4a",
            "audio/m4a" to "m4a",
            "audio/x-m4a" to "m4a",
            "audio/ogg" to "ogg",
            "application/ogg" to "ogg",
            "audio/opus" to "opus",
            "audio/wav" to "wav",
            "audio/x-wav" to "wav",
            "audio/aac" to "aac",
        )
        private val SUPPORTED_EXT = setOf("mp3", "flac", "m4a", "ogg", "opus", "wav", "aac")

        private fun createDefaultClient(): HttpClient = HttpClient(OkHttp) {
            followRedirects = false
            install(HttpTimeout) {
                requestTimeoutMillis = 12_000
                connectTimeoutMillis = 6_000
                socketTimeoutMillis = 12_000
            }
        }
    }

    override suspend fun availability(): ProviderAvailability = ProviderAvailability.Available

    override suspend fun search(query: String, offset: Int, limit: Int): FsxResult<RemoteSearchResults> =
        FsxResult.Error("Direct Audio URL provider resolves direct HTTPS links rather than text queries.", code = ErrorCode.UNSUPPORTED_TRACK)

    override suspend fun resolveIdentifier(identifier: ExternalTrackIdentifier): FsxResult<RemoteTrack> =
        when (identifier) {
            is ExternalTrackIdentifier.DirectAudioUrl -> resolveTrack(identifier.url)
            else -> FsxResult.Error("Direct Audio URL provider requires an HTTPS audio link.", code = ErrorCode.UNSUPPORTED_TRACK)
        }

    override suspend fun resolveTrack(trackId: String): FsxResult<RemoteTrack> {
        val rawUrl = trackId.trim()
        val uri = validateHttpsPublicUrl(rawUrl)
            ?: return FsxResult.Error("Invalid or insecure URL. Only public HTTPS audio URLs are permitted.", code = ErrorCode.INVALID_URL)

        return try {
            val headResp = runCatching { client.head(rawUrl) }.getOrNull()
            if (headResp != null && !headResp.status.isSuccess() && headResp.status.value !in 300..399 && headResp.status.value != 405) {
                return FsxResult.Error("Remote audio URL returned HTTP ${headResp.status.value}.", code = ErrorCode.FILE_NOT_FOUND)
            }

            val contentType = headResp?.headers?.get(HttpHeaders.ContentType)
                ?.substringBefore(';')?.trim()?.lowercase()
            if (contentType != null && (contentType.startsWith("text/") || contentType.contains("html") || contentType.contains("json"))) {
                return FsxResult.Error(
                    "URL points to a web page ($contentType) rather than a direct audio file.",
                    code = ErrorCode.INVALID_FORMAT,
                )
            }

            val contentLength = headResp?.headers?.get(HttpHeaders.ContentLength)?.toLongOrNull()
            val pathName = URLDecoder.decode(uri.path.orEmpty().substringAfterLast('/'), "UTF-8")
            val extFromMime = contentType?.let { AUDIO_MIME_TO_EXT[it] }
            val extFromUrl = pathName.substringAfterLast('.', "").lowercase().takeIf { it in SUPPORTED_EXT }
            val format = extFromMime ?: extFromUrl ?: "mp3"

            val rawStem = pathName.substringBeforeLast('.').ifBlank { "Audio Track" }
            val (artist, title) = parseTitleArtistFromFilename(rawStem)
            val quality = when (format) {
                "flac", "wav" -> AudioQuality.LOSSLESS
                "m4a", "opus" -> AudioQuality.HIGH
                else -> AudioQuality.HIGH
            }

            val stableId = sha256Hex(rawUrl).take(16)
            FsxResult.Success(
                RemoteTrack(
                    id = stableId,
                    title = title,
                    artist = artist,
                    album = null,
                    albumArtist = null,
                    artworkUrl = null,
                    duration = null,
                    year = null,
                    genre = null,
                    isrc = null,
                    externalUrl = rawUrl,
                    provider = ProviderType.DIRECT_URL,
                    canStream = true,
                    canDownload = true,
                    streamUrl = rawUrl,
                    downloadUrl = rawUrl,
                    quality = quality,
                    fileFormat = format,
                    availableFormats = listOf(
                        AudioFormatOption(
                            format = format,
                            quality = quality,
                            fileSizeBytes = contentLength,
                            downloadUrl = rawUrl,
                        )
                    ),
                    fileSizeBytes = contentLength,
                    attribution = "Direct HTTPS Audio (${uri.host ?: "remote"})",
                )
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatchingFsx<RemoteTrack> { throw e }
        }
    }

    override suspend fun getStreamUrl(trackId: String): FsxResult<String> =
        if (validateHttpsPublicUrl(trackId) != null) FsxResult.Success(trackId.trim())
        else FsxResult.Error("Invalid HTTPS URL", code = ErrorCode.INVALID_URL)

    override suspend fun getDownloadUrl(trackId: String): FsxResult<String> = getStreamUrl(trackId)

    private fun parseTitleArtistFromFilename(stem: String): Pair<String, String> {
        val cleaned = stem.replace('_', ' ').replace(Regex("\\s+"), " ").trim()
        return if (" - " in cleaned) {
            val parts = cleaned.split(" - ", limit = 2)
            parts[0].trim().ifBlank { "Unknown Artist" } to parts[1].trim().ifBlank { cleaned }
        } else {
            "Unknown Artist" to cleaned.ifBlank { "Audio Track" }
        }
    }

    private fun validateHttpsPublicUrl(raw: String): URI? {
        if (!raw.startsWith("https://", ignoreCase = true)) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        if (!uri.rawUserInfo.isNullOrBlank()) return null
        val host = uri.host?.lowercase()?.trim() ?: return null
        if (host == "localhost" || host.endsWith(".localhost") || host.endsWith(".local")) return null
        val isNumericIpv4 = host.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))
        val isNumericIpv6 = host.contains(':')
        if (isNumericIpv4 || isNumericIpv6) {
            val addr = runCatching { InetAddress.getByName(host.removeSurrounding("[", "]")) }.getOrNull() ?: return null
            if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress || addr.isSiteLocalAddress) {
                return null
            }
            if (addr is Inet4Address && ((addr.address[0].toInt() and 0xFF) == 0)) return null
        }
        return uri
    }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    override fun close() {
        client.close()
    }
}
