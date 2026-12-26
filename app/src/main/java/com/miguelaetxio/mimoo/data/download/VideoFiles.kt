package com.miguelaetxio.mimoo.data.download

import android.content.Context
import java.io.File

/**
 * S039 (H15) -- vídeos descargados con la opción «Audio y vídeo»
 * (Miguel Ángel, 26/12). Solo la pista de vídeo (hasta 720p), en la
 * carpeta privada de la app, un archivo por id de YouTube: el audio
 * sigue siendo el .opus de la biblioteca y ExoPlayer junta los dos.
 * ---
 * S039 (H15) -- downloaded video-only tracks, one file per YouTube id
 * in the app's private storage; audio stays in the library's .opus.
 */
object VideoFiles {

    fun dir(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "videos").apply { mkdirs() }

    /** Archivo de vídeo terminado de [youtubeId], o `null` si no está bajado. */
    fun find(context: Context, youtubeId: String): File? =
        dir(context).listFiles()?.firstOrNull { f ->
            f.isFile && f.name.startsWith("$youtubeId.") &&
                !f.name.endsWith(".part") && !f.name.endsWith(".ytdl") && f.length() > 0
        }
}
