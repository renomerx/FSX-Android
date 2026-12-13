/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.feature.library

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.renomerx.fsx.core.model.Album
import dev.renomerx.fsx.core.model.Artist
import dev.renomerx.fsx.core.model.Folder
import dev.renomerx.fsx.core.model.Genre
import dev.renomerx.fsx.core.model.Song
import dev.renomerx.fsx.core.scanner.ScannerTrigger
import dev.renomerx.fsx.core.scanner.repository.SongRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import javax.inject.Inject

sealed interface LibraryCategorySelection {
    val label: String
    data class AlbumCategory(val albumId: Long, override val label: String) : LibraryCategorySelection
    data class ArtistCategory(val artistName: String, override val label: String = artistName) : LibraryCategorySelection
    data class GenreCategory(val genreName: String, override val label: String = genreName) : LibraryCategorySelection
    data class FolderCategory(val folderPath: String, override val label: String) : LibraryCategorySelection
}

data class LibraryUiState(
    val songs            : List<Song>                = emptyList(),
    val albums           : List<Album>               = emptyList(),
    val artists          : List<Artist>              = emptyList(),
    val genres           : List<Genre>               = emptyList(),
    val folders          : List<Folder>              = emptyList(),
    val isScanning       : Boolean                   = false,
    val isLoading        : Boolean                   = true,
    val selectedTab      : LibraryTab                = LibraryTab.SONGS,
    val selectedCategory : LibraryCategorySelection? = null,
)

enum class LibraryTab { SONGS, ALBUMS, ARTISTS, GENRES, FOLDERS }

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class LibraryViewModel @Inject constructor(
    private val songRepository : SongRepository,
    private val scannerTrigger : ScannerTrigger,
) : ViewModel() {

    private val _isScanning       = MutableStateFlow(false)
    private val _selectedTab      = MutableStateFlow(LibraryTab.SONGS)
    private val _selectedCategory = MutableStateFlow<LibraryCategorySelection?>(null)

    val uiState: StateFlow<LibraryUiState> = combine(
        songRepository.getAllSongs(),
        songRepository.getAllAlbums(),
        songRepository.getAllArtists(),
        songRepository.getAllGenres(),
        songRepository.getAllFolders(),
        _isScanning,
        _selectedTab,
        _selectedCategory,
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        LibraryUiState(
            songs            = values[0] as List<Song>,
            albums           = values[1] as List<Album>,
            artists          = values[2] as List<Artist>,
            genres           = values[3] as List<Genre>,
            folders          = values[4] as List<Folder>,
            isScanning       = values[5] as Boolean,
            isLoading        = false,
            selectedTab      = values[6] as LibraryTab,
            selectedCategory = values[7] as LibraryCategorySelection?,
        )
    }.stateIn(
        scope        = viewModelScope,
        started      = SharingStarted.WhileSubscribed(5_000),
        initialValue = LibraryUiState(),
    )

    val categorySongs: StateFlow<List<Song>> = _selectedCategory
        .flatMapLatest { category ->
            when (category) {
                null -> flowOf(emptyList())
                is LibraryCategorySelection.AlbumCategory -> songRepository.getSongsByAlbum(category.albumId)
                is LibraryCategorySelection.ArtistCategory -> songRepository.getSongsByArtist(category.artistName)
                is LibraryCategorySelection.GenreCategory -> songRepository.getSongsByGenre(category.genreName)
                is LibraryCategorySelection.FolderCategory -> songRepository.getSongsByFolder(category.folderPath)
            }
        }
        .stateIn(
            scope        = viewModelScope,
            started      = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )

    fun selectTab(tab: LibraryTab) {
        _selectedTab.update { tab }
    }

    fun openAlbum(albumId: Long) {
        val label = uiState.value.albums.firstOrNull { it.id == albumId }?.name ?: "Album"
        _selectedCategory.value = LibraryCategorySelection.AlbumCategory(albumId, label)
    }

    fun openArtist(artistName: String) {
        _selectedCategory.value = LibraryCategorySelection.ArtistCategory(artistName)
    }

    fun openGenre(genreName: String) {
        _selectedCategory.value = LibraryCategorySelection.GenreCategory(genreName)
    }

    fun openFolder(folder: Folder) {
        _selectedCategory.value = LibraryCategorySelection.FolderCategory(folder.path, folder.name)
    }

    fun closeCategory() {
        _selectedCategory.value = null
    }

    fun startScan() {
        _isScanning.update { true }
        scannerTrigger.triggerScan()
        _isScanning.update { false }
    }
}
