package dev.renomerx.fsx.core.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import dev.renomerx.fsx.core.database.entity.DownloadJobEntity
import kotlinx.coroutines.flow.Flow

@Dao
interface DownloadJobDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(job: DownloadJobEntity)

    @Update
    suspend fun update(job: DownloadJobEntity)

    @Query("SELECT * FROM download_jobs ORDER BY created_at DESC")
    fun getAllJobs(): Flow<List<DownloadJobEntity>>

    @Query(
        """
        SELECT * FROM download_jobs
        WHERE status IN (
            'QUEUED','RESOLVING','IDENTIFYING_TRACK','RESOLVING_TRACK','MATCHING_RECORDING',
            'RESOLVING_SOURCE','RESOLVING_AUDIO','FETCHING_METADATA','DOWNLOADING','PAUSED',
            'VERIFYING','VERIFYING_AUDIO','PROCESSING_AUDIO','PROCESSING_METADATA',
            'EMBEDDING_METADATA','SAVING','SAVING_TO_STORAGE','IMPORTING','SYNCHRONIZING_LIBRARY'
        )
        ORDER BY created_at ASC
        """
    )
    fun getActiveJobs(): Flow<List<DownloadJobEntity>>

    @Query(
        """
        SELECT * FROM download_jobs
        WHERE status IN (
            'RESOLVING','IDENTIFYING_TRACK','RESOLVING_TRACK','MATCHING_RECORDING',
            'RESOLVING_SOURCE','RESOLVING_AUDIO','FETCHING_METADATA','DOWNLOADING',
            'VERIFYING','VERIFYING_AUDIO','PROCESSING_AUDIO','PROCESSING_METADATA',
            'EMBEDDING_METADATA','SAVING','SAVING_TO_STORAGE','IMPORTING','SYNCHRONIZING_LIBRARY'
        )
        ORDER BY created_at ASC
        """
    )
    suspend fun getInterruptedRunningJobs(): List<DownloadJobEntity>

    @Query("SELECT * FROM download_jobs WHERE id = :id")
    suspend fun getJobById(id: String): DownloadJobEntity?

    @Query(
        """
        SELECT * FROM download_jobs
        WHERE source_url = :sourceUrl
          AND status IN (
            'QUEUED','RESOLVING','IDENTIFYING_TRACK','RESOLVING_TRACK','MATCHING_RECORDING',
            'RESOLVING_SOURCE','RESOLVING_AUDIO','FETCHING_METADATA','DOWNLOADING','PAUSED',
            'VERIFYING','VERIFYING_AUDIO','PROCESSING_AUDIO','PROCESSING_METADATA',
            'EMBEDDING_METADATA','SAVING','SAVING_TO_STORAGE','IMPORTING','SYNCHRONIZING_LIBRARY','COMPLETED'
          )
        LIMIT 1
        """
    )
    suspend fun findExistingBySourceUrl(sourceUrl: String): DownloadJobEntity?

    @Query(
        """
        SELECT * FROM download_jobs
        WHERE provider = :provider AND source_track_id = :sourceTrackId
          AND status IN (
            'QUEUED','RESOLVING','IDENTIFYING_TRACK','RESOLVING_TRACK','MATCHING_RECORDING',
            'RESOLVING_SOURCE','RESOLVING_AUDIO','FETCHING_METADATA','DOWNLOADING','PAUSED',
            'VERIFYING','VERIFYING_AUDIO','PROCESSING_AUDIO','PROCESSING_METADATA',
            'EMBEDDING_METADATA','SAVING','SAVING_TO_STORAGE','IMPORTING','SYNCHRONIZING_LIBRARY','COMPLETED'
          )
        LIMIT 1
        """
    )
    suspend fun findExistingByProviderTrack(provider: String, sourceTrackId: String): DownloadJobEntity?

    @Query(
        """
        SELECT * FROM download_jobs
        WHERE content_sha256 = :sha256 AND status = 'COMPLETED'
        LIMIT 1
        """
    )
    suspend fun findCompletedBySha256(sha256: String): DownloadJobEntity?

    @Query(
        """
        UPDATE download_jobs
        SET status = :status,
            progress = :progress,
            bytes_done = :done,
            bytes_total = :total,
            transfer_speed_bps = :speedBps,
            eta_seconds = :etaSeconds,
            updated_at = :updatedAt
        WHERE id = :id
        """
    )
    suspend fun updateProgress(
        id: String,
        status: String,
        progress: Float,
        done: Long,
        total: Long,
        speedBps: Long = 0L,
        etaSeconds: Int? = null,
        updatedAt: Long = System.currentTimeMillis(),
    )

    @Query(
        """
        UPDATE download_jobs
        SET status = :status,
            completed_at = :time,
            output_path = :path,
            error_message = :error,
            error_code = :errorCode,
            media_store_uri = :mediaStoreUri,
            mime_type = :mimeType,
            file_format = :fileFormat,
            updated_at = :updatedAt
        WHERE id = :id
        """
    )
    suspend fun updateStatus(
        id: String,
        status: String,
        time: Long?,
        path: String?,
        error: String?,
        errorCode: String? = null,
        mediaStoreUri: String? = null,
        mimeType: String? = null,
        fileFormat: String? = null,
        updatedAt: Long = System.currentTimeMillis(),
    )

    @Query(
        """
        UPDATE download_jobs
        SET title = :title,
            artist = :artist,
            album = :album,
            album_artist = :albumArtist,
            track_number = :trackNumber,
            disc_number = :discNumber,
            release_year = :releaseYear,
            release_date = :releaseDate,
            genre = :genre,
            duration_ms = :durationMs,
            isrc = :isrc,
            artwork_url = :artworkUrl,
            metadata_incomplete = :metadataIncomplete,
            metadata_provenance = :provenance,
            updated_at = :updatedAt
        WHERE id = :id
        """
    )
    suspend fun updateEnrichedMetadata(
        id: String,
        title: String,
        artist: String,
        album: String?,
        albumArtist: String?,
        trackNumber: Int?,
        discNumber: Int?,
        releaseYear: Int?,
        releaseDate: String?,
        genre: String?,
        durationMs: Long?,
        isrc: String?,
        artworkUrl: String?,
        metadataIncomplete: Boolean,
        provenance: String?,
        updatedAt: Long = System.currentTimeMillis(),
    )

    @Query(
        """
        UPDATE download_jobs
        SET publication_checkpoint = :checkpoint,
            media_store_uri = :mediaStoreUri,
            output_path = :outputPath,
            content_sha256 = :sha256,
            updated_at = :updatedAt
        WHERE id = :id
        """
    )
    suspend fun updatePublicationCheckpoint(
        id: String,
        checkpoint: String,
        mediaStoreUri: String?,
        outputPath: String?,
        sha256: String?,
        updatedAt: Long = System.currentTimeMillis(),
    )

    @Query("UPDATE download_jobs SET attempt_count = attempt_count + 1, updated_at = :updatedAt WHERE id = :id")
    suspend fun incrementAttempt(id: String, updatedAt: Long = System.currentTimeMillis())

    @Query("UPDATE download_jobs SET etag = :etag, temp_path = :tempPath, can_resume = :canResume, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateTempInfo(
        id: String,
        etag: String?,
        tempPath: String?,
        canResume: Boolean = false,
        updatedAt: Long = System.currentTimeMillis(),
    )

    @Query("UPDATE download_jobs SET processing_summary = :summary, file_format = :fileFormat, mime_type = :mimeType, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateProcessingResult(
        id: String,
        summary: String?,
        fileFormat: String?,
        mimeType: String?,
        updatedAt: Long = System.currentTimeMillis(),
    )

    @Query("UPDATE download_jobs SET retry_after_ms = :retryAfterMs, updated_at = :updatedAt WHERE id = :id")
    suspend fun updateRetryAfter(
        id: String,
        retryAfterMs: Long?,
        updatedAt: Long = System.currentTimeMillis(),
    )

    @Query("DELETE FROM download_jobs WHERE id = :id")
    suspend fun deleteJob(id: String)

    @Query("DELETE FROM download_jobs WHERE status IN ('COMPLETED','DONE')")
    suspend fun clearCompleted()

    @Query(
        """
        SELECT COUNT(*) FROM download_jobs
        WHERE status IN (
            'QUEUED','RESOLVING','IDENTIFYING_TRACK','RESOLVING_TRACK','MATCHING_RECORDING',
            'RESOLVING_SOURCE','RESOLVING_AUDIO','FETCHING_METADATA','DOWNLOADING',
            'VERIFYING','VERIFYING_AUDIO','PROCESSING_AUDIO','PROCESSING_METADATA',
            'EMBEDDING_METADATA','SAVING','SAVING_TO_STORAGE','IMPORTING','SYNCHRONIZING_LIBRARY'
        )
        """
    )
    suspend fun getActiveCount(): Int

    @Query(
        """
        SELECT COUNT(*) FROM download_jobs
        WHERE status IN (
            'RESOLVING','IDENTIFYING_TRACK','RESOLVING_TRACK','MATCHING_RECORDING',
            'RESOLVING_SOURCE','RESOLVING_AUDIO','FETCHING_METADATA','DOWNLOADING',
            'VERIFYING','VERIFYING_AUDIO','PROCESSING_AUDIO','PROCESSING_METADATA',
            'EMBEDDING_METADATA','SAVING','SAVING_TO_STORAGE','IMPORTING','SYNCHRONIZING_LIBRARY'
        )
        """
    )
    suspend fun getRunningCount(): Int

    @Query("SELECT * FROM download_jobs WHERE status = 'QUEUED' ORDER BY created_at ASC LIMIT 1")
    suspend fun getNextQueuedJob(): DownloadJobEntity?
}
