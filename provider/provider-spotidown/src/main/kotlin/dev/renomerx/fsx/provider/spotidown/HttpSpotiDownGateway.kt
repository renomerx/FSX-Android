/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * Isolated SpotiDown HTTP Adapter & Gateway.
 *
 * All SpotiDown-specific HTTP transport, header/challenge detection, response
 * parsing, rate-limit handling, and URL security validation are encapsulated here.
 * Never bypasses CAPTCHA, Turnstile, or access controls.
 */
package dev.renomerx.fsx.provider.spotidown

import dev.renomerx.fsx.core.common.extensions.redactUrlForLogs
import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.provider.AudioFormatOption
import dev.renomerx.fsx.core.provider.AudioQuality
import dev.renomerx.fsx.core.provider.ExternalTrackIdentifier
import dev.renomerx.fsx.core.provider.ProviderAvailability
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.provider.RemoteTrack
import dev.renomerx.fsx.core.provider.SpotiDownCandidateConfig
import dev.renomerx.fsx.core.provider.SpotiDownGateway
import dev.renomerx.fsx.core.provider.SpotifyLinkParser
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.Closeable
import java.net.URI
import java.util.UUID

class HttpSpotiDownGateway internal constructor(
    private val configProvider: () -> SpotiDownCandidateConfig,
    private val client: HttpClient,
) : SpotiDownGateway, Closeable {

    constructor(
        configProvider: () -> SpotiDownCandidateConfig,
    ) : this(configProvider = configProvider, client = createDefaultClient())

    companion object {
        private const val PUBLIC_SPOTIDOWN_ORIGIN = "https://spotidown.app"
        private val CHALLENGE_MARKERS = listOf(
            "cf-turnstile",
            "challenges.cloudflare.com",
            "cf-chl-",
            "g-recaptcha",
            "recaptcha/api.js",
            "hcaptcha",
            "verify you are human",
        )
        private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }

        private fun createDefaultClient(): HttpClient = HttpClient(OkHttp) {
            followRedirects = false
            install(HttpTimeout) {
                requestTimeoutMillis = 15_000
                connectTimeoutMillis = 6_000
                socketTimeoutMillis = 15_000
            }
            install(ContentNegotiation) {
                json(jsonParser)
            }
        }
    }

    override suspend fun checkAvailability(config: SpotiDownCandidateConfig): ProviderAvailability {
        if (!config.enabled) {
            return ProviderAvailability.FeatureFlaggedOff("SPOTIDOWN_CANDIDATE", config.authorizationNotice)
        }
        val baseUrl = config.authorizedEndpointBaseUrl?.trim()?.trimEnd('/')
        if (!baseUrl.isNullOrBlank()) {
            if (!isSafeHttpsUrl(baseUrl)) {
                return ProviderAvailability.Unconfigured("SpotiDown gateway URL must be a valid public HTTPS endpoint.")
            }
            return try {
                val resp = client.get("$baseUrl/health")
                when {
                    resp.status.isSuccess() -> ProviderAvailability.Available
                    resp.status == HttpStatusCode.Unauthorized || resp.status == HttpStatusCode.Forbidden ->
                        ProviderAvailability.AuthRequired("Authorized SpotiDown gateway rejected credentials (HTTP ${resp.status.value}).")
                    resp.status == HttpStatusCode.TooManyRequests ->
                        ProviderAvailability.RateLimited(parseRetryAfter(resp) ?: 30L, "SpotiDown gateway rate limited.")
                    else -> ProviderAvailability.Unavailable("SpotiDown gateway returned HTTP ${resp.status.value}.")
                }
            } catch (e: Exception) {
                Timber.w("SpotiDown gateway health check failed: ${e.message}")
                ProviderAvailability.Unavailable("SpotiDown gateway unreachable: ${e.message ?: "network error"}")
            }
        }

        if (!config.probePublicSiteWhenNoGateway) {
            return ProviderAvailability.Unconfigured("Configure an authorized SpotiDown HTTPS gateway URL in Provider Settings.")
        }

        return probePublicSpotiDown()
    }

    internal suspend fun probePublicSpotiDown(): ProviderAvailability {
        return try {
            var currentUrl = PUBLIC_SPOTIDOWN_ORIGIN
            var resp = client.get(currentUrl) {
                header("User-Agent", "FSX-Android/1.0")
            }
            var hops = 0
            while (resp.status.value in 300..399 && hops < 3) {
                val location = resp.headers[HttpHeaders.Location]?.trim() ?: break
                val resolved = runCatching { URI(currentUrl).resolve(location).toString() }.getOrNull() ?: break
                val host = runCatching { URI(resolved).host?.lowercase() }.getOrNull() ?: break
                if (!isSafeHttpsUrl(resolved) || (host != "spotidown.app" && !host.endsWith(".spotidown.app"))) {
                    break
                }
                currentUrl = resolved
                hops++
                resp = client.get(currentUrl) {
                    header("User-Agent", "FSX-Android/1.0")
                }
            }
            if (resp.status == HttpStatusCode.TooManyRequests) {
                return ProviderAvailability.RateLimited(parseRetryAfter(resp) ?: 30L, "SpotiDown rate limit active.")
            }
            if (resp.status == HttpStatusCode.Forbidden || resp.status == HttpStatusCode.ServiceUnavailable) {
                return ProviderAvailability.ChallengeRequired(
                    "SpotiDown public endpoint is protected by anti-bot verification (HTTP ${resp.status.value}). Configure an authorized gateway or select another provider.",
                )
            }
            val body = resp.bodyAsText().lowercase()
            if (CHALLENGE_MARKERS.any { it in body }) {
                return ProviderAvailability.ChallengeRequired(
                    "SpotiDown public website requires Turnstile/reCAPTCHA verification, which FSX does not bypass. Configure an authorized SpotiDown gateway or use another provider.",
                )
            }
            ProviderAvailability.Unavailable(
                "SpotiDown public website has no unauthenticated JSON API; configure an authorized SpotiDown HTTPS gateway.",
            )
        } catch (e: Exception) {
            ProviderAvailability.Unavailable("Could not reach SpotiDown: ${e.message ?: "network error"}")
        }
    }

    override suspend fun resolveSpotifyTrackUrl(spotifyUrlOrId: String): FsxResult<RemoteTrack> {
        val corrId = UUID.randomUUID().toString().take(8)
        val cfg = configProvider()
        if (!cfg.enabled) {
            return FsxResult.Error(cfg.authorizationNotice, code = ErrorCode.PROVIDER_UNAVAILABLE, correlationId = corrId)
        }

        val trackId = when (val parsed = SpotifyLinkParser.parse(spotifyUrlOrId)) {
            is ExternalTrackIdentifier.SpotifyTrack -> parsed.trackId
            else -> spotifyUrlOrId.trim()
        }
        if (trackId.isBlank()) {
            return FsxResult.Error("Invalid Spotify track identifier.", code = ErrorCode.INVALID_LINK, correlationId = corrId)
        }

        val baseUrl = cfg.authorizedEndpointBaseUrl?.trim()?.trimEnd('/')
        if (baseUrl.isNullOrBlank() || !isSafeHttpsUrl(baseUrl)) {
            if (cfg.probePublicSiteWhenNoGateway) {
                val probe = probePublicSpotiDown()
                val msg = when (probe) {
                    is ProviderAvailability.ChallengeRequired -> probe.reason
                    is ProviderAvailability.RateLimited -> probe.reason
                    is ProviderAvailability.Unavailable -> probe.reason
                    else -> "SpotiDown requires an authorized HTTPS gateway."
                }
                val code = if (probe is ProviderAvailability.ChallengeRequired) ErrorCode.CHALLENGE_REQUIRED else ErrorCode.PROVIDER_UNAVAILABLE
                return FsxResult.Error(msg, code = code, correlationId = corrId)
            }
            return FsxResult.Error(
                "SpotiDown requires an authorized HTTPS gateway URL in Provider Settings.",
                code = ErrorCode.PROVIDER_UNAVAILABLE,
                correlationId = corrId,
            )
        }

        return try {
            val endpoint = "$baseUrl/track/$trackId"
            Timber.d("[$corrId] SpotiDown gateway resolve: ${endpoint.redactUrlForLogs()}")
            val resp = client.get(endpoint) {
                parameter("url", "https://open.spotify.com/track/$trackId")
            }
            parseGatewayTrackResponse(resp, trackId, corrId)
        } catch (e: Exception) {
            Timber.w(e, "[$corrId] SpotiDown gateway request failed")
            FsxResult.Error(
                message = "SpotiDown gateway request failed: ${e.message ?: "network error"}",
                cause = e,
                code = ErrorCode.NETWORK_ERROR,
                correlationId = corrId,
            )
        }
    }

    override suspend fun fetchDownloadUrl(trackId: String): FsxResult<String> {
        return when (val resolved = resolveSpotifyTrackUrl(trackId)) {
            is FsxResult.Success -> {
                val url = resolved.data.downloadUrl
                if (!url.isNullOrBlank() && isSafeHttpsUrl(url)) {
                    FsxResult.Success(url)
                } else {
                    FsxResult.Error("No authorized HTTPS download URL returned by SpotiDown gateway.", code = ErrorCode.NO_AUDIO_AVAILABLE)
                }
            }
            is FsxResult.Error -> resolved
            is FsxResult.Loading -> FsxResult.Error("Gateway busy", code = ErrorCode.PROVIDER_UNAVAILABLE)
        }
    }

    internal suspend fun parseGatewayTrackResponse(
        resp: HttpResponse,
        trackId: String,
        corrId: String,
    ): FsxResult<RemoteTrack> {
        val rawBody = resp.bodyAsText()
        if (resp.status == HttpStatusCode.TooManyRequests) {
            val retryAfter = parseRetryAfter(resp)
            return FsxResult.Error(
                message = "SpotiDown rate limited. Retry later.",
                code = ErrorCode.RATE_LIMITED,
                retryAfterSeconds = retryAfter,
                correlationId = corrId,
            )
        }
        if (resp.status == HttpStatusCode.Unauthorized || resp.status == HttpStatusCode.Forbidden) {
            return FsxResult.Error(
                message = "SpotiDown gateway denied access (HTTP ${resp.status.value}).",
                code = ErrorCode.UNAUTHORIZED,
                correlationId = corrId,
            )
        }
        if (!resp.status.isSuccess()) {
            return FsxResult.Error(
                message = "SpotiDown gateway returned HTTP ${resp.status.value}.",
                code = ErrorCode.PROVIDER_UNAVAILABLE,
                correlationId = corrId,
            )
        }

        val lowerBody = rawBody.lowercase()
        if (CHALLENGE_MARKERS.any { it in lowerBody }) {
            return FsxResult.Error(
                message = "SpotiDown returned an anti-bot challenge that requires interactive verification.",
                code = ErrorCode.CHALLENGE_REQUIRED,
                correlationId = corrId,
            )
        }

        val dto = runCatching { jsonParser.decodeFromString<SpotiDownGatewayTrackResponse>(rawBody) }.getOrNull()
            ?: return FsxResult.Error(
                message = "Unexpected response format from SpotiDown gateway.",
                code = ErrorCode.PARSE_ERROR,
                correlationId = corrId,
            )

        if (!dto.success && !dto.error.isNullOrBlank()) {
            val mappedCode = when {
                dto.error.contains("captcha", true) || dto.error.contains("challenge", true) -> ErrorCode.CHALLENGE_REQUIRED
                dto.error.contains("rate", true) -> ErrorCode.RATE_LIMITED
                dto.error.contains("not found", true) -> ErrorCode.FILE_NOT_FOUND
                else -> ErrorCode.NO_AUDIO_AVAILABLE
            }
            return FsxResult.Error(dto.error, code = mappedCode, correlationId = corrId)
        }

        val dlUrl = dto.downloadUrl?.trim()?.takeIf { isSafeHttpsUrl(it) }
            ?: return FsxResult.Error(
                message = "SpotiDown gateway did not provide a valid HTTPS download URL.",
                code = ErrorCode.NO_AUDIO_AVAILABLE,
                correlationId = corrId,
            )

        val format = dto.fileFormat?.lowercase()?.takeIf { it.isNotBlank() } ?: "mp3"
        val quality = when (dto.quality?.uppercase()) {
            "LOSSLESS" -> AudioQuality.LOSSLESS
            "HIGH" -> AudioQuality.HIGH
            "LOW" -> AudioQuality.LOW
            else -> AudioQuality.HIGH
        }

        return FsxResult.Success(
            RemoteTrack(
                id = dto.id.ifBlank { trackId },
                title = dto.title.ifBlank { "Spotify Track" },
                artist = dto.artist.ifBlank { "Unknown Artist" },
                album = dto.album?.takeIf { it.isNotBlank() },
                albumArtist = dto.albumArtist?.takeIf { it.isNotBlank() },
                artworkUrl = dto.artworkUrl?.takeIf { isSafeHttpsUrl(it) },
                duration = dto.durationMs,
                year = dto.year,
                genre = dto.genre,
                isrc = dto.isrc,
                externalUrl = "https://open.spotify.com/track/$trackId",
                provider = ProviderType.SPOTIDOWN,
                canStream = false,
                canDownload = true,
                streamUrl = null,
                downloadUrl = dlUrl,
                quality = quality,
                fileFormat = format,
                spotifyTrackId = trackId,
                availableFormats = listOf(
                    AudioFormatOption(
                        format = format,
                        quality = quality,
                        bitrateKbps = dto.bitrateKbps,
                        downloadUrl = dlUrl,
                    )
                ),
                bitrateKbps = dto.bitrateKbps,
                attribution = "Resolved via authorized SpotiDown gateway",
            )
        )
    }

    private fun parseRetryAfter(resp: HttpResponse): Long? =
        resp.headers[HttpHeaders.RetryAfter]?.trim()?.toLongOrNull()?.coerceIn(1L, 3600L)

    private fun isSafeHttpsUrl(raw: String): Boolean {
        if (!raw.startsWith("https://", ignoreCase = true)) return false
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        if (host == "localhost" || host.endsWith(".local") || host.startsWith("127.") ||
            host.startsWith("10.") || host.startsWith("192.168.")
        ) {
            return false
        }
        return uri.rawUserInfo.isNullOrBlank()
    }

    override fun close() {
        client.close()
    }
}

@Serializable
data class SpotiDownGatewayTrackResponse(
    val success: Boolean = true,
    val error: String? = null,
    val id: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String? = null,
    val albumArtist: String? = null,
    val artworkUrl: String? = null,
    val durationMs: Long? = null,
    val year: Int? = null,
    val genre: String? = null,
    val isrc: String? = null,
    val downloadUrl: String? = null,
    val fileFormat: String? = null,
    val quality: String? = null,
    val bitrateKbps: Int? = null,
)
