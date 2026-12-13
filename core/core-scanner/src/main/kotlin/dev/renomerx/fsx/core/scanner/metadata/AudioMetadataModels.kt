/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.scanner.metadata

data class AudioTechnicalInfo(
    val containerFormat: String,
    val mimeType: String,
    val codec: String,
    val bitrateKbps: Int? = null,
    val sampleRateHz: Int? = null,
    val channelCount: Int? = null,
    val durationMs: Long? = null,
    val fileSizeBytes: Long = 0L,
    val isPlayableStream: Boolean = true,
)

data class EmbeddedArtwork(
    val bytes: ByteArray,
    val mimeType: String,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EmbeddedArtwork) return false
        return mimeType == other.mimeType && bytes.contentEquals(other.bytes)
    }

    override fun hashCode(): Int = 31 * mimeType.hashCode() + bytes.contentHashCode()
}

data class AudioTagData(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val albumArtist: String? = null,
    val trackNumber: Int? = null,
    val discNumber: Int? = null,
    val year: Int? = null,
    val releaseDate: String? = null,
    val genre: String? = null,
    val isrc: String? = null,
    val recordingVersion: String? = null,
    val provenance: String? = null,
    val artwork: EmbeddedArtwork? = null,
)

data class InspectedAudioFile(
    val technical: AudioTechnicalInfo,
    val tags: AudioTagData,
)

/**
 * Deterministic metadata merger: preserves trustworthy existing embedded tags and
 * user edits while filling missing fields from verified provider metadata without
 * inventing unknown data.
 */
object MetadataMerger {
    private val PLACEHOLDER_VALUES = setOf(
        "unknown",
        "unknown artist",
        "<unknown artist>",
        "unknown album",
        "<unknown album>",
        "untitled",
        "untitled track",
        "spotify artist",
    )

    fun isTrustworthy(value: String?): Boolean {
        val clean = value?.trim()?.takeIf { it.isNotBlank() } ?: return false
        return clean.lowercase() !in PLACEHOLDER_VALUES
    }

    fun merge(
        existing: AudioTagData,
        provider: AudioTagData,
        providerLabel: String,
    ): Pair<AudioTagData, String> {
        val sources = LinkedHashSet<String>()
        if (isTrustworthy(existing.title) || isTrustworthy(existing.artist) || isTrustworthy(existing.album)) {
            sources += "Embedded"
        }
        if (isTrustworthy(provider.title) || isTrustworthy(provider.artist) || isTrustworthy(provider.album)) {
            sources += providerLabel
        }

        val title = pickText(existing.title, provider.title)
        val artist = pickText(existing.artist, provider.artist)
        val album = pickText(existing.album, provider.album)
        val albumArtist = pickText(existing.albumArtist, provider.albumArtist) ?: artist
        val trackNumber = existing.trackNumber?.takeIf { it > 0 } ?: provider.trackNumber?.takeIf { it > 0 }
        val discNumber = existing.discNumber?.takeIf { it > 0 } ?: provider.discNumber?.takeIf { it > 0 }
        val year = existing.year?.takeIf { it in 1900..2100 } ?: provider.year?.takeIf { it in 1900..2100 }
        val releaseDate = existing.releaseDate?.takeIf { it.isNotBlank() } ?: provider.releaseDate?.takeIf { it.isNotBlank() }
        val genre = pickText(existing.genre, provider.genre)
        val isrc = existing.isrc?.trim()?.takeIf { it.isNotBlank() } ?: provider.isrc?.trim()?.takeIf { it.isNotBlank() }
        val version = existing.recordingVersion?.takeIf { it.isNotBlank() } ?: provider.recordingVersion?.takeIf { it.isNotBlank() }
        val artwork = existing.artwork ?: provider.artwork
        val provenance = sources.joinToString(" + ").ifBlank { providerLabel }

        return AudioTagData(
            title = title,
            artist = artist,
            album = album,
            albumArtist = albumArtist,
            trackNumber = trackNumber,
            discNumber = discNumber,
            year = year,
            releaseDate = releaseDate,
            genre = genre,
            isrc = isrc,
            recordingVersion = version,
            provenance = provenance,
            artwork = artwork,
        ) to provenance
    }

    private fun pickText(primary: String?, fallback: String?): String? {
        if (isTrustworthy(primary)) return primary!!.trim()
        if (isTrustworthy(fallback)) return fallback!!.trim()
        return primary?.trim()?.takeIf { it.isNotBlank() } ?: fallback?.trim()?.takeIf { it.isNotBlank() }
    }
}
