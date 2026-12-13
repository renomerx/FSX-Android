/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * iTunes Search Catalog Provider — Universal Metadata, Artwork & 30s Preview Discovery.
 *
 * Uses Apple's public unauthenticated iTunes Search API (same metadata backbone used
 * by legacy FSX main.py, upgraded with Unicode support, album/track/disc numbers,
 * explicitness flags, high-res 600x600 artwork, and MusicBrainz ISRC enrichment).
 * Full-track downloads are NOT offered here (canDownload = false).
 */
package dev.renomerx.fsx.provider.itunes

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
import dev.renomerx.fsx.core.provider.RemoteSearchResults
import dev.renomerx.fsx.core.provider.RemoteTrack
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.Closeable
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ItunesMetadataProvider internal constructor(
    private val client: HttpClient,
) : AudioSourceProvider, Closeable {

    @Inject
    constructor() : this(createDefaultClient())

    override val providerType: ProviderType = ProviderType.ITUNES
    override val displayName: String = "iTunes Catalog"
    override val isConfigured: Boolean = true
    override val supportsSearch: Boolean = true
    override val supportsStream: Boolean = false // 30s previewUrl only, never full track
    override val supportsDownload: Boolean = false

    override val capabilities = ProviderCapabilities(
        capabilities = setOf(
            ProviderCapability.SEARCH_TRACKS,
            ProviderCapability.METADATA_ENRICHMENT,
            ProviderCapability.ARTWORK_RETRIEVAL,
        ),
        requiresAuthentication = false,
        requiresUserAuthorization = false,
        notes = "Universal multilingual catalog metadata, high-res artwork, and 30s previews (no full-track downloads).",
    )

    companion object {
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

    override suspend fun search(
        query: String,
        offset: Int,
        limit: Int,
    ): FsxResult<RemoteSearchResults> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return FsxResult.Success(RemoteSearchResults(provider = ProviderType.ITUNES, query = query))
        }
        return try {
            val httpResp = client.get("https://itunes.apple.com/search") {
                parameter("term", trimmed)
                parameter("media", "music")
                parameter("entity", "song")
                parameter("limit", limit.coerceIn(1, 50))
                parameter("offset", offset.coerceAtLeast(0))
            }
            if (!httpResp.status.isSuccess()) {
                val code = when (httpResp.status) {
                    HttpStatusCode.TooManyRequests -> ErrorCode.RATE_LIMITED
                    else -> ErrorCode.PROVIDER_UNAVAILABLE
                }
                return FsxResult.Error("iTunes search HTTP ${httpResp.status.value}", code = code)
            }
            val parsed = jsonParser.decodeFromString<ItunesSearchResponse>(httpResp.bodyAsText())
            val tracks = parsed.results.mapNotNull { it.toRemoteTrackOrNull() }
            Timber.d("iTunes catalog: ${tracks.size} metadata matches for '$trimmed'")
            FsxResult.Success(
                RemoteSearchResults(
                    tracks = tracks,
                    provider = ProviderType.ITUNES,
                    query = trimmed,
                    hasMore = tracks.size >= limit,
                    nextOffset = offset + limit,
                )
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatchingFsx<RemoteSearchResults> { throw e }
        }
    }

    override suspend fun resolveTrack(trackId: String): FsxResult<RemoteTrack> {
        val cleanId = trackId.trim()
        if (cleanId.isEmpty()) {
            return FsxResult.Error("iTunes track ID is blank", code = ErrorCode.INVALID_FORMAT)
        }
        return try {
            val httpResp = client.get("https://itunes.apple.com/lookup") {
                parameter("id", cleanId)
                parameter("entity", "song")
            }
            if (!httpResp.status.isSuccess()) {
                return FsxResult.Error("iTunes lookup HTTP ${httpResp.status.value}", code = ErrorCode.PROVIDER_UNAVAILABLE)
            }
            val parsed = jsonParser.decodeFromString<ItunesSearchResponse>(httpResp.bodyAsText())
            val item = parsed.results.firstOrNull()?.toRemoteTrackOrNull()
                ?: return FsxResult.Error("Track $cleanId not found in iTunes catalog", code = ErrorCode.FILE_NOT_FOUND)
            FsxResult.Success(item)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatchingFsx<RemoteTrack> { throw e }
        }
    }

    override suspend fun resolveIdentifier(identifier: ExternalTrackIdentifier): FsxResult<RemoteTrack> =
        when (identifier) {
            is ExternalTrackIdentifier.FreeTextQuery -> {
                when (val s = search(identifier.query, limit = 1)) {
                    is FsxResult.Success -> s.data.tracks.firstOrNull()?.let { FsxResult.Success(it) }
                        ?: FsxResult.Error("No catalog metadata found", code = ErrorCode.FILE_NOT_FOUND)
                    is FsxResult.Error -> s
                    is FsxResult.Loading -> FsxResult.Error("Search pending", code = ErrorCode.UNKNOWN)
                }
            }
            else -> FsxResult.Error("iTunes catalog resolves text queries or track IDs", code = ErrorCode.UNSUPPORTED_TRACK)
        }

    override suspend fun getStreamUrl(trackId: String): FsxResult<String> =
        FsxResult.Error("iTunes only provides 30-second previews, not full streams.", code = ErrorCode.UNSUPPORTED_TRACK)

    override suspend fun getDownloadUrl(trackId: String): FsxResult<String> =
        FsxResult.Error("iTunes catalog provides metadata only and does not permit downloads.", code = ErrorCode.NO_AUDIO_AVAILABLE)

    /**
     * Enrich canonical ISRC and MusicBrainz Recording ID from MusicBrainz WS/2.
     */
    suspend fun lookupMusicBrainzMetadata(title: String, artist: String): MusicBrainzRecordingHit? {
        if (title.isBlank()) return null
        return runCatching {
            val q = buildString {
                append("recording:\"")
                append(title.replace("\"", ""))
                append("\"")
                if (artist.isNotBlank()) {
                    append(" AND artist:\"")
                    append(artist.replace("\"", ""))
                    append("\"")
                }
            }
            val resp = client.get("https://musicbrainz.org/ws/2/recording/") {
                header("User-Agent", "FSX-Android/1.0 (https://github.com/renomerx/FSX-Android)")
                parameter("query", q)
                parameter("inc", "isrcs")
                parameter("limit", 1)
                parameter("fmt", "json")
            }
            if (!resp.status.isSuccess()) return null
            val parsed: MusicBrainzSearchResponse = resp.body()
            val rec = parsed.recordings.firstOrNull() ?: return null
            MusicBrainzRecordingHit(
                mbid = rec.id,
                isrc = rec.isrcs.firstOrNull(),
                releaseDate = rec.releases.firstOrNull()?.date,
                albumTitle = rec.releases.firstOrNull()?.title,
            )
        }.getOrNull()
    }

    internal fun parseSearchResponseJson(rawJson: String): List<RemoteTrack> {
        val parsed = jsonParser.decodeFromString<ItunesSearchResponse>(rawJson)
        return parsed.results.mapNotNull { it.toRemoteTrackOrNull() }
    }

    private fun ItunesTrackDto.toRemoteTrackOrNull(): RemoteTrack? {
        val title = trackName?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val artist = artistName?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val highResArtwork = artworkUrl100
            ?.replace("100x100bb", "600x600bb")
            ?.replace("http://", "https://")
            ?.takeIf { it.startsWith("https://", ignoreCase = true) }

        val preview = previewUrl
            ?.replace("http://", "https://")
            ?.takeIf { it.startsWith("https://", ignoreCase = true) }

        val relDate = releaseDate?.take(10)
        val yr = relDate?.take(4)?.toIntOrNull()
        val isExp = trackExplicitness.equals("explicit", ignoreCase = true)

        return RemoteTrack(
            id = (trackId ?: 0L).toString(),
            title = title,
            artist = artist,
            album = collectionName?.takeIf { it.isNotBlank() },
            albumArtist = artist,
            artworkUrl = highResArtwork,
            duration = trackTimeMillis?.takeIf { it > 0L },
            year = yr,
            releaseDate = relDate,
            genre = primaryGenreName?.takeIf { it.isNotBlank() },
            isrc = null,
            externalUrl = trackViewUrl?.takeIf { it.startsWith("https://", ignoreCase = true) },
            provider = ProviderType.ITUNES,
            canStream = false,
            canDownload = false,
            streamUrl = null,
            downloadUrl = null,
            quality = AudioQuality.UNKNOWN,
            fileFormat = null,
            trackNumber = trackNumber?.takeIf { it > 0 },
            discNumber = discNumber?.takeIf { it > 0 },
            explicit = isExp,
            previewUrl = preview,
            isPreviewOnly = preview != null,
            attribution = "\"$title\" by $artist — Metadata via iTunes Catalog",
        )
    }

    override fun close() {
        client.close()
    }
}

data class MusicBrainzRecordingHit(
    val mbid: String,
    val isrc: String?,
    val releaseDate: String?,
    val albumTitle: String?,
)

@Serializable
data class ItunesSearchResponse(
    val resultCount: Int = 0,
    val results: List<ItunesTrackDto> = emptyList(),
)

@Serializable
data class ItunesTrackDto(
    val trackId: Long? = null,
    val trackName: String? = null,
    val artistName: String? = null,
    val collectionName: String? = null,
    val artworkUrl100: String? = null,
    val previewUrl: String? = null,
    val trackViewUrl: String? = null,
    val releaseDate: String? = null,
    val trackExplicitness: String? = null,
    val discNumber: Int? = null,
    val trackNumber: Int? = null,
    val trackTimeMillis: Long? = null,
    val primaryGenreName: String? = null,
)

@Serializable
private data class MusicBrainzSearchResponse(
    val recordings: List<MusicBrainzRecordingDto> = emptyList(),
)

@Serializable
private data class MusicBrainzRecordingDto(
    val id: String = "",
    val isrcs: List<String> = emptyList(),
    val releases: List<MusicBrainzReleaseDto> = emptyList(),
)

@Serializable
private data class MusicBrainzReleaseDto(
    val title: String? = null,
    val date: String? = null,
)
