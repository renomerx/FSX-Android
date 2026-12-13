package dev.renomerx.fsx.core.scanner.storage

import android.content.Context
import com.google.common.truth.Truth.assertThat
import dev.renomerx.fsx.core.datastore.StorageOrganizationMode
import io.mockk.mockk
import org.junit.jupiter.api.Test

class StoragePathSanitizationTest {

    private val storageManager = FsxStorageManager(mockk<Context>(relaxed = true))

    @Test
    fun `preserves Unicode scripts while blocking path traversal and illegal chars`() {
        val safeHindi = storageManager.sanitizePathSegment("अरिजीत सिंह: तुम ही हो?")
        assertThat(safeHindi).contains("अरिजीत सिंह")
        assertThat(safeHindi).doesNotContain(":")
        assertThat(safeHindi).doesNotContain("?")

        val traversal = storageManager.sanitizePathSegment("../../etc/passwd")
        assertThat(traversal).doesNotContain("..")
        assertThat(traversal).doesNotContain("/")

        val reserved = storageManager.sanitizePathSegment("CON")
        assertThat(reserved).isEqualTo("_CON")
    }

    @Test
    fun `builds organized track filenames across storage modes`() {
        val organized = storageManager.buildTrackFilename(
            title = "First Season",
            artist = "Moodsaver",
            trackNumber = 1,
            extension = "flac",
            mode = StorageOrganizationMode.ARTIST_ALBUM,
        )
        assertThat(organized).isEqualTo("01 - First Season.flac")

        val flat = storageManager.buildTrackFilename(
            title = "First Season",
            artist = "Moodsaver",
            trackNumber = 1,
            extension = "mp3",
            mode = StorageOrganizationMode.FLAT,
        )
        assertThat(flat).isEqualTo("Moodsaver - First Season.mp3")
    }
}
