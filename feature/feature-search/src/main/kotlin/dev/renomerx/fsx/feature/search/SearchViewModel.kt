package dev.renomerx.fsx.feature.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.renomerx.fsx.core.model.Album
import dev.renomerx.fsx.core.model.Artist
import dev.renomerx.fsx.core.model.Song
import dev.renomerx.fsx.core.provider.SpotifyLinkParser
import dev.renomerx.fsx.core.scanner.repository.SongRepository
import dev.renomerx.fsx.core.search.FsxSearchEngine
import dev.renomerx.fsx.core.search.SearchResults
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject

data class SearchUiState(
    val displayedQuery: String        = "",
    val results       : SearchResults = SearchResults(),
    val isSearching   : Boolean       = false,
    val isRemoteLink  : Boolean       = false,
    val recentSearches: List<String>  = emptyList(),
    val activeFilter  : SearchFilter  = SearchFilter.ALL,
) {
    // Compatibility alias for callers reading uiState.query
    val query: String get() = displayedQuery
}

enum class SearchFilter { ALL, SONGS, ALBUMS, ARTISTS }

@OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
@HiltViewModel
class SearchViewModel @Inject constructor(
    private val songRepository: SongRepository,
    private val searchEngine  : FsxSearchEngine,
) : ViewModel() {

    private val _uiState        = MutableStateFlow(SearchUiState())
    val uiState: StateFlow<SearchUiState> = _uiState.asStateFlow()

    private val _rawQuery       = MutableStateFlow("")
    val rawQuery: StateFlow<String> = _rawQuery.asStateFlow()

    private val _recentSearches = MutableStateFlow<List<String>>(emptyList())
    private val searchGeneration = AtomicLong(0L)

    @Volatile private var allSongs   = listOf<Song>()
    @Volatile private var allAlbums  = listOf<Album>()
    @Volatile private var allArtists = listOf<Artist>()

    init {
        loadLibrary()
        observeQuery()
    }

    private fun loadLibrary() {
        viewModelScope.launch(Dispatchers.IO) {
            combine(
                songRepository.getAllSongs(),
                songRepository.getAllAlbums(),
                songRepository.getAllArtists(),
            ) { songs, albums, artists ->
                Triple(songs, albums, artists)
            }.collect { (songs, albums, artists) ->
                allSongs   = songs
                allAlbums  = albums
                allArtists = artists
            }
        }
    }

    private fun observeQuery() {
        viewModelScope.launch {
            _rawQuery
                .debounce(200L)
                .distinctUntilChangedBy { it.trim() }
                .mapLatest { raw ->
                    val trimmed = raw.trim()
                    val gen = searchGeneration.incrementAndGet()
                    if (trimmed.isEmpty()) {
                        gen to Triple("", SearchResults(), false)
                    } else {
                        _uiState.update { it.copy(isSearching = true) }
                        val res = withContext(Dispatchers.Default) {
                            searchEngine.searchAll(trimmed, allSongs, allAlbums, allArtists)
                        }
                        val isLink = SpotifyLinkParser.parse(trimmed) != null ||
                            trimmed.startsWith("https://", ignoreCase = true)
                        gen to Triple(trimmed, res, isLink)
                    }
                }
                .collectLatest { (gen, data) ->
                    if (gen != searchGeneration.get()) return@collectLatest
                    val (q, res, isLink) = data
                    _uiState.update {
                        it.copy(
                            displayedQuery = q,
                            results = res,
                            isSearching = false,
                            isRemoteLink = isLink,
                        )
                    }
                }
        }
    }

    fun onQueryChange(query: String) {
        // Never trim/modify editable text; store verbatim raw string for debounced pipeline
        _rawQuery.value = query
        val isLink = SpotifyLinkParser.parse(query) != null || query.trim().startsWith("https://", ignoreCase = true)
        _uiState.update { it.copy(isRemoteLink = isLink) }
    }

    fun onSearch(query: String) {
        val clean = query.trim()
        if (clean.isEmpty()) return
        val updated = (_recentSearches.value + clean).distinct().takeLast(8)
        _recentSearches.value = updated
        _uiState.update { it.copy(recentSearches = updated) }
    }

    fun clearQuery() {
        searchGeneration.incrementAndGet()
        _rawQuery.value = ""
        _uiState.update { it.copy(displayedQuery = "", results = SearchResults(), isSearching = false, isRemoteLink = false) }
    }

    fun setFilter(filter: SearchFilter) {
        _uiState.update { it.copy(activeFilter = filter) }
    }

    fun clearRecentSearches() {
        _recentSearches.value = emptyList()
        _uiState.update { it.copy(recentSearches = emptyList()) }
    }
}
