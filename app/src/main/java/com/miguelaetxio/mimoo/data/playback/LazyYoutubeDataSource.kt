package com.miguelaetxio.mimoo.data.playback

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy

/**
 * S039 -- lazy audio resolution (H15 roadmap, point 1). Builds the
 * player's media source factory: a `mimoo-yt://{id}` item is resolved
 * with yt-dlp only when ExoPlayer opens it (the playing track and,
 * near its end, the next one), never when it is queued. Any other URI
 * (local file, already resolved URL, radio station) goes through
 * untouched. A failed resolution is not retried: the player skips the
 * track (see `PlayerManager.onPlayerError()`).
 * ---
 * S039 -- resolución perezosa del audio (hoja de ruta de H15, punto
 * 1). Construye la fábrica de fuentes del reproductor: una pista
 * `mimoo-yt://{id}` se resuelve con yt-dlp solo cuando ExoPlayer la
 * abre (el tema que suena y, cerca de su final, el siguiente), nunca
 * al encolarla. Cualquier otra URI (archivo local, URL ya resuelta,
 * emisora) pasa sin tocar. Una resolución fallida no se reintenta: el
 * reproductor salta el tema (ver `PlayerManager.onPlayerError()`).
 */
@OptIn(UnstableApi::class)
object LazyYoutubeDataSource {

    /**
     * Media source factory with lazy YouTube resolution.
     * ---
     * Fábrica de fuentes con resolución perezosa de YouTube.
     */
    fun mediaSourceFactory(
        context: Context,
        streamResolver: StreamResolver,
    ): MediaSource.Factory {
        val resolver = object : ResolvingDataSource.Resolver {
            override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
                val uri = dataSpec.uri.toString()
                // S039 (H15) -- pista de vídeo del modo vídeo.
                StreamResolver.youtubeIdOfVideoLazyUri(uri)?.let { videoId ->
                    return dataSpec.withUri(Uri.parse(streamResolver.resolveVideoLazyBlocking(videoId)))
                }
                val id = StreamResolver.youtubeIdOfLazyUri(uri)
                    ?: return dataSpec
                val url = streamResolver.resolveLazyBlocking(id)
                return dataSpec.withUri(Uri.parse(url))
            }
        }
        val base = DefaultMediaSourceFactory(
            ResolvingDataSource.Factory(DefaultDataSource.Factory(context), resolver),
        ).setLoadErrorHandlingPolicy(NoRetryOnLazyFailurePolicy())
        return VideoModeMediaSourceFactory(base, streamResolver)
    }

    /** S039 (H15) -- marca en `customCacheKey` de las pistas en modo vídeo. */
    const val VIDEO_MODE_CACHE_KEY = "mimoo-video-mode"

    /**
     * S039 (H15) -- modo vídeo (selector Audio | Vídeo, Miguel Ángel
     * 26/12). Una pista de YouTube marcada con [VIDEO_MODE_CACHE_KEY]
     * se monta como audio + vídeo (MergingMediaSource); el resto, igual
     * que siempre. La marca está en la configuración local del
     * MediaItem, así que cambiar de modo obliga a ExoPlayer a rehacer la
     * fuente de la pista.
     * ---
     * S039 (H15) -- video mode: YouTube items tagged with the video
     * cache key are built as audio + video merged sources.
     */
    private class VideoModeMediaSourceFactory(
        private val delegate: DefaultMediaSourceFactory,
        private val streamResolver: StreamResolver,
    ) : MediaSource.Factory by delegate {
        override fun createMediaSource(mediaItem: androidx.media3.common.MediaItem): MediaSource {
            val local = mediaItem.localConfiguration
            val youtubeId = if (local?.customCacheKey == VIDEO_MODE_CACHE_KEY) {
                mediaItem.mediaId.takeIf { it.isNotBlank() && it != androidx.media3.common.MediaItem.DEFAULT_MEDIA_ID }
            } else {
                null
            }
            if (youtubeId == null) return delegate.createMediaSource(mediaItem)
            streamResolver.markVideoWanted(youtubeId)
            val audio = delegate.createMediaSource(mediaItem)
            val video = delegate.createMediaSource(
                androidx.media3.common.MediaItem.Builder()
                    .setUri(StreamResolver.videoLazyUri(youtubeId))
                    .setMediaId(youtubeId + "#video")
                    .build()
            )
            return androidx.media3.exoplayer.source.MergingMediaSource(
                /* adjustPeriodTimeOffsets = */ true,
                /* clipDurations = */ true,
                audio, video,
            )
        }
    }

    /**
     * Default policy, except that a lazy resolution failure (broken
     * video, YouTube limit) is never retried: retrying would call
     * yt-dlp again for nothing.
     * ---
     * Política por defecto, salvo que un fallo de resolución perezosa
     * (vídeo roto, límite de YouTube) no se reintenta nunca: volver a
     * intentarlo llamaría a yt-dlp otra vez para nada.
     */
    private class NoRetryOnLazyFailurePolicy : DefaultLoadErrorHandlingPolicy() {
        override fun getRetryDelayMsFor(
            loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo,
        ): Long {
            var cause: Throwable? = loadErrorInfo.exception
            while (cause != null) {
                if (cause is LazyStreamResolutionException) return C.TIME_UNSET
                cause = cause.cause
            }
            return super.getRetryDelayMsFor(loadErrorInfo)
        }
    }
}
