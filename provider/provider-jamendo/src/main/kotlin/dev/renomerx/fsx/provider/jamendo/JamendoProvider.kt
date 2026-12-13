/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * Jamendo Provider — optional lawful Creative Commons streaming and download source.
 */
package dev.renomerx.fsx.provider.jamendo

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
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.Closeable
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class JamendoProvider internal constructor(
    initialClientIdProvider: () -> String,
    private val client: HttpClient,
) : AudioSourceProvider, Closeable {

    @Volatile
    private var clientIdProvider: () -> String = initialClientIdProvider

    @Inject
    constructor() : this(
        initialClientIdProvider = { DEFAULT_DEMO_CLIENT_ID },
        client = createDefaultClient(),
    )

    constructor(clientId: String, client: HttpClient = createDefaultClient()) : this(
        initialClientIdProvider = { clientId },
        client = client,
    )

    fun setClientIdProvider(provider: () -> String) {
        clientIdProvider = provider
    }

    private fun activeClientId(): String =
        clientIdProvider().trim().ifBlank { DEFAULT_DEMO_CLIENT_ID }

    override val providerType     = ProviderType.JAMENDO
    override val displayName      = "Jamendo"
    override val isConfigured: Boolean get() = activeClientId().isNotBlank()
    override val supportsSearch   = true
    override val supportsStream   = true
    override val supportsDownload = true

    override val capabilities = ProviderCapabilities(
        capabilities = setOf(
            ProviderCapability.SEARCH_TRACKS,
            ProviderCapability.STREAM,
            ProviderCapability.DOWNLOAD,
            ProviderCapability.ARTWORK_RETRIEVAL,
        ),
        requiresAuthentication = false,
        requiresUserAuthorization = false,
        notes = "Optional Creative Commons catalog; configure your own Jamendo client_id in Settings if demo quota is exceeded.",
    )

    companion object {
        private const val DEFAULT_DEMO_CLIENT_ID = "b6747d04"
        private const val BASE_URL   = "https://api.jamendo.com/v3.0"
        private const val ATTRIBUTION = "Music provided by Jamendo (jamendo.com) under Creative Commons license."

        private fun createDefaultClient(): HttpClient = HttpClient(OkHttp) {
            install(HttpTimeout) {
                requestTimeoutMillis = 12_000
                connectTimeoutMillis = 6_000
                socketTimeoutMillis = 12_000
            }
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true; isLenient = true })
            }
            defaultRequest { url(BASE_URL) }
        }
    }

    override suspend fun availability(): ProviderAvailability {
        return if (isConfigured) ProviderAvailability.Available
        else ProviderAvailability.Unconfigured("Jamendo client_id is not configured")
    }

    override suspend fun search(query: String, offset: Int, limit: Int): FsxResult<RemoteSearchResults> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return FsxResult.Success(RemoteSearchResults(provider = ProviderType.JAMENDO, query = query))
        }
        val cid = activeClientId()
        if (cid.isBlank()) {
            return FsxResult.Error("Jamendo client_id not configured", code = ErrorCode.PROVIDER_UNAVAILABLE)
        }
        return safeCall {
            Timber.d("Jamendo search: '$trimmed' offset=$offset limit=$limit")
            val httpResponse = client.get("/tracks") {
                parameter("client_id", cid)
                parameter("format", "jsonpretty")
                parameter("search", trimmed)
                parameter("include", "musicinfo")
                parameter("imagesize", "500")
                parameter("audioformat", "mp32")
                parameter("limit", limit.coerceIn(1, 50))
                parameter("offset", offset.coerceAtLeast(0))
                parameter("order", "relevance")
            }
            val response = parseResponse(httpResponse)
            val warning = response.headers.warnings.trim().takeIf { it.isNotBlank() }
            if (warning != null && response.results.isEmpty() && warning.contains("usage limits", ignoreCase = true)) {
                throw JamendoApiException(
                    "Jamendo demo client quota exceeded. Add your free Jamendo client_id in Provider Settings.",
                    ErrorCode.RATE_LIMITED,
                )
            }
            val tracks = response.results.map { it.toRemoteTrack() }
            Timber.d("Jamendo: found ${tracks.size} tracks")

            RemoteSearchResults(
                tracks = tracks,
                provider = ProviderType.JAMENDO,
                query = trimmed,
                hasMore = tracks.size == limit,
                nextOffset = offset + limit,
                warningMessage = warning,
            )
        }
    }

    override suspend fun resolveTrack(trackId: String): FsxResult<RemoteTrack> {
        val cid = activeClientId()
        if (cid.isBlank()) {
            return FsxResult.Error("Jamendo client_id not configured", code = ErrorCode.PROVIDER_UNAVAILABLE)
        }
        val cleanId = trackId.trim()
        if (cleanId.isEmpty()) {
            return FsxResult.Error("Track ID is blank", code = ErrorCode.INVALID_FORMAT)
        }
        return safeCall {
            val httpResponse = client.get("/tracks") {
                parameter("client_id", cid)
                parameter("id", cleanId)
                parameter("format", "jsonpretty")
                parameter("include", "musicinfo")
                parameter("imagesize", "500")
                parameter("audioformat", "mp32")
            }
            val response = parseResponse(httpResponse)
            val track = response.results.firstOrNull()
                ?: throw JamendoApiException("Track $cleanId not found on Jamendo", ErrorCode.FILE_NOT_FOUND)
            track.toRemoteTrack()
        }
    }

    override suspend fun getStreamUrl(trackId: String): FsxResult<String> =
        when (val res = resolveTrack(trackId)) {
            is FsxResult.Success -> {
                val streamUrl = res.data.streamUrl?.takeIf { it.startsWith("https://", ignoreCase = true) }
                if (streamUrl != null) FsxResult.Success(streamUrl)
                else FsxResult.Error("No HTTPS stream URL for track $trackId", code = ErrorCode.UNSUPPORTED_TRACK)
            }
            is FsxResult.Error -> res
            is FsxResult.Loading -> FsxResult.Error("Lookup pending", code = ErrorCode.UNKNOWN)
        }

    override suspend fun getDownloadUrl(trackId: String): FsxResult<String> =
        when (val res = resolveTrack(trackId)) {
            is FsxResult.Success -> {
                val dl = res.data.downloadUrl?.takeIf { it.startsWith("https://", ignoreCase = true) }
                if (res.data.canDownload && dl != null) FsxResult.Success(dl)
                else FsxResult.Error(
                    "Download is not permitted for Jamendo track $trackId.",
                    code = ErrorCode.UNSUPPORTED_TRACK,
                )
            }
            is FsxResult.Error -> res
            is FsxResult.Loading -> FsxResult.Error("Lookup pending", code = ErrorCode.UNKNOWN)
        }

    override suspend fun resolveIdentifier(identifier: ExternalTrackIdentifier): FsxResult<RemoteTrack> =
        when (identifier) {
            is ExternalTrackIdentifier.FreeTextQuery -> {
                when (val s = search(identifier.query, limit = 1)) {
                    is FsxResult.Success -> s.data.tracks.firstOrNull()?.let { FsxResult.Success(it) }
                        ?: FsxResult.Error("No matching Jamendo track found", code = ErrorCode.FILE_NOT_FOUND)
                    is FsxResult.Error -> s
                    is FsxResult.Loading -> FsxResult.Error("Search pending", code = ErrorCode.UNKNOWN)
                }
            }
            else -> FsxResult.Error(
                "Jamendo cannot directly resolve $identifier",
                code = ErrorCode.UNSUPPORTED_TRACK,
            )
        }

    private suspend fun <T> safeCall(block: suspend () -> T): FsxResult<T> {
        return try {
            FsxResult.Success(block())
        } catch (e: JamendoApiException) {
            FsxResult.Error(message = e.message ?: "Jamendo API error", cause = e, code = e.code)
        } catch (e: Exception) {
            runCatchingFsx { throw e }
        }
    }

    private suspend fun parseResponse(httpResponse: HttpResponse): JamendoTracksResponse {
        if (!httpResponse.status.isSuccess()) {
            val code = when (httpResponse.status) {
                HttpStatusCode.TooManyRequests -> ErrorCode.RATE_LIMITED
                HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden -> ErrorCode.UNAUTHORIZED
                HttpStatusCode.NotFound -> ErrorCode.FILE_NOT_FOUND
                else -> if (httpResponse.status.value >= 500) ErrorCode.PROVIDER_UNAVAILABLE else ErrorCode.NETWORK_ERROR
            }
            throw JamendoApiException("Jamendo HTTP ${httpResponse.status.value}", code)
        }
        val body: JamendoTracksResponse = httpResponse.body()
        if (body.headers.status.equals("failed", ignoreCase = true) || body.headers.code != 0) {
            val mapped = when (body.headers.code) {
                5, 6 -> ErrorCode.UNAUTHORIZED
                22 -> ErrorCode.RATE_LIMITED
                else -> ErrorCode.PROVIDER_UNAVAILABLE
            }
            throw JamendoApiException("Jamendo API error code ${body.headers.code}: ${body.headers.error_message}", mapped)
        }
        return body
    }

    private fun JamendoTrack.toRemoteTrack(): RemoteTrack {
        val safeStream = audio.takeIf { it.startsWith("https://", ignoreCase = true) }
        val safeDownload = if (audiodownload_allowed == 1) {
            audiodownload.takeIf { it.startsWith("https://", ignoreCase = true) }
        } else null

        val formats = if (safeDownload != null) {
            listOf(AudioFormatOption(format = "mp3", quality = AudioQuality.MEDIUM, downloadUrl = safeDownload))
        } else emptyList()

        return RemoteTrack(
            id = id,
            title = name,
            artist = artist_name,
            album = album_name.ifBlank { null },
            albumArtist = artist_name,
            artworkUrl = image.ifBlank { album_image }.ifBlank { null }?.replace("http://", "https://"),
            duration = duration?.let { it * 1000L },
            year = releasedate?.take(4)?.toIntOrNull(),
            releaseDate = releasedate?.take(10),
            genre = musicinfo?.tags?.genres?.firstOrNull(),
            isrc = null,
            externalUrl = shareurl.ifBlank { null }?.replace("http://", "https://"),
            provider = ProviderType.JAMENDO,
            canStream = safeStream != null,
            canDownload = safeDownload != null,
            streamUrl = safeStream,
            downloadUrl = safeDownload,
            quality = AudioQuality.MEDIUM,
            fileFormat = "mp3",
            availableFormats = formats,
            attribution = "\"$name\" by $artist_name — $ATTRIBUTION",
        )
    }

    override fun close() {
        client.close()
    }
}

private class JamendoApiException(
    message: String,
    val code: ErrorCode,
) : Exception(message)

@Serializable
data class JamendoTracksResponse(
    val headers: JamendoHeaders = JamendoHeaders(),
    val results: List<JamendoTrack> = emptyList(),
)

@Serializable
data class JamendoHeaders(
    val status: String = "",
    val code: Int = 0,
    val error_message: String = "",
    val warnings: String = "",
    val results_count: Int = 0,
)

@Serializable
data class JamendoTrack(
    val id: String = "",
    val name: String = "",
    val duration: Int? = null,
    val artist_id: String = "",
    val artist_name: String = "",
    val album_id: String = "",
    val album_name: String = "",
    val releasedate: String? = null,
    val album_image: String = "",
    val image: String = "",
    val audio: String = "",
    val audiodownload: String = "",
    val audiodownload_allowed: Int = 0,
    val shareurl: String = "",
    val musicinfo: JamendoMusicInfo? = null,
)

@Serializable
data class JamendoMusicInfo(
    val tags: JamendoTags = JamendoTags(),
)

@Serializable
data class JamendoTags(
    val genres: List<String> = emptyList(),
    val vartags: List<String> = emptyList(),
)
