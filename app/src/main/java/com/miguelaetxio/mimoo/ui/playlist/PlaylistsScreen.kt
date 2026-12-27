package com.miguelaetxio.mimoo.ui.playlist

import com.miguelaetxio.mimoo.ui.common.MiMooAlertDialog
import android.app.Activity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.QueueMusic
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import coil.compose.SubcomposeAsyncImage
import com.miguelaetxio.mimoo.data.local.entity.Playlist
import com.miguelaetxio.mimoo.ui.common.SortControl
import com.miguelaetxio.mimoo.ui.theme.glassChip

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaylistsScreen(
    viewModel: PlaylistsViewModel = hiltViewModel(),
    onOpenDrawer: () -> Unit,
    onOpenPlaylist: (playlistId: Long) -> Unit,
    onOpenSavedYoutubeList: (url: String) -> Unit = {},
) {
    val uiState by viewModel.uiState.collectAsState()
    val activity = LocalContext.current as Activity
    var showCreateDialog by remember { mutableStateOf(false) }
    var playlistPendingRename by remember { mutableStateOf<Playlist?>(null) }
    var playlistPendingDelete by remember { mutableStateOf<Playlist?>(null) }
    var playlistPendingDownload by remember { mutableStateOf<Playlist?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }

    // H07 PARTE 1 -- aviso cuando crear/borrar se rechaza por falta de conexión.
    LaunchedEffect(uiState.syncBlockedMessage) {
        uiState.syncBlockedMessage?.let { message ->
            snackbarHostState.showSnackbar(message)
            viewModel.dismissSyncBlockedMessage()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Box(modifier = Modifier.glassChip(interactive = false)) {
                        Text(
                            "Listas de reproducción",
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                },
                navigationIcon = {
                    Box(modifier = Modifier.padding(4.dp).glassChip(shape = androidx.compose.foundation.shape.CircleShape)) {
                        IconButton(onClick = onOpenDrawer) {
                            Icon(Icons.Filled.Menu, contentDescription = "Menú")
                        }
                    }
                },
                actions = {
                    IconButton(onClick = { showCreateDialog = true }) {
                        Icon(Icons.Filled.Add, contentDescription = "Nueva lista")
                    }
                },
            )
        },
    ) { padding ->
        if (uiState.playlists.isEmpty() && uiState.savedYoutubeLists.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    "Todavía no tienes listas de reproducción.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
            ) {
                Spacer(Modifier.height(8.dp))

                // H08 PARTE 1 -- mismo patrón visual que "Filtrar
                // biblioteca" (LibraryScreen.kt). A diferencia de
                // Biblioteca, Playlists no tiene niveles de navegación
                // por capas, así que el filtro está siempre visible
                // mientras haya al menos una playlist creada. El
                // margen horizontal se aplica solo aquí (y en el
                // mensaje de "sin resultados"), no a la Column ni a
                // PlaylistRow, que ya trae su propio padding
                // horizontal de 16dp -- evita duplicar el margen.
                OutlinedTextField(
                    value = uiState.filterQuery,
                    onValueChange = viewModel::onFilterQueryChange,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    label = { Text("Filtrar listas") },
                    leadingIcon = {
                        Icon(Icons.Filled.Search, contentDescription = null)
                    },
                    singleLine = true,
                )
                Spacer(Modifier.height(8.dp))

                SortControl(
                    criterion = uiState.sortCriterion,
                    direction = uiState.sortDirection,
                    onCriterionChange = viewModel::setSortCriterion,
                    onToggleDirection = viewModel::toggleSortDirection,
                )

                if (uiState.filteredPlaylists.isEmpty() && uiState.filteredSavedYoutubeLists.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "Ninguna lista coincide con \"${uiState.filterQuery}\".",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else {
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        // S039 -- listas y mixes de YouTube guardados sin descargar.
                        if (uiState.filteredSavedYoutubeLists.isNotEmpty()) {
                            item(key = "saved-header") {
                                Text(
                                    "Guardadas de YouTube",
                                    style = MaterialTheme.typography.titleMedium,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                )
                            }
                            items(uiState.filteredSavedYoutubeLists, key = { "saved-${it.url}" }) { saved ->
                                SavedYoutubeListRow(
                                    saved = saved,
                                    onOpen = { onOpenSavedYoutubeList(saved.url) },
                                    onRemove = { viewModel.removeSavedYoutubeList(saved.url) },
                                )
                            }
                            if (uiState.filteredPlaylists.isNotEmpty()) {
                                item(key = "own-header") {
                                    Text(
                                        "Mis listas",
                                        style = MaterialTheme.typography.titleMedium,
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                    )
                                }
                            }
                        }
                        items(uiState.filteredPlaylists, key = { it.id }) { playlist ->
                            PlaylistRow(
                                playlist = playlist,
                                isFavorite = playlist.id in uiState.favoritePlaylistIds,
                                coverArt = uiState.coverArtByPlaylist[playlist.id],
                                isResolving = uiState.resolvingPlaylistId == playlist.id,
                                onOpen = { onOpenPlaylist(playlist.id) },
                                onPlay = { viewModel.playPlaylist(playlist.id) },
                                onPlayShuffled = { viewModel.playPlaylistShuffled(playlist.id) },
                                onToggleFavorite = { viewModel.toggleFavoritePlaylist(activity, playlist.id) },
                                onDownload = { playlistPendingDownload = playlist },
                                onRename = { playlistPendingRename = playlist },
                                onDelete = { playlistPendingDelete = playlist },
                            )
                        }
                    }
                }
            }
        }
    }

    // S039 (H15) -- descargar lista: solo audio (por defecto) o audio y vídeo.
    playlistPendingDownload?.let { playlist ->
        com.miguelaetxio.mimoo.ui.common.MiMooAlertDialog(
            onDismissRequest = { playlistPendingDownload = null },
            title = { Text("Descargar «${playlist.name}»") },
            text = {
                Text(
                    "«Audio y vídeo» baja además el vídeo de cada tema para verlo sin conexión, " +
                        "en la calidad elegida en Ajustes > Vídeo. Ocupa mucho más: a 720p, unos " +
                        "30-60 MB por tema."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.downloadPlaylist(playlist.id, playlist.name)
                    playlistPendingDownload = null
                }) { Text("Solo audio") }
            },
            dismissButton = {
                TextButton(onClick = {
                    viewModel.downloadPlaylist(playlist.id, playlist.name, withVideo = true)
                    playlistPendingDownload = null
                }) { Text("Audio y vídeo") }
            },
        )
    }

    if (showCreateDialog) {
        NamePlaylistDialog(
            title = "Nueva lista",
            initialName = "",
            onDismiss = { showCreateDialog = false },
            onConfirm = { name ->
                viewModel.createPlaylist(activity, name)
                showCreateDialog = false
            },
        )
    }

    playlistPendingRename?.let { playlist ->
        NamePlaylistDialog(
            title = "Renombrar lista",
            initialName = playlist.name,
            onDismiss = { playlistPendingRename = null },
            onConfirm = { name ->
                viewModel.renamePlaylist(playlist.id, name)
                playlistPendingRename = null
            },
        )
    }

    playlistPendingDelete?.let { playlist ->
        MiMooAlertDialog(
            onDismissRequest = { playlistPendingDelete = null },
            title = { Text("Borrar lista") },
            text = {
                Text(
                    "Se eliminará la lista \"${playlist.name}\". Las pistas " +
                        "en sí no se borran, solo dejan de estar en esta " +
                        "lista. Esta acción no se puede deshacer."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deletePlaylist(activity, playlist.id)
                    playlistPendingDelete = null
                }) {
                    Text("Borrar")
                }
            },
            dismissButton = {
                TextButton(onClick = { playlistPendingDelete = null }) {
                    Text("Cancelar")
                }
            },
        )
    }
}

@Composable
private fun PlaylistRow(
    playlist: Playlist,
    isFavorite: Boolean,
    coverArt: com.miguelaetxio.mimoo.data.local.dao.PlaylistCoverArt?,
    isResolving: Boolean,
    onOpen: () -> Unit,
    onPlay: () -> Unit,
    onPlayShuffled: () -> Unit,
    onToggleFavorite: () -> Unit,
    onDownload: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    // S062 -- mismo arreglo que álbumes (S052) y artistas (S058): con
    // play+aleatorio añadidos, son 5 iconos -- una sola fila junto al
    // nombre vuelve a apretar el texto. Dos filas: arriba
    // carátula+nombre a todo lo ancho, debajo los iconos alineados a
    // la derecha.
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .glassChip()
            .clickable(onClick = onOpen)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            PlaylistCoverThumbnail(coverArt?.coverArtUrl, coverArt?.thumbnailUrl)
            Spacer(Modifier.width(12.dp))
            Text(
                text = playlist.name,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // S062 -- petición explícita de Miguel Ángel: "no se puede
            // tocar una lista desde el listado de listas". Spinner
            // breve en vez del icono de play mientras se resuelve la
            // primera pista reproducible (arranque progresivo, ver
            // PlaylistRepository.playPlaylistById()) -- nunca la lista
            // entera, solo el tiempo de encontrar la primera pista que
            // suene.
            if (isResolving) {
                Box(modifier = Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp))
                }
            } else {
                IconButton(onClick = onPlay) {
                    Icon(Icons.Filled.PlayArrow, contentDescription = "Reproducir lista")
                }
                IconButton(onClick = onPlayShuffled) {
                    Icon(Icons.Filled.Shuffle, contentDescription = "Reproducir lista aleatoria")
                }
            }
            IconButton(onClick = onToggleFavorite) {
                Icon(
                    if (isFavorite) Icons.Filled.Star else Icons.Filled.StarBorder,
                    contentDescription = if (isFavorite) "Quitar de favoritos" else "Marcar como favorita",
                    tint = if (isFavorite) MaterialTheme.colorScheme.primary else LocalContentColor.current,
                )
            }
            IconButton(onClick = onDownload) {
                Icon(Icons.Filled.Download, contentDescription = "Descargar lista entera")
            }
            IconButton(onClick = onRename) {
                Icon(Icons.Filled.Edit, contentDescription = "Renombrar")
            }
            IconButton(onClick = onDelete) {
                Icon(
                    Icons.Filled.Delete,
                    contentDescription = "Borrar lista",
                    tint = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

/**
 * S057 -- petición explícita de Miguel Ángel: "Listas se quedan sin
 * carátula! O meter una o la carátula por defecto." Muestra la
 * carátula real (MusicBrainz+Cover Art Archive) del primer tema de la
 * lista si existe; si no, la miniatura de YouTube de ese tema; si
 * tampoco hay eso, un icono de nota musical genérico dentro de una
 * placa del mismo tamaño -- nunca deja el hueco vacío que reportó.
 */
@Composable
private fun PlaylistCoverThumbnail(coverArtUrl: String?, fallbackThumbnailUrl: String?) {
    val size = 44.dp
    val shape = RoundedCornerShape(6.dp)

    if (coverArtUrl == null && fallbackThumbnailUrl == null) {
        Box(
            modifier = Modifier
                .size(size)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.QueueMusic,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(size / 2),
            )
        }
        return
    }

    SubcomposeAsyncImage(
        model = coverArtUrl ?: fallbackThumbnailUrl,
        contentDescription = "Carátula de la lista",
        modifier = Modifier.size(size).clip(shape),
        error = {
            if (coverArtUrl != null && fallbackThumbnailUrl != null) {
                SubcomposeAsyncImage(
                    model = fallbackThumbnailUrl,
                    contentDescription = "Carátula de la lista",
                    modifier = Modifier.size(size).clip(shape),
                    error = { PlaylistCoverThumbnail(null, null) },
                )
            } else {
                PlaylistCoverThumbnail(null, null)
            }
        },
    )
}

@Composable
private fun NamePlaylistDialog(
    title: String,
    initialName: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var name by remember { mutableStateOf(initialName) }

    MiMooAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Nombre") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name) },
                enabled = name.isNotBlank(),
            ) {
                Text("Guardar")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar") }
        },
    )
}

@Composable
private fun SavedYoutubeListRow(
    saved: com.miguelaetxio.mimoo.data.local.entity.SavedYoutubeList,
    onOpen: () -> Unit,
    onRemove: () -> Unit,
) {
    var confirmRemove by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onOpen)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        coil.compose.AsyncImage(
            model = saved.thumbnailUrl,
            contentDescription = null,
            modifier = Modifier
                .size(48.dp)
                .clip(androidx.compose.foundation.shape.RoundedCornerShape(6.dp)),
            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(saved.title, style = MaterialTheme.typography.bodyLarge, maxLines = 2)
            Text(
                "${saved.trackCount} temas · YouTube",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IconButton(onClick = { confirmRemove = true }) {
            Icon(Icons.Filled.Delete, contentDescription = "Quitar de guardadas")
        }
    }
    if (confirmRemove) {
        com.miguelaetxio.mimoo.ui.common.MiMooAlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text("Quitar de guardadas") },
            text = { Text("«${saved.title}» deja de estar en tus listas guardadas de YouTube.") },
            confirmButton = {
                TextButton(onClick = { confirmRemove = false; onRemove() }) { Text("Quitar") }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemove = false }) { Text("Cancelar") }
            },
        )
    }
}
