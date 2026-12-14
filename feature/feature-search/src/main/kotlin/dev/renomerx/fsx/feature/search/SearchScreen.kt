package dev.renomerx.fsx.feature.search

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.renomerx.fsx.core.model.Album
import dev.renomerx.fsx.core.model.Artist
import dev.renomerx.fsx.core.model.Song
import dev.renomerx.fsx.core.ui.artwork.ArtworkUtils
import dev.renomerx.fsx.core.ui.theme.FsxColors

@Composable
fun SearchScreen(
    onPlaySongs     : (List<Song>, Int) -> Unit = { _, _ -> },
    onAlbumClick    : (Long) -> Unit = {},
    onArtistClick   : (String) -> Unit = {},
    onSearchOnline  : (String) -> Unit = {},
    modifier        : Modifier = Modifier,
) {
    val viewModel: SearchViewModel = hiltViewModel()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    // Authoritative synchronous local editing state — never overwritten by async results
    var fieldValue by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(""))
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF050505))
            .statusBarsPadding(),
    ) {
        FsxSearchBar(
            fieldValue    = fieldValue,
            onValueChange = { next ->
                fieldValue = next
                viewModel.onQueryChange(next.text)
            },
            onSearch      = {
                viewModel.onSearch(fieldValue.text)
                if (uiState.isRemoteLink) onSearchOnline(fieldValue.text)
            },
            onClear       = {
                fieldValue = TextFieldValue("")
                viewModel.clearQuery()
            },
        )

        AnimatedVisibility(visible = fieldValue.text.isNotBlank()) {
            SearchFilterRow(
                activeFilter = uiState.activeFilter,
                onFilter     = viewModel::setFilter,
            )
        }

        if (fieldValue.text.isNotBlank()) {
            TextButton(
                onClick = { onSearchOnline(fieldValue.text) },
                modifier = Modifier.padding(horizontal = 12.dp),
            ) {
                Text(
                    text = if (uiState.isRemoteLink) {
                        "Resolve link in Discover & Acquire →"
                    } else {
                        "Search \"${fieldValue.text.trim()}\" online in Discover →"
                    },
                    color = FsxColors.EmeraldAccent,
                    fontSize = 13.sp,
                )
            }
        }

        if (fieldValue.text.isBlank()) {
            RecentSearches(
                recent   = uiState.recentSearches,
                onSelect = { selected ->
                    fieldValue = TextFieldValue(selected, TextRange(selected.length))
                    viewModel.onQueryChange(selected)
                },
                onClear  = viewModel::clearRecentSearches,
            )
        } else {
            SearchResultsList(
                uiState        = uiState,
                onPlaySongs    = onPlaySongs,
                onAlbumClick   = onAlbumClick,
                onArtistClick  = onArtistClick,
                onSearchOnline = { onSearchOnline(fieldValue.text) },
            )
        }
    }
}

@Composable
private fun FsxSearchBar(
    fieldValue   : TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    onSearch     : () -> Unit,
    onClear      : () -> Unit,
) {
    Row(
        modifier          = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextField(
            value         = fieldValue,
            onValueChange = onValueChange,
            modifier      = Modifier.weight(1f).clip(RoundedCornerShape(14.dp)),
            placeholder   = { Text("Search songs, artists, albums...", color = FsxColors.TextTertiary, fontSize = 14.sp) },
            leadingIcon   = { Icon(Icons.Filled.Search, null, tint = FsxColors.ControlInactive) },
            trailingIcon  = if (fieldValue.text.isNotEmpty()) {
                { IconButton(onClick = onClear) { Icon(Icons.Filled.Clear, null, tint = FsxColors.ControlInactive) } }
            } else null,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { onSearch() }),
            singleLine    = true,
            colors        = TextFieldDefaults.colors(
                focusedContainerColor   = FsxColors.ElevatedSurface,
                unfocusedContainerColor = FsxColors.ElevatedSurface,
                focusedTextColor        = FsxColors.TextPrimary,
                unfocusedTextColor      = FsxColors.TextPrimary,
                cursorColor             = FsxColors.ControlActive,
                focusedIndicatorColor   = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
            ),
        )
    }
}

@Composable
private fun SearchFilterRow(
    activeFilter: SearchFilter,
    onFilter    : (SearchFilter) -> Unit,
) {
    LazyRow(
        contentPadding        = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(SearchFilter.entries) { filter ->
            FilterChip(
                selected = filter == activeFilter,
                onClick  = { onFilter(filter) },
                label    = { Text(filter.name.lowercase().replaceFirstChar { it.uppercase() }) },
                colors   = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = FsxColors.ControlActive,
                    selectedLabelColor     = FsxColors.Black,
                    containerColor         = FsxColors.ElevatedSurface,
                    labelColor             = FsxColors.TextSecondary,
                ),
            )
        }
    }
}

@Composable
private fun RecentSearches(
    recent  : List<String>,
    onSelect: (String) -> Unit,
    onClear : () -> Unit,
) {
    if (recent.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(Icons.Filled.Search, null, tint = FsxColors.ControlDimmed, modifier = Modifier.size(64.dp))
                Text("Search your library", style = MaterialTheme.typography.titleMedium, color = FsxColors.TextSecondary, modifier = Modifier.padding(top = 12.dp))
                Text("Songs, artists, albums, genres", style = MaterialTheme.typography.bodySmall, color = FsxColors.TextTertiary, modifier = Modifier.padding(top = 4.dp))
            }
        }
        return
    }

    Column(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Recent Searches", style = MaterialTheme.typography.titleSmall, color = FsxColors.TextSecondary)
            TextButton(onClick = onClear) { Text("Clear", color = FsxColors.TextTertiary, fontSize = 12.sp) }
        }
        recent.reversed().forEach { search ->
            Row(
                modifier          = Modifier.fillMaxWidth().clickable { onSelect(search) }.padding(vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Filled.History, null, tint = FsxColors.ControlDimmed, modifier = Modifier.size(18.dp))
                Text(search, style = MaterialTheme.typography.bodyMedium, color = FsxColors.TextPrimary, modifier = Modifier.padding(start = 12.dp))
            }
        }
    }
}

@Composable
private fun SearchResultsList(
    uiState       : SearchUiState,
    onPlaySongs   : (List<Song>, Int) -> Unit,
    onAlbumClick  : (Long) -> Unit,
    onArtistClick : (String) -> Unit,
    onSearchOnline: () -> Unit,
) {
    val results = uiState.results
    val filter  = uiState.activeFilter

    if (uiState.isSearching) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = FsxColors.ControlActive)
        }
        return
    }

    if (results.isEmpty) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("No local results for", style = MaterialTheme.typography.bodyMedium, color = FsxColors.TextTertiary)
                Text(
                    text     = "\"${uiState.query}\"",
                    style    = MaterialTheme.typography.titleMedium,
                    color    = FsxColors.TextPrimary,
                    modifier = Modifier.padding(top = 4.dp),
                )
                TextButton(onClick = onSearchOnline, modifier = Modifier.padding(top = 8.dp)) {
                    Text("Search Online in Discover", color = FsxColors.EmeraldAccent)
                }
            }
        }
        return
    }

    val songs   = results.songs.map  { it.song   }
    val albums  = results.albums.map { it.album  }
    val artists = results.artists.map{ it.artist }

    LazyColumn(
        modifier       = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(bottom = 120.dp),
    ) {
        if ((filter == SearchFilter.ALL || filter == SearchFilter.SONGS) && songs.isNotEmpty()) {
            item { SearchSectionHeader("Songs", songs.size) }
            items(songs.take(if (filter == SearchFilter.SONGS) 100 else 5), key = { it.id }) { song ->
                SearchSongRow(song = song, onClick = { onPlaySongs(songs, songs.indexOf(song)) })
            }
        }

        if ((filter == SearchFilter.ALL || filter == SearchFilter.ALBUMS) && albums.isNotEmpty()) {
            item { SearchSectionHeader("Albums", albums.size) }
            items(albums.take(if (filter == SearchFilter.ALBUMS) 100 else 5), key = { it.id }) { album ->
                SearchAlbumRow(album = album, onClick = { onAlbumClick(album.id) })
            }
        }

        if ((filter == SearchFilter.ALL || filter == SearchFilter.ARTISTS) && artists.isNotEmpty()) {
            item { SearchSectionHeader("Artists", artists.size) }
            items(artists.take(if (filter == SearchFilter.ARTISTS) 100 else 5), key = { it.id }) { artist ->
                SearchArtistRow(artist = artist, onClick = { onArtistClick(artist.name) })
            }
        }
    }
}

@Composable
private fun SearchSectionHeader(title: String, count: Int) {
    Row(
        modifier              = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold), color = FsxColors.TextPrimary)
        Text("$count", style = MaterialTheme.typography.labelSmall, color = FsxColors.TextTertiary)
    }
}

@Composable
private fun SearchSongRow(song: Song, onClick: () -> Unit) {
    Row(
        modifier          = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(44.dp).clip(RoundedCornerShape(6.dp)).background(FsxColors.CardSurface),
        ) {
            AsyncImage(
                model              = ArtworkUtils.resolveArtworkUri(song.artworkUri),
                contentDescription = song.title,
                modifier           = Modifier.fillMaxSize(),
                contentScale       = ContentScale.Crop,
            )
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(song.title, style = MaterialTheme.typography.bodyMedium, color = FsxColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(song.displayArtist, style = MaterialTheme.typography.bodySmall, color = FsxColors.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun SearchAlbumRow(album: Album, onClick: () -> Unit) {
    Row(
        modifier          = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier.size(44.dp).clip(RoundedCornerShape(6.dp)).background(FsxColors.CardSurface),
        ) {
            AsyncImage(
                model              = ArtworkUtils.resolveArtworkUri(album.artworkUri),
                contentDescription = album.name,
                modifier           = Modifier.fillMaxSize(),
                contentScale       = ContentScale.Crop,
            )
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(album.name, style = MaterialTheme.typography.bodyMedium, color = FsxColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(album.artist ?: "Unknown Artist", style = MaterialTheme.typography.bodySmall, color = FsxColors.TextSecondary)
        }
        Text("${album.songCount} songs", style = MaterialTheme.typography.labelSmall, color = FsxColors.TextTertiary)
    }
}

@Composable
private fun SearchArtistRow(artist: Artist, onClick: () -> Unit) {
    val initial = if (artist.name.isNotBlank()) artist.name.substring(0, 1).uppercase() else "A"
    Row(
        modifier          = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier         = Modifier.size(44.dp).clip(CircleShape).background(FsxColors.CardSurface),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text  = initial,
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = FsxColors.TextSecondary,
            )
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(artist.name, style = MaterialTheme.typography.bodyMedium, color = FsxColors.TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${artist.songCount} songs", style = MaterialTheme.typography.bodySmall, color = FsxColors.TextSecondary)
        }
    }
}