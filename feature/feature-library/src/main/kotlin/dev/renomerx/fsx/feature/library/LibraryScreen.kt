/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.feature.library

import android.Manifest
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.accompanist.permissions.ExperimentalPermissionsApi
import com.google.accompanist.permissions.isGranted
import com.google.accompanist.permissions.rememberPermissionState
import dev.renomerx.fsx.core.model.Song
import dev.renomerx.fsx.core.ui.theme.FsxColors

@OptIn(ExperimentalPermissionsApi::class)
@Composable
fun LibraryScreen(
    // Returns (clickedSong, fullSongQueue) so caller can start playback with full queue
    onPlaySongs  : (List<Song>, Int) -> Unit = { _, _ -> },
    onAlbumClick : (Long)            -> Unit = {},
    onArtistClick: (String)          -> Unit = {},
    modifier     : Modifier = Modifier,
) {
    val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
        Manifest.permission.READ_MEDIA_AUDIO
    else
        Manifest.permission.READ_EXTERNAL_STORAGE

    val permissionState = rememberPermissionState(permission)

    if (!permissionState.status.isGranted) {
        PermissionScreen(onPermissionGranted = {}, modifier = modifier)
        return
    }

    val viewModel: LibraryViewModel = hiltViewModel()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val categorySongs by viewModel.categorySongs.collectAsStateWithLifecycle()

    val selectedCategory = uiState.selectedCategory
    if (selectedCategory != null) {
        BackHandler { viewModel.closeCategory() }
        CategorySongsView(
            title = selectedCategory.label,
            songs = categorySongs,
            onBack = viewModel::closeCategory,
            onPlaySongs = onPlaySongs,
            modifier = modifier,
        )
        return
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding(),
    ) {
        LibraryTabRow(
            selectedTab   = uiState.selectedTab,
            onTabSelected = viewModel::selectTab,
        )

        when (uiState.selectedTab) {
            LibraryTab.SONGS -> SongsTab(
                songs       = uiState.songs,
                isLoading   = uiState.isLoading,
                onSongClick = { songId ->
                    val songs = uiState.songs
                    val index = songs.indexOfFirst { it.id == songId }
                    if (index >= 0) onPlaySongs(songs, index)
                },
                onScanClick = viewModel::startScan,
            )
            LibraryTab.ALBUMS  -> AlbumsTab(
                albums       = uiState.albums,
                isLoading    = uiState.isLoading,
                onAlbumClick = { albumId ->
                    viewModel.openAlbum(albumId)
                    onAlbumClick(albumId)
                },
            )
            LibraryTab.ARTISTS -> ArtistsTab(
                artists       = uiState.artists,
                isLoading     = uiState.isLoading,
                onArtistClick = { artistName ->
                    viewModel.openArtist(artistName)
                    onArtistClick(artistName)
                },
            )
            LibraryTab.GENRES  -> GenresTab(
                genres       = uiState.genres,
                isLoading    = uiState.isLoading,
                onGenreClick = viewModel::openGenre,
            )
            LibraryTab.FOLDERS -> FoldersTab(
                folders       = uiState.folders,
                isLoading     = uiState.isLoading,
                onFolderClick = viewModel::openFolder,
            )
        }
    }
}

@Composable
private fun CategorySongsView(
    title: String,
    songs: List<Song>,
    onBack: () -> Unit,
    onPlaySongs: (List<Song>, Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f),
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White)
                }
                Column(modifier = Modifier.padding(start = 4.dp)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${songs.size} songs",
                        style = MaterialTheme.typography.labelSmall,
                        color = FsxColors.TextSecondary,
                    )
                }
            }
            if (songs.isNotEmpty()) {
                Button(
                    onClick = { onPlaySongs(songs, 0) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = FsxColors.EmeraldAccent,
                        contentColor = FsxColors.Black,
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Icon(Icons.Filled.PlayArrow, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.size(4.dp))
                    Text("Play All")
                }
            }
        }

        if (songs.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No songs in this category", color = FsxColors.TextSecondary)
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = 120.dp),
            ) {
                itemsIndexed(songs, key = { _, song -> song.id }) { index, song ->
                    SongRow(
                        song = song,
                        onClick = { onPlaySongs(songs, index) },
                    )
                    if (index < songs.lastIndex) {
                        HorizontalDivider(
                            color = FsxColors.DividerSubtle,
                            thickness = 0.5.dp,
                            modifier = Modifier.padding(start = 72.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryTabRow(
    selectedTab  : LibraryTab,
    onTabSelected: (LibraryTab) -> Unit,
) {
    val tabs          = LibraryTab.entries
    val selectedIndex = tabs.indexOf(selectedTab)

    ScrollableTabRow(
        selectedTabIndex = selectedIndex,
        containerColor   = MaterialTheme.colorScheme.background,
        contentColor     = FsxColors.TextPrimary,
        edgePadding      = 0.dp,
        indicator        = { tabPositions ->
            TabRowDefaults.SecondaryIndicator(
                modifier = Modifier.tabIndicatorOffset(tabPositions[selectedIndex]),
                color    = FsxColors.ControlActive,
            )
        },
        divider = {},
    ) {
        tabs.forEach { tab ->
            val selected = tab == selectedTab
            Tab(
                selected = selected,
                onClick  = { onTabSelected(tab) },
                text     = {
                    Text(
                        text  = tab.name.lowercase().replaceFirstChar { it.uppercase() },
                        style = MaterialTheme.typography.labelLarge,
                        color = if (selected) FsxColors.ControlActive else FsxColors.ControlInactive,
                    )
                },
            )
        }
    }
}
