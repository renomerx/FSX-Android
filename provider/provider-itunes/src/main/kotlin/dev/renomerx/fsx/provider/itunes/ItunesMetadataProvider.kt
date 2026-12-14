/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * Internal Catalog Metadata & Artwork Service (iTunes Search + MusicBrainz WS/2).
 *
 * Used strictly as an internal metadata catalog by the FSX Precision Music Engine.
 * Never acts as an audio download source and completely excludes 30s preview URLs
 * from downloadable or streamable track candidates.
 */
package dev.renomerx.fsx.provider.itunes

import dev.renomerx.fsx.core.common.result.ErrorCode
import dev.renomerx.fsx.core.common.result.FsxResult
import dev.renomerx.fsx.core.common.result.runCatchingFsx
import dev.renomerx.fsx.core.provider.AudioQuality
import dev.renomerx.fsx.core.provider.CatalogEnrichmentHit
import dev.renomerx.fsx.core.provider.CatalogMetadataSource
import dev.renomerx.fsx.core.provider.ProviderType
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
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.Closeable
import java.util.LinkedHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ItunesMetadataProvider internal constructor(
    private val client: HttpClient,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : CatalogMetadataSource, Closeable {

    @Inject
    constructor() : this(createDefaultClient())

    override val sourceName: String = "iTunes Catalog"

    private data class CachedCatalogEntry(
        val expiresAtMs: Long,
        val tracks: List<RemoteTrack>,
    )

    private val searchCache = object : LinkedHashMap<String, CachedCatalogEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedCatalogEntry>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }

    companion object {
        private const val CACHE_TTL_MS = 5 * 60 * 1000L
        private const val MAX_CACHE_ENTRIES = 64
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

    override suspend fun searchCatalog(query: String, limit: Int): FsxResult<List<RemoteTrack>> {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return FsxResult.Success(emptyList())

        val coercedLimit = limit.coerceIn(1, 30)
        val cacheKey = "${trimmed.lowercase()}|$coercedLimit"
        val now = clockMs()
        synchronized(searchCache) {
            val hit = searchCache[cacheKey]
            if (hit != null && now < hit.expiresAtMs) {
                return FsxResult.Success(hit.tracks)
            }
        }

        return try {
            val httpResp = client.get("https://itunes.apple.com/search") {
                parameter("term", trimmed)
                parameter("media", "music")
                parameter("entity", "song")
                parameter("limit", coercedLimit)
            }
            if (!httpResp.status.isSuccess()) {
                val code = when (httpResp.status) {
                    HttpStatusCode.TooManyRequests -> ErrorCode.RATE_LIMITED
                    else -> ErrorCode.PROVIDER_UNAVAILABLE
                }
                return FsxResult.Error("Catalog metadata lookup HTTP ${httpResp.status.value}", code = code)
            }
            val tracks = parseSearchResponseJson(httpResp.bodyAsText())
            synchronized(searchCache) {
                searchCache[cacheKey] = CachedCatalogEntry(
                    expiresAtMs = clockMs() + CACHE_TTL_MS,
                    tracks = tracks,
                )
            }
            Timber.d("iTunes catalog: ${tracks.size} candidates cached for '$trimmed'")
            FsxResult.Success(tracks)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatchingFsx<List<RemoteTrack>> { throw e }
        }
    }

    override suspend fun lookupById(catalogTrackId: String): FsxResult<RemoteTrack> {
        val cleanId = catalogTrackId.trim()
        if (cleanId.isEmpty()) {
            return FsxResult.Error("Catalog track ID is blank", code = ErrorCode.INVALID_FORMAT)
        }
        return try {
            val httpResp = client.get("https://itunes.apple.com/lookup") {
                parameter("id", cleanId)
                parameter("entity", "song")
            }
            if (!httpResp.status.isSuccess()) {
                return FsxResult.Error("Catalog lookup HTTP ${httpResp.status.value}", code = ErrorCode.PROVIDER_UNAVAILABLE)
            }
            val parsed = jsonParser.decodeFromString<ItunesSearchResponse>(httpResp.bodyAsText())
            val item = parsed.results.firstOrNull()?.toRemoteTrackOrNull()
                ?: return FsxResult.Error("Track $cleanId not found in catalog", code = ErrorCode.FILE_NOT_FOUND)
            FsxResult.Success(item)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatchingFsx<RemoteTrack> { throw e }
        }
    }

    override suspend fun lookupIsrcMetadata(title: String, artist: String): CatalogEnrichmentHit? {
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
            CatalogEnrichmentHit(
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

        val relDate = releaseDate?.take(10)
        val yr = relDate?.take(4)?.toIntOrNull()
        val isExp = trackExplicitness.equals("explicit", ignoreCase = true)
        val catId = trackId?.takeIf { it > 0L }?.toString() ?: "${artist}_${title}"

        // Completely exclude previewUrl so 30s catalog previews can never be exposed or queued as full tracks
        return RemoteTrack(
            id = catId,
            title = title,
            artist = artist,
            album = collectionName?.takeIf { it.isNotBlank() },
            albumArtist = collectionArtistName?.takeIf { it.isNotBlank() } ?: artist,
            artworkUrl = highResArtwork,
            duration = trackTimeMillis?.takeIf { it > 0L },
            year = yr,
            releaseDate = relDate,
            genre = primaryGenreName?.takeIf { it.isNotBlank() },
            isrc = null,
            externalUrl = trackViewUrl?.takeIf { it.startsWith("https://", ignoreCase = true) },
            provider = ProviderType.ITUNES_CATALOG,
            canStream = false,
            canDownload = false,
            streamUrl = null,
            downloadUrl = null,
            quality = AudioQuality.UNKNOWN,
            fileFormat = null,
            trackNumber = trackNumber?.takeIf { it > 0 },
            discNumber = discNumber?.takeIf { it > 0 },
            explicit = isExp,
            itunesTrackId = trackId?.takeIf { it > 0L }?.toString(),
            previewUrl = null,
            isPreviewOnly = false,
            attribution = "\"$title\" by $artist — Metadata via iTunes Catalog",
        )
    }

    override fun close() {
        client.close()
    }
}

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
    val collectionArtistName: String? = null,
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
