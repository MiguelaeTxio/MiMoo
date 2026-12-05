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
                val id = StreamResolver.youtubeIdOfLazyUri(dataSpec.uri.toString())
                    ?: return dataSpec
                val url = streamResolver.resolveLazyBlocking(id)
                return dataSpec.withUri(Uri.parse(url))
            }
        }
        return DefaultMediaSourceFactory(
            ResolvingDataSource.Factory(DefaultDataSource.Factory(context), resolver),
        ).setLoadErrorHandlingPolicy(NoRetryOnLazyFailurePolicy())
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
