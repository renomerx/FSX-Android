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
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class SearchUiState(
    val query         : String        = "",
    val results       : SearchResults = SearchResults(),
    val isSearching   : Boolean       = false,
    val isRemoteLink  : Boolean       = false,
    val recentSearches: List<String>  = emptyList(),
    val activeFilter  : SearchFilter  = SearchFilter.ALL,
)

enum class SearchFilter { ALL, SONGS, ALBUMS, ARTISTS }

@OptIn(FlowPreview::class)
@HiltViewModel
class SearchViewModel @Inject constructor(
    private val songRepository: SongRepository,
    private val searchEngine  : FsxSearchEngine,
) : ViewModel() {

    private val _uiState      = MutableStateFlow(SearchUiState())
    val uiState: StateFlow<SearchUiState> = _uiState.asStateFlow()

    private val _query        = MutableStateFlow("")
    private val _recentSearches = MutableStateFlow<List<String>>(emptyList())

    @Volatile private var allSongs   = listOf<Song>()
    @Volatile private var allAlbums  = listOf<Album>()
    @Volatile private var allArtists = listOf<Artist>()

    init {
        loadLibrary()
        observeQuery()
    }

    private fun loadLibrary() {
        viewModelScope.launch {
            combine(
                songRepository.getAllSongs(),
                songRepository.getAllAlbums(),
                songRepository.getAllArtists(),
            ) { songs, albums, artists ->
                allSongs   = songs
                allAlbums  = albums
                allArtists = artists
            }.collect {}
        }
    }

    private fun observeQuery() {
        viewModelScope.launch {
            _query
                .debounce(200)
                .distinctUntilChanged()
                .collectLatest { query ->
                    if (query.isBlank()) {
                        _uiState.update { it.copy(results = SearchResults(), isSearching = false) }
                        return@collectLatest
                    }
                    _uiState.update { it.copy(isSearching = true) }
                    val results = withContext(Dispatchers.Default) {
                        searchEngine.searchAll(query, allSongs, allAlbums, allArtists)
                    }
                    _uiState.update { it.copy(results = results, isSearching = false) }
                }
        }
    }

    fun onQueryChange(query: String) {
        _query.value = query
        val isLink = SpotifyLinkParser.parse(query) != null || query.trim().startsWith("https://", ignoreCase = true)
        _uiState.update { it.copy(query = query, isRemoteLink = isLink) }
    }

    fun onSearch(query: String) {
        if (query.isBlank()) return
        val updated = (_recentSearches.value + query).distinct().takeLast(8)
        _recentSearches.value = updated
        _uiState.update { it.copy(recentSearches = updated) }
    }

    fun clearQuery() {
        _query.value = ""
        _uiState.update { it.copy(query = "", results = SearchResults()) }
    }

    fun setFilter(filter: SearchFilter) {
        _uiState.update { it.copy(activeFilter = filter) }
    }

    fun clearRecentSearches() {
        _recentSearches.value = emptyList()
        _uiState.update { it.copy(recentSearches = emptyList()) }
    }
}