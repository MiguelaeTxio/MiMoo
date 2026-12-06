package com.miguelaetxio.mimoo.data.remote

import android.content.Context
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.miguelaetxio.mimoo.data.download.StorageManager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Log de diagnóstico de H15 ("miMooutCast" -- Radio anclada a mano
 * por género/origen/década) a archivo -- mismo patrón exacto que
 * `RadioDebugLogger` (H08), `RadioBrowserDebugLogger` (H09),
 * `BackupDebugLogger` (H06) y `PopurriDebugLogger` (Favoritos).
 * Archivo separado a propósito ("mimooutcast_debug.txt"), para no
 * mezclar el diagnóstico de esta pantalla con el de la Radio
 * automática (`radio_relacionados_debug.txt`) -- aunque
 * `fetchSimpleManualCandidate()` reutilice piezas del motor de H08
 * (dictionario/MusicBrainz/biblioteca local), el punto de entrada, el
 * ancla y el criterio SIN CUPOS son completamente distintos.
 */
object MimooutcastDebugLogger {
    private const val FILE_NAME = "mimooutcast_debug.txt"
    // Mismo límite que RadioDebugLogger (S027): suficiente para varias
    // sesiones de miMooutCast sin volverse inmanejable.
    // S038 -- subido de 400 a 2000: con el relleno continuo de
    // miMooutCast, 400 líneas eran ~15 min y el arranque de la sesión
    // (justo donde falló el 04/12 a las 08:52) ya se había perdido al
    // subir los logs. 2000 líneas cubren ~1 h.
    // ---
    // S038 -- 400 lines lasted ~15 min; 2000 cover ~1 h.
    // S039 -- con la resolución perezosa el relleno ya no espera a
    // yt-dlp y escribe cientos de líneas por minuto: el log del 06/12
    // (2.000 líneas) empezaba a las 08:41:19 y había perdido el
    // arranque de Rock y su primer tema. 10.000 líneas (~2 MB).
    // ---
    // S039 -- lazy fill writes hundreds of lines a minute; 10000.
    private const val MAX_LINES = 10_000
    private const val LOGCAT_TAG = "MiMoo-miMooutCast"
    private const val TRIM_EVERY_WRITES = 200
    @Volatile private var writesSinceTrim = 0
    @Volatile private var cachedDoc: DocumentFile? = null
    @Volatile private var cachedRoot: android.net.Uri? = null

    // H15, S032 -- bug real de diagnóstico reportado por Miguel Ángel:
    // sin fecha en el timestamp, y con el archivo recortado a las
    // últimas MAX_LINES líneas sin importar el día, entradas de
    // sesiones de DÍAS DISTINTOS podían convivir en el mismo archivo
    // sin ninguna forma de distinguirlas -- llevó a diagnosticar como
    // "bug todavía vivo" lo que en realidad era una prueba de un día
    // anterior al arreglo. Aplicado a los siete logs de depuración de
    // la app por igual, no solo a este.
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.getDefault())

    fun log(context: Context, storageManager: StorageManager, line: String) {
        Log.d(LOGCAT_TAG, line)
        val stamped = "${timeFormat.format(Date())}  $line\n"
        try {
            val rootUri = storageManager.getRootUri()
            if (rootUri != null) {
                // S038 -- findFile() lista la carpeta raíz entera por SAF
                // en cada línea; el documento se cachea por raíz.
                // ---
                // S038 -- cache the log document per root.
                val cached = cachedDoc?.takeIf { cachedRoot == rootUri && it.exists() }
                val file = cached ?: run {
                    val rootDoc = DocumentFile.fromTreeUri(context, rootUri)
                    (rootDoc?.findFile(FILE_NAME) ?: rootDoc?.createFile("text/plain", FILE_NAME))
                        ?.also {
                            cachedDoc = it
                            cachedRoot = rootUri
                        }
                }
                file?.let { doc ->
                    // S038 -- log real 2026-12-04 10:10: el primer tema de
                    // Clásica se encontró a los 9,5 s, pero reescribir el
                    // archivo entero en cada línea (leer + escribir por
                    // SAF) sumó 1,4 s y el tope de 10 s lo cortó. Ahora
                    // se añade al final ("wa") y solo cada
                    // TRIM_EVERY_WRITES escrituras se recorta a las
                    // últimas MAX_LINES.
                    // ---
                    // S038 -- append per line; trim only every
                    // TRIM_EVERY_WRITES writes.
                    writesSinceTrim++
                    if (writesSinceTrim < TRIM_EVERY_WRITES) {
                        context.contentResolver.openOutputStream(doc.uri, "wa")?.use { out ->
                            out.write(stamped.toByteArray())
                        }
                    } else {
                        writesSinceTrim = 0
                        val existing = try {
                            context.contentResolver.openInputStream(doc.uri)
                                ?.bufferedReader()?.use { it.readText() }
                                ?: ""
                        } catch (e: Exception) {
                            ""
                        }
                        context.contentResolver.openOutputStream(doc.uri, "wt")?.use { out ->
                            val combined = (existing + stamped)
                                .lines()
                                .takeLast(MAX_LINES)
                                .joinToString("\n")
                            out.write(combined.toByteArray())
                        }
                    }
                }
            } else {
                File(context.filesDir, FILE_NAME).appendText(stamped)
            }
        } catch (e: Exception) {
            // Un fallo escribiendo el log de diagnóstico nunca debe
            // afectar al flujo real de miMooutCast.
        }
    }
}
