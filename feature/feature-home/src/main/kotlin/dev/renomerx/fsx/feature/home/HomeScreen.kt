package dev.renomerx.fsx.feature.home

import androidx.compose.animation.core.EaseInOutSine
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.NewReleases
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.compose.rememberAsyncImagePainter
import dev.renomerx.fsx.core.model.Song
import dev.renomerx.fsx.core.ui.artwork.ArtworkUtils
import dev.renomerx.fsx.core.ui.theme.FsxColors
import dev.renomerx.fsx.feature.importfeature.DiscoveryViewModel
import dev.renomerx.fsx.feature.player.ArtworkColors
import dev.renomerx.fsx.feature.player.PlayerUiState
import dev.renomerx.fsx.feature.search.SearchScreen

@Composable
fun HomeScreen(
    playerState      : PlayerUiState,
    artworkColors    : ArtworkColors,
    onSongClick      : (List<Song>, Int) -> Unit = { _, _ -> },
    onExpandPlayer   : () -> Unit = {},
    onToggleFavorite : (Song?) -> Unit = {},
    onOpenDiscover   : (String?) -> Unit = {},
    onOpenDownloads  : () -> Unit = {},
    onOpenSettings   : () -> Unit = {},
    modifier         : Modifier = Modifier,
) {
    val viewModel: HomeViewModel = hiltViewModel()
    val uiState  by viewModel.uiState.collectAsStateWithLifecycle()
    var showSearch by remember { mutableStateOf(false) }

    Box(modifier = modifier.fillMaxSize().background(Color(0xFF050505))) {
        LazyColumn(
            modifier       = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 140.dp),
        ) {
            item {
                HomeHero(
                    playerState      = playerState,
                    artworkColors    = artworkColors,
                    onExpandPlayer   = onExpandPlayer,
                    onToggleFavorite = { onToggleFavorite(playerState.currentSong) },
                    onSearchClick    = { showSearch = true },
                    onSettingsClick  = onOpenSettings,
                )
            }

            if (uiState.totalSongs > 0) {
                item { StatsRow(uiState = uiState) }
            }

            if (uiState.recentlyPlayed.isNotEmpty()) {
                item { SectionHeader("Recently Played", Icons.Filled.History) }
                item { SongHorizontalRow(songs = uiState.recentlyPlayed, onSongClick = onSongClick) }
            }

            if (uiState.favorites.isNotEmpty()) {
                item { SectionHeader("Favorites", Icons.Filled.Favorite) }
                item { SongHorizontalRow(songs = uiState.favorites, onSongClick = onSongClick) }
            }

            if (uiState.recentlyAdded.isNotEmpty()) {
                item { SectionHeader("Recently Added", Icons.Filled.NewReleases) }
                item { SongHorizontalRow(songs = uiState.recentlyAdded, onSongClick = onSongClick) }
            }

            if (uiState.mostPlayed.isNotEmpty()) {
                item { SectionHeader("Most Played", Icons.Filled.BarChart) }
                item { SongHorizontalRow(songs = uiState.mostPlayed, onSongClick = onSongClick) }
            }

            item {
                DiscoverSection(
                    onOpenDiscover = onOpenDiscover,
                    onOpenDownloads = onOpenDownloads,
                )
            }

            if (uiState.totalSongs == 0) {
                item { HomeEmptyState() }
            }
        }

        if (showSearch) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xFF050505))
                    .statusBarsPadding(),
            ) {
                Column {
                    Row(
                        Modifier.fillMaxWidth().padding(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconButton(onClick = { showSearch = false }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White)
                        }
                        Text(
                            "Search",
                            style    = MaterialTheme.typography.titleMedium,
                            color    = Color.White,
                            modifier = Modifier.padding(start = 4.dp),
                        )
                    }
                    SearchScreen(
                        onPlaySongs = { songs, index ->
                            onSongClick(songs, index)
                            showSearch = false
                        },
                        onSearchOnline = { q ->
                            showSearch = false
                            onOpenDiscover(q)
                        },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }
}

// â”€â”€ Hero â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€

@Composable
private fun HomeHero(
    playerState      : PlayerUiState,
    artworkColors    : ArtworkColors,
    onExpandPlayer   : () -> Unit,
    onToggleFavorite : () -> Unit,
    onSearchClick    : () -> Unit,
    onSettingsClick  : () -> Unit,
) {
    val song    = playerState.currentSong
    val artwork = ArtworkUtils.resolveArtworkUri(song?.artworkUri)
    val motion  = dev.renomerx.fsx.core.ui.theme.LocalFsxMotion.current
    val shouldAnimateHero = playerState.isPlaying && !motion.reducedMotion && !motion.lowPowerRendering

    val pulse = if (shouldAnimateHero) {
        val animated by rememberInfiniteTransition(label = "pulse").animateFloat(
            initialValue  = 1f,
            targetValue   = 1.04f,
            animationSpec = infiniteRepeatable(tween(2000, easing = EaseInOutSine), RepeatMode.Reverse),
            label         = "pulse",
        )
        animated
    } else {
        1f
    }

    val heroImageModifier = if (motion.lowPowerRendering) {
        Modifier.fillMaxSize()
    } else {
        Modifier.fillMaxSize().scale(pulse).blur(48.dp)
    }

    Box(modifier = Modifier.fillMaxWidth().height(340.dp)) {
        AsyncImage(
            model              = artwork,
            contentDescription = null,
            modifier           = heroImageModifier,
            contentScale       = ContentScale.Crop,
            error              = rememberAsyncImagePainter(ArtworkUtils.DEFAULT_ARTWORK_URI),
            fallback           = rememberAsyncImagePainter(ArtworkUtils.DEFAULT_ARTWORK_URI),
        )
        Box(
            modifier = Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    0f to Color(0xCC050505), 0.4f to Color(0x88050505), 1f to Color(0xFF050505),
                )
            )
        )
        Box(
            modifier = Modifier.fillMaxSize().background(
                Brush.radialGradient(
                    colors = listOf(artworkColors.ambientGlow.copy(alpha = 0.2f), Color.Transparent),
                    radius = 700f,
                )
            )
        )

        Column(
            modifier            = Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                Modifier.fillMaxWidth().padding(top = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment     = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        "FSX",
                        style = MaterialTheme.typography.headlineMedium.copy(
                            fontWeight = FontWeight.Black, letterSpacing = 4.sp,
                        ),
                        color = Color.White,
                    )
                    Text(
                        "by Renomerx",
                        style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 2.sp),
                        color = FsxColors.TextTertiary,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IconButton(
                        onClick  = onSearchClick,
                        modifier = Modifier.size(44.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.1f)),
                    ) {
                        Icon(Icons.Filled.Search, "Search", tint = Color.White)
                    }
                    IconButton(
                        onClick  = onSettingsClick,
                        modifier = Modifier.size(44.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.1f)),
                    ) {
                        Icon(Icons.Filled.Settings, "Provider Settings", tint = Color.White)
                    }
                }
            }

            if (song != null) {
                NowPlayingCard(
                    song             = song,
                    artwork          = artwork,
                    isPlaying        = playerState.isPlaying,
                    progress         = playerState.progress,
                    onTap            = onExpandPlayer,
                    onToggleFavorite = onToggleFavorite,
                )
            } else {
                Box(Modifier.height(90.dp))
            }
        }
    }
}

@Composable
private fun NowPlayingCard(
    song            : Song,
    artwork         : String,
    isPlaying       : Boolean,
    progress        : Float,
    onTap           : () -> Unit,
    onToggleFavorite: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 16.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(Color.White.copy(alpha = 0.09f))
            .clickable(onClick = onTap)
            .padding(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(FsxColors.CardSurface),
            ) {
                AsyncImage(
                    model              = artwork,
                    contentDescription = song.title,
                    modifier           = Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)),
                    contentScale       = ContentScale.Crop,
                    error              = rememberAsyncImagePainter(ArtworkUtils.DEFAULT_ARTWORK_URI),
                    fallback           = rememberAsyncImagePainter(ArtworkUtils.DEFAULT_ARTWORK_URI),
                )
            }
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(
                    "Now Playing",
                    style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.sp),
                    color = FsxColors.TextTertiary,
                )
                Text(
                    song.title,
                    style    = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
                    color    = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    song.displayArtist,
                    style    = MaterialTheme.typography.bodySmall,
                    color    = FsxColors.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onToggleFavorite) {
                Icon(
                    imageVector        = if (song.isFavorite) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                    contentDescription = "Favorite",
                    tint               = if (song.isFavorite) FsxColors.FavoriteActive else FsxColors.ControlInactive,
                )
            }
            Icon(
                Icons.Filled.KeyboardArrowUp, "Expand",
                tint     = FsxColors.TextTertiary,
                modifier = Modifier.size(20.dp),
            )
        }
        Spacer(Modifier.height(8.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(2.dp)
                .clip(RoundedCornerShape(1.dp))
                .background(FsxColors.ProgressTrack),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(progress.coerceIn(0f, 1f))
                    .height(2.dp)
                    .background(Color.White),
            )
        }
    }
}

// â”€â”€ Stats â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€

@Composable
private fun StatsRow(uiState: HomeUiState) {
    Row(
        modifier              = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StatCard("Songs",     uiState.totalSongs.toString(),    Icons.Filled.MusicNote, Modifier.weight(1f))
        StatCard("Artists",   uiState.totalArtists.toString(),  Icons.Filled.Person,    Modifier.weight(1f))
        StatCard("Favorites", uiState.favorites.size.toString(),Icons.Filled.Favorite,  Modifier.weight(1f))
    }
}

@Composable
private fun StatCard(label: String, value: String, icon: ImageVector, modifier: Modifier) {
    Column(
        modifier            = modifier.clip(RoundedCornerShape(12.dp)).background(FsxColors.ElevatedSurface).padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, tint = FsxColors.ControlActive, modifier = Modifier.size(18.dp))
        Text(value, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold), color = Color.White, modifier = Modifier.padding(top = 4.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = FsxColors.TextTertiary)
    }
}

// â”€â”€ Section Header â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€

@Composable
private fun SectionHeader(title: String, icon: ImageVector) {
    Row(
        modifier              = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 8.dp),
        verticalAlignment     = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, null, tint = FsxColors.ControlActive, modifier = Modifier.size(16.dp))
        Text(title, style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold), color = Color.White)
    }
}

// â”€â”€ Song Cards â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€

@Composable
private fun SongHorizontalRow(songs: List<Song>, onSongClick: (List<Song>, Int) -> Unit) {
    LazyRow(
        contentPadding        = PaddingValues(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(songs, key = { it.id }) { song ->
            SongCard(
                song    = song,
                onClick = {
                    val index = songs.indexOfFirst { it.id == song.id }.coerceAtLeast(0)
                    onSongClick(songs, index)
                },
            )
        }
    }
}

@Composable
private fun SongCard(song: Song, onClick: () -> Unit) {
    val artwork = ArtworkUtils.resolveArtworkUri(song.artworkUri)
    Column(modifier = Modifier.width(120.dp).clickable(onClick = onClick)) {
        Box(
            modifier = Modifier.size(120.dp).clip(RoundedCornerShape(14.dp)).background(FsxColors.CardSurface),
        ) {
            AsyncImage(
                model              = artwork,
                contentDescription = song.title,
                modifier           = Modifier.fillMaxSize().clip(RoundedCornerShape(14.dp)),
                contentScale       = ContentScale.Crop,
                error              = rememberAsyncImagePainter(ArtworkUtils.DEFAULT_ARTWORK_URI),
                fallback           = rememberAsyncImagePainter(ArtworkUtils.DEFAULT_ARTWORK_URI),
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth().height(40.dp).align(Alignment.BottomCenter)
                    .background(Brush.verticalGradient(colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.7f))))
            )
        }
        Text(song.title, style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
        Text(song.displayArtist, style = MaterialTheme.typography.labelSmall, color = FsxColors.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

// â”€â”€ Discover Section (Jamendo) â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€

@Composable
private fun DiscoverSection(
    onOpenDiscover: (String?) -> Unit,
    onOpenDownloads: () -> Unit,
) {
    val discoveryViewModel: DiscoveryViewModel = hiltViewModel()
    val discoveryState    by discoveryViewModel.uiState.collectAsStateWithLifecycle()
    val jobs              by discoveryViewModel.jobs.collectAsStateWithLifecycle()
    val activeCount        = jobs.count { it.status.isActive }
    val uriHandler         = LocalUriHandler.current
    var homeFieldValue by rememberSaveable(stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(""))
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier              = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 8.dp),
            verticalAlignment     = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Filled.Download, null, tint = FsxColors.ControlActive, modifier = Modifier.size(16.dp))
                Text("Discover & Acquire", style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold), color = Color.White)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                if (activeCount > 0) {
                    Text(
                        "$activeCount downloading",
                        style = MaterialTheme.typography.labelSmall,
                        color = FsxColors.EmeraldAccent,
                        modifier = Modifier.clickable(onClick = onOpenDownloads),
                    )
                }
                Text(
                    "Open Discover →",
                    style = MaterialTheme.typography.labelSmall,
                    color = FsxColors.EmeraldAccent,
                    modifier = Modifier.clickable { onOpenDiscover(homeFieldValue.text.takeIf { it.isNotBlank() }) },
                )
            }
        }

        Row(
            modifier              = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment     = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value         = homeFieldValue,
                onValueChange = { next ->
                    homeFieldValue = next
                    discoveryViewModel.onRawQueryChange(next.text)
                },
                modifier      = Modifier.weight(1f),
                placeholder   = { Text("Search song title or paste Spotify link...", color = FsxColors.TextTertiary, fontSize = 13.sp) },
                singleLine    = true,
                shape         = RoundedCornerShape(12.dp),
                colors        = OutlinedTextFieldDefaults.colors(
                    focusedTextColor        = Color.White,
                    unfocusedTextColor      = Color.White,
                    focusedBorderColor      = FsxColors.ControlActive,
                    unfocusedBorderColor    = FsxColors.ControlDimmed,
                    cursorColor             = FsxColors.ControlActive,
                    focusedContainerColor   = FsxColors.ElevatedSurface,
                    unfocusedContainerColor = FsxColors.ElevatedSurface,
                ),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch  = { discoveryViewModel.submitExplicitSearch(homeFieldValue.text) }),
            )
            Button(
                onClick        = { discoveryViewModel.submitExplicitSearch(homeFieldValue.text) },
                colors         = ButtonDefaults.buttonColors(containerColor = FsxColors.ControlActive),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                shape          = RoundedCornerShape(12.dp),
            ) {
                if (discoveryState.isSearching) {
                    CircularProgressIndicator(
                        color       = FsxColors.Black,
                        modifier    = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Icon(Icons.Filled.Search, "Search", tint = FsxColors.Black)
                }
            }
        }

        val banner = discoveryState.error ?: discoveryState.statusNotice
        if (banner != null) {
            Text(
                banner,
                style    = MaterialTheme.typography.bodySmall,
                color    = if (discoveryState.error != null) Color(0xFFCF6679) else FsxColors.EmeraldAccent,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }

        discoveryState.remoteResults.take(8).forEach { track ->
            Row(
                modifier          = Modifier
                    .fillMaxWidth()
                    .clickable { onOpenDiscover(homeFieldValue.text.ifBlank { track.title }) }
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)).background(FsxColors.CardSurface),
                ) {
                    AsyncImage(
                        model              = ArtworkUtils.resolveArtworkUri(track.artworkUrl),
                        contentDescription = track.title,
                        modifier           = Modifier.fillMaxSize(),
                        contentScale       = ContentScale.Crop,
                        error              = rememberAsyncImagePainter(ArtworkUtils.DEFAULT_ARTWORK_URI),
                        fallback           = rememberAsyncImagePainter(ArtworkUtils.DEFAULT_ARTWORK_URI),
                    )
                }
                Column(Modifier.weight(1f).padding(start = 10.dp)) {
                    Text(track.title, style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold), color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${track.artist} • ${track.provider.name}", style = MaterialTheme.typography.bodySmall, color = FsxColors.TextSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (track.canDownload) {
                    IconButton(
                        onClick  = { discoveryViewModel.downloadTrack(track) },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(Icons.Filled.Download, "Download", tint = Color(0xFF4CAF50), modifier = Modifier.size(18.dp))
                    }
                } else if (track.externalUrl != null) {
                    IconButton(
                        onClick  = { onOpenDiscover(track.externalUrl) },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(Icons.Filled.OpenInBrowser, "Inspect in Discover", tint = FsxColors.ControlInactive, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

// â”€â”€ Empty State â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€â”€

@Composable
private fun HomeEmptyState() {
    Box(
        modifier         = Modifier.fillMaxWidth().height(300.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                "FSX",
                style = MaterialTheme.typography.displayMedium.copy(
                    fontWeight = FontWeight.Black, letterSpacing = 8.sp,
                ),
                color = Color.White.copy(alpha = 0.06f),
            )
            Spacer(Modifier.height(16.dp))
            Text("No music yet", style = MaterialTheme.typography.titleMedium, color = FsxColors.TextSecondary)
            Text("Go to Library and Scan Library", style = MaterialTheme.typography.bodySmall, color = FsxColors.TextTertiary, modifier = Modifier.padding(top = 6.dp))
        }
    }
}