package dev.renomerx.fsx.core.database.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "download_jobs",
    indices = [
        Index("status"),
        Index("created_at"),
        Index("content_sha256"),
    ],
)
data class DownloadJobEntity(
    @PrimaryKey val id: String,
    val title: String,
    val artist: String,
    val album: String?,
    @ColumnInfo(name = "artwork_url") val artworkUrl: String?,
    @ColumnInfo(name = "source_url") val sourceUrl: String?,
    @ColumnInfo(name = "output_path") val outputPath: String?,
    @ColumnInfo(name = "temp_path") val tempPath: String?,
    val status: String,
    val progress: Float = 0f,
    @ColumnInfo(name = "bytes_done") val bytesDone: Long = 0,
    @ColumnInfo(name = "bytes_total") val bytesTotal: Long = 0,
    @ColumnInfo(name = "error_message") val errorMessage: String? = null,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "completed_at") val completedAt: Long? = null,
    val provider: String = "local",
    @ColumnInfo(name = "source_track_id") val sourceTrackId: String? = null,
    @ColumnInfo(name = "mime_type") val mimeType: String? = null,
    @ColumnInfo(name = "file_format") val fileFormat: String? = null,
    @ColumnInfo(name = "media_store_uri") val mediaStoreUri: String? = null,
    @ColumnInfo(name = "transfer_speed_bps", defaultValue = "0") val transferSpeedBps: Long = 0L,
    @ColumnInfo(name = "eta_seconds") val etaSeconds: Int? = null,
    @ColumnInfo(name = "error_code") val errorCode: String? = null,
    @ColumnInfo(name = "attempt_count", defaultValue = "0") val attemptCount: Int = 0,
    val etag: String? = null,
    val attribution: String? = null,
    @ColumnInfo(name = "updated_at", defaultValue = "0") val updatedAt: Long = 0L,
    @ColumnInfo(name = "album_artist") val albumArtist: String? = null,
    @ColumnInfo(name = "track_number") val trackNumber: Int? = null,
    @ColumnInfo(name = "disc_number") val discNumber: Int? = null,
    @ColumnInfo(name = "release_year") val releaseYear: Int? = null,
    @ColumnInfo(name = "release_date") val releaseDate: String? = null,
    val genre: String? = null,
    @ColumnInfo(name = "duration_ms") val durationMs: Long? = null,
    val isrc: String? = null,
    @ColumnInfo(name = "recording_version") val recordingVersion: String? = null,
    @ColumnInfo(name = "content_sha256") val contentSha256: String? = null,
    @ColumnInfo(name = "metadata_incomplete", defaultValue = "0") val metadataIncomplete: Boolean = false,
    @ColumnInfo(name = "metadata_provenance") val metadataProvenance: String? = null,
    @ColumnInfo(name = "can_resume", defaultValue = "0") val canResume: Boolean = false,
    @ColumnInfo(name = "retry_after_ms") val retryAfterMs: Long? = null,
    @ColumnInfo(name = "correlation_id") val correlationId: String? = null,
    @ColumnInfo(name = "publication_checkpoint") val publicationCheckpoint: String? = null,
    @ColumnInfo(name = "processing_mode") val processingMode: String? = null,
    @ColumnInfo(name = "target_mp3_bitrate_kbps") val targetMp3BitrateKbps: Int? = null,
    @ColumnInfo(name = "processing_summary") val processingSummary: String? = null,
)
