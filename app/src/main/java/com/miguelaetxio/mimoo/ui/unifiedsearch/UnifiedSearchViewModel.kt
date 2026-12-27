package com.miguelaetxio.mimoo.ui.unifiedsearch

import android.app.Activity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.miguelaetxio.mimoo.data.backup.AutoSyncPusher
import com.miguelaetxio.mimoo.data.backup.MutationOutcome
import com.miguelaetxio.mimoo.data.local.repository.ChannelSubscriptionRepository
import com.miguelaetxio.mimoo.data.remote.AlbumCandidate
import com.miguelaetxio.mimoo.data.remote.AlbumMatchRepository
import com.miguelaetxio.mimoo.data.remote.ArtistDirectoryRepository
import com.miguelaetxio.mimoo.data.remote.ExternalLinkResolver
import com.miguelaetxio.mimoo.data.remote.SearchResultType
import com.miguelaetxio.mimoo.data.remote.dto.MusicBrainzArtistSummary
import com.miguelaetxio.mimoo.data.remote.dto.SearchTypeResult
import com.miguelaetxio.mimoo.data.remote.dto.TrackDto
import com.miguelaetxio.mimoo.util.YoutubeTitleCleaner
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Tipo de resultado para restringir la VISTA (S018, rediseño de la
 * búsqueda unificada): "lanza la búsqueda, presenta unos resultados,
 * toco álbum, restringe la búsqueda a los álbumes" -- las cinco
 * fuentes siguen buscando TODAS en paralelo en search() (sin
 * cambios), esto solo decide qué secciones se pintan en pantalla.
 * ---
 * Result type to restrict the VIEW (S018, unified search redesign):
 * "run the search, show results, tap album, restrict the view to
 * albums" -- all five sources still search in parallel in search()
 * (unchanged), this only decides which sections get painted on
 * screen.
 */
enum class SearchResultKind { SONG, ALBUM, ARTIST, PLAYLIST, CHANNEL }

data class UnifiedSearchUiState(
    val query: String = "",
    val isSearching: Boolean = false,
    val hasSearched: Boolean = false,
    val errorMessage: String? = null,
    val songs: List<TrackDto> = emptyList(),
    val albums: List<AlbumCandidate> = emptyList(),
    val artists: List<MusicBrainzArtistSummary> = emptyList(),
    val playlists: List<SearchTypeResult> = emptyList(),
    val channels: List<SearchTypeResult> = emptyList(),
    val syncBlockedMessage: String? = null,
    // S039 -- los temas siguen llegando por tandas tras pintar los primeros.
    val songsLoadingMore: Boolean = false,
    // null = sin restringir, se ven las cinco secciones (S018).
    val activeFilter: SearchResultKind? = null,
) {
    val isEmpty: Boolean
        get() = songs.isEmpty() && albums.isEmpty() && artists.isEmpty() &&
            playlists.isEmpty() && channels.isEmpty()
}

/**
 * ViewModel de la búsqueda unificada (H12, bloque 5, S018): sustituye
 * a SearchScreen (H01) y AlbumSearchScreen (H05) como único punto de
 * entrada de búsqueda del catálogo online. Una sola query se reparte
 * a las fuentes que ya existían -- YouTube vía ExternalLinkResolver
 * (sencillos, listas, canales) y MusicBrainz vía AlbumMatchRepository/
 * ArtistDirectoryRepository (álbumes, artistas) -- en paralelo, cada
 * una con su propio try/catch para que el fallo de una fuente no
 * tumbe las demás (una búsqueda filtrada de listas/canales es zona
 * menos estable de yt-dlp, ver ExternalLinkResolver.searchByType()).
 *
 * Cambio deliberado respecto al SearchViewModel antiguo: los
 * resultados de tipo canción ya NO se cachean en search_result_tracks
 * en el momento de buscar -- solo se muestran como TrackDto. La
 * pantalla nueva (SongScreen) resuelve la pista otra vez al entrar,
 * así que cachear aquí sería un efecto secundario innecesario en cada
 * tecleo de búsqueda (a diferencia de H01 original, donde el propio
 * resultado de búsqueda YA era la fila reproducible/descargable).
 * ---
 * Unified search's ViewModel (H12, block 5, S018): replaces
 * SearchScreen (H01) and AlbumSearchScreen (H05) as the sole entry
 * point for catalog search. One query is distributed to the sources
 * that already existed -- YouTube via ExternalLinkResolver (singles,
 * playlists, channels) and MusicBrainz via AlbumMatchRepository/
 * ArtistDirectoryRepository (albums, artists) -- in parallel, each
 * with its own try/catch so one source's failure doesn't take down
 * the rest (type-filtered playlist/channel search is a less stable
 * area of yt-dlp, see ExternalLinkResolver.searchByType()).
 *
 * Deliberate change from the old SearchViewModel: song results are no
 * longer cached into search_result_tracks at search time -- they're
 * only shown as TrackDto. The new screen (SongScreen) resolves the
 * track again on entry, so caching here would be an unneeded side
 * effect on every search keystroke (unlike original H01, where the
 * search result itself WAS the playable/downloadable row).
 */
@HiltViewModel
class UnifiedSearchViewModel @Inject constructor(
    private val externalLinkResolver: ExternalLinkResolver,
    private val albumMatchRepository: AlbumMatchRepository,
    private val artistDirectoryRepository: ArtistDirectoryRepository,
    private val channelSubscriptionRepository: ChannelSubscriptionRepository,
    private val autoSyncPusher: AutoSyncPusher,
    private val uiPreferencesManager: com.miguelaetxio.mimoo.data.access.UiPreferencesManager,
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context,
) : ViewModel() {

    /** S039 -- búsquedas recientes, se muestran con el campo vacío o antes de buscar. */
    val searchHistory: StateFlow<List<String>> = uiPreferencesManager.searchHistory

    private var searchJob: kotlinx.coroutines.Job? = null

    // S039 -- la búsqueda de temas corre en Python y no se cancela con
    // la corrutina: cada búsqueda nueva sube el número y la anterior se
    // corta en su siguiente tanda.
    @Volatile private var searchGeneration = 0

    private val _uiState = MutableStateFlow(UnifiedSearchUiState())
    val uiState: StateFlow<UnifiedSearchUiState> = _uiState.asStateFlow()

    /** Mismo patrón que SearchViewModel.subscribedChannelIds (H11, S011). */
    val subscribedChannelIds: StateFlow<List<String>> =
        channelSubscriptionRepository.getAllChannelIds()
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun onQueryChange(query: String) {
        _uiState.value = _uiState.value.copy(query = query)
    }

    /** Toggle: tocar el chip ya activo lo desactiva (vuelve a ver las cinco secciones). */
    fun setFilter(kind: SearchResultKind) {
        val current = _uiState.value.activeFilter
        _uiState.value = _uiState.value.copy(activeFilter = if (current == kind) null else kind)
    }

    fun searchFromHistory(query: String) {
        _uiState.value = _uiState.value.copy(query = query)
        search()
    }

    fun removeFromHistory(query: String) = uiPreferencesManager.removeSearchQuery(query)

    fun clearHistory() = uiPreferencesManager.clearSearchHistory()

    /**
     * S039 -- antes se esperaba a las cinco fuentes y, en temas, a que
     * ytsearchall: paginara hasta el final de YouTube antes de pintar
     * nada (de ahí que una búsqueda de mixes «tardara un siglo»). Ahora
     * cada sección aparece en cuanto su fuente responde, y los temas
     * llegan por tandas sin tope: los primeros en un par de segundos y
     * el resto se van añadiendo debajo.
     */
    fun search() {
        val query = _uiState.value.query.trim()
        if (query.isEmpty()) return
        uiPreferencesManager.addSearchQuery(query)

        searchJob?.cancel()
        val generation = ++searchGeneration
        val startedAt = System.currentTimeMillis()
        fun log(message: String) = com.miguelaetxio.mimoo.data.playback.StreamingDebugLogger.log(
            appContext,
            "búsqueda '$query': $message a los ${System.currentTimeMillis() - startedAt} ms",
        )
        _uiState.value = _uiState.value.copy(
            isSearching = true,
            hasSearched = true,
            errorMessage = null,
            songs = emptyList(),
            albums = emptyList(),
            artists = emptyList(),
            playlists = emptyList(),
            channels = emptyList(),
            songsLoadingMore = true,
        )
        searchJob = viewModelScope.launch {
            coroutineScope {
                launch {
                    val albums = searchAlbums(query)
                    if (generation != searchGeneration) return@launch
                    _uiState.value = _uiState.value.copy(albums = albums)
                    log("${albums.size} álbum(es)")
                }
                launch {
                    val artists = searchArtists(query)
                    if (generation != searchGeneration) return@launch
                    _uiState.value = _uiState.value.copy(artists = artists)
                    log("${artists.size} artista(s)")
                }
                launch {
                    val playlists = searchType(query, SearchResultType.PLAYLIST)
                    if (generation != searchGeneration) return@launch
                    _uiState.value = _uiState.value.copy(playlists = playlists)
                    log("${playlists.size} lista(s)")
                }
                launch {
                    val channels = searchType(query, SearchResultType.CHANNEL)
                    if (generation != searchGeneration) return@launch
                    _uiState.value = _uiState.value.copy(channels = channels)
                    log("${channels.size} canal(es)")
                }
                launch {
                    streamSongs(query, generation, ::log)
                    if (generation == searchGeneration) {
                        _uiState.value = _uiState.value.copy(songsLoadingMore = false)
                    }
                }
            }
            if (generation == searchGeneration) {
                _uiState.value = _uiState.value.copy(isSearching = false, songsLoadingMore = false)
                log("búsqueda terminada")
            }
        }
    }

    private suspend fun streamSongs(query: String, generation: Int, log: (String) -> Unit) {
        val seenKeys = mutableSetOf<String>()
        var first = true
        try {
            val total = externalLinkResolver.searchYoutubeStream(query) { batch ->
                if (generation != searchGeneration) return@searchYoutubeStream false
                val fresh = batch.mapNotNull { entry ->
                    val cleanedTitle = YoutubeTitleCleaner.clean(entry.title)
                    val key = com.miguelaetxio.mimoo.util.SearchNormalizer.songTitleKey(
                        cleanedTitle,
                        entry.channelTitle,
                    )
                    if (!seenKeys.add(key)) return@mapNotNull null
                    TrackDto(
                        youtubeId = entry.youtubeId,
                        title = cleanedTitle,
                        durationSeconds = entry.durationSeconds,
                        thumbnailUrl = entry.thumbnailUrl,
                        channelTitle = entry.channelTitle,
                    )
                }
                synchronized(this) {
                    val current = _uiState.value
                    _uiState.value = current.copy(songs = current.songs + fresh)
                }
                if (first) {
                    first = false
                    log("primeros ${fresh.size} tema(s)")
                }
                true
            }
            log("$total resultado(s) de temas de YouTube")
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log("temas FALLÓ (${e.javaClass.simpleName}: ${e.message?.take(200)})")
        }
    }

    private suspend fun searchAlbums(query: String): List<AlbumCandidate> =
        try {
            // S061 -- mismo motivo que searchSongs() de arriba.
            albumMatchRepository.searchAlbumCandidates(artist = null, album = query).take(25)
        } catch (e: Exception) {
            emptyList()
        }

    private suspend fun searchArtists(query: String): List<MusicBrainzArtistSummary> =
        try {
            artistDirectoryRepository.searchArtistsByQuery(query)
        } catch (e: Exception) {
            emptyList()
        }

    private suspend fun searchType(query: String, type: SearchResultType): List<SearchTypeResult> =
        try {
            // S061 -- mismo motivo que searchSongs() de arriba; sube el
            // límite por defecto de searchByType() (15 -> 25) solo
            // para esta llamada, sin tocar otros llamantes de
            // ExternalLinkResolver.searchByType() que pudiera haber.
            //
            // S084 -- crash real (IllegalArgumentException: "Key
            // 'playlist-X' was already used"): YouTube puede devolver
            // la misma playlist/canal repetida dentro de los mismos
            // resultados de búsqueda (a diferencia de las pistas
            // dentro de una lista, aquí un duplicado nunca es
            // legítimo -- es la MISMA playlist, no una repetición a
            // propósito). La LazyColumn de UnifiedSearchScreen usa
            // "playlist-${it.id}" como key, y Compose exige claves
            // únicas -- se deduplica por id antes de devolver la
            // lista, quedándose con la primera aparición de cada una.
            externalLinkResolver.searchByType(query, type, limit = 25)
                .distinctBy { it.id }
        } catch (e: Exception) {
            emptyList()
        }

    /** Mismo patrón que SearchViewModel.toggleChannelSubscription() (H07 PARTE 1, S015). */
    fun toggleChannelSubscription(activity: Activity, result: SearchTypeResult) {
        viewModelScope.launch {
            val outcome = autoSyncPusher.executeIfConnected(activity) {
                channelSubscriptionRepository.toggle(result)
            }
            if (outcome is MutationOutcome.NoConnection) {
                _uiState.value = _uiState.value.copy(
                    syncBlockedMessage = "Sin conexión: no se puede cambiar la suscripción ahora mismo.",
                )
            }
        }
    }

    fun dismissSyncBlockedMessage() {
        _uiState.value = _uiState.value.copy(syncBlockedMessage = null)
    }

    override fun onCleared() {
        searchGeneration++
        super.onCleared()
    }
}
