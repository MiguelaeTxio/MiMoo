package com.miguelaetxio.mimoo.data.download

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * S039 (H15) -- vídeos descargados con la opción «Audio y vídeo»
 * (Miguel Ángel, 26/12). Solo la pista de vídeo (hasta la calidad de
 * Ajustes), en la carpeta privada de la app, un archivo por id de
 * YouTube: el audio sigue siendo el .opus de la biblioteca y ExoPlayer
 * junta los dos.
 *
 * ANR del 26/12 22:21: ExoPlayer crea las fuentes de TODA la cola en el
 * hilo principal al cambiar de modo (690 pistas), y cada una listaba la
 * carpeta de vídeos en disco. Ahora la carpeta se lee una sola vez y se
 * consulta un índice en memoria; VideoDownloadWorker lo actualiza.
 * ---
 * S039 (H15) -- downloaded video-only tracks, one file per YouTube id.
 * The folder is listed once and kept as an in-memory index (the player
 * builds every queue item's source on the main thread).
 */
object VideoFiles {

    @Volatile
    private var index: ConcurrentHashMap<String, File>? = null

    fun dir(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "videos").apply { mkdirs() }

    private fun isComplete(f: File) =
        f.isFile && !f.name.endsWith(".part") && !f.name.endsWith(".ytdl") && f.length() > 0

    private fun index(context: Context): ConcurrentHashMap<String, File> {
        index?.let { return it }
        synchronized(this) {
            index?.let { return it }
            val map = ConcurrentHashMap<String, File>()
            dir(context).listFiles()?.filter(::isComplete)?.forEach { f ->
                map[f.name.substringBefore('.')] = f
            }
            index = map
            return map
        }
    }

    /** Lee la carpeta en segundo plano al arrancar, para no hacerlo en el hilo principal. */
    fun warmUp(context: Context) {
        index(context)
    }

    /** Archivo de vídeo terminado de [youtubeId], o `null` si no está bajado. Sin E/S tras la primera vez. */
    fun find(context: Context, youtubeId: String): File? =
        index(context)[youtubeId]?.takeIf { it.exists() }

    /** VideoDownloadWorker, al terminar una descarga. */
    fun register(context: Context, youtubeId: String, file: File) {
        if (isComplete(file)) index(context)[youtubeId] = file
    }
}
