package com.miguelaetxio.mimoo.data.download

import android.content.Context
import androidx.work.Data
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.miguelaetxio.mimoo.data.local.entity.DownloadStatus
import com.miguelaetxio.mimoo.data.local.entity.SearchResultTrack
import com.miguelaetxio.mimoo.data.local.repository.SearchResultTrackRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Singleton that enqueues and cancels audio download jobs via
 * WorkManager. Each download is a OneTimeWorkRequest tagged with
 * the youtubeId so it can be cancelled individually.
 * ---
 * Singleton que encola y cancela trabajos de descarga de audio via
 * WorkManager. Cada descarga es un OneTimeWorkRequest etiquetado con
 * el youtubeId para poder cancelarla individualmente.
 */
@Singleton
class DownloadQueueManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: SearchResultTrackRepository,
) {

    private val workManager = WorkManager.getInstance(context)

    /**
     * Enqueues a download job for the given YouTube video.
     * DownloadWorker resolves the output path internally via SAF.
     * Marca la pista como QUEUED en Room antes de encolar el
     * OneTimeWorkRequest — único punto de entrada real de toda
     * descarga pedida por el usuario (SearchScreen, AlbumSearchScreen,
     * ImportLinkScreen), así que es el sitio correcto para que la
     * pantalla "Descargas" pueda verla de inmediato, sin esperar a
     * que WorkManager arranque el Worker.
     * ---
     * Encola un trabajo de descarga para el video de YouTube indicado.
     * DownloadWorker resuelve la ruta de salida internamente via SAF.
     * Marca la pista como QUEUED en Room antes de encolar el
     * OneTimeWorkRequest — único punto de entrada real de toda
     * descarga pedida por el usuario (SearchScreen, AlbumSearchScreen,
     * ImportLinkScreen), así que es el sitio correcto para que la
     * pantalla "Descargas" pueda verla de inmediato, sin esperar a
     * que WorkManager arranque el Worker.
     *
     * @param youtubeId  11-char YouTube video ID.
     * @param title      Track title (used as filename by DownloadWorker).
     * @param artist     Artist/channel name (used as dir by DownloadWorker).
     * @param album      Album name (used as sub-dir by DownloadWorker), or
     *                   null for a sencillo — DownloadDirManager falls
     *                   back to "Sencillos" in that case, never before.
     * @param trackPosition Posición dentro del álbum (0-indexed), o null
     *                   si no se conoce (sencillos, pistas de Búsqueda).
     *                   Se antepone al nombre de archivo -- ver
     *                   DownloadWorker.KEY_TRACK_POSITION.
     */
    suspend fun enqueue(
        youtubeId: String,
        title: String,
        artist: String,
        album: String? = null,
        trackPosition: Int? = null,
    ) {
        // S025 -- antes era `repository.markQueued(youtubeId)`, un
        // UPDATE puro: si la pista no tenía fila en Room (Radio, H12,
        // enlaces compartidos) no actualizaba nada, en silencio, y toda
        // la descarga quedaba sin rastro. Ver
        // SearchResultTrackRepository.markQueuedEnsuringRow().
        repository.markQueuedEnsuringRow(
            youtubeId = youtubeId,
            title = title,
            artist = artist,
            album = album,
            trackPosition = trackPosition,
        )

        val inputData = Data.Builder()
            .putString(DownloadWorker.KEY_YOUTUBE_ID, youtubeId)
            .putString(DownloadWorker.KEY_TITLE, title)
            .putString(DownloadWorker.KEY_ARTIST, artist)
            .putString(DownloadWorker.KEY_ALBUM, album)
            .apply {
                if (trackPosition != null) {
                    putInt(DownloadWorker.KEY_TRACK_POSITION, trackPosition)
                }
            }
            .build()

        val request = OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(inputData)
            .addTag(youtubeId)
            .build()

        workManager.enqueue(request)
    }

    /**
     * Re-queues many already-known tracks whose file is gone: ONE Room
     * write (in chunks) and ONE WorkManager enqueue, instead of
     * [enqueue] per track. Looping [enqueue] thousands of times made the
     * app crash (S037, 3017 tracks).
     * ---
     * Reencola muchas pistas ya conocidas cuyo archivo ha desaparecido:
     * UNA escritura en Room (por trozos) y UN encolado en WorkManager,
     * en vez de [enqueue] por pista. Repetir [enqueue] miles de veces
     * hizo petar la app (S037, 3017 pistas).
     */
    /**
     * S039 (H15) -- opción «Audio y vídeo»: encola la descarga de la
     * pista de vídeo de [youtubeId] (ver VideoDownloadWorker). Si ya
     * está en cola o bajada, no hace nada.
     */
    fun enqueueVideo(youtubeId: String, title: String) {
        val request = OneTimeWorkRequestBuilder<VideoDownloadWorker>()
            .setInputData(
                Data.Builder()
                    .putString(VideoDownloadWorker.KEY_YOUTUBE_ID, youtubeId)
                    .putString(VideoDownloadWorker.KEY_TITLE, title)
                    .build()
            )
            .setConstraints(
                androidx.work.Constraints.Builder()
                    .setRequiredNetworkType(androidx.work.NetworkType.CONNECTED)
                    .build()
            )
            .addTag("video")
            .build()
        workManager.enqueueUniqueWork(
            VideoDownloadWorker.uniqueWorkName(youtubeId),
            androidx.work.ExistingWorkPolicy.KEEP,
            request,
        )
    }

    suspend fun enqueueMissingBatch(tracks: List<SearchResultTrack>) {
        if (tracks.isEmpty()) return
        repository.requeueMissingBatch(tracks.map { it.youtubeId })
        val requests = tracks.map { track ->
            val inputData = Data.Builder()
                .putString(DownloadWorker.KEY_YOUTUBE_ID, track.youtubeId)
                .putString(DownloadWorker.KEY_TITLE, track.title)
                .putString(DownloadWorker.KEY_ARTIST, track.artist ?: track.channelTitle)
                .putString(DownloadWorker.KEY_ALBUM, track.album)
                .apply {
                    track.trackPosition?.let { putInt(DownloadWorker.KEY_TRACK_POSITION, it) }
                }
                .build()
            OneTimeWorkRequestBuilder<DownloadWorker>()
                .setInputData(inputData)
                .addTag(track.youtubeId)
                .build()
        }
        workManager.enqueue(requests)
    }

    /**
     * Cancels any in-progress or pending download for the given video.
     * ---
     * Cancela cualquier descarga en curso o pendiente para el video dado.
     *
     * @param youtubeId  Tag used when the work request was enqueued.
     */
    fun cancelDownload(youtubeId: String) {
        workManager.cancelAllWorkByTag(youtubeId)
    }

    /**
     * Reencola cualquier pista QUEUED/DOWNLOADING en Room que no tenga
     * un WorkRequest real vivo en WorkManager (ENQUEUED o RUNNING).
     * Bug real reportado por Miguel Ángel (2026-07-03, verificación de
     * Moon Safari): sin esto, una fila que se queda huérfana -- el
     * proceso murió a mitad de descarga, o el sistema canceló el
     * WorkRequest -- se queda visible en "Descargas" para siempre, sin
     * avanzar ni pasar nunca a "Con error", y sin ningún botón de
     * reintentar (esa fila no está en la sección ERROR). No hace falta
     * tocar trackPosition/album al reencolar: enqueue() usa los
     * valores ya guardados en la fila, así que el orden de disco
     * (fix S003) se conserva igual que en un reintento manual.
     *
     * Llamar una sola vez al arrancar la app (ver MiMooApp.onCreate()).
     * ---
     * Re-enqueues any QUEUED/DOWNLOADING track in Room that has no
     * live WorkRequest (ENQUEUED or RUNNING) in WorkManager. Real bug
     * reported by Miguel Ángel (2026-07-03, Moon Safari verification):
     * without this, an orphaned row -- process died mid-download, or
     * the system cancelled the WorkRequest -- stays visible in
     * "Descargas" forever, never progressing and never moving to "Con
     * error" either (that row isn't in the ERROR section, so there's
     * no retry button for it). No need to touch trackPosition/album on
     * re-enqueue: enqueue() reads the values already stored in the
     * row, so disk order (S003 fix) is preserved just like on a manual
     * retry.
     *
     * Call once at app startup (see MiMooApp.onCreate()).
     */
    suspend fun reconcileOrphanedDownloads() {
        val active = repository.getActiveDownloadsOnce()
        if (active.isEmpty()) return

        for (track in active) {
            val hasLiveWork = withContext(Dispatchers.IO) {
                workManager.getWorkInfosByTag(track.youtubeId).get()
            }.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING }

            if (!hasLiveWork) {
                enqueue(
                    youtubeId = track.youtubeId,
                    title = track.title,
                    // S025 -- el canal no es el artista. Ver
                    // PlayerBarViewModel.downloadCurrentTrack().
                    artist = track.artist
                        ?: com.miguelaetxio.mimoo.util.SearchNormalizer.artistFromTitle(track.title)
                        ?: track.title,
                    album = track.album,
                )
            }
        }
    }

    /**
     * S082 -- petición explícita de Miguel Ángel: "cuando reconciliamos
     * una copia de Drive y tenemos descargas deberíamos limpiar las
     * descargas tb, pq lo que queremos es traer la copia de Drive."
     * Cancela toda descarga QUEUED/DOWNLOADING en curso (WorkManager +
     * Room) antes de aplicar una copia de Drive -- lo que interesa en
     * ese momento es la copia que va a llegar, no lo que ya estuviera
     * en cola de antes (que puede no encajar con lo que trae Drive, o
     * ser justo lo que se quiere descartar si se eligió "quedarme con
     * Drive"). Se resetea a PENDING en vez de dejarlas a medias --
     * `applyCloudWinsTargeted()`/`restoreFromCloud()` reencolan
     * después exactamente lo que haga falta según el sobre de Drive.
     */
    /**
     * S082/S083 -- petición explícita de Miguel Ángel: "cuando
     * reconciliamos una copia de Drive y tenemos descargas deberíamos
     * limpiar las descargas tb" -- y, tras verlo en uso real: "estas
     * son descargas fallidas, no las ha borrado al traer la copia de
     * drive". Causa real de ese hueco: la primera versión (S082) solo
     * miraba `getActiveDownloadsOnce()` (QUEUED/DOWNLOADING) -- las
     * que ya habían fallado del todo (ERROR) son un estado aparte, sin
     * cubrir. Ahora también se limpian esas -- lo que interesa al
     * traer una copia de Drive es partir de cero, sea cual sea el
     * estado en el que se quedaran las descargas de antes. Se
     * resetea a PENDING en vez de borrar la fila directamente --
     * `applyCloudWinsTargeted()`/`restoreFromCloud()`, que se llama
     * justo después, ya decide de verdad qué filas sobreviven según
     * el sobre de Drive (borra las que no estén en él).
     */
    suspend fun cancelAllDownloads() {
        val active = repository.getActiveDownloadsOnce()
        active.forEach { track ->
            workManager.cancelAllWorkByTag(track.youtubeId)
            repository.updateDownloadStatus(track.youtubeId, DownloadStatus.PENDING)
        }
        val failed = repository.getByStatus(DownloadStatus.ERROR).first()
        failed.forEach { track ->
            workManager.cancelAllWorkByTag(track.youtubeId)
            repository.updateDownloadStatus(track.youtubeId, DownloadStatus.PENDING)
        }
    }

    /**
     * S083 -- petición explícita de Miguel Ángel: botón "Borrar todas"
     * junto a "Reintentar todas" en la sección "Con error" de
     * Descargas. A diferencia de `cancelAllDownloads()` (pensado para
     * antes de traer una copia de Drive, deja las filas en PENDING
     * para que la reconciliación decida su suerte), esto es una acción
     * manual y definitiva: borra la fila entera de Room, no solo el
     * estado. No hay archivo que borrar (una fila ERROR nunca llegó a
     * tener uno) -- ver `LibraryViewModel.deleteTrack()` para el caso
     * de una pista DONE con archivo real, que sí necesita ese paso.
     */
    suspend fun deleteAllFailedDownloads() {
        val failed = repository.getByStatus(DownloadStatus.ERROR).first()
        failed.forEach { track ->
            workManager.cancelAllWorkByTag(track.youtubeId)
            repository.delete(track)
        }
    }
}

