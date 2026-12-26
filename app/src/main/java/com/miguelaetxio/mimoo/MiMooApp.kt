package com.miguelaetxio.mimoo

import android.app.Application
import androidx.documentfile.provider.DocumentFile
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Constraints
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import com.miguelaetxio.mimoo.data.channels.ChannelCheckWorker
import com.miguelaetxio.mimoo.data.download.DownloadQueueManager
import com.miguelaetxio.mimoo.data.download.StorageManager
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import javax.inject.Inject

/**
 * Application class for MiMoo. Bootstraps Hilt, Chaquopy Python
 * runtime, and WorkManager with HiltWorkerFactory so that
 * @HiltWorker classes receive their injected dependencies.
 * ---
 * Clase Application de MiMoo. Arranca Hilt, el runtime Python de
 * Chaquopy y WorkManager con HiltWorkerFactory para que las clases
 * @HiltWorker reciban sus dependencias inyectadas.
 *
 * WorkManager initialisation pattern:
 * 1. The default WorkManagerInitializer ContentProvider is removed
 *    from the Manifest (tools:node="remove") to prevent auto-init
 *    before Hilt is ready.
 * 2. MiMooApp implements Configuration.Provider and returns a
 *    Configuration that uses HiltWorkerFactory.
 * WorkManager then picks up this configuration lazily on first use.
 */
@HiltAndroidApp
class MiMooApp : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var storageManager: StorageManager

    @Inject
    lateinit var downloadQueueManager: DownloadQueueManager

    // Vive tanto como el proceso -- solo se usa para el disparo puntual
    // de reconcileOrphanedDownloads() al arrancar, no para trabajo
    // continuo (eso sigue siendo responsabilidad de WorkManager).
    // ---
    // Lives as long as the process -- only used for the one-shot
    // reconcileOrphanedDownloads() trigger at startup, not for ongoing
    // work (that remains WorkManager's responsibility).
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        if (!Python.isStarted()) {
            Python.start(AndroidPlatform(this))
        }
        installCrashLogger()
        logPreviousExitReasons()
        // S039 (H15) -- índice de vídeos descargados, fuera del hilo principal.
        Thread { runCatching { com.miguelaetxio.mimoo.data.download.VideoFiles.warmUp(this) } }.start()

        // S038 -- log real 2026-12-04 19:24 (miMooutCast Pop, recién
        // abierta la app): los 4 intentos encontraron un enlace validado
        // de la semilla, pero el primer `resolveAudioStreamUrl()` tardó
        // 18,9 s (en caliente tarda 3-6 s) y el tope de 10 s lo cortó.
        // Se carga `resolver` (que importa yt-dlp) en segundo plano al
        // arrancar, para que el primer tema no pague esa carga.
        // ---
        // S038 -- preload the resolver module (imports yt-dlp) at
        // startup so the first stream resolution is not cold.
        appScope.launch {
            val started = System.currentTimeMillis()
            runCatching { Python.getInstance().getModule("resolver") }
                .onSuccess {
                    com.miguelaetxio.mimoo.data.playback.StreamingDebugLogger.log(
                        this@MiMooApp,
                        "yt-dlp precargado en ${System.currentTimeMillis() - started} ms",
                    )
                }
        }

        // Reencola al arrancar cualquier descarga QUEUED/DOWNLOADING
        // que se quedó huérfana (proceso muerto o WorkRequest
        // cancelado por el sistema antes de llegar a DONE/ERROR) --
        // bug real reportado por Miguel Ángel el 2026-07-03
        // reimportando Moon Safari: 4 de 10 pistas se quedaban "En
        // cola" para siempre sin avanzar y sin reintento manual
        // posible. Ver DownloadQueueManager.reconcileOrphanedDownloads().
        // ---
        // Re-enqueues at startup any QUEUED/DOWNLOADING download left
        // orphaned (process died or WorkRequest cancelled by the
        // system before reaching DONE/ERROR) -- real bug reported by
        // Miguel Ángel on 2026-07-03 while re-importing Moon Safari: 4
        // of 10 tracks stayed "En cola" forever, never progressing and
        // with no manual retry possible. See DownloadQueueManager.
        // reconcileOrphanedDownloads().
        appScope.launch {
            downloadQueueManager.reconcileOrphanedDownloads()
        }

        // H11 PASO 4 (S011) -- comprobación periódica de contenido
        // nuevo en canales suscritos, "como un guardado de podcast"
        // (petición explícita de Miguel Ángel). Periodicidad de
        // partida: una vez al día -- ver DOCS/ANNEX_H11.md, ajustable
        // si Miguel Ángel quiere otra cosa. ExistingPeriodicWorkPolicy.KEEP
        // para no reprogramar (y perder el ciclo en curso) en cada
        // arranque de la app, mismo criterio que WorkManager recomienda
        // para trabajo periódico registrado desde Application.onCreate().
        // Requiere red -- sin conexión no tiene sentido intentarlo.
        val channelCheckRequest = PeriodicWorkRequestBuilder<ChannelCheckWorker>(
            1, TimeUnit.DAYS,
        )
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
            )
            .build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "channel_check",
            ExistingPeriodicWorkPolicy.KEEP,
            channelCheckRequest,
        )
    }

    /**
     * DIAGNÓSTICO TEMPORAL — instalado para capturar el crash real al
     * entrar en Biblioteca reportado por Miguel Ángel (2026-07-03),
     * sin acceso a adb/logcat ni a "Crashes & ANRs" del sistema.
     * Mismo mecanismo que DownloadWorker.debug_error.txt: escribe el
     * stacktrace completo a crash_log.txt en la raíz de la carpeta SAF
     * elegida, y reenvía la excepción al handler por defecto del
     * sistema para no alterar el comportamiento normal de cierre tras
     * un crash. Candidato a retirar una vez diagnosticado el bug —
     * no es una herramienta de producción permanente.
     * ---
     * TEMPORARY DIAGNOSTIC — installed to capture the real crash on
     * entering Biblioteca reported by Miguel Ángel (2026-07-03),
     * without adb/logcat access or a working system "Crashes & ANRs"
     * screen. Same mechanism as DownloadWorker.debug_error.txt: writes
     * the full stacktrace to crash_log.txt at the root of the chosen
     * SAF folder, then forwards the exception to the system's default
     * handler so normal crash-close behaviour is unaffected. Candidate
     * for removal once the bug is diagnosed — not a permanent
     * production tool.
     */
    /**
     * S039 (H15) -- 26/12: la app se cerró de golpe en modo vídeo y
     * crash_log.txt no cambió (el manejador solo ve excepciones de
     * Java). Al arrancar se apunta en streaming_debug.txt por qué murió
     * el proceso las últimas veces (cierre nativo, ANR, falta de
     * memoria, cerrada por el usuario...), según Android.
     * ---
     * S039 (H15) -- log why the previous processes died (native crash,
     * ANR, low memory, user...), as reported by Android 11+.
     */
    private fun logPreviousExitReasons() {
        if (android.os.Build.VERSION.SDK_INT < 30) return
        try {
            val am = getSystemService(android.app.ActivityManager::class.java) ?: return
            val prefs = getSharedPreferences("exit_reasons", MODE_PRIVATE)
            val lastSeen = prefs.getLong("last_seen_ts", 0L)
            val infos = am.getHistoricalProcessExitReasons(packageName, 0, 5)
                .filter { it.timestamp > lastSeen && it.processName == packageName }
                .sortedBy { it.timestamp }
            val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
            for (info in infos) {
                val reason = when (info.reason) {
                    android.app.ApplicationExitInfo.REASON_CRASH -> "CIERRE POR ERROR (Java)"
                    android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "CIERRE POR ERROR NATIVO"
                    android.app.ApplicationExitInfo.REASON_ANR -> "ANR (app colgada)"
                    android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "falta de memoria"
                    android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "cerrada por el usuario"
                    android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "detenida por el usuario"
                    android.app.ApplicationExitInfo.REASON_SIGNALED -> "matada por señal ${info.status}"
                    android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "salida propia"
                    android.app.ApplicationExitInfo.REASON_OTHER -> "otro"
                    else -> "motivo ${info.reason}"
                }
                // ANR: la pila del hilo principal («"main"»), que es la que dice qué lo bloqueó.
                val trace = if (info.reason == android.app.ApplicationExitInfo.REASON_ANR) {
                    runCatching {
                        info.traceInputStream?.bufferedReader()?.useLines { lines ->
                            lines.dropWhile { !it.startsWith("\"main\"") }
                                .takeWhile { it.isNotBlank() }
                                .take(60)
                                .joinToString(" | ") { it.trim() }
                        }
                    }.getOrNull()
                } else {
                    null
                }
                com.miguelaetxio.mimoo.data.playback.StreamingDebugLogger.log(
                    this,
                    "proceso anterior terminó ${fmt.format(java.util.Date(info.timestamp))}: $reason -- " +
                        "${info.description ?: "sin descripción"} (pss=${info.pss / 1024} MB)" +
                        (trace?.let { " -- hilo principal: ${it.take(4000)}" } ?: ""),
                )
            }
            infos.maxOfOrNull { it.timestamp }?.let { prefs.edit().putLong("last_seen_ts", it).apply() }
        } catch (_: Exception) {
        }
    }

    private fun installCrashLogger() {
        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val rootUri = storageManager.getRootUri()
                if (rootUri != null) {
                    val rootDoc = DocumentFile.fromTreeUri(this, rootUri)
                    val logFile = rootDoc?.findFile("crash_log.txt")
                        ?: rootDoc?.createFile("text/plain", "crash_log.txt")
                    logFile?.let { doc ->
                        contentResolver.openOutputStream(doc.uri, "wt")?.use { out ->
                            out.write(
                                buildString {
                                    appendLine("timestamp   : ${System.currentTimeMillis()}")
                                    appendLine("thread      : ${thread.name}")
                                    appendLine("exception   : ${throwable::class.java.name}")
                                    appendLine("message     : ${throwable.message}")
                                    appendLine("--- stacktrace ---")
                                    appendLine(throwable.stackTraceToString())
                                }.toByteArray()
                            )
                        }
                    }
                }
            } catch (_: Exception) {
                // Si ni siquiera esto funciona, no hay nada más que
                // hacer aquí — no debe impedir el cierre normal.
            }
            defaultHandler?.uncaughtException(thread, throwable)
        }
    }

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()
}
