package com.example.playverse.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.playverse.data.local.FavoriteGame
import com.example.playverse.data.model.Game
import com.example.playverse.data.model.GameDetail
import com.example.playverse.data.repository.GameRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class GameViewModel(private val repository: GameRepository) : ViewModel() {

    private val _games = MutableStateFlow<UiState<List<Game>>>(UiState.Loading)
    val games: StateFlow<UiState<List<Game>>> = _games.asStateFlow()

    private val _searchResults = MutableStateFlow<UiState<List<Game>>>(UiState.Loading)
    val searchResults: StateFlow<UiState<List<Game>>> = _searchResults.asStateFlow()

    private val _selectedPlatform = MutableStateFlow<String?>(null)
    val selectedPlatform: StateFlow<String?> = _selectedPlatform.asStateFlow()

    private val _recentSearches = MutableStateFlow<List<String>>(emptyList())
    val recentSearches: StateFlow<List<String>> = _recentSearches.asStateFlow()

    private var currentQuery: String = ""
    private var searchJob: Job? = null

    private val _gameDetail = MutableStateFlow<UiState<GameDetail>>(UiState.Loading)
    val gameDetail: StateFlow<UiState<GameDetail>> = _gameDetail.asStateFlow()

    val favorites: StateFlow<List<FavoriteGame>> = repository.getFavorites()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun fetchAllGames() {
        viewModelScope.launch {
            // First, show cached data if available
            repository.getCachedGames().collect { cachedGames ->
                if (cachedGames.isNotEmpty() && _games.value is UiState.Loading) {
                    _games.value = UiState.Success(cachedGames)
                    onSearchQueryChanged(currentQuery)
                }
            }
        }

        viewModelScope.launch {
            try {
                val response = repository.getAllGamesRemote()
                if (response.isSuccessful) {
                    val games = response.body() ?: emptyList()
                    _games.value = UiState.Success(games)
                    onSearchQueryChanged(currentQuery)
                    repository.refreshCache(games) // Save to local DB
                } else {
                    if (_games.value !is UiState.Success) {
                        _games.value = UiState.Error(response.message())
                    }
                }
            } catch (e: Exception) {
                if (_games.value !is UiState.Success) {
                    _games.value = UiState.Error(e.message ?: "Unknown Error")
                }
            }
        }
    }

    fun setPlatformFilter(platform: String?) {
        _selectedPlatform.value = platform
        onSearchQueryChanged(currentQuery, platform)
    }

    fun clearSearchHistory() {
        repository.clearRecentSearches()
        _recentSearches.value = repository.getRecentSearches()
    }

    fun onSearchQueryChanged(query: String, platform: String? = _selectedPlatform.value) {
        currentQuery = query
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            try {
                if (query.isNotBlank()) {
                    delay(300)
                }
                val state = _games.value
                if (state is UiState.Success) {
                    val filtered = repository.filterGames(state.data, query, platform)
                    _searchResults.value = UiState.Success(filtered)
                    if (query.trim().length >= 3) {
                        repository.recordRecentSearch(query)
                        _recentSearches.value = repository.getRecentSearches()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _searchResults.value = UiState.Error(e.message ?: "Search failed")
            }
        }
    }

    fun fetchGamesByCategory(category: String) {
        viewModelScope.launch {
            _games.value = UiState.Loading
            try {
                val response = repository.getGamesByCategory(category)
                if (response.isSuccessful) {
                    _games.value = UiState.Success(response.body() ?: emptyList())
                } else {
                    _games.value = UiState.Error(response.message())
                }
            } catch (e: Exception) {
                _games.value = UiState.Error(e.message ?: "Unknown Error")
            }
        }
    }

    fun fetchGameDetails(id: Int) {
        viewModelScope.launch {
            _gameDetail.value = UiState.Loading
            try {
                val response = repository.getGameDetails(id)
                if (response.isSuccessful && response.body() != null) {
                    _gameDetail.value = UiState.Success(response.body()!!)
                } else {
                    _gameDetail.value = UiState.Error(response.message())
                }
            } catch (e: Exception) {
                _gameDetail.value = UiState.Error(e.message ?: "Unknown Error")
            }
        }
    }

    fun toggleFavorite(game: Game) {
        viewModelScope.launch {
            val favorite = FavoriteGame(
                id = game.id,
                title = game.title,
                thumbnail = game.thumbnail,
                genre = game.genre,
                platform = game.platform
            )
            // Logic to check if exists and toggle
            // For simplicity, we can use a separate flow or check repository
        }
    }
    
    fun addFavorite(favorite: FavoriteGame) = viewModelScope.launch {
        repository.addFavorite(favorite)
    }
    
    fun removeFavorite(favorite: FavoriteGame) = viewModelScope.launch {
        repository.removeFavorite(favorite)
    }

    fun isFavorite(id: Int) = repository.isFavorite(id)

    sealed class UiState<out T> {
        object Loading : UiState<Nothing>()
        data class Success<T>(val data: T) : UiState<T>()
        data class Error(val message: String) : UiState<Nothing>()
    }
}

class GameViewModelFactory(private val repository: GameRepository) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(GameViewModel::class.java)) {
            @Suppress("UNCHECKED_CAST")
            return GameViewModel(repository) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class")
    }
}
