package com.miguelaetxio.mimoo.ui.importlink

import com.miguelaetxio.mimoo.ui.common.MiMooAlertDialog
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.BookmarkBorder
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import coil.compose.SubcomposeAsyncImage
import com.miguelaetxio.mimoo.data.remote.dto.ExternalLinkTrack
import com.miguelaetxio.mimoo.ui.library.displayArtistName
import com.miguelaetxio.mimoo.ui.theme.glassChip

/**
 * Comparte un texto (un enlace, en nuestro caso) vía el selector
 * nativo de Android -- WhatsApp incluido. Petición explícita de
 * Miguel Ángel (2026-07-04): poder pasarle a su pareja el enlace de un
 * álbum, o pedírselo ella a él, sin salir de MiMoo.
 * ---
 * Shares a text (a link, in our case) via Android's native share
 * sheet -- WhatsApp included. Explicit request from Miguel Ángel
 * (2026-07-04): being able to send his partner an album link, or have
 * her ask him for one, without leaving MiMoo.
 */
private fun shareText(context: Context, text: String) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(intent, null))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ImportLinkScreen(
    viewModel: ImportLinkViewModel = hiltViewModel(),
    onOpenDrawer: () -> Unit,
    onNavigateToLibrary: () -> Unit,
) {
    val uiState by viewModel.uiState.collectAsState()
    var showMetadataDialog by remember { mutableStateOf(false) }
    // S050 -- petición explícita de Miguel Ángel: al posicionarse en
    // el campo de enlace, inspeccionar el portapapeles y ofrecer la
    // opción de pegar desde él. Se comprueba SOLO al ganar el foco
    // (no en cada recomposición) -- leer el portapapeles en Android
    // 12+ dispara un aviso visual del sistema cada vez, así que se
    // hace lo mínimo posible. `clipboardSuggestion` es null cuando no
    // hay nada que ofrecer (portapapeles vacío, o ya coincide con lo
    // que hay escrito). Se oculta también en cuanto el usuario escribe
    // algo (ver onUrlChangeAndDismissClipboardSuggestion más abajo),
    // para no dejar una sugerencia obsoleta pegada a un campo que el
    // usuario ya está editando a mano.
    var clipboardSuggestion by remember { mutableStateOf<String?>(null) }
    val clipboardManager = LocalClipboardManager.current
    var metadataArtist by remember { mutableStateOf("") }
    var metadataAlbum by remember { mutableStateOf("") }
    val context = LocalContext.current

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Box(modifier = Modifier.glassChip(interactive = false)) {
                        Text("Importar enlace", modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                    }
                },
                navigationIcon = {
                    Box(modifier = Modifier.padding(4.dp).glassChip(shape = androidx.compose.foundation.shape.CircleShape)) {
                        IconButton(onClick = onOpenDrawer) {
                            Icon(Icons.Filled.Menu, contentDescription = "Menú")
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
        ) {
            Spacer(Modifier.height(8.dp))
            Text(
                "Pega un enlace de una playlist/álbum de YouTube o " +
                    "YouTube Music, o de un solo vídeo.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))

            OutlinedTextField(
                value = uiState.url,
                onValueChange = {
                    viewModel.onUrlChange(it)
                    clipboardSuggestion = null
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { focusState ->
                        if (focusState.isFocused) {
                            val clipped = clipboardManager.getText()?.text?.trim()
                            clipboardSuggestion = if (
                                !clipped.isNullOrBlank() && clipped != uiState.url
                            ) {
                                clipped
                            } else {
                                null
                            }
                        }
                    },
                label = { Text("Enlace de YouTube / YouTube Music") },
                leadingIcon = {
                    Icon(Icons.Filled.Link, contentDescription = null)
                },
                trailingIcon = {
                    // S049 -- petición explícita de Miguel Ángel: falta
                    // el aspa para borrar el enlace anterior y pegar
                    // uno nuevo. Va PRIMERO (a la izquierda del de
                    // compartir), mismo orden que cualquier campo de
                    // texto con "borrar" -- limpia TODO el estado
                    // (ver ImportLinkViewModel.clearUrl()), no solo el
                    // texto.
                    if (uiState.url.isNotBlank()) {
                        Row {
                            IconButton(onClick = {
                                viewModel.clearUrl()
                                clipboardSuggestion = null
                            }) {
                                Icon(Icons.Filled.Close, contentDescription = "Borrar enlace")
                            }
                            // Compartir el enlace pegado -- petición
                            // explícita de Miguel Ángel (2026-07-04),
                            // para poder pasárselo a su pareja por
                            // WhatsApp antes/después de importarlo.
                            // ---
                            // Share the pasted link -- explicit request
                            // from Miguel Ángel (2026-07-04), to send it
                            // to his partner via WhatsApp before/after
                            // importing it.
                            IconButton(onClick = { shareText(context, uiState.url) }) {
                                Icon(Icons.Filled.Share, contentDescription = "Compartir enlace")
                            }
                        }
                    }
                },
                singleLine = true,
            )

            // S050 -- chip de sugerencia "Pegar desde el portapapeles"
            // -- solo visible si hay algo distinto de lo ya escrito.
            // AssistChip con icono de pegar + una vista previa recortada
            // del contenido, para que quede claro qué se va a pegar
            // antes de tocarlo.
            clipboardSuggestion?.let { suggestion ->
                Spacer(Modifier.height(4.dp))
                AssistChip(
                    onClick = {
                        viewModel.onUrlChange(suggestion)
                        clipboardSuggestion = null
                    },
                    leadingIcon = {
                        Icon(
                            Icons.Filled.ContentPaste,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                    },
                    label = {
                        Text(
                            "Pegar: " + if (suggestion.length > 40) {
                                suggestion.take(40) + "…"
                            } else {
                                suggestion
                            },
                        )
                    },
                )
            }

            Spacer(Modifier.height(8.dp))
            Button(
                onClick = viewModel::resolveLink,
                enabled = uiState.url.isNotBlank() && !uiState.isResolving,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Ver contenido del enlace")
            }

            if (uiState.isResolving) {
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            uiState.errorMessage?.let { message ->
                Spacer(Modifier.height(8.dp))
                Text(
                    text = message,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(vertical = 8.dp),
                )
            }

            if (uiState.tracks.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (uiState.isPlaylist) {
                        LinkCoverThumbnail(
                            coverArtUrl = uiState.coverArtUrl,
                            fallbackThumbnailUrl = uiState.tracks.firstOrNull()?.thumbnailUrl,
                        )
                        Spacer(Modifier.width(12.dp))
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            uiState.resolvedTitle ?: "",
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            "${uiState.selectedYoutubeIds.size} de " +
                                "${uiState.tracks.size} seleccionadas" +
                                if (uiState.batchMode) " · ${uiState.linkCount} enlaces" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    // S039 -- guardar la lista o el mix sin descargarlo
                    // (sale en Listas → «Guardadas de YouTube»).
                    if (uiState.isPlaylist && !uiState.batchMode) {
                        IconButton(onClick = viewModel::toggleSavedList) {
                            Icon(
                                if (uiState.isSaved) {
                                    androidx.compose.material.icons.Icons.Filled.Bookmark
                                } else {
                                    androidx.compose.material.icons.Icons.Filled.BookmarkBorder
                                },
                                contentDescription = if (uiState.isSaved) "Quitar de guardadas" else "Guardar lista",
                            )
                        }
                    }
                }

                Spacer(Modifier.height(4.dp))
                Row(modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = viewModel::addAnotherLink,
                        enabled = !uiState.isResolving,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (uiState.batchMode) "Añadir otro más" else "Añadir otro enlace")
                    }
                    if (uiState.batchMode) {
                        Spacer(Modifier.width(8.dp))
                        TextButton(onClick = viewModel::resetAll) {
                            Text("Empezar de nuevo")
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                LazyColumn(modifier = Modifier.weight(1f)) {
                    items(uiState.tracks, key = { it.youtubeId }) { track ->
                        ExternalLinkTrackRow(
                            track = track,
                            checked = track.youtubeId in uiState.selectedYoutubeIds,
                            onToggle = { viewModel.toggleTrackSelected(track.youtubeId) },
                        )
                        HorizontalDivider()
                    }
                }

                if (uiState.isResolvingQueue) {
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                Spacer(Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = viewModel::playSelected,
                        enabled = uiState.selectedYoutubeIds.isNotEmpty() &&
                            !uiState.isResolvingQueue,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Filled.PlayArrow, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("Reproducir")
                    }
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = {
                            // Antes solo se mostraba el diálogo cuando
                            // needsArtistConfirmation() detectaba que
                            // YouTube no daba ningún nombre de artista
                            // -- petición explícita de Miguel Ángel
                            // (2026-07-05): "casi nunca viene bien" el
                            // nombre automático (canales como "Air
                            // french Band", "Canal IMAR", etc. sí
                            // tienen nombre, pero no es el que
                            // quieres), así que ahora se muestra
                            // SIEMPRE, sin esa condición.
                            // ---
                            // Previously the dialog only showed when
                            // needsArtistConfirmation() detected
                            // YouTube gave no artist name at all --
                            // explicit request from Miguel Ángel
                            // (2026-07-05): the automatic name is
                            // "almost never right" (channels like "Air
                            // french Band", "Canal IMAR", etc. DO have
                            // a name, just not the one you want), so it
                            // now ALWAYS shows, without that condition.
                            val (defArtist, defAlbum) = viewModel.defaultArtistAndAlbum()
                            metadataArtist = defArtist
                            metadataAlbum = defAlbum
                            showMetadataDialog = true
                        },
                        enabled = uiState.selectedYoutubeIds.isNotEmpty(),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Filled.Download, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text("Descargar (${uiState.selectedYoutubeIds.size})")
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }

    if (showMetadataDialog) {
        MiMooAlertDialog(
            onDismissRequest = { showMetadataDialog = false },
            title = { Text("Confirmar artista y álbum") },
            text = {
                Column {
                    Text(
                        "Revisa o corrige el artista y el álbum antes " +
                            "de descargar -- el nombre que trae YouTube " +
                            "no siempre es el que quieres. Se aplicarán " +
                            "a las ${uiState.selectedYoutubeIds.size} " +
                            "pistas seleccionadas.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(12.dp))
                    OutlinedTextField(
                        value = metadataArtist,
                        onValueChange = { metadataArtist = it },
                        label = { Text("Artista") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = metadataAlbum,
                        onValueChange = { metadataAlbum = it },
                        label = { Text("Álbum (vacío = Sencillos)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showMetadataDialog = false
                        viewModel.importSelected(
                            artistOverride = metadataArtist,
                            albumOverride = metadataAlbum,
                        )
                    },
                ) {
                    Text("Descargar")
                }
            },
            dismissButton = {
                TextButton(onClick = { showMetadataDialog = false }) {
                    Text("Cancelar")
                }
            },
        )
    }

    uiState.importedCount?.let { count ->
        MiMooAlertDialog(
            onDismissRequest = {},
            title = { Text("Importado") },
            text = {
                Text(
                    "$count pistas añadidas y descargándose. Se " +
                        "escucharán desde Biblioteca en cuanto terminen."
                )
            },
            confirmButton = {
                TextButton(onClick = viewModel::dismissImportedDialog) {
                    Text("Aceptar")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        viewModel.dismissImportedDialog()
                        onNavigateToLibrary()
                    },
                ) {
                    Text("Ver en Biblioteca")
                }
            },
        )
    }
}

/**
 * Same fallback chain as LibraryScreen.AlbumCoverThumbnail: MusicBrainz
 * + Cover Art Archive first, then the first track's own YouTube
 * thumbnail, then a generic album icon.
 * ---
 * Misma cadena de fallback que LibraryScreen.AlbumCoverThumbnail:
 * primero MusicBrainz + Cover Art Archive, luego la miniatura de
 * YouTube de la primera pista, luego un icono genérico de álbum.
 */
@Composable
private fun LinkCoverThumbnail(
    coverArtUrl: String?,
    fallbackThumbnailUrl: String?,
) {
    val size = 48.dp
    val shape = RoundedCornerShape(4.dp)

    if (coverArtUrl == null && fallbackThumbnailUrl == null) {
        Box(
            modifier = Modifier
                .size(size)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Filled.Album,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
        }
        return
    }

    SubcomposeAsyncImage(
        model = coverArtUrl ?: fallbackThumbnailUrl,
        contentDescription = "Carátula",
        modifier = Modifier.size(size).clip(shape),
        error = {
            if (coverArtUrl != null && fallbackThumbnailUrl != null) {
                SubcomposeAsyncImage(
                    model = fallbackThumbnailUrl,
                    contentDescription = "Carátula",
                    modifier = Modifier.size(size).clip(shape),
                    error = { LinkCoverThumbnail(null, null) },
                )
            } else {
                LinkCoverThumbnail(null, null)
            }
        },
    )
}

@Composable
private fun ExternalLinkTrackRow(
    track: ExternalLinkTrack,
    checked: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = checked, onCheckedChange = { onToggle() })
        Spacer(Modifier.width(4.dp))
        if (track.thumbnailUrl != null) {
            SubcomposeAsyncImage(
                model = track.thumbnailUrl,
                contentDescription = null,
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(4.dp)),
                error = {},
            )
            Spacer(Modifier.width(8.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(track.title, style = MaterialTheme.typography.bodyMedium)
            Text(
                text = listOfNotNull(
                    displayArtistName(track.channelTitle),
                    track.durationSeconds.takeIf { it > 0 }?.let { formatDuration(it) },
                ).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun formatDuration(totalSeconds: Int): String {
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "%d:%02d".format(minutes, seconds)
}
