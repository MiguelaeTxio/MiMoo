package com.miguelaetxio.mimoo.data.playback

import com.chaquo.python.Python
import com.miguelaetxio.mimoo.data.download.CookiesManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Raised when a lazy queue item could not get its audio stream URL.
 * Non-retryable: the player skips the track instead of retrying.
 * ---
 * Se lanza cuando una pista perezosa de la cola no consigue su URL de
 * audio. No se reintenta: el reproductor salta el tema.
 */
open class LazyStreamResolutionException(message: String, cause: Throwable? = null) :
    IOException(message, cause)

/**
 * YouTube rate-limited the yt-dlp session of this device. Nothing is
 * resolved until the block expires.
 * ---
 * YouTube ha limitado la sesión de yt-dlp del móvil. No se resuelve
 * nada hasta que caduque el bloqueo.
 */
class YoutubeRateLimitedException(message: String) : LazyStreamResolutionException(message)

/**
 * Resolves the direct audio stream URL of a YouTube video using the
 * embedded yt-dlp Python module (via Chaquopy), without downloading
 * the file. Runs on Dispatchers.IO since yt-dlp's extraction call is
 * blocking and network-bound.
 *
 * S039 -- lazy resolution: queue items may carry `mimoo-yt://{id}`
 * instead of a real stream URL; the player resolves them only when it
 * is about to load them (see `LazyYoutubeDataSource`). Successful
 * URLs are cached per video. A "rate-limited" answer from YouTube
 * blocks every resolution for `RATE_LIMIT_BLOCK_MS`.
 * ---
 * Resuelve la URL directa de stream de audio de un video de YouTube
 * usando el módulo Python embebido yt-dlp (vía Chaquopy), sin
 * descargar el archivo. Se ejecuta en Dispatchers.IO porque la
 * llamada de extracción de yt-dlp es bloqueante y depende de red.
 *
 * S039 -- resolución perezosa: las pistas de la cola pueden llevar
 * `mimoo-yt://{id}` en vez de la URL real; el reproductor las resuelve
 * solo cuando va a cargarlas (ver `LazyYoutubeDataSource`). Las URLs
 * buenas se guardan por vídeo. Un «rate-limited» de YouTube bloquea
 * toda resolución durante `RATE_LIMIT_BLOCK_MS`.
 */
@Singleton
class StreamResolver @Inject constructor(
    private val cookiesManager: CookiesManager,
    // S039 (H15) -- calidad máxima del vídeo en directo (Ajustes).
    private val uiPreferencesManager: com.miguelaetxio.mimoo.data.access.UiPreferencesManager,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
) {

    private data class CachedUrl(val url: String, val atMs: Long)

    private val urlCache = ConcurrentHashMap<String, CachedUrl>()
    private val resolutionCount = AtomicInteger(0)

    @Volatile
    private var rateLimitedUntilMs = 0L

    private val _rateLimited = MutableStateFlow(false)

    /**
     * True while YouTube's rate limit is in force.
     * ---
     * True mientras dura el límite de YouTube.
     */
    val rateLimited: StateFlow<Boolean> = _rateLimited

    /**
     * Whether resolutions are currently blocked by YouTube's limit.
     * ---
     * Si las resoluciones están bloqueadas por el límite de YouTube.
     */
    fun isRateLimited(): Boolean {
        val limited = System.currentTimeMillis() < rateLimitedUntilMs
        if (!limited && _rateLimited.value) _rateLimited.value = false
        return limited
    }

    /**
     * Forgets the cached URL of a video (expired URL, HTTP 403).
     * ---
     * Olvida la URL guardada de un vídeo (URL caducada, HTTP 403).
     */
    fun invalidate(youtubeId: String) {
        urlCache.remove(youtubeId)
        videoUrlCache.remove(youtubeId)
    }

    // ---------------------------------------------------------------
    // S039 (H15) -- modo vídeo (Miguel Ángel, 26/12): selector
    // Audio | Vídeo del reproductor. El vídeo (hasta 720p) se pide
    // aparte del audio y ExoPlayer los junta (MergingMediaSource).
    // ---
    // S039 (H15) -- video mode: the video stream (up to 720p) is
    // resolved alongside the audio and merged by ExoPlayer.
    // ---------------------------------------------------------------

    private val videoUrlCache = ConcurrentHashMap<String, CachedUrl>()
    private val videoWantedIds: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val idLocks = ConcurrentHashMap<String, Any>()

    private fun lockFor(youtubeId: String): Any = idLocks.getOrPut(youtubeId) { Any() }

    /** La fuente de vídeo de [youtubeId] se va a abrir: su audio sale de la misma extracción. */
    fun markVideoWanted(youtubeId: String) {
        videoWantedIds += youtubeId
    }

    /** S039 (H15) -- entrada del Mix de YouTube de un vídeo. */
    /** S039 -- categoría de YouTube de cada vídeo resuelto ("Music", "Education"...). */
    private val categories = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun rememberCategory(youtubeId: String, summary: String) {
        Regex("categoría=(.+)$").find(summary)?.groupValues?.get(1)?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let { categories[youtubeId] = it }
    }

    /** S039 -- categoría de YouTube del vídeo, si ya se resolvió en esta ejecución. */
    fun categoryOf(youtubeId: String?): String? = youtubeId?.let { categories[it] }

    data class MixEntry(val id: String, val title: String, val channel: String, val durationSec: Int)

    /**
     * S039 (H15) -- el «Mix» que arma YouTube con los relacionados de
     * [youtubeId] (lista RD{id}), sin URLs de audio: hasta 50 entradas.
     * Miguel Ángel, 27/12: en modo vídeo la Radio sigue con esto.
     */
    fun youtubeMix(youtubeId: String, title: String): Pair<List<MixEntry>, String> {
        val json = Python.getInstance().getModule("resolver")
            .callAttr("youtube_mix", youtubeId, cookiesManager.cookiesFilePathOrNull(), title)
            .toString()
        val root = org.json.JSONObject(json)
        val array = root.optJSONArray("entries") ?: org.json.JSONArray()
        val entries = (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            MixEntry(
                id = o.optString("id"),
                title = o.optString("title"),
                channel = o.optString("channel"),
                durationSec = o.optInt("duration"),
            )
        }.filter { it.id.length == 11 }
        return entries to root.optString("diag")
    }

    /** Al volver a modo audio: el audio vuelve a resolverse solo. */
    fun clearVideoWanted() {
        videoWantedIds.clear()
    }

    /**
     * URL del vídeo de [youtubeId]. Si el vídeo no tiene pista de vídeo
     * aparte, devuelve la del audio: la pista se oye igual y no se
     * salta el tema por no tener imagen.
     */
    fun resolveVideoLazyBlocking(youtubeId: String): String {
        synchronized(lockFor(youtubeId)) {
            val now = System.currentTimeMillis()
            videoUrlCache[youtubeId]?.takeIf { now - it.atMs < CACHE_TTL_MS }?.let { return it.url }
            val (video, audio) = try {
                resolveAvBlocking(youtubeId)
            } catch (e: LazyStreamResolutionException) {
                throw e
            } catch (e: Exception) {
                throw LazyStreamResolutionException(
                    "resolución de vídeo de $youtubeId falló: " +
                        "${e.javaClass.simpleName}: ${e.message?.take(300)}",
                    e,
                )
            }
            return video.ifBlank { audio }
        }
    }

    /** Una extracción de yt-dlp para vídeo + audio; devuelve (vídeo, audio) y cachea ambos. */
    private fun resolveAvBlocking(youtubeId: String): Pair<String, String> {
        val youtubeUrl = "https://youtu.be/$youtubeId"
        if (isRateLimited()) {
            StreamingDebugLogger.log(
                context,
                "resolveAvStreamUrls($youtubeUrl) NO SE INTENTA: YouTube sigue limitando la sesión",
            )
            throw YoutubeRateLimitedException(RATE_LIMIT_MESSAGE)
        }
        val started = System.currentTimeMillis()
        val count = resolutionCount.incrementAndGet()
        try {
            val resolved = Python.getInstance().getModule("resolver")
                .callAttr(
                    "resolve_av_stream_urls",
                    youtubeUrl,
                    cookiesManager.cookiesFilePathOrNull(),
                    uiPreferencesManager.videoStreamMaxHeight.value,
                )
                .toString()
            val parts = resolved.split('\t', limit = 3)
            val video = parts.getOrElse(0) { "" }
            val audio = parts.getOrElse(1) { "" }
            val summary = parts.getOrElse(2) { "formato=?" }
            rememberCategory(youtubeId, summary)
            val atMs = System.currentTimeMillis()
            urlCache[youtubeId] = CachedUrl(audio, atMs)
            videoUrlCache[youtubeId] = CachedUrl(video.ifBlank { audio }, atMs)
            StreamingDebugLogger.log(
                context,
                "resolveAvStreamUrls($youtubeUrl) OK en ${atMs - started} ms " +
                    "resolución con vídeo nº $count -- $summary",
            )
            return video to audio
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            StreamingDebugLogger.log(
                context,
                "resolveAvStreamUrls($youtubeUrl) FALLÓ en ${System.currentTimeMillis() - started} ms " +
                    "resolución con vídeo nº $count -- ${e.javaClass.simpleName}: ${msg.take(400)}",
            )
            if (msg.contains("rate-limited", ignoreCase = true) ||
                msg.contains("rate limited", ignoreCase = true)
            ) {
                rateLimitedUntilMs = System.currentTimeMillis() + RATE_LIMIT_BLOCK_MS
                _rateLimited.value = true
                throw YoutubeRateLimitedException(RATE_LIMIT_MESSAGE)
            }
            if (UNAVAILABLE_MARKERS.any { msg.contains(it, ignoreCase = true) }) markUnavailable(youtubeId)
            throw e
        }
    }

    /**
     * S027 -- bug real reportado por Miguel Ángel con captura: "Sign
     * in to confirm you're not a bot" al darle a Reproducir. Esta
     * función no llevaba cabecera User-Agent ni cookies, a diferencia
     * de la descarga (`downloader.py`), que las tiene desde el
     * 2026-07-24 por exactamente este motivo -- mismo bloqueo de
     * YouTube, sin el mismo arreglo aplicado en streaming.
     */
    suspend fun resolveAudioStreamUrl(youtubeUrl: String): String =
        withContext(Dispatchers.IO) { resolveBlocking(youtubeUrl, null) }

    /**
     * S039 -- resolution for a lazy queue item: cached URL if fresh,
     * otherwise yt-dlp. Blocking; called from the player's loader
     * thread. Always throws `LazyStreamResolutionException`.
     * ---
     * S039 -- resolución de una pista perezosa: URL guardada si sigue
     * fresca, si no yt-dlp. Bloqueante; la llama el hilo de carga del
     * reproductor. Siempre lanza `LazyStreamResolutionException`.
     */
    fun resolveLazyBlocking(youtubeId: String): String {
        synchronized(lockFor(youtubeId)) {
            val cached = urlCache[youtubeId]
            if (cached != null && System.currentTimeMillis() - cached.atMs < CACHE_TTL_MS) {
                return cached.url
            }
            return try {
                // S039 (H15) -- en modo vídeo, audio y vídeo salen de una
                // sola extracción de yt-dlp (no dos resoluciones por tema).
                if (youtubeId in videoWantedIds) {
                    resolveAvBlocking(youtubeId).second
                } else {
                    resolveBlocking("https://youtu.be/$youtubeId", youtubeId)
                }
            } catch (e: LazyStreamResolutionException) {
                throw e
            } catch (e: Exception) {
                throw LazyStreamResolutionException(
                    "resolución perezosa de $youtubeId falló: " +
                        "${e.javaClass.simpleName}: ${e.message?.take(300)}",
                    e,
                )
            }
        }
    }

    private fun resolveBlocking(youtubeUrl: String, lazyId: String?): String {
        val mode = if (lazyId != null) "perezosa" else "inmediata"
        if (isRateLimited()) {
            StreamingDebugLogger.log(
                context,
                "resolveAudioStreamUrl($youtubeUrl) NO SE INTENTA: YouTube " +
                    "sigue limitando la sesión (resolución $mode)",
            )
            throw YoutubeRateLimitedException(RATE_LIMIT_MESSAGE)
        }
        val started = System.currentTimeMillis()
        val count = resolutionCount.incrementAndGet()
        try {
            val py = Python.getInstance()
            val resolverModule = py.getModule("resolver")
            // S039 (H15) -- resolver.py devuelve "url<TAB>formato" para
            // registrar la calidad de audio que suena de verdad.
            val resolved = resolverModule
                .callAttr(
                    "resolve_audio_stream_url",
                    youtubeUrl,
                    cookiesManager.cookiesFilePathOrNull(),
                )
                .toString()
            val url = resolved.substringBefore('\t')
            val formatSummary = resolved.substringAfter('\t', "formato=?")
            val id = lazyId ?: youtubeIdOf(youtubeUrl)
            if (id != null) rememberCategory(id, formatSummary)
            if (id != null) urlCache[id] = CachedUrl(url, System.currentTimeMillis())
            StreamingDebugLogger.log(
                context,
                "resolveAudioStreamUrl($youtubeUrl) OK en " +
                    "${System.currentTimeMillis() - started} ms " +
                    "host=${runCatching { java.net.URI(url).host }.getOrNull()} " +
                    "resolución $mode nº $count -- $formatSummary",
            )
            return url
        } catch (e: Exception) {
            val msg = e.message.orEmpty()
            StreamingDebugLogger.log(
                context,
                "resolveAudioStreamUrl($youtubeUrl) FALLÓ en " +
                    "${System.currentTimeMillis() - started} ms " +
                    "cookies=${cookiesManager.cookiesFilePathOrNull() != null} " +
                    "resolución $mode nº $count -- " +
                    "${e.javaClass.simpleName}: ${msg.take(400)}",
            )
            if (msg.contains("rate-limited", ignoreCase = true) ||
                msg.contains("rate limited", ignoreCase = true)
            ) {
                rateLimitedUntilMs = System.currentTimeMillis() + RATE_LIMIT_BLOCK_MS
                _rateLimited.value = true
                StreamingDebugLogger.log(
                    context,
                    "YOUTUBE LIMITÓ LAS PETICIONES (rate-limited) tras $count " +
                        "resoluciones -- no se resuelve nada durante " +
                        "${RATE_LIMIT_BLOCK_MS / 60_000} min",
                )
                throw YoutubeRateLimitedException(RATE_LIMIT_MESSAGE)
            }
            // S039 (H15) -- vídeo retirado o privado: se recuerda para
            // no volver a encolarlo (log 13-14/12: el mismo enlace de la
            // lista de clásica falló tres veces en dos días).
            if (UNAVAILABLE_MARKERS.any { msg.contains(it, ignoreCase = true) }) {
                (lazyId ?: youtubeIdOf(youtubeUrl))?.let { markUnavailable(it) }
            }
            throw e
        }
    }

    /**
     * S039 (H15) -- vídeos que YouTube da por no disponibles (retirados,
     * privados, bloqueados). Persisten en disco: no se vuelven a encolar
     * desde las listas prehechas.
     * ---
     * S039 (H15) -- videos YouTube reports as unavailable; persisted so
     * prebuilt lists never queue them again.
     */
    private val unavailableFile by lazy { java.io.File(context.filesDir, "youtube_unavailable_ids.txt") }
    private val unavailableIds: MutableSet<String> by lazy {
        java.util.Collections.synchronizedSet(
            runCatching { unavailableFile.readLines().map { it.trim() }.filter { it.isNotEmpty() } }
                .getOrDefault(emptyList()).toMutableSet()
        )
    }

    fun isKnownUnavailable(youtubeId: String): Boolean = youtubeId in unavailableIds

    private fun markUnavailable(youtubeId: String) {
        if (!unavailableIds.add(youtubeId)) return
        runCatching { unavailableFile.appendText(youtubeId + "\n") }
        StreamingDebugLogger.log(
            context,
            "vídeo $youtubeId no disponible en YouTube: se anota y no se volverá a encolar " +
                "(${unavailableIds.size} anotados)",
        )
    }

    companion object {
        /** S039 (H15) -- textos de yt-dlp de vídeo no disponible. */
        val UNAVAILABLE_MARKERS = listOf(
            "This video is not available", "Video unavailable", "Private video",
            "This video has been removed", "account associated with this video has been terminated",
        )

        /** Esquema de las pistas de la cola pendientes de resolver. */
        const val LAZY_SCHEME = "mimoo-yt"

        /** Las URLs de googlevideo caducan a las ~6 h; se usan 2 h. */
        private const val CACHE_TTL_MS = 2L * 60 * 60 * 1000

        /** YouTube dice «up to an hour». */
        const val RATE_LIMIT_BLOCK_MS = 60L * 60 * 1000

        const val RATE_LIMIT_MESSAGE =
            "YouTube ha limitado las peticiones; vuelve a intentarlo en un rato."

        /**
         * Builds the lazy URI of a video.
         * ---
         * Construye la URI perezosa de un vídeo.
         */
        fun lazyUri(youtubeId: String): String = "$LAZY_SCHEME://$youtubeId"

        /** S039 (H15) -- pista de vídeo pendiente de resolver (modo vídeo). */
        const val VIDEO_LAZY_SCHEME = "mimoo-ytv"

        fun videoLazyUri(youtubeId: String): String = "$VIDEO_LAZY_SCHEME://$youtubeId"

        fun youtubeIdOfVideoLazyUri(uri: String?): String? {
            if (uri == null || !uri.startsWith("$VIDEO_LAZY_SCHEME://")) return null
            return uri.removePrefix("$VIDEO_LAZY_SCHEME://").substringBefore('?').ifBlank { null }
        }

        /**
         * Video id of a lazy URI, or null if the URI is not lazy.
         * ---
         * Id del vídeo de una URI perezosa, o null si no lo es.
         */
        fun youtubeIdOfLazyUri(uri: String?): String? {
            if (uri == null || !uri.startsWith("$LAZY_SCHEME://")) return null
            return uri.removePrefix("$LAZY_SCHEME://").ifBlank { null }
        }

        private fun youtubeIdOf(youtubeUrl: String): String? =
            youtubeUrl.substringAfter("youtu.be/", "").substringBefore('?')
                .ifBlank { null }
    }
}
