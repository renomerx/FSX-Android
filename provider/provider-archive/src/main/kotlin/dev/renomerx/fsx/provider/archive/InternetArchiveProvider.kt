/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * Internet Archive Audio Provider — Open-Access / Creative Commons / Netlabel Music.
 *
 * Queries archive.org advancedsearch + item metadata APIs to locate genuine
 * downloadable MP3, FLAC, M4A, and Ogg Vorbis recordings with zero API secrets.
 */
package dev.renomerx.fsx.provider.archive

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
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import timber.log.Timber
import java.io.Closeable
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class InternetArchiveProvider internal constructor(
    private val client: HttpClient,
) : AudioSourceProvider, Closeable {

    @Inject
    constructor() : this(createDefaultClient())

    override val providerType: ProviderType = ProviderType.ARCHIVE_ORG
    override val displayName: String = "Internet Archive"
    override val isConfigured: Boolean = true
    override val supportsSearch: Boolean = true
    override val supportsStream: Boolean = true
    override val supportsDownload: Boolean = true

    override val capabilities = ProviderCapabilities(
        capabilities = setOf(
            ProviderCapability.SEARCH_TRACKS,
            ProviderCapability.STREAM,
            ProviderCapability.DOWNLOAD,
            ProviderCapability.ARTWORK_RETRIEVAL,
        ),
        requiresAuthentication = false,
        requiresUserAuthorization = false,
        notes = "Open-access Creative Commons, Netlabel, and Public Domain audio hosted on archive.org.",
    )

    companion object {
        private const val USER_AGENT = "FSX-Android/1.0 (https://github.com/renomerx/FSX-Android)"
        private val SUPPORTED_AUDIO_EXTENSIONS = setOf("mp3", "flac", "m4a", "ogg", "opus", "wav")
        private val jsonParser = Json { ignoreUnknownKeys = true; isLenient = true }

        private fun createDefaultClient(): HttpClient = HttpClient(OkHttp) {
            install(HttpTimeout) {
                requestTimeoutMillis = 15_000
                connectTimeoutMillis = 7_000
                socketTimeoutMillis = 15_000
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
            return FsxResult.Success(RemoteSearchResults(provider = ProviderType.ARCHIVE_ORG, query = query))
        }
        return try {
            val sanitized = trimmed.replace("\"", " ").replace(":", " ").trim()
            val luceneQuery = "($sanitized) AND mediatype:audio AND (collection:netlabels OR collection:opensource_audio OR collection:audio_music)"
            val pageRows = limit.coerceIn(1, 10)
            val page = (offset / pageRows) + 1

            val searchResp = client.get("https://archive.org/advancedsearch.php") {
                header("User-Agent", USER_AGENT)
                parameter("q", luceneQuery)
                parameter("fl[]", "identifier")
                parameter("fl[]", "title")
                parameter("fl[]", "creator")
                parameter("fl[]", "year")
                parameter("sort[]", "downloads desc")
                parameter("rows", pageRows.coerceAtMost(5))
                parameter("page", page)
                parameter("output", "json")
            }
            if (!searchResp.status.isSuccess()) {
                val code = when (searchResp.status) {
                    HttpStatusCode.TooManyRequests -> ErrorCode.RATE_LIMITED
                    else -> ErrorCode.PROVIDER_UNAVAILABLE
                }
                return FsxResult.Error("Archive.org search HTTP ${searchResp.status.value}", code = code)
            }

            val searchParsed = jsonParser.decodeFromString<ArchiveSearchResponse>(searchResp.bodyAsText())
            var docs = searchParsed.response?.docs.orEmpty()
            var totalFound = searchParsed.response?.numFound ?: 0
            if (docs.isEmpty()) {
                val broadResp = client.get("https://archive.org/advancedsearch.php") {
                    header("User-Agent", USER_AGENT)
                    parameter("q", "($sanitized) AND mediatype:audio")
                    parameter("fl[]", "identifier")
                    parameter("fl[]", "title")
                    parameter("fl[]", "creator")
                    parameter("fl[]", "year")
                    parameter("sort[]", "downloads desc")
                    parameter("rows", pageRows.coerceAtMost(5))
                    parameter("page", page)
                    parameter("output", "json")
                }
                if (broadResp.status.isSuccess()) {
                    val broadParsed = jsonParser.decodeFromString<ArchiveSearchResponse>(broadResp.bodyAsText())
                    docs = broadParsed.response?.docs.orEmpty()
                    totalFound = broadParsed.response?.numFound ?: 0
                }
            }
            if (docs.isEmpty()) {
                return FsxResult.Success(
                    RemoteSearchResults(provider = ProviderType.ARCHIVE_ORG, query = trimmed)
                )
            }

            val tracks = coroutineScope {
                docs.take(5).map { doc ->
                    async {
                        fetchItemTracks(doc)
                    }
                }.awaitAll().flatten()
            }

            Timber.d("Internet Archive: ${tracks.size} downloadable tracks for '$trimmed'")
            FsxResult.Success(
                RemoteSearchResults(
                    tracks = tracks.take(limit),
                    provider = ProviderType.ARCHIVE_ORG,
                    query = trimmed,
                    hasMore = totalFound > offset + pageRows,
                    nextOffset = offset + pageRows,
                )
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            runCatchingFsx<RemoteSearchResults> { throw e }
        }
    }

    override suspend fun resolveTrack(trackId: String): FsxResult<RemoteTrack> {
        val clean = trackId.trim()
        if (clean.isEmpty()) {
            return FsxResult.Error("Archive track ID is blank", code = ErrorCode.INVALID_FORMAT)
        }
        val itemId = clean.substringBefore("::")
        val targetFile = clean.substringAfter("::", "")
        return try {
            val tracks = fetchItemTracks(ArchiveDoc(identifier = itemId))
            val matched = if (targetFile.isNotBlank()) {
                tracks.firstOrNull { it.id == clean || it.downloadUrl?.endsWith("/$targetFile") == true }
            } else {
                tracks.firstOrNull()
            }
            matched?.let { FsxResult.Success(it) }
                ?: FsxResult.Error("Audio track not found in Archive.org item $itemId", code = ErrorCode.FILE_NOT_FOUND)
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
                        ?: FsxResult.Error("No matching Internet Archive audio found", code = ErrorCode.FILE_NOT_FOUND)
                    is FsxResult.Error -> s
                    is FsxResult.Loading -> FsxResult.Error("Search pending", code = ErrorCode.UNKNOWN)
                }
            }
            else -> FsxResult.Error("Internet Archive resolves text queries or item IDs", code = ErrorCode.UNSUPPORTED_TRACK)
        }

    override suspend fun getStreamUrl(trackId: String): FsxResult<String> =
        when (val res = resolveTrack(trackId)) {
            is FsxResult.Success -> res.data.streamUrl?.let { FsxResult.Success(it) }
                ?: FsxResult.Error("No stream URL available", code = ErrorCode.NO_AUDIO_AVAILABLE)
            is FsxResult.Error -> res
            is FsxResult.Loading -> FsxResult.Error("Lookup pending", code = ErrorCode.UNKNOWN)
        }

    override suspend fun getDownloadUrl(trackId: String): FsxResult<String> =
        when (val res = resolveTrack(trackId)) {
            is FsxResult.Success -> res.data.downloadUrl?.let { FsxResult.Success(it) }
                ?: FsxResult.Error("No download URL available", code = ErrorCode.NO_AUDIO_AVAILABLE)
            is FsxResult.Error -> res
            is FsxResult.Loading -> FsxResult.Error("Lookup pending", code = ErrorCode.UNKNOWN)
        }

    private suspend fun fetchItemTracks(doc: ArchiveDoc): List<RemoteTrack> {
        val id = doc.identifier.trim().takeIf { it.isNotBlank() } ?: return emptyList()
        return runCatching {
            val resp = client.get("https://archive.org/metadata/$id") {
                header("User-Agent", USER_AGENT)
            }
            if (!resp.status.isSuccess()) return emptyList()
            parseItemMetadata(id, doc, resp.bodyAsText())
        }.getOrDefault(emptyList())
    }

    internal fun parseItemMetadata(
        identifier: String,
        doc: ArchiveDoc,
        rawJson: String,
    ): List<RemoteTrack> {
        val parsed = runCatching { jsonParser.decodeFromString<ArchiveMetadataResponse>(rawJson) }.getOrNull()
            ?: return emptyList()
        val files = parsed.files
        if (files.isEmpty()) return emptyList()

        val docTitle = doc.title?.stringValue() ?: parsed.metadata?.title?.stringValue() ?: identifier
        val docCreator = doc.creator?.stringValue() ?: parsed.metadata?.creator?.stringValue() ?: "Internet Archive Artist"
        val docYear = doc.year?.stringValue()?.take(4)?.toIntOrNull()
            ?: parsed.metadata?.year?.stringValue()?.take(4)?.toIntOrNull()
        val artwork = "https://archive.org/services/img/$identifier"

        val audioFiles = files.filter { file ->
            val ext = file.name.substringAfterLast('.', "").lowercase()
            ext in SUPPORTED_AUDIO_EXTENSIONS && !file.name.startsWith("__")
        }
        if (audioFiles.isEmpty()) return emptyList()

        // Group variants by stem (e.g., song.mp3 + song.flac + song.ogg)
        val groupedByStem = audioFiles.groupBy { file ->
            file.name.substringBeforeLast('.')
                .removeSuffix("_64kb")
                .lowercase()
        }

        return groupedByStem.entries.take(6).mapNotNull { (_, groupFiles) ->
            val formatOptions = groupFiles.mapNotNull { f ->
                val ext = f.name.substringAfterLast('.', "").lowercase()
                if (ext !in SUPPORTED_AUDIO_EXTENSIONS) return@mapNotNull null
                val quality = when {
                    ext == "flac" || ext == "wav" -> AudioQuality.LOSSLESS
                    ext == "m4a" || ext == "opus" -> AudioQuality.HIGH
                    f.format?.contains("64Kbps", ignoreCase = true) == true -> AudioQuality.LOW
                    else -> AudioQuality.HIGH
                }
                val encodedPath = f.name.split('/').joinToString("/") { seg ->
                    URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
                }
                AudioFormatOption(
                    format = ext,
                    quality = quality,
                    fileSizeBytes = f.size?.toLongOrNull(),
                    downloadUrl = "https://archive.org/download/$identifier/$encodedPath",
                )
            }.sortedByDescending {
                when (it.quality) {
                    AudioQuality.LOSSLESS -> 4
                    AudioQuality.HIGH -> 3
                    AudioQuality.MEDIUM -> 2
                    AudioQuality.LOW -> 1
                    AudioQuality.UNKNOWN -> 0
                }
            }

            if (formatOptions.isEmpty()) return@mapNotNull null
            // Default to MP3/M4A/FLAC best compatible high quality
            val preferredFile = groupFiles.firstOrNull { it.name.endsWith(".mp3", true) }
                ?: groupFiles.firstOrNull { it.name.endsWith(".flac", true) }
                ?: groupFiles.first()
            val preferredOption = formatOptions.firstOrNull { it.format == preferredFile.name.substringAfterLast('.', "").lowercase() }
                ?: formatOptions.first()

            val trackTitle = preferredFile.title?.takeIf { it.isNotBlank() }
                ?: preferredFile.name.substringAfterLast('/').substringBeforeLast('.').replace('_', ' ').ifBlank { docTitle }
            val trackArtist = preferredFile.artist?.takeIf { it.isNotBlank() } ?: docCreator
            val trackAlbum = preferredFile.album?.takeIf { it.isNotBlank() } ?: docTitle
            val durationMs = parseDurationMs(preferredFile.length)

            RemoteTrack(
                id = "$identifier::${preferredFile.name}",
                title = trackTitle,
                artist = trackArtist,
                album = trackAlbum,
                albumArtist = trackCreatorOrArtist(docCreator, trackArtist),
                artworkUrl = artwork,
                duration = durationMs,
                year = docYear,
                genre = preferredFile.genre?.takeIf { it.isNotBlank() },
                isrc = null,
                externalUrl = "https://archive.org/details/$identifier",
                provider = ProviderType.ARCHIVE_ORG,
                canStream = true,
                canDownload = true,
                streamUrl = preferredOption.downloadUrl,
                downloadUrl = preferredOption.downloadUrl,
                quality = preferredOption.quality,
                fileFormat = preferredOption.format,
                trackNumber = preferredFile.track?.substringBefore('/')?.toIntOrNull(),
                availableFormats = formatOptions,
                fileSizeBytes = preferredOption.fileSizeBytes,
                attribution = "\"$trackTitle\" by $trackArtist — Open-access audio via Internet Archive (archive.org)",
            )
        }
    }

    private fun trackCreatorOrArtist(docCreator: String, trackArtist: String): String =
        if (docCreator.isNotBlank() && docCreator != "Internet Archive Artist") docCreator else trackArtist

    private fun parseDurationMs(raw: String?): Long? {
        val clean = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
        clean.toDoubleOrNull()?.let { secs ->
            return (secs * 1000.0).toLong().takeIf { it > 0L }
        }
        val parts = clean.split(':')
        return when (parts.size) {
            2 -> {
                val m = parts[0].toLongOrNull() ?: return null
                val s = parts[1].toDoubleOrNull() ?: return null
                ((m * 60 + s) * 1000.0).toLong().takeIf { it > 0L }
            }
            3 -> {
                val h = parts[0].toLongOrNull() ?: return null
                val m = parts[1].toLongOrNull() ?: return null
                val s = parts[2].toDoubleOrNull() ?: return null
                (((h * 3600) + (m * 60) + s) * 1000.0).toLong().takeIf { it > 0L }
            }
            else -> null
        }
    }

    override fun close() {
        client.close()
    }
}

private fun JsonElement.stringValue(): String? = when (this) {
    is JsonPrimitive -> content.takeIf { it.isNotBlank() }
    else -> runCatching { jsonArray.firstOrNull()?.jsonPrimitive?.content }.getOrNull()?.takeIf { it.isNotBlank() }
}

@Serializable
data class ArchiveSearchResponse(
    val response: ArchiveSearchBody? = null,
)

@Serializable
data class ArchiveSearchBody(
    val numFound: Int = 0,
    val docs: List<ArchiveDoc> = emptyList(),
)

@Serializable
data class ArchiveDoc(
    val identifier: String = "",
    val title: JsonElement? = null,
    val creator: JsonElement? = null,
    val year: JsonElement? = null,
)

@Serializable
data class ArchiveMetadataResponse(
    val metadata: ArchiveItemMetadata? = null,
    val files: List<ArchiveFileEntry> = emptyList(),
)

@Serializable
data class ArchiveItemMetadata(
    val title: JsonElement? = null,
    val creator: JsonElement? = null,
    val year: JsonElement? = null,
)

@Serializable
data class ArchiveFileEntry(
    val name: String = "",
    val format: String? = null,
    val size: String? = null,
    val length: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val track: String? = null,
    val genre: String? = null,
)
