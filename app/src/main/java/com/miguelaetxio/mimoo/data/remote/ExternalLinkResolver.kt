package com.miguelaetxio.mimoo.data.remote

import com.chaquo.python.Python
import com.google.gson.Gson
import com.miguelaetxio.mimoo.data.remote.dto.ExternalLinkResult
import com.miguelaetxio.mimoo.data.remote.dto.SearchTypeResult
import com.miguelaetxio.mimoo.data.remote.dto.SearchTypeResultsWrapper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * H08 PARTE 1 (S009) -- tipo de resultado por el que filtrar una
 * búsqueda de YouTube, usando el mismo token "sp" que el propio
 * selector "Filtros de búsqueda" de la app de YouTube. Valores
 * verificados contra una captura real de esa UI y contra
 * documentación independiente de terceros (no una única fuente) --
 * YouTube no tiene un tipo "Podcast"/"Audiolibro" dedicado, así que
 * no existe un tercer valor para eso.
 * ---
 * H08 PARTE 1 (S009) -- result type to filter a YouTube search by,
 * using the same "sp" token as YouTube's own "Filtros de búsqueda"
 * selector. Values verified against a real screenshot of that UI and
 * against independent third-party documentation (not a single
 * source) -- YouTube has no dedicated "Podcast"/"Audiobook" type, so
 * there is no third value for that.
 */
enum class SearchResultType(val spFilter: String) {
    PLAYLIST("EgIQAw%3D%3D"),
    CHANNEL("EgIQAg%3D%3D"),
}

/**
 * Resolves a pasted YouTube/YouTube Music link (single video or
 * playlist/album) via the embedded yt-dlp Python module (PASO 6f,
 * H05) — same Chaquopy calling pattern as StreamResolver. Runs on
 * Dispatchers.IO since yt-dlp's extraction is blocking and
 * network-bound.
 *
 * Deliberately bypasses the YouTube Data API entirely: the user
 * already found the content themselves on YouTube and pastes the
 * link ("aquí la búsqueda es externa" — Miguel Ángel, 2026-07-02),
 * so there is nothing to search — yt-dlp reads the link directly,
 * at zero quota cost.
 * ---
 * Resuelve un enlace de YouTube/YouTube Music pegado (vídeo suelto o
 * playlist/álbum) vía el módulo Python embebido yt-dlp (PASO 6f,
 * H05) — mismo patrón de invocación Chaquopy que StreamResolver. Se
 * ejecuta en Dispatchers.IO porque la extracción de yt-dlp es
 * bloqueante y depende de red.
 *
 * Deliberadamente evita la YouTube Data API por completo: el usuario
 * ya encontró el contenido él mismo en YouTube y pega el enlace
 * ("aquí la búsqueda es externa" — Miguel Ángel, 2026-07-02), así que
 * no hay nada que buscar — yt-dlp lee el enlace directamente, con
 * coste de cuota cero.
 */
@Singleton
class ExternalLinkResolver @Inject constructor() {

    private val gson = Gson()

    /**
     * Raises RuntimeException (wrapping the Python-side RuntimeError
     * message via Chaquopy) if the link cannot be resolved at all —
     * private/deleted playlist, malformed URL, etc.
     * ---
     * Lanza RuntimeException (envolviendo el mensaje de RuntimeError
     * del lado Python vía Chaquopy) si el enlace no se puede resolver
     * en absoluto — playlist privada/borrada, URL mal formada, etc.
     */
    suspend fun resolveLink(url: String): ExternalLinkResult =
        withContext(Dispatchers.IO) {
            val py = Python.getInstance()
            val module = py.getModule("link_resolver")
            val json = module.callAttr("resolve_youtube_link", url).toString()
            gson.fromJson(json, ExternalLinkResult::class.java)
        }

    /**
     * Búsqueda por texto libre gratuita, a coste de cuota CERO --
     * petición explícita de Miguel Ángel (2026-07-04): "quiero poder
     * realizar las búsquedas de forma gratuita... prefiero tener que
     * escribir los nombres a gastar mi cuota". Usa la sintaxis
     * pseudo-URL "ytsearchN:query" de yt-dlp, que resolve_youtube_link()
     * ya sabe tratar exactamente igual que una playlist real (mismos
     * "entries", mismo extract_flat) -- no hace falta ninguna función
     * Python nueva. Sustituye a YouTubeApiService.search() (search.list,
     * 100 unidades/llamada sobre un pool diario de 10.000) en la
     * pantalla de Búsqueda.
     * ---
     * Free-text search at ZERO quota cost -- explicit request from
     * Miguel Ángel (2026-07-04): "I want to be able to search for
     * free... I'd rather type the names than spend my quota". Uses
     * yt-dlp's "ytsearchN:query" pseudo-URL syntax, which
     * resolve_youtube_link() already knows how to handle exactly like
     * a real playlist (same "entries", same extract_flat) -- no new
     * Python function needed. Replaces YouTubeApiService.search()
     * (search.list, 100 units/call over a 10,000/day pool) in the
     * Search screen.
     */
    suspend fun searchYoutube(query: String, limit: Int = 15): ExternalLinkResult =
        resolveLink("ytsearch$limit:$query")

    /**
     * S061 -- petición explícita de Miguel Ángel: cualquier tope fijo
     * (10, 25, 50...) "coarta la búsqueda" para un catálogo grande
     * (Rolling Stones, Tiësto) -- "limitar a 50 [...] es dejar la
     * búsqueda como una función que no vas a usar pq terminas buscando
     * en YouTube en vez de en la aplicación". `ytsearchall:` es el
     * modo real de yt-dlp para esto: pagina de verdad contra YouTube
     * hasta agotar los resultados de la búsqueda, no es un número
     * grande disfrazado -- el propio buscador de YouTube es el que
     * decide cuándo se acaban los resultados, no un límite inventado
     * aquí. Coste de cuota sigue siendo CERO (mismo scraping que
     * `ytsearchN:`); el coste real es tiempo -- una búsqueda de un
     * artista enorme puede tardar más en volver, aceptado a cambio de
     * no perder temas reales por un tope arbitrario.
     * ---
     * S061 -- explicit request from Miguel Ángel: any fixed cap (10,
     * 25, 50...) "constrains the search" for a large catalog (Rolling
     * Stones, Tiësto) -- "capping at 50 [...] turns search into a
     * feature you won't use because you end up searching on YouTube
     * instead of in the app". `ytsearchall:` is yt-dlp's real mechanism
     * for this: it genuinely paginates against YouTube until the
     * search results run out, it's not a disguised big number --
     * YouTube's own search decides when results end, not an invented
     * limit here. Quota cost stays ZERO (same scraping as
     * `ytsearchN:`); the real cost is time -- a search for a huge
     * artist may take longer to come back, accepted in exchange for
     * not losing real tracks to an arbitrary cap.
     */
    suspend fun searchYoutubeAll(query: String): ExternalLinkResult =
        resolveLink("ytsearchall:$query")

    /**
     * S039 -- misma búsqueda sin tope que searchYoutubeAll(), pero
     * entregada por tandas según YouTube devuelve cada página: la
     * primera tanda (8 temas) se pinta en un par de segundos y el resto
     * sigue llegando. onBatch devuelve false para parar (búsqueda nueva
     * o pantalla cerrada). Devuelve el total de pistas entregadas.
     */
    suspend fun searchYoutubeStream(
        query: String,
        onBatch: (List<com.miguelaetxio.mimoo.data.remote.dto.ExternalLinkTrack>) -> Boolean,
    ): Int =
        withContext(Dispatchers.IO) {
            val py = Python.getInstance()
            val module = py.getModule("link_resolver")
            val listener = SearchBatchListener { json ->
                val tracks = gson.fromJson(
                    json,
                    Array<com.miguelaetxio.mimoo.data.remote.dto.ExternalLinkTrack>::class.java,
                ).toList()
                onBatch(tracks)
            }
            module.callAttr("search_stream", query, listener).toInt()
        }

    /**
     * H08 PARTE 1 (S009) -- busca listas o canales por texto libre,
     * a coste de cuota CERO (mismo mecanismo de scraping que
     * searchYoutube(), requisito explícito de Miguel Ángel). Cada
     * resultado trae su propia url resoluble, que se abre después
     * con resolveLink() exactamente igual que un enlace pegado a
     * mano en "Importar enlace" -- no hace falta ninguna lógica de
     * apertura nueva.
     *
     * Aviso de riesgo, no oculto: la búsqueda filtrada por tipo es
     * una zona menos estable de yt-dlp que la búsqueda normal de
     * vídeos (historial de roturas documentado en su propio
     * tracker); una lista vacía de resultados es un desenlace
     * esperable a mostrar con gracia en la UI, no necesariamente un
     * error.
     * ---
     * H08 PARTE 1 (S009) -- searches playlists or channels by free
     * text, at ZERO quota cost (same scraping mechanism as
     * searchYoutube(), Miguel Ángel's explicit requirement). Each
     * result carries its own resolvable url, later opened with
     * resolveLink() exactly like a link pasted by hand in "Importar
     * enlace" -- no new opening logic needed.
     *
     * Risk disclosure, not hidden: type-filtered search is a less
     * stable area of yt-dlp than plain video search (documented
     * history of breakage in its own tracker); an empty result list
     * is an expected outcome to show gracefully in the UI, not
     * necessarily an error.
     */
    suspend fun searchByType(
        query: String,
        type: SearchResultType,
        limit: Int = 15,
    ): List<SearchTypeResult> =
        withContext(Dispatchers.IO) {
            val py = Python.getInstance()
            val module = py.getModule("link_resolver")
            val json = module.callAttr(
                "search_by_type", query, type.spFilter, limit,
            ).toString()
            gson.fromJson(json, SearchTypeResultsWrapper::class.java).results
        }
}

/** S039 -- tanda de resultados de link_resolver.search_stream(); false = parar. */
fun interface SearchBatchListener {
    fun onBatch(json: String): Boolean
}
