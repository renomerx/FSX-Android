/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 *
 * FSX Storage Manager — Manages isolated per-job staging storage and atomic
 * Scoped Storage publication into Music/FSX/.
 */
package dev.renomerx.fsx.core.scanner.storage

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.renomerx.fsx.core.datastore.StorageOrganizationMode
import timber.log.Timber
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import javax.inject.Inject
import javax.inject.Singleton

data class PublicationResult(
    val mediaStoreUri: String?,
    val displayPath: String,
    val relativePath: String,
    val fileName: String,
    val byteSize: Long,
    val mediaStoreId: Long? = null,
)

@Singleton
class FsxStorageManager @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    companion object {
        const val FSX_FOLDER_NAME = "FSX"
        const val MUSIC_FOLDER    = "Music"
        const val TEMP_SUFFIX     = ".fsxtmp"
        const val SAFETY_FREE_MARGIN_BYTES = 25L * 1024L * 1024L
        private val RESERVED_NAMES = setOf(
            "CON", "PRN", "AUX", "NUL",
            "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
            "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
        )
    }

    val stagingDir: File by lazy {
        val dir = File(context.cacheDir, "fsx_download_staging")
        if (!dir.exists()) dir.mkdirs()
        dir
    }

    val fsxMusicDir: File by lazy {
        val externalMedia = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(externalMedia, "$MUSIC_FOLDER/$FSX_FOLDER_NAME")
        if (!dir.exists()) {
            dir.mkdirs()
            Timber.d("Created FSX music dir: ${dir.absolutePath}")
        }
        dir
    }

    @Suppress("DEPRECATION")
    val publicFsxMusicDir: File?
        get() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) return null
            return try {
                val publicMusic = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
                val dir = File(publicMusic, FSX_FOLDER_NAME)
                if (!dir.exists()) dir.mkdirs()
                dir.takeIf { it.exists() && it.canWrite() }
            } catch (e: Exception) {
                Timber.w("Public music dir unavailable: ${e.message}")
                null
            }
        }

    val bestFsxDir: File get() = publicFsxMusicDir ?: fsxMusicDir

    fun getAvailableBytes(): Long = try {
        StatFs(stagingDir.absolutePath).availableBytes
    } catch (e: Exception) {
        Timber.w(e, "StatFs lookup failed")
        0L
    }

    fun hasSufficientSpace(
        requiredBytes: Long,
        safetyMarginBytes: Long = SAFETY_FREE_MARGIN_BYTES,
    ): Boolean {
        val available = getAvailableBytes()
        if (available <= 0L) return true
        val needed = requiredBytes.coerceAtLeast(0L) + safetyMarginBytes
        return available >= needed
    }

    fun buildRelativeSubPath(
        artist: String,
        album: String?,
        mode: StorageOrganizationMode,
    ): String {
        val base = "${Environment.DIRECTORY_MUSIC}/$FSX_FOLDER_NAME"
        return when (mode) {
            StorageOrganizationMode.FLAT -> base
            StorageOrganizationMode.ARTIST_ONLY -> {
                val safeArtist = sanitizePathSegment(artist, 80, fallback = "Unknown Artist")
                "$base/$safeArtist"
            }
            StorageOrganizationMode.ARTIST_ALBUM -> {
                val safeArtist = sanitizePathSegment(artist, 80, fallback = "Unknown Artist")
                val safeAlbum = album?.trim()?.takeIf { it.isNotBlank() }
                    ?.let { sanitizePathSegment(it, 80, fallback = "Singles") }
                if (safeAlbum != null) "$base/$safeArtist/$safeAlbum" else "$base/$safeArtist"
            }
        }
    }

    fun buildTrackFilename(
        title: String,
        artist: String,
        trackNumber: Int?,
        extension: String,
        mode: StorageOrganizationMode,
    ): String {
        val cleanExt = extension.trim().lowercase().ifBlank { "mp3" }.filter { it.isLetterOrDigit() }
        val baseStem = when (mode) {
            StorageOrganizationMode.FLAT -> sanitizePathSegment("$artist - $title", 140, "fsx_track")
            StorageOrganizationMode.ARTIST_ONLY,
            StorageOrganizationMode.ARTIST_ALBUM -> {
                val prefix = trackNumber?.takeIf { it in 1..999 }?.let { "%02d - ".format(it) }.orEmpty()
                sanitizePathSegment("$prefix$title", 140, "fsx_track")
            }
        }
        return "$baseStem.$cleanExt"
    }

    fun createStagedTempFile(jobId: String): File {
        val safeId = sanitizeFilename(jobId).ifBlank { "job" }
        if (!stagingDir.exists()) stagingDir.mkdirs()
        return File(stagingDir, "$safeId$TEMP_SUFFIX")
    }

    fun copyUriToStagedTemp(sourceUri: Uri, targetTemp: File): Long {
        targetTemp.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val resolver = context.contentResolver
        var total = 0L
        resolver.openInputStream(sourceUri)?.use { input ->
            FileOutputStream(targetTemp).use { out ->
                val buf = ByteArray(16_384)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                    total += read
                }
                out.flush()
            }
        } ?: throw IllegalStateException("Cannot open input stream for $sourceUri")
        return total
    }

    /**
     * Publishes a verified temporary audio file into permanent shared Music/FSX storage.
     * - API 29+ (Android 10+): inserts with IS_PENDING=1, avoids filename collisions,
     *   copies bytes, flips IS_PENDING=0, and validates readability.
     * - API 26-28 (Android 8-9): moves/copies to legacy Music/FSX sub-structure and runs MediaScannerConnection.
     */
    fun publishAudioFile(
        tempFile: File,
        title: String,
        artist: String,
        album: String?,
        albumArtist: String? = null,
        trackNumber: Int? = null,
        year: Int? = null,
        genre: String? = null,
        durationMs: Long? = null,
        extension: String,
        mimeType: String,
        organizationMode: StorageOrganizationMode = StorageOrganizationMode.ARTIST_ALBUM,
    ): PublicationResult {
        require(tempFile.exists() && tempFile.length() > 0L) {
            "Verified temp file missing or empty"
        }

        val relativePath = buildRelativeSubPath(artist, album, organizationMode)
        val desiredName = buildTrackFilename(title, artist, trackNumber, extension, organizationMode)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val uniqueName = resolveUniqueMediaStoreName(collection, relativePath, desiredName)

            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, uniqueName)
                put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
                put(MediaStore.Audio.Media.TITLE, title)
                put(MediaStore.Audio.Media.ARTIST, artist)
                if (!album.isNullOrBlank()) put(MediaStore.Audio.Media.ALBUM, album)
                if (!albumArtist.isNullOrBlank()) put(MediaStore.Audio.Media.ALBUM_ARTIST, albumArtist)
                if (trackNumber != null && trackNumber > 0) put(MediaStore.Audio.Media.TRACK, trackNumber)
                if (year != null && year > 0) put(MediaStore.Audio.Media.YEAR, year)
                if (!genre.isNullOrBlank() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    put(MediaStore.Audio.Media.GENRE, genre)
                }
                if (durationMs != null && durationMs > 0L) put(MediaStore.Audio.Media.DURATION, durationMs)
                put(MediaStore.Audio.Media.RELATIVE_PATH, relativePath)
                put(MediaStore.Audio.Media.IS_MUSIC, 1)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }

            val insertedUri: Uri = resolver.insert(collection, values)
                ?: throw IllegalStateException("MediaStore rejected insert for $uniqueName")

            try {
                resolver.openOutputStream(insertedUri, "w")?.use { out ->
                    FileInputStream(tempFile).use { input ->
                        input.copyTo(out, bufferSize = 16_384)
                    }
                    out.flush()
                } ?: throw IllegalStateException("Could not open MediaStore output stream")

                val finalizeValues = ContentValues().apply {
                    put(MediaStore.Audio.Media.IS_PENDING, 0)
                }
                resolver.update(insertedUri, finalizeValues, null, null)

                if (!isContentUriReadable(insertedUri.toString())) {
                    throw IllegalStateException("Published MediaStore URI is unreadable")
                }

                val byteSize = tempFile.length()
                val mediaId = runCatching { ContentUris.parseId(insertedUri) }.getOrNull()
                tempFile.delete()
                return PublicationResult(
                    mediaStoreUri = insertedUri.toString(),
                    displayPath = "$relativePath/$uniqueName",
                    relativePath = "$relativePath/",
                    fileName = uniqueName,
                    byteSize = byteSize,
                    mediaStoreId = mediaId,
                )
            } catch (e: Exception) {
                runCatching { resolver.delete(insertedUri, null, null) }
                throw e
            }
        }

        // Android 8-9 compatibility path
        val subPath = relativePath.removePrefix("${Environment.DIRECTORY_MUSIC}/$FSX_FOLDER_NAME").trim('/')
        val targetDir = if (subPath.isNotBlank()) File(bestFsxDir, subPath) else bestFsxDir
        if (!targetDir.exists()) targetDir.mkdirs()

        val stem = desiredName.substringBeforeLast('.')
        val ext = desiredName.substringAfterLast('.', extension)
        var finalFile = File(targetDir, desiredName)
        var counter = 1
        while (finalFile.exists()) {
            finalFile = File(targetDir, "${stem}_$counter.$ext")
            counter++
        }

        val byteSize = tempFile.length()
        if (!commitTempFile(tempFile, finalFile)) {
            FileInputStream(tempFile).use { input ->
                FileOutputStream(finalFile).use { output ->
                    input.copyTo(output, bufferSize = 16_384)
                }
            }
            tempFile.delete()
        }
        MediaScannerConnection.scanFile(
            context,
            arrayOf(finalFile.absolutePath),
            arrayOf(mimeType),
            null,
        )
        return PublicationResult(
            mediaStoreUri = Uri.fromFile(finalFile).toString(),
            displayPath = finalFile.absolutePath,
            relativePath = "$relativePath/",
            fileName = finalFile.name,
            byteSize = byteSize,
            mediaStoreId = null,
        )
    }

    fun isContentUriReadable(uriString: String?): Boolean {
        val raw = uriString?.trim()?.takeIf { it.isNotBlank() } ?: return false
        val uri = runCatching { Uri.parse(raw) }.getOrNull() ?: return false
        return if (uri.scheme == "file") {
            val f = uri.path?.let(::File)
            f != null && f.exists() && f.length() > 0L
        } else {
            runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
            }.getOrDefault(false)
        }
    }

    private fun resolveUniqueMediaStoreName(
        collection: Uri,
        relativePath: String,
        desiredName: String,
    ): String {
        val stem = desiredName.substringBeforeLast('.')
        val ext = desiredName.substringAfterLast('.', "mp3")
        val existingNames = HashSet<String>()
        runCatching {
            val projection = arrayOf(MediaStore.Audio.Media.DISPLAY_NAME)
            val selection = "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?"
            val args = arrayOf("$relativePath%")
            context.contentResolver.query(collection, projection, selection, args, null)?.use { c ->
                val nameCol = c.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
                while (c.moveToNext()) {
                    if (nameCol >= 0) c.getString(nameCol)?.let { existingNames.add(it.lowercase()) }
                }
            }
        }
        var candidate = desiredName
        var counter = 1
        while (candidate.lowercase() in existingNames) {
            candidate = "${stem}_$counter.$ext"
            counter++
        }
        return candidate
    }

    fun commitTempFile(tempFile: File, finalFile: File): Boolean {
        return try {
            finalFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
            if (finalFile.exists()) return false // Never overwrite existing music
            tempFile.renameTo(finalFile).also { success ->
                if (success) Timber.d("Committed: ${finalFile.name}")
                else Timber.w("Rename fallback needed for ${tempFile.name}")
            }
        } catch (e: Exception) {
            Timber.e(e, "Commit failed")
            false
        }
    }

    fun cleanupTempFiles(activeTempPaths: Set<String> = emptySet()) {
        listOf(stagingDir, bestFsxDir).distinctBy { it.absolutePath }.forEach { dir ->
            try {
                dir.listFiles()
                    ?.filter { it.name.endsWith(TEMP_SUFFIX) && it.absolutePath !in activeTempPaths }
                    ?.forEach {
                        if (it.delete()) Timber.d("Cleaned orphaned temp: ${it.name}")
                    }
            } catch (e: Exception) {
                Timber.w("Temp cleanup failed in ${dir.name}: ${e.message}")
            }
        }
    }

    fun getStorageInfo(): StorageInfo {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val queried = queryMediaStoreFsxStats()
            if (queried != null) return queried
        }
        val dir = bestFsxDir
        val files = dir.walkTopDown()
            .filter { it.isFile && it.extension.lowercase() in setOf("mp3", "flac", "m4a", "ogg", "opus", "wav", "aac") }
            .toList()
        return StorageInfo(
            path = "${Environment.DIRECTORY_MUSIC}/$FSX_FOLDER_NAME",
            fileCount = files.size,
            totalBytes = files.sumOf { it.length() },
            freeBytes = getAvailableBytes(),
        )
    }

    private fun queryMediaStoreFsxStats(): StorageInfo? {
        return try {
            val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val projection = arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.SIZE)
            val selection = "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?"
            val args = arrayOf("%${Environment.DIRECTORY_MUSIC}/$FSX_FOLDER_NAME%")
            var count = 0
            var total = 0L
            context.contentResolver.query(collection, projection, selection, args, null)?.use { cursor ->
                val sizeCol = cursor.getColumnIndex(MediaStore.Audio.Media.SIZE)
                while (cursor.moveToNext()) {
                    count++
                    if (sizeCol >= 0) total += cursor.getLong(sizeCol).coerceAtLeast(0L)
                }
            }
            StorageInfo(
                path = "${Environment.DIRECTORY_MUSIC}/$FSX_FOLDER_NAME",
                fileCount = count,
                totalBytes = total,
                freeBytes = getAvailableBytes(),
            )
        } catch (e: Exception) {
            Timber.w(e, "MediaStore FSX stats query failed")
            null
        }
    }

    /**
     * Sanitizes directory/filename segments while preserving Unicode scripts
     * (Hindi, Punjabi, Urdu, Bengali, CJK, Cyrillic, Latin diacritics).
     */
    fun sanitizePathSegment(
        name: String,
        maxLength: Int = 140,
        fallback: String = "fsx_track",
    ): String {
        val cleaned = name
            .replace("..", "_")
            .replace(Regex("[/\\\\:*?\"<>|\\x00-\\x1F]"), "_")
            .replace(Regex("\\s+"), " ")
            .trim('.', '_', ' ')
            .take(maxLength)
            .trimEnd('.', ' ')
        if (cleaned.isBlank()) return fallback
        return if (cleaned.uppercase() in RESERVED_NAMES) "_$cleaned" else cleaned
    }

    fun sanitizeFilename(name: String): String =
        sanitizePathSegment(name, maxLength = 160, fallback = "fsx_track")
            .replace(' ', '_')

    data class StorageInfo(
        val path       : String,
        val fileCount  : Int,
        val totalBytes : Long,
        val freeBytes  : Long = 0L,
    )
}
