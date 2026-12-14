/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * Spotify Metadata Provider — METADATA AND LINK IDENTIFICATION ONLY.
 *
 * SECURITY & LEGAL NOTICE:
 *   - No OAuth client_secret is embedded in source code or APKs.
 *   - Spotify track URLs (open.spotify.com/track/<id> or spotify:track:<id>) are
 *     identified via Spotify's official public embed / oEmbed metadata endpoints
 *     when no authenticated API token is supplied, OR via official Web API when an
 *     authorized access token (e.g. PKCE user auth / backend broker) is injected.
 *   - canStream = false, canDownload = false, streamUrl = null, downloadUrl = null ALWAYS.
 */
package dev.renomerx.fsx.provider.spotifymeta

import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.common.result.runCatchingFsx
import dev.renomerx.fsx.core.provider.AudioQuality
import dev.renomerx.fsx.core.provider.AudioSourceProvider
import dev.renomerx.fsx.core.provider.ExternalTrackIdentifier
import dev.renomerx.fsx.core.provider.ProviderAvailability
import dev.renomerx.fsx.core.provider.ProviderCapabilities
import dev.renomerx.fsx.core.provider.ProviderCapability
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.provider.RemoteAlbum
import dev.renomerx.fsx.core.provider.RemoteArtist
import dev.renomerx.fsx.core.provider.RemoteSearchResults
import dev.renomerx.fsx.core.provider.RemoteTrack
import dev.renomerx.fsx.core.provider.SpotifyLinkParser
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import java.net.URI
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import timber.log.Timber
import java.io.Closeable
import javax.inject.Inject
import javax.inject.Singleton

data class SpotifyAuthConfig(
    val accessTokenProvider: (suspend () -> String?)? = null,
)

@Singleton
class SpotifyMetadataProvider internal constructor(
    private val authConfig: SpotifyAuthConfig,
    private val client: HttpClient,
) : AudioSourceProvider, Closeable {

    @Inject
    constructor() : this(
        authConfig = SpotifyAuthConfig(),
        client = createDefaultClient(),
    )

    override val providerType     = ProviderType.SPOTIFY
    override val displayName      = "Spotify"
    override val supportsSearch: Boolean get() = hasWebApiTokenProvider
    override val supportsStream   = false // NEVER — Spotify ToS
    override val supportsDownload = false // NEVER — Spotify ToS

    private val hasWebApiTokenProvider: Boolean
        get() = authConfig.accessTokenProvider != null

    override val isConfigured: Boolean = true

    override val capabilities: ProviderCapabilities
        get() = ProviderCapabilities(
            capabilities = buildSet {
                add(ProviderCapability.LINK_RESOLUTION)
                add(ProviderCapability.METADATA_ENRICHMENT)
                add(ProviderCapability.ARTWORK_RETRIEVAL)
                if (hasWebApiTokenProvider) {
                    add(ProviderCapability.SEARCH_TRACKS)
                    add(ProviderCapability.SEARCH_ALBUMS)
                    add(ProviderCapability.SEARCH_ARTISTS)
                    add(ProviderCapability.ISRC_LOOKUP)
                }
            },
            requiresAuthentication = hasWebApiTokenProvider,
            requiresUserAuthorization = false,
            notes = "Public Spotify embed & oEmbed identify track links without secrets; catalog search requires an authorized Web API token.",
        )

    companion object {
        private val NEXT_DATA_REGEX = Regex(
            """<script\s+id="__NEXT_DATA__"[^>]*>(.*?)</script>""",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }

        private fun createDefaultClient(): HttpClient = HttpClient(OkHttp) {
            install(HttpTimeout) {
                requestTimeoutMillis = 12_000
                connectTimeoutMillis = 6_000
                socketTimeoutMillis = 12_000
            }
            install(ContentNegotiation) {
                json(jsonParser)
            }
        }
    }

    override suspend fun availability(): ProviderAvailability = ProviderAvailability.Available

    override suspend fun search(query: String, offset: Int, limit: Int): FsxResult<RemoteSearchResults> {
        val parsed = SpotifyLinkParser.parse(query)
        if (parsed is ExternalTrackIdentifier.SpotifyTrack) {
            return when (val single = resolveIdentifier(parsed)) {
                is FsxResult.Success -> FsxResult.Success(
                    RemoteSearchResults(
                        tracks = listOf(single.data),
                        provider = ProviderType.SPOTIFY,
                        query = query,
                    )
                )
                is FsxResult.Error -> single
                is FsxResult.Loading -> FsxResult.Loading
            }
        }

        val token = authConfig.accessTokenProvider?.invoke()?.takeIf { it.isNotBlank() }
        if (token == null) {
            Timber.d("Spotify Web API token absent; paste a Spotify track link for metadata identification")
            return FsxResult.Error(
                message = "Spotify catalog search requires an authorized token. Paste a Spotify track link or search via iTunes/Jamendo/Archive.",
                code = ErrorCode.UNAUTHORIZED,
            )
        }

        return safeCall {
            val httpResp = client.get("https://api.spotify.com/v1/search") {
                header("Authorization", "Bearer $token")
                parameter("q", query)
                parameter("type", "track,album,artist")
                parameter("limit", limit.coerceIn(1, 50))
                parameter("offset", offset.coerceAtLeast(0))
            }
            if (!httpResp.status.isSuccess()) {
                val err = when (httpResp.status) {
                    HttpStatusCode.Unauthorized -> ErrorCode.UNAUTHORIZED
                    HttpStatusCode.TooManyRequests -> ErrorCode.RATE_LIMITED
                    else -> ErrorCode.PROVIDER_UNAVAILABLE
                }
                throw SpotifyApiException("Spotify search HTTP ${httpResp.status.value}", err)
            }
            val response: SpotifySearchResponse = httpResp.body()
            val tracks = response.tracks?.items?.map { it.toRemoteTrack() } ?: emptyList()
            val albums = response.albums?.items?.map { it.toRemoteAlbum() } ?: emptyList()
            val artists = response.artists?.items?.map { it.toRemoteArtist() } ?: emptyList()

            RemoteSearchResults(
                tracks = tracks,
                albums = albums,
                artists = artists,
                provider = ProviderType.SPOTIFY,
                query = query,
                hasMore = (response.tracks?.next != null),
                nextOffset = offset + limit,
            )
        }
    }

    override suspend fun resolveIdentifier(identifier: ExternalTrackIdentifier): FsxResult<RemoteTrack> {
        return when (identifier) {
            is ExternalTrackIdentifier.SpotifyTrack -> resolveTrack(identifier.trackId)
            is ExternalTrackIdentifier.SpotifyShortLink -> resolveShortLink(identifier.rawUrl)
            else -> FsxResult.Error(
                message = "Spotify metadata provider supports Spotify track URLs/IDs.",
                code = ErrorCode.UNSUPPORTED_TRACK,
            )
        }
    }

    private suspend fun resolveShortLink(shortUrl: String): FsxResult<RemoteTrack> {
        return safeCall {
            var current = shortUrl.trim()
            if (!current.startsWith("https://", ignoreCase = true)) {
                throw SpotifyApiException("Only HTTPS Spotify share links are permitted.", ErrorCode.INVALID_LINK)
            }
            var hops = 0
            val noRedirectClient = client.config { followRedirects = false }
            try {
                while (hops < 4) {
                    val resp = noRedirectClient.get(current)
                    val parsed = SpotifyLinkParser.parse(current)
                    if (parsed is ExternalTrackIdentifier.SpotifyTrack) {
                        val inner = resolveTrack(parsed.trackId)
                        return@safeCall when (inner) {
                            is FsxResult.Success -> inner.data
                            is FsxResult.Error -> throw SpotifyApiException(inner.message, inner.code)
                            is FsxResult.Loading -> throw SpotifyApiException("Resolution pending", ErrorCode.UNKNOWN)
                        }
                    }
                    if (resp.status.value in 300..399) {
                        val loc = resp.headers[HttpHeaders.Location]?.trim()
                            ?: throw SpotifyApiException("Broken Spotify short link redirect.", ErrorCode.INVALID_LINK)
                        val resolved = runCatching { URI(current).resolve(loc).toString() }.getOrNull()
                            ?: throw SpotifyApiException("Malformed redirect URL.", ErrorCode.INVALID_LINK)
                        if (!resolved.startsWith("https://", ignoreCase = true)) {
                            throw SpotifyApiException("Blocked unsafe non-HTTPS redirect.", ErrorCode.INVALID_URL)
                        }
                        current = resolved
                        hops++
                    } else {
                        break
                    }
                }
            } finally {
                noRedirectClient.close()
            }
            throw SpotifyApiException("Could not resolve Spotify short link to a track.", ErrorCode.INVALID_LINK)
        }
    }

    override suspend fun resolveTrack(trackId: String): FsxResult<RemoteTrack> {
        val cleanId = when (val parsed = SpotifyLinkParser.parse(trackId)) {
            is ExternalTrackIdentifier.SpotifyTrack -> parsed.trackId
            else -> trackId.trim()
        }
        if (cleanId.isEmpty()) {
            return FsxResult.Error("Spotify track ID is blank", code = ErrorCode.INVALID_FORMAT)
        }

        val token = authConfig.accessTokenProvider?.invoke()?.takeIf { it.isNotBlank() }
        if (token != null) {
            val apiResult = safeCall {
                val httpResp = client.get("https://api.spotify.com/v1/tracks/$cleanId") {
                    header("Authorization", "Bearer $token")
                }
                if (!httpResp.status.isSuccess()) {
                    throw SpotifyApiException(
                        "Spotify track lookup failed (${httpResp.status.value})",
                        if (httpResp.status == HttpStatusCode.NotFound) ErrorCode.FILE_NOT_FOUND else ErrorCode.PROVIDER_UNAVAILABLE,
                    )
                }
                httpResp.body<SpotifyTrack>().toRemoteTrack()
            }
            if (apiResult is FsxResult.Success) return apiResult
        }

        // Primary zero-secret resolution: public Spotify embed page (__NEXT_DATA__) returns
        // title, full artists list, duration, release date, explicit flag, and high-res artwork.
        val embedResult = fetchEmbedTrackMetadata(cleanId)
        if (embedResult is FsxResult.Success) {
            return embedResult
        }

        // Fallback: Spotify public oEmbed endpoint
        return safeCall {
            val canonicalUrl = "https://open.spotify.com/track/$cleanId"
            val httpResp = client.get("https://open.spotify.com/oembed") {
                parameter("url", canonicalUrl)
            }
            if (!httpResp.status.isSuccess()) {
                val code = when (httpResp.status) {
                    HttpStatusCode.NotFound -> ErrorCode.FILE_NOT_FOUND
                    HttpStatusCode.TooManyRequests -> ErrorCode.RATE_LIMITED
                    else -> ErrorCode.PROVIDER_UNAVAILABLE
                }
                throw SpotifyApiException("Spotify oEmbed HTTP ${httpResp.status.value}", code)
            }
            val oembed: SpotifyOEmbedResponse = httpResp.body()
            val (parsedTitle, parsedArtist) = parseOEmbedTitle(oembed.title, oembed.author_name)
            RemoteTrack(
                id = cleanId,
                title = parsedTitle,
                artist = parsedArtist,
                album = null,
                albumArtist = null,
                artworkUrl = oembed.thumbnail_url?.takeIf { it.startsWith("https://") },
                duration = null,
                year = null,
                genre = null,
                isrc = null,
                externalUrl = canonicalUrl,
                provider = ProviderType.SPOTIFY,
                canStream = false,
                canDownload = false,
                streamUrl = null,
                downloadUrl = null,
                quality = AudioQuality.UNKNOWN,
                fileFormat = null,
                spotifyTrackId = cleanId,
                attribution = "\"$parsedTitle\" — Identified via Spotify oEmbed",
            )
        }
    }

    internal suspend fun fetchEmbedTrackMetadata(cleanId: String): FsxResult<RemoteTrack> = safeCall {
        val canonicalUrl = "https://open.spotify.com/track/$cleanId"
        val embedUrl = "https://open.spotify.com/embed/track/$cleanId"
        val resp = client.get(embedUrl) {
            header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/125.0 Mobile Safari/537.36")
        }
        if (!resp.status.isSuccess()) {
            val code = when (resp.status) {
                HttpStatusCode.NotFound -> ErrorCode.FILE_NOT_FOUND
                HttpStatusCode.TooManyRequests -> ErrorCode.RATE_LIMITED
                else -> ErrorCode.PROVIDER_UNAVAILABLE
            }
            throw SpotifyApiException("Spotify embed HTTP ${resp.status.value}", code)
        }
        val html = resp.bodyAsText()
        parseEmbedHtml(cleanId, canonicalUrl, html)
            ?: throw SpotifyApiException("Could not parse Spotify embed payload", ErrorCode.PARSE_ERROR)
    }

    internal fun parseEmbedHtml(
        cleanId: String,
        canonicalUrl: String,
        html: String,
    ): RemoteTrack? {
        val jsonText = NEXT_DATA_REGEX.find(html)?.groupValues?.getOrNull(1) ?: return null
        val root = runCatching { jsonParser.parseToJsonElement(jsonText).jsonObject }.getOrNull() ?: return null
        val entity = root["props"]?.jsonObject
            ?.get("pageProps")?.jsonObject
            ?.get("state")?.jsonObject
            ?.get("data")?.jsonObject
            ?.get("entity")?.jsonObject
            ?: return null

        val title = entity["title"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: entity["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: return null

        val artistList = entity["artists"]?.jsonArray
            ?.mapNotNull { it.jsonObject["name"]?.jsonPrimitive?.content?.trim()?.takeIf { n -> n.isNotBlank() } }
            ?: emptyList()
        val artist = artistList.joinToString(", ").ifBlank { "Unknown Artist" }

        val durationMs = entity["duration"]?.jsonPrimitive?.longOrNull
        val isoRelease = entity["releaseDate"]?.jsonObject?.get("isoString")?.jsonPrimitive?.content
        val releaseDate = isoRelease?.take(10)
        val year = releaseDate?.take(4)?.toIntOrNull()
        val explicit = entity["isExplicit"]?.jsonPrimitive?.booleanOrNull ?: false
        val preview = entity["audioPreview"]?.jsonObject?.get("url")?.jsonPrimitive?.content
            ?.takeIf { it.startsWith("https://", ignoreCase = true) }

        val images = entity["visualIdentity"]?.jsonObject?.get("image")?.jsonArray
        val artworkUrl = images
            ?.maxByOrNull { it.jsonObject["maxWidth"]?.jsonPrimitive?.intOrNull ?: 0 }
            ?.jsonObject?.get("url")?.jsonPrimitive?.content
            ?.takeIf { it.startsWith("https://", ignoreCase = true) }

        return RemoteTrack(
            id = cleanId,
            title = title,
            artist = artist,
            album = null,
            albumArtist = artistList.firstOrNull(),
            artworkUrl = artworkUrl,
            duration = durationMs,
            year = year,
            genre = null,
            isrc = null,
            externalUrl = canonicalUrl,
            provider = ProviderType.SPOTIFY,
            canStream = false,
            canDownload = false,
            streamUrl = null,
            downloadUrl = null,
            quality = AudioQuality.UNKNOWN,
            fileFormat = null,
            explicit = explicit,
            releaseDate = releaseDate,
            spotifyTrackId = cleanId,
            previewUrl = preview,
            isPreviewOnly = preview != null,
            contributingArtists = artistList,
            attribution = "\"$title\" by $artist — Identified via Spotify",
        )
    }

    override suspend fun getStreamUrl(trackId: String): FsxResult<String> =
        FsxResult.Error(
            "Spotify does not permit full-track streaming through third-party apps.",
            code = ErrorCode.UNSUPPORTED_TRACK,
        )

    override suspend fun getDownloadUrl(trackId: String): FsxResult<String> =
        FsxResult.Error(
            "Spotify does not permit downloading audio directly.",
            code = ErrorCode.UNSUPPORTED_TRACK,
        )

    private suspend fun <T> safeCall(block: suspend () -> T): FsxResult<T> {
        return try {
            FsxResult.Success(block())
        } catch (e: SpotifyApiException) {
            FsxResult.Error(message = e.message ?: "Spotify API error", cause = e, code = e.code)
        } catch (e: Exception) {
            runCatchingFsx { throw e }
        }
    }

    private fun parseOEmbedTitle(raw: String, authorName: String?): Pair<String, String> {
        val clean = raw.trim().ifBlank { "Unknown Track" }
        val explicitAuthor = authorName?.trim()?.takeIf { it.isNotBlank() }
        if (explicitAuthor != null) {
            return clean to explicitAuthor
        }
        val sep = when {
            " · " in clean -> " · "
            " - " in clean -> " - "
            else -> null
        }
        return if (sep != null) {
            val parts = clean.split(sep, limit = 2)
            parts[0].trim() to parts.getOrNull(1)?.trim().orEmpty()
        } else {
            clean to ""
        }
    }

    private fun SpotifyTrack.toRemoteTrack() = RemoteTrack(
        id = id,
        title = name,
        artist = artists.joinToString(", ") { it.name },
        album = album?.name,
        albumArtist = album?.artists?.firstOrNull()?.name,
        artworkUrl = album?.images?.maxByOrNull { it.width ?: 0 }?.url,
        duration = duration_ms,
        year = album?.release_date?.take(4)?.toIntOrNull(),
        releaseDate = album?.release_date?.take(10),
        genre = null,
        isrc = external_ids?.isrc,
        externalUrl = external_urls?.spotify,
        provider = ProviderType.SPOTIFY,
        canStream = false,
        canDownload = false,
        streamUrl = null,
        downloadUrl = null,
        quality = AudioQuality.UNKNOWN,
        fileFormat = null,
        spotifyTrackId = id,
        previewUrl = preview_url?.takeIf { it.startsWith("https://", ignoreCase = true) },
        isPreviewOnly = preview_url != null,
        contributingArtists = artists.map { it.name },
        attribution = "\"$name\" by ${artists.joinToString { it.name }} — Available on Spotify",
    )

    private fun SpotifyAlbum.toRemoteAlbum() = RemoteAlbum(
        id = id,
        name = name,
        artist = artists.joinToString(", ") { it.name },
        artworkUrl = images?.maxByOrNull { it.width ?: 0 }?.url,
        year = release_date?.take(4)?.toIntOrNull(),
        trackCount = total_tracks,
        provider = ProviderType.SPOTIFY,
        externalUrl = external_urls?.spotify,
    )

    private fun SpotifyArtistItem.toRemoteArtist() = RemoteArtist(
        id = id,
        name = name,
        artworkUrl = images?.maxByOrNull { it.width ?: 0 }?.url,
        provider = ProviderType.SPOTIFY,
        externalUrl = external_urls?.spotify,
    )

    override fun close() {
        client.close()
    }
}

private class SpotifyApiException(
    message: String,
    val code: ErrorCode,
) : Exception(message)

@Serializable
data class SpotifyOEmbedResponse(
    val title: String = "",
    val author_name: String? = null,
    val thumbnail_url: String? = null,
    val provider_name: String = "Spotify",
    val type: String = "rich",
)

@Serializable data class SpotifySearchResponse(
    val tracks: SpotifyTrackPage? = null,
    val albums: SpotifyAlbumPage? = null,
    val artists: SpotifyArtistPage? = null,
)

@Serializable data class SpotifyTrackPage(val items: List<SpotifyTrack> = emptyList(), val next: String? = null)
@Serializable data class SpotifyAlbumPage(val items: List<SpotifyAlbum> = emptyList(), val next: String? = null)
@Serializable data class SpotifyArtistPage(val items: List<SpotifyArtistItem> = emptyList())

@Serializable data class SpotifyTrack(
    val id: String = "",
    val name: String = "",
    val duration_ms: Long = 0L,
    val artists: List<SpotifyArtistSimple> = emptyList(),
    val album: SpotifyAlbum? = null,
    val external_ids: SpotifyExternalIds? = null,
    val external_urls: SpotifyExternalUrls? = null,
    val preview_url: String? = null,
)

@Serializable data class SpotifyAlbum(
    val id: String = "",
    val name: String = "",
    val release_date: String? = null,
    val total_tracks: Int? = null,
    val images: List<SpotifyImage>? = null,
    val artists: List<SpotifyArtistSimple> = emptyList(),
    val external_urls: SpotifyExternalUrls? = null,
)

@Serializable data class SpotifyArtistItem(
    val id: String = "",
    val name: String = "",
    val images: List<SpotifyImage>? = null,
    val external_urls: SpotifyExternalUrls? = null,
)

@Serializable data class SpotifyArtistSimple(val id: String = "", val name: String = "")
@Serializable data class SpotifyImage(val url: String = "", val width: Int? = null, val height: Int? = null)
@Serializable data class SpotifyExternalIds(val isrc: String? = null)
@Serializable data class SpotifyExternalUrls(val spotify: String? = null)
