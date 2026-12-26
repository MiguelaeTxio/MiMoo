package com.miguelaetxio.mimoo.data.download

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.miguelaetxio.mimoo.data.playback.StreamingDebugLogger
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * S039 (H15) -- descarga la pista de vídeo de un tema (opción «Audio y
 * vídeo» al descargar una lista). Comparte el límite de descargas
 * simultáneas con DownloadWorker. No toca la biblioteca de audio.
 * ---
 * S039 (H15) -- downloads a track's video stream only; shares the
 * concurrency limit with DownloadWorker; never touches the audio.
 */
@HiltWorker
class VideoDownloadWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val cookiesManager: CookiesManager,
    private val concurrencyLimiter: DownloadConcurrencyLimiter,
    // S039 (H15) -- calidad máxima del vídeo descargado (Ajustes).
    private val uiPreferencesManager: com.miguelaetxio.mimoo.data.access.UiPreferencesManager,
) : CoroutineWorker(appContext, workerParams) {

    companion object {
        const val KEY_YOUTUBE_ID = "youtube_id"
        const val KEY_TITLE = "title"

        fun uniqueWorkName(youtubeId: String) = "video-$youtubeId"
    }

    override suspend fun doWork(): Result {
        val youtubeId = inputData.getString(KEY_YOUTUBE_ID) ?: return Result.failure()
        val title = inputData.getString(KEY_TITLE).orEmpty()
        if (VideoFiles.find(applicationContext, youtubeId) != null) return Result.success()
        return concurrencyLimiter.semaphore.withPermit {
            withContext(Dispatchers.IO) {
                val started = System.currentTimeMillis()
                try {
                    val base = java.io.File(VideoFiles.dir(applicationContext), youtubeId).absolutePath
                    val path = com.chaquo.python.Python.getInstance().getModule("downloader")
                        .callAttr(
                            "download_video_only",
                            "https://youtu.be/$youtubeId",
                            base,
                            null,
                            cookiesManager.cookiesFilePathOrNull(),
                            uiPreferencesManager.videoDownloadMaxHeight.value,
                        )
                        .toString()
                    val size = java.io.File(path).length()
                    VideoFiles.register(applicationContext, youtubeId, java.io.File(path))
                    StreamingDebugLogger.log(
                        applicationContext,
                        "vídeo descargado '$title' ($youtubeId): ${size / (1024 * 1024)} MB en " +
                            "${(System.currentTimeMillis() - started) / 1000} s",
                    )
                    Result.success()
                } catch (e: Exception) {
                    StreamingDebugLogger.log(
                        applicationContext,
                        "vídeo NO descargado '$title' ($youtubeId) intento ${runAttemptCount + 1}: " +
                            "${e.javaClass.simpleName}: ${e.message?.take(300)}",
                    )
                    if (runAttemptCount < 2) Result.retry() else Result.failure()
                }
            }
        }
    }
}
