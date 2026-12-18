/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.core.provider

import java.util.Locale

enum class TrackResolutionState {
    IDENTIFIED_METADATA_ONLY,
    UNINSPECTED_CANDIDATE,
    STREAM_READY,
    DOWNLOAD_READY,
    NEEDS_USER_SELECTION,
    RUNTIME_UNAVAILABLE,
    UNAVAILABLE,
}

data class AudioFormatOption(
    val format: String,
    val quality: AudioQuality,
    val bitrateKbps: Int? = null,
    val fileSizeBytes: Long? = null,
    val downloadUrl: String,
    val formatId: String? = null,
    val codec: String? = null,
    val sampleRateHz: Int? = null,
    val isAudioOnly: Boolean = true,
)

data class RemoteTrack(
    val id          : String,
    val title       : String,
    val artist      : String,
    val album       : String?,
    val albumArtist : String?,
    val artworkUrl  : String?,
    val duration    : Long?,
    val year        : Int?,
    val genre       : String?,
    val isrc        : String?,
    val externalUrl : String?,
    val provider    : ProviderType,
    val canStream   : Boolean,
    val canDownload : Boolean,
    val streamUrl   : String?,
    val downloadUrl : String?,
    val quality     : AudioQuality,
    val fileFormat  : String?,
    val attribution : String,
    val score       : Float = 0f,
    val trackNumber : Int? = null,
    val explicit    : Boolean = false,
    val matchConfidence: MatchConfidence = MatchConfidence.UNVERIFIED,
    val discNumber  : Int? = null,
    val releaseDate : String? = null,
    val recordingVersion: String? = null,
    val spotifyTrackId: String? = null,
    val itunesTrackId: String? = null,
    val musicBrainzId: String? = null,
    val previewUrl  : String? = null,
    val isPreviewOnly: Boolean = false,
    val availableFormats: List<AudioFormatOption> = emptyList(),
    val bitrateKbps : Int? = null,
    val fileSizeBytes: Long? = null,
    val contributingArtists: List<String> = emptyList(),
    val resolutionState: TrackResolutionState = TrackResolutionState.IDENTIFIED_METADATA_ONLY,
    val sourcePlatform: String? = null,
    val streamFormatLabel: String? = null,
    val supportsOnlinePlayback: Boolean = canStream && !isPreviewOnly,
    val extractorTargetUrl: String? = null,
    val preferredFormatId: String? = null,
    val uploaderName: String? = null,
    val metadataSource: String? = null,
)

/**
 * Canonical recording identity synthesized by the FSX Precision Music Engine across
 * link identification, catalog metadata, and verified permitted audio candidates.
 */
data class CanonicalRecording(
    val canonicalId: String,
    val title: String,
    val artist: String,
    val contributingArtists: List<String> = emptyList(),
    val album: String? = null,
    val albumArtist: String? = null,
    val durationMs: Long? = null,
    val trackNumber: Int? = null,
    val discNumber: Int? = null,
    val releaseYear: Int? = null,
    val releaseDate: String? = null,
    val genre: String? = null,
    val isrc: String? = null,
    val spotifyTrackId: String? = null,
    val itunesTrackId: String? = null,
    val musicBrainzId: String? = null,
    val artworkUrl: String? = null,
    val explicit: Boolean? = null,
    val recordingVersion: String = "Original",
    val metadataSources: List<String> = emptyList(),
    val matchConfidence: MatchConfidence = MatchConfidence.UNVERIFIED,
)

enum class ProviderType {
    TYPE_TUBE,
    FSX_PRECISION,
    SPOTIFY,
    ITUNES_CATALOG,
    ARCHIVE_ORG,
    JAMENDO,
    DIRECT_URL,
    EXTRACTOR,
    LOCAL,
    UNKNOWN;

    companion object {
        fun fromStoredName(raw: String?): ProviderType = when (raw?.trim()?.uppercase(Locale.ROOT)) {
            "TYPE_TUBE", "TYPETUBE" -> TYPE_TUBE
            "SPOTIDOWN", "FSX_PRECISION", "FSX_SMART", "FSX_SMART_DOWNLOAD" -> FSX_PRECISION
            "ITUNES", "ITUNES_CATALOG" -> ITUNES_CATALOG
            "SPOTIFY" -> SPOTIFY
            "ARCHIVE_ORG" -> ARCHIVE_ORG
            "JAMENDO" -> JAMENDO
            "DIRECT_URL" -> DIRECT_URL
            "EXTRACTOR", "YTDLP", "YTDLP_EXTRACTOR" -> EXTRACTOR
            "LOCAL", "LOCAL_IMPORT" -> LOCAL
            else -> UNKNOWN
        }
    }
}

enum class AudioQuality {
    LOW, MEDIUM, HIGH, LOSSLESS, UNKNOWN,
}

data class RemoteSearchResults(
    val tracks    : List<RemoteTrack>  = emptyList(),
    val albums    : List<RemoteAlbum>  = emptyList(),
    val artists   : List<RemoteArtist> = emptyList(),
    val provider  : ProviderType,
    val query     : String,
    val hasMore   : Boolean = false,
    val nextOffset: Int     = 0,
    val warningMessage: String? = null,
)

data class RemoteAlbum(
    val id         : String,
    val name       : String,
    val artist     : String,
    val artworkUrl : String?,
    val year       : Int?,
    val trackCount : Int?,
    val provider   : ProviderType,
    val externalUrl: String?,
)

data class RemoteArtist(
    val id         : String,
    val name       : String,
    val artworkUrl : String?,
    val provider   : ProviderType,
    val externalUrl: String?,
)
