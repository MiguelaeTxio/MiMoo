package com.miguelaetxio.mimoo.ui.playlist

import android.app.Activity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.miguelaetxio.mimoo.data.backup.AutoSyncPusher
import com.miguelaetxio.mimoo.data.backup.isSyntheticLocalTrack
import com.miguelaetxio.mimoo.data.local.entity.Playlist
import com.miguelaetxio.mimoo.data.local.repository.FavoritePlaylistRepository
import com.miguelaetxio.mimoo.data.local.repository.PlaylistRepository
import com.miguelaetxio.mimoo.data.playback.PlayerManager
import com.miguelaetxio.mimoo.data.playback.StreamResolver
import com.miguelaetxio.mimoo.ui.common.SortCriterion
import com.miguelaetxio.mimoo.ui.common.SortDirection
import com.miguelaetxio.mimoo.ui.common.sortedByCriterion
import com.miguelaetxio.mimoo.util.SearchNormalizer
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

private val ALREADY_HANDLED_STATUSES = setOf(
    com.miguelaetxio.mimoo.data.local.entity.DownloadStatus.DONE,
    com.miguelaetxio.mimoo.data.local.entity.DownloadStatus.QUEUED,
    com.miguelaetxio.mimoo.data.local.entity.DownloadStatus.DOWNLOADING,
)

data class PlaylistsUiState(
    val playlists: List<Playlist> = emptyList(),
    // H08 PARTE 1 -- filteredPlaylists is a derived view consumed by
    // PlaylistsScreen.kt; playlists ALWAYS keeps the full list, same
    // pattern as Biblioteca (LibraryViewModel never replaces its base
    // list when filtering).
    // ---
    // H08 PARTE 1 -- filteredPlaylists es la vista derivada que
    // consume PlaylistsScreen.kt; playlists conserva SIEMPRE la lista
    // completa, mismo patrón que Biblioteca (LibraryViewModel no
    // sustituye su lista base al filtrar).
    val filterQuery: String = "",
    val filteredPlaylists: List<Playlist> = emptyList(),
    // H07 PARTE 1 -- aviso cuando una acción de crear/borrar se
    // rechaza por falta de conexión (regla de negocio de Miguel
    // Ángel, S008).
    val syncBlockedMessage: String? = null,
    // Sesión de diseño de Favoritos (2026-08-02): playlists propias marcadas como favoritas.
    val favoritePlaylistIds: Set<Long> = emptySet(),
    // H18 (S032) -- ordenación reutilizando Playlist.createdAt, ya existente, sin migración.
    val sortCriterion: SortCriterion = SortCriterion.ALPHABETICAL,
    val sortDirection: SortDirection = SortDirection.ASCENDING,
    // S057 -- carátula (o miniatura de YouTube) del primer tema de
    // cada lista, para no dejarlas con un icono genérico -- ver
    // PlaylistDao.getFirstTrackCoverArtPerPlaylist().
    val coverArtByPlaylist: Map<Long, com.miguelaetxio.mimoo.data.local.dao.PlaylistCoverArt> = emptyMap(),
    // S062 -- id de la lista que se está resolviendo ahora mismo desde
    // este listado (spinner breve por fila, ver playInternal()). null
    // cuando no hay ninguna en curso.
    val resolvingPlaylistId: Long? = null,
    // S039 -- listas y mixes de YouTube guardados sin descargar.
    val savedYoutubeLists: List<com.miguelaetxio.mimoo.data.local.entity.SavedYoutubeList> = emptyList(),
    val filteredSavedYoutubeLists: List<com.miguelaetxio.mimoo.data.local.entity.SavedYoutubeList> = emptyList(),
)

/**
 * ViewModel for the playlist listing screen (Hito 04): create,
 * rename, delete. Track membership/order and playback live in
 * PlaylistDetailViewModel, one level down.
 * ---
 * ViewModel de la pantalla de listado de playlists (Hito 04): crear,
 * renombrar, borrar. La pertenencia/orden de pistas y la reproducción
 * viven en PlaylistDetailViewModel, un nivel más abajo.
 */
@HiltViewModel
class PlaylistsViewModel @Inject constructor(
    private val repository: PlaylistRepository,
    private val favoritePlaylistRepository: FavoritePlaylistRepository,
    private val savedYoutubeListRepository: com.miguelaetxio.mimoo.data.local.repository.SavedYoutubeListRepository,
    private val autoSyncPusher: AutoSyncPusher,
    // S062 -- petición explícita de Miguel Ángel: "no se puede tocar
    // una lista desde el listado de listas". Hace falta PlayerManager/
    // StreamResolver para poder reproducir directamente desde aquí,
    // igual que ya hace PlaylistDetailViewModel.
    private val playerManager: PlayerManager,
    private val streamResolver: StreamResolver,
    // S037 (H04) -- "Descargar lista" from the playlists list.
    // ---
    // S037 (H04) -- "Descargar lista" desde el listado de listas.
    private val downloadQueueManager: com.miguelaetxio.mimoo.data.download.DownloadQueueManager,
    // S039 (H15) -- para saber qué vídeos están ya descargados.
    @dagger.hilt.android.qualifiers.ApplicationContext private val appContext: android.content.Context,
) : ViewModel() {

    private val _uiState = MutableStateFlow(PlaylistsUiState())
    val uiState: StateFlow<PlaylistsUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            repository.getAllPlaylists().collect { playlists ->
                _uiState.value = _uiState.value.copy(playlists = playlists)
                recompute()
            }
        }
        viewModelScope.launch {
            savedYoutubeListRepository.getAll().collect { saved ->
                _uiState.value = _uiState.value.copy(savedYoutubeLists = saved)
                recompute()
            }
        }
        viewModelScope.launch {
            favoritePlaylistRepository.getAll().collect { favorites ->
                _uiState.value = _uiState.value.copy(
                    favoritePlaylistIds = favorites.map { it.playlistId }.toSet(),
                )
            }
        }
        viewModelScope.launch {
            repository.getFirstTrackCoverArtPerPlaylist().collect { rows ->
                _uiState.value = _uiState.value.copy(
                    coverArtByPlaylist = rows.associateBy { it.playlistId },
                )
            }
        }
    }

    /**
     * Bug real (2026-08-02, ver comentario de
     * ArtistViewModel.toggleFavorite()): esta mutación tampoco pasaba
     * por AutoSyncPusher.
     */
    /**
     * S062 -- petición explícita de Miguel Ángel: "no se puede tocar
     * una lista desde el listado de listas" -- antes solo se podía
     * reproducir entrando primero al detalle de la lista.
     * `resolvingPlaylistId` refleja qué fila muestra el spinner
     * mientras se resuelve la primera pista reproducible (breve, ver
     * el arranque progresivo de PlaylistRepository.playPlaylistById(),
     * S062) -- no bloquea el resto de la pantalla.
     */
    fun playPlaylist(playlistId: Long) = playInternal(playlistId, shuffle = false)

    fun playPlaylistShuffled(playlistId: Long) = playInternal(playlistId, shuffle = true)

    private fun playInternal(playlistId: Long, shuffle: Boolean) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(resolvingPlaylistId = playlistId)
            repository.playPlaylistById(
                playlistId = playlistId,
                shuffle = shuffle,
                playerManager = playerManager,
                streamResolver = streamResolver,
            )
            _uiState.value = _uiState.value.copy(resolvingPlaylistId = null)
        }
    }

    /**
     * S037 (H04) -- queues for download every track of the list that is
     * not downloaded yet (explicit request from Miguel Ángel: a button
     * to download a whole list, for every list, in the playlists list
     * view). Tracks already downloaded, queued or downloading are
     * skipped; synthetic local rows have no YouTube video to fetch.
     * Uses the same DownloadQueueManager.enqueue() as every other
     * user-requested download.
     * ---
     * S037 (H04) -- encola para descarga todas las pistas de la lista
     * que aún no estén descargadas (petición explícita de Miguel Ángel:
     * un botón para descargar una lista entera, para todas las listas,
     * en el listado de listas). Se saltan las ya descargadas, en cola o
     * descargándose; las filas locales sintéticas no tienen vídeo de
     * YouTube que bajar. Usa el mismo DownloadQueueManager.enqueue()
     * que cualquier otra descarga pedida por el usuario.
     */
    fun downloadPlaylist(playlistId: Long, playlistName: String, withVideo: Boolean = false) {
        viewModelScope.launch {
            val allTracks = repository.getTracksForPlaylistOnce(playlistId)
            // S039 (H15) -- opción «Audio y vídeo» (Miguel Ángel, 26/12):
            // además del audio que falte, la pista de vídeo de TODOS los
            // temas de la lista, también los que ya tenían el audio.
            var videosQueued = 0
            if (withVideo) {
                allTracks.filter { !it.isSyntheticLocalTrack() }.forEach { track ->
                    if (com.miguelaetxio.mimoo.data.download.VideoFiles.find(appContext, track.youtubeId) == null) {
                        downloadQueueManager.enqueueVideo(track.youtubeId, track.title)
                        videosQueued++
                    }
                }
            }
            val pending = allTracks.filter { track ->
                track.downloadStatus !in ALREADY_HANDLED_STATUSES &&
                    !track.isSyntheticLocalTrack()
            }
            pending.forEach { track ->
                downloadQueueManager.enqueue(
                    youtubeId = track.youtubeId,
                    title = track.title,
                    artist = track.artist ?: track.channelTitle,
                    album = track.album,
                    trackPosition = track.trackPosition,
                )
            }
            _uiState.value = _uiState.value.copy(
                syncBlockedMessage = when {
                    withVideo && (pending.isNotEmpty() || videosQueued > 0) ->
                        "\"$playlistName\": ${pending.size} audio(s) y $videosQueued vídeo(s) puestos a descargar."
                    pending.isEmpty() && (!withVideo || videosQueued == 0) ->
                        "\"$playlistName\": no queda nada por descargar."
                    else -> "\"$playlistName\": ${pending.size} tema(s) puestos a descargar."
                },
            )
        }
    }

    fun toggleFavoritePlaylist(activity: Activity, playlistId: Long) {
        viewModelScope.launch {
            autoSyncPusher.executeIfConnected(activity) {
                favoritePlaylistRepository.toggle(playlistId)
            }
        }
    }

    fun createPlaylist(activity: Activity, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            val outcome = autoSyncPusher.executeIfConnected(activity) {
                repository.createPlaylist(trimmed)
            }
            if (outcome is com.miguelaetxio.mimoo.data.backup.MutationOutcome.NoConnection) {
                _uiState.value = _uiState.value.copy(
                    syncBlockedMessage = "Sin conexión: no se puede crear la lista ahora mismo."
                )
            }
        }
    }

    fun renamePlaylist(playlistId: Long, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch { repository.renamePlaylist(playlistId, trimmed) }
    }

    fun deletePlaylist(activity: Activity, playlistId: Long) {
        viewModelScope.launch {
            val outcome = autoSyncPusher.executeIfConnected(activity) {
                repository.deletePlaylist(playlistId)
            }
            if (outcome is com.miguelaetxio.mimoo.data.backup.MutationOutcome.NoConnection) {
                _uiState.value = _uiState.value.copy(
                    syncBlockedMessage = "Sin conexión: no se puede borrar la lista ahora mismo."
                )
            }
        }
    }

    /** Descarta el aviso de mutación bloqueada por falta de conexión (H07 PARTE 1). */
    fun dismissSyncBlockedMessage() {
        _uiState.value = _uiState.value.copy(syncBlockedMessage = null)
    }

    /**
     * H08 PARTE 1 -- text filter for the Playlists screen. Matches
     * accent- and case-insensitively via `SearchNormalizer` (fixes a
     * real gap found in the equivalent Biblioteca filter, which only
     * lowercased -- corrected there too, not just avoided here).
     * ---
     * H08 PARTE 1 -- filtro de texto de la pantalla de Playlists.
     * Coincide sin distinguir acentos ni mayúsculas vía
     * `SearchNormalizer` (corrige un hueco real encontrado en el
     * filtro equivalente de Biblioteca, que solo hacía lowercase --
     * corregido también allí, no solo evitado aquí).
     */
    fun onFilterQueryChange(query: String) {
        _uiState.value = _uiState.value.copy(filterQuery = query)
        recompute()
    }

    // --- Ordenación (H18, S032) ---

    fun setSortCriterion(criterion: SortCriterion) {
        _uiState.value = _uiState.value.copy(sortCriterion = criterion)
        recompute()
    }

    fun toggleSortDirection() {
        val next = if (_uiState.value.sortDirection == SortDirection.ASCENDING) {
            SortDirection.DESCENDING
        } else {
            SortDirection.ASCENDING
        }
        _uiState.value = _uiState.value.copy(sortDirection = next)
        recompute()
    }

    private fun recompute() {
        val query = SearchNormalizer.normalize(_uiState.value.filterQuery)
        val playlists = _uiState.value.playlists
        val filtered = if (query.isEmpty()) {
            playlists
        } else {
            playlists.filter { SearchNormalizer.normalize(it.name).contains(query) }
        }
        val sorted = sortedByCriterion(
            filtered, _uiState.value.sortCriterion, _uiState.value.sortDirection,
            nameOf = { it.name }, addedAtOf = { it.createdAt },
        )
        val saved = _uiState.value.savedYoutubeLists
        val savedFiltered = if (query.isEmpty()) saved
        else saved.filter { SearchNormalizer.normalize(it.title).contains(query) }
        _uiState.value = _uiState.value.copy(
            filteredPlaylists = sorted,
            filteredSavedYoutubeLists = savedFiltered,
        )
    }

    /** S039 -- quita una lista/mix de «Guardadas de YouTube». */
    fun removeSavedYoutubeList(url: String) {
        viewModelScope.launch { savedYoutubeListRepository.remove(url) }
    }
}
