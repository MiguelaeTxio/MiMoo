package com.miguelaetxio.mimoo.data.playback

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import com.miguelaetxio.mimoo.data.download.StorageManager
import com.miguelaetxio.mimoo.data.remote.ExternalLinkResolver
import com.miguelaetxio.mimoo.data.remote.RadioAnchor
import com.miguelaetxio.mimoo.data.remote.MimooutcastDebugLogger
import com.miguelaetxio.mimoo.data.remote.RadioDebugLogger
import com.miguelaetxio.mimoo.data.remote.RadioRepository
import com.miguelaetxio.mimoo.util.SearchNormalizer
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * A single entry in the playback queue.
 *
 * artist (H08 PARTE 2, S009): opcional porque QueueItem se usaba
 * antes solo para reproducción, sin necesitar saber el artista de
 * cada pista -- ahora hace falta para poder buscar "algo relacionado
 * con X" al terminar la cola (ver PlayerManager). Los llamantes que sí
 * conocen el artista (Biblioteca, Importar enlace, Búsqueda,
 * Playlists) lo pasan; ningún llamante existente se rompe al quedar
 * con el valor por defecto null.
 * isFromRadio: true solo en la pista que la propia Radio añadió --
 * distingue "esto lo elegiste tú" de "esto lo sugirió la Radio", por
 * si la UI quiere mostrarlo alguna vez (no usado todavía en pantalla).
 * youtubeId (S010, favoritos desde el reproductor): opcional por el
 * mismo motivo que artist -- permite marcar/quitar de favoritos la
 * pista que está sonando o en cola reutilizando
 * SearchResultTrackRepository.updateFavorite() (H03), sin duplicar el
 * concepto de favorito. Queda null para pistas sin equivalente real en
 * la biblioteca (nada distinto cambia para ellas: simplemente no se
 * ofrece el botón de favorito). Los llamantes que sí conocen el
 * youtubeId (Biblioteca, Importar enlace, Búsqueda, Playlists, y la
 * propia Radio de H08 vía ExternalLinkTrack) lo pasan.
 * ---
 * A single entry in the playback queue.
 *
 * artist (H08 PARTE 2, S009): optional because QueueItem was only
 * used for playback before, with no need to know each track's artist
 * -- now needed to be able to search "something related to X" when
 * the queue ends (see PlayerManager). Callers that do know the artist
 * (Biblioteca, Importar enlace, Búsqueda, Playlists) pass it; no
 * existing caller breaks by falling back to the default null value.
 * isFromRadio: true only on the track Radio itself added -- tells
 * apart "you chose this" from "Radio suggested this", in case the UI
 * ever wants to show it (not used on screen yet).
 * youtubeId (S010, favorites from the player): optional for the same
 * reason as artist -- lets the currently playing/queued track be
 * favorited/unfavorited by reusing
 * SearchResultTrackRepository.updateFavorite() (H03), without
 * duplicating the favorite concept. Stays null for tracks with no real
 * library equivalent (nothing changes for them: the favorite button is
 * simply not offered). Callers that do know the youtubeId pass it.
 */
data class QueueItem(
    val uri: String,
    val title: String,
    val isLocal: Boolean,
    val artist: String? = null,
    val isFromRadio: Boolean = false,
    /**
     * Bug real reportado por Miguel Ángel (2026-08-03), con captura de
     * pantalla: reproducir la emisora ShoutCast "Adroit Jazz
     * Underground" (H09, `PlayerManager.playRadioStation()`) disparaba
     * el modal "¿Quién es el artista?" de la Radio interna (H08) --
     * distinto del que se arregló hacía un momento para el mismo
     * síntoma en `play()`. Causa: `topUpRadioQueueIfNeeded()` (la
     * lógica de "qué suena después" de la Radio, ver su kdoc) se
     * dispara con CUALQUIER pista nueva que empieza a sonar, sin
     * distinguir una emisora en directo -- que NUNCA termina, así que
     * "qué suena después" no tiene ningún sentido para ella -- de una
     * pista normal. Al no tener artista (nunca lo tendrá, es un
     * stream, no una canción), preguntaba igual que si fuera una pista
     * propia sin identificar.
     *
     * `true` marca un `QueueItem` como emisora de radio en directo --
     * el ancla de Radio y `topUpRadioQueueIfNeeded()` lo ignoran por
     * completo, nunca preguntan artista por su culpa. Solo lo pone
     * `playRadioStation()`.
     * ---
     * Real bug reported by Miguel Ángel (2026-08-03), with a
     * screenshot: playing the ShoutCast station "Adroit Jazz
     * Underground" (H09, `PlayerManager.playRadioStation()`) triggered
     * the internal Radio (H08) "Who's the artist?" modal -- different
     * from the one just fixed for the same symptom in `play()`. Cause:
     * `topUpRadioQueueIfNeeded()` (Radio's "what plays next" logic,
     * see its kdoc) fires for ANY new track that starts playing,
     * without distinguishing a live station -- which NEVER ends, so
     * "what plays next" makes no sense for it -- from a normal track.
     * With no artist (it never will have one, it's a stream, not a
     * song), it asked just as if it were an unidentified own track.
     *
     * `true` marks a `QueueItem` as a live radio station -- Radio's
     * anchor and `topUpRadioQueueIfNeeded()` ignore it completely,
     * never ask for an artist because of it. Only `playRadioStation()`
     * sets this.
     */
    val isRadioStation: Boolean = false,
    val youtubeId: String? = null,
    /**
     * S034 -- distinto de `isFromRadio`/`isRadioStation`. Marca que
     * esta pista concreta vino de `mimooutcast_seed.json` (la semilla
     * bundleada en el APK, ver `MimooutcastSeedRepository`), no de una
     * búsqueda en vivo -- guarda el género exacto de la semilla bajo
     * el que se encontró, para poder anotar el enlace roto bajo el
     * género correcto si `onPlayerError()` la descarta (ver
     * `MimooutcastBrokenLinksLogger`). `null` para cualquier pista que
     * no venga de la semilla (búsqueda en vivo, biblioteca local,
     * clásica -- que tiene su propio sistema de validados aparte).
     */
    val mimooutcastSeedGenre: String? = null,
    /**
     * S010 -- distinto de `artist`. `artist` es el "artista
     * estructurado" de H05 (AlbumMatchRepository): un emparejamiento
     * heurístico contra releases de MusicBrainz por título, útil para
     * organizar la Biblioteca pero con falsos positivos reales en
     * títulos ambiguos/poco conocidos (reportado por Miguel Ángel,
     * S010: "EL PISTOLERO -pistones" emparejó con un release
     * atribuido a "Kris", sin relación real). `channelTitle` es el
     * nombre del canal de YouTube de ESE vídeo concreto (ya limpio de
     * sufijos "- Topic"/"VEVO"/"Oficial", ver link_resolver.py).
     *
     * S025 -- ESTE CAMPO NO TIENE NADA QUE VER CON EL ANCLA DE LA
     * RADIO (H08). S010 lo declaró aquí "más fiable como ancla"; era
     * falso y costó varias sesiones de radios descarriladas. El canal
     * describe a QUIEN SUBIÓ el vídeo, no QUÉ ES el vídeo: solo
     * acierta por casualidad, cuando el canal resulta ser el artista.
     * Sigue siendo válido para mostrar en pantalla, para H11 (Canales)
     * y para comprobar si un vídeo candidato es de verdad del artista
     * pedido (`matchesArtist`), que es una verificación y no una
     * fuente de identidad.
     * ---
     * S010 -- different from `artist`. `artist` is H05's "structured
     * artist" (AlbumMatchRepository): a heuristic match against
     * MusicBrainz releases by title, useful for organizing the
     * Library but with real false positives on ambiguous/obscure
     * titles. `channelTitle` is that specific video's YouTube channel
     * name (already cleaned of "- Topic"/"VEVO"/"Oficial" suffixes).
     *
     * S025 -- this field has nothing to do with Radio's anchor (H08).
     * It describes WHO UPLOADED the video, not WHAT it is. Still valid
     * for display, for H11 (Channels) and for verifying a candidate
     * video really belongs to the requested artist.
     */
    val channelTitle: String? = null,
    /**
     * S011 -- fallo real reportado por Miguel Ángel ("carátula canción
     * tocándose, de fondo" en la notificación): `toMediaItem()` nunca
     * ponía artista ni carátula en el `MediaMetadata`, así que
     * `DefaultMediaNotificationProvider` (que fabrica la notificación
     * DIRECTAMENTE a partir de esos metadatos) nunca tenía nada que
     * mostrar. `coverArtUrl` real de MusicBrainz si ya está resuelto,
     * si no la miniatura de YouTube como respaldo -- así la
     * notificación muestra algo desde el primer segundo en vez de
     * esperar a que Biblioteca resuelva la carátula real. Los
     * llamantes que conocen la pista pasan
     * `track.coverArtUrl ?: track.thumbnailUrl`.
     * ---
     * S011 -- real bug reported by Miguel Ángel ("song artwork playing
     * in the background" of the notification): `toMediaItem()` never
     * set artist or artwork on `MediaMetadata`, so
     * `DefaultMediaNotificationProvider` (which builds the
     * notification DIRECTLY from that metadata) never had anything to
     * show. Real MusicBrainz `coverArtUrl` if already resolved,
     * otherwise the YouTube thumbnail as a fallback -- so the
     * notification shows something from the first second instead of
     * waiting for the Library to resolve the real cover art.
     */
    val artworkUri: String? = null,
    /**
     * S038 -- bug real con dos logs cruzados de Miguel Ángel
     * (mimooutcast_debug.txt + notification_debug.txt): la cola se
     * construyó a las 06:51-06:56, pero no se intentó reproducir hasta
     * las 12:48 -- SEIS HORAS después. Las URLs de streaming de
     * YouTube caducan a las pocas horas; al arrancar, la cola ENTERA
     * falló en cadena con `ERROR_CODE_IO_BAD_HTTP_STATUS`, una pista
     * tras otra, cada ~5 segundos -- `onPlayerError()` se limitaba a
     * saltar a la siguiente sin más, consumiendo la cola completa en
     * minutos ("ha puesto una lista que no son ni cien temas... se ha
     * parado").
     *
     * `true` marca que YA se intentó refrescar la URL de streaming de
     * esta pista una vez (ver `onPlayerError()`) -- evita un bucle de
     * reintento infinito si el vídeo está genuinamente roto (no solo
     * con la URL caducada) y el refresco también falla.
     */
    val refreshAttempted: Boolean = false,
    /**
     * S037 (H13) -- explicit origin shown in the player ("Lista:
     * {name}"), set per item so the label stays right even when the
     * queue mixes sources (Radio appending after a single, etc.). Only
     * playlist playback sets it today; null means the UI derives the
     * origin from the track itself (album -> "Álbum: X", otherwise
     * "Sencillo"). Explicit request from Miguel Ángel: "el nombre de la
     * lista que se está ejecutando debe aparecer en algún sitio para
     * que en todo momento se sepa qué está sonando, a qué lista o álbum
     * o si es un sencillo".
     * ---
     * S037 (H13) -- origen explícito que muestra el reproductor
     * ("Lista: {nombre}"), por pista, para que la etiqueta siga siendo
     * correcta aunque la cola mezcle fuentes (la Radio añadiendo detrás
     * de un sencillo, etc.). Hoy solo lo fija la reproducción de listas;
     * null significa que la UI deduce el origen de la propia pista
     * (álbum -> "Álbum: X", si no "Sencillo").
     */
    val originLabel: String? = null,
)

data class PlaybackState(
    val isPlaying: Boolean = false,
    val currentTitle: String? = null,
    val currentYoutubeId: String? = null,
    /** S010 -- necesarios junto a currentYoutubeId para poder crear la fila de favorito de una pista transitoria de Radio (SearchResultTrackRepository.setFavoriteEnsuringRow()). */
    val currentArtist: String? = null,
    val currentChannelTitle: String? = null,
    /**
     * H17 (S031, punto 6 del anexo) -- true cuando la pista/stream que
     * suena ahora mismo es una emisora en directo marcada
     * `QueueItem.isRadioStation` (Radio-Browser.info, H09, o el bucle
     * de apertura transitorio de miMooutCast antes de fijar el ancla
     * real) -- ambos casos son streams sin metadatos fiables de
     * artista/título, exactamente lo que Miguel Ángel pidió excluir
     * del karaoke. La UI del menú de tres puntos de PlayerBar oculta
     * la entrada "Karaoke / Ver letra" cuando esto es true, en vez de
     * intentar una consulta a lrclib.net que nunca podría acertar.
     * ---
     * H17 (S031, annex point 6) -- true when the currently playing
     * track/stream is a live station marked `QueueItem.isRadioStation`
     * -- both cases are streams without reliable artist/title
     * metadata, exactly what Miguel Ángel asked to exclude from
     * karaoke.
     */
    val currentIsRadioStation: Boolean = false,
    /**
     * S037 (H13) -- `QueueItem.originLabel` of the current track.
     * ---
     * S037 (H13) -- `QueueItem.originLabel` de la pista actual.
     */
    val currentOriginLabel: String? = null,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val isLocal: Boolean = false,
    val queueIndex: Int = -1,
    val queueSize: Int = 0,
    /** H07 PARTE 3 -- true si la cola vuelve al principio al terminar. */
    val repeatModeEnabled: Boolean = false,
    /** H07 PARTE 3 -- true si el orden de reproducción es aleatorio. */
    val shuffleModeEnabled: Boolean = false,
    /**
     * S026 -- true cuando la Radio se ha detenido porque no pudo
     * verificar contra ninguna fuente (diccionarios/MusicBrainz/
     * Discogs/Wikidata) que un vídeo candidato fuera de verdad un tema
     * del artista sugerido, por falta de red. Orden explícita de
     * Miguel Ángel: mejor parar del todo y avisar que meter un vídeo
     * sin verificar. La UI debe mostrar un aviso y ofrecer reintentar
     * -- ver `PlayerManager.dismissRadioNetworkLost()`.
     */
    val radioNetworkLost: Boolean = false,
    /**
     * H15 (miMooutCast), S032 -- bug real reportado por Miguel Ángel:
     * una sesión anclada en "Minimal Techno" sirvió un único tema y
     * se quedó muda para siempre, sin ningún aviso -- `break` sin más
     * en `topUpRadioQueueIfNeeded()` cuando `fetchOneRadioTrack()`
     * devuelve `null`. El ancla en miMooutCast nunca se relaja (ver
     * `fetchSimpleManualCandidate()`), así que cuando de verdad se
     * agota en las tres fuentes no hay ningún otro candidato posible
     * que ofrecer -- la única alternativa honesta es avisar, igual
     * que ya hace `radioNetworkLost`, en vez de dejar sonar el
     * silencio. `String?` en vez de `Boolean`: guarda la etiqueta del
     * ancla agotada (p.ej. "miMooutCast: Minimal Techno") para que el
     * mensaje sea concreto. Ver `PlayerManager.dismissMiMooutCastAnchorExhausted()`.
     */
    val miMooutCastAnchorExhausted: String? = null,
    /**
     * S039 (H15) -- género de la sesión de miMooutCast en curso, o
     * `null` si no hay sesión o no tiene género. Si no es nulo, el
     * reproductor muestra el botón «No es de este género».
     */
    val miMooutCastGenre: String? = null,
    /** S039 (H15) -- selector Audio | Vídeo del reproductor: `true` = vídeo. */
    val videoMode: Boolean = false,
    /** S039 (H15) -- ancho/alto del vídeo que suena (0f si no hay vídeo). */
    val videoAspectRatio: Float = 0f,
    /**
     * S039 -- YouTube limitó la sesión de yt-dlp del móvil
     * («rate-limited»). Se deja de resolver y se avisa en pantalla en
     * vez de consumir intentos. Ver
     * `PlayerManager.dismissYoutubeRateLimited()`.
     */
    val youtubeRateLimited: Boolean = false,
    /**
     * S027 -- no nulo cuando la última pista propia del usuario (la
     * que arrancaría la Radio) no tiene artista identificable, ni por
     * el artista estructurado de H05 ni por el propio título
     * ("Artista - Canción"). Orden explícita de Miguel Ángel: el
     * nombre del canal de YouTube NUNCA se usa como sustituto, bajo
     * ningún concepto -- si no hay artista, se pregunta. Contiene el
     * título del vídeo tal cual, solo para dar contexto en el modal;
     * la UI debe pedir Artista y Título de la canción -- ver
     * `PlayerManager.submitRadioArtist()`/`dismissRadioArtistPrompt()`.
     */
    val radioArtistPromptTrackTitle: String? = null,
    /**
     * S027 -- TERCERA corrección: orden explícita de Miguel Ángel,
     * "tanto si hay título y artista, como si no, debe,
     * obligatoriamente saltar el modal, bien para preguntar o bien
     * para informar de título y artista". Ya NO es condicional a que
     * falte el artista -- `play()` lo dispara SIEMPRE que el vídeo es
     * streaming (no local), precargado con lo que se haya podido
     * resolver (artista estructurado o `identifyFromTitleWords()`) o
     * vacío si no se resolvió nada. No nulo mientras el modal está
     * pendiente de respuesta. Contiene el título del vídeo tal cual,
     * solo de contexto -- ver `streamArtistPromptPrefilledArtist`/
     * `streamArtistPromptPrefilledTitle` para los valores precargados
     * de los campos, y `PlayerManager.submitStreamArtist()`/
     * `dismissStreamArtistPrompt()`. El nombre del canal de YouTube no
     * interviene en este flujo.
     */
    val streamArtistPromptVideoTitle: String? = null,
    /** S027 -- valor precargado del campo Artista del modal (vacío si no se resolvió ninguno). */
    val streamArtistPromptPrefilledArtist: String? = null,
    /** S027 -- valor precargado del campo Título del modal (el título del vídeo si no hay uno mejor). */
    val streamArtistPromptPrefilledTitle: String? = null,
)

/**
 * Wraps a single ExoPlayer instance for audio-only playback, y
 * gestiona la COLA DE REPRODUCCIÓN DE SESIÓN -- petición explícita de
 * Miguel Ángel (2026-07-05): "hay lo que es una lista de reproducción
 * actual... una lista temporal de lo que se está oyendo... una vez
 * que cierras la app, la lista desaparece". Esta cola vive SOLO en
 * memoria -- nunca se persiste en Room, así que desaparece sola al
 * matar el proceso, exactamente como se pidió. No confundir con las
 * Playlists guardadas (PlaylistRepository/Room), que son un concepto
 * totalmente distinto y persistente.
 *
 * LA COLA VIVE DENTRO DEL PROPIO EXOPLAYER (2026-07-05, corrige un bug
 * real): antes, `_queue` era una lista aparte mantenida a mano, y el
 * player solo veía UNA pista suelta cada vez (player.setMediaItem()).
 * Eso rompía los botones nativos siguiente/anterior de la notificación
 * del sistema -- esos botones actúan sobre el ExoPlayer de verdad via
 * la MediaSession, no sobre nuestra lógica interna, y un player con
 * una sola pista cargada nunca tiene un "siguiente" real que ofrecer
 * (por eso el botón "anterior" sí aparecía -- ExoPlayer permite
 * reiniciar la pista actual sin necesitar más de un item -- pero
 * "siguiente" nunca funcionaba). Ahora `queueItems` (nuestros datos:
 * título, uri, isLocal) se mantiene en paralelo, en el mismo orden,
 * 1:1 con la playlist real del player (player.addMediaItems()/
 * removeMediaItem()/moveMediaItem()), así que
 * seekToNextMediaItem()/seekToPreviousMediaItem() del propio ExoPlayer
 * -- lo que la notificación llama de verdad -- funcionan con datos
 * reales. `currentIndex` ya no se guarda a mano: siempre se lee de
 * player.currentMediaItemIndex, la única fuente de verdad.
 *
 * Semántica clave, tal como la describió Miguel Ángel:
 *   - "Reproducir" un álbum/pista/lista NUNCA sustituye la cola
 *     entera -- se INSERTA justo después de la pista actual y se
 *     salta a reproducirla ya. Lo que quedaba en cola después de la
 *     pista que sonaba antes se conserva y sigue sonando después
 *     (playQueue()).
 *   - "Añadir a la cola" añade al FINAL sin interrumpir lo que suena
 *     (addToQueue()).
 *   - La pantalla de gestión de la cola (QueueScreen) puede reordenar,
 *     quitar pistas, saltar a una concreta, o vaciarla entera.
 * ---
 * Wraps a single ExoPlayer instance for audio-only playback, and
 * manages the SESSION PLAYBACK QUEUE -- explicit request from Miguel
 * Ángel (2026-07-05): "there's a thing called the current playlist...
 * a temporary list of what's playing... once you close the app, the
 * list disappears". This queue lives ONLY in memory -- it's never
 * persisted to Room, so it disappears on its own when the process
 * dies, exactly as requested. Not to be confused with saved Playlists
 * (PlaylistRepository/Room), which are a completely different,
 * persistent concept.
 *
 * THE QUEUE NOW LIVES INSIDE EXOPLAYER ITSELF (2026-07-05, fixes a
 * real bug): previously, `_queue` was a separate hand-maintained list,
 * and the player only ever saw ONE loose track at a time
 * (player.setMediaItem()). That broke the system notification's native
 * next/previous buttons -- those buttons act on the real ExoPlayer via
 * the MediaSession, not on our internal logic, and a player with only
 * one item loaded never has a real "next" to offer (which is why
 * "previous" did show up -- ExoPlayer allows restarting the current
 * item without needing more than one item -- but "next" never worked).
 * Now `queueItems` (our own data: title, uri, isLocal) is kept in
 * parallel, in the same order, 1:1 with the player's real playlist
 * (player.addMediaItems()/removeMediaItem()/moveMediaItem()), so the
 * ExoPlayer's own seekToNextMediaItem()/seekToPreviousMediaItem() --
 * what the notification actually calls -- work with real data.
 * `currentIndex` is no longer hand-tracked: it's always read from
 * player.currentMediaItemIndex, the single source of truth.
 *
 * Key semantics, as described by Miguel Ángel:
 *   - "Playing" an album/track/playlist NEVER replaces the whole
 *     queue -- it gets INSERTED right after the current track and
 *     jumped to immediately. Whatever was queued after the
 *     previously-playing track is preserved and keeps playing
 *     afterwards (playQueue()).
 *   - "Add to queue" appends at the END without interrupting what's
 *     currently playing (addToQueue()).
 *   - The queue management screen (QueueScreen) can reorder, remove
 *     tracks, jump to a specific one, or clear it entirely.
 */
@Singleton
class PlayerManager @Inject constructor(
    @ApplicationContext private val appContext: Context,
    private val storageManager: StorageManager,
    // H08 PARTE 2 (S009) -- dependencias de red que PlayerManager no
    // necesitaba hasta ahora (era pura infraestructura de
    // reproducción). Se aceptan aquí, en vez de crear un coordinador
    // aparte, porque PlayerManager es el único sitio que sabe de
    // verdad cuándo la cola termina de verdad sin cíclico
    // (onPlaybackStateChanged) -- un ViewModel no sirve, se destruye
    // al salir de pantalla y el enganche dejaría de disparar.
    // ---
    // H08 PARTE 2 (S009) -- network dependencies PlayerManager didn't
    // need until now (it was pure playback infrastructure). Accepted
    // here, instead of a separate coordinator, because PlayerManager
    // is the only place that truly knows when the queue really ends
    // without cyclic (onPlaybackStateChanged) -- a ViewModel won't do,
    // it gets destroyed on leaving the screen and the hook would stop
    // firing.
    private val radioRepository: RadioRepository,
    private val externalLinkResolver: ExternalLinkResolver,
    private val streamResolver: StreamResolver,
    private val knownHitsRepository: com.miguelaetxio.mimoo.data.remote.KnownHitsRepository,
    // H15 (miMooutCast), S032 -- recopilatorio de enlaces ya validados
    // para clásica, ver su kdoc completo.
    private val classicalValidatedLinksRepository: com.miguelaetxio.mimoo.data.remote.ClassicalValidatedLinksRepository,
    // S034 -- semilla bundleada de miMooutCast para TODOS los
    // géneros (no solo clásica), ver su kdoc completo.
    private val mimooutcastSeedRepository: com.miguelaetxio.mimoo.data.remote.MimooutcastSeedRepository,
    private val mimooutcastDecadeSeedRepository: com.miguelaetxio.mimoo.data.remote.MimooutcastDecadeSeedRepository,
    private val mimooutcastBrokenLinksLogger: MimooutcastBrokenLinksLogger,
    // S013/S014 -- fuente de "disco" del cupo 80/10/10 (10%, ver
    // ANNEX_H08.md sección "S013" punto 8): lista los artistas ya
    // descargados para poder ofrecer alguno como parte de la Radio.
    private val searchResultTrackRepository: com.miguelaetxio.mimoo.data.local.repository.SearchResultTrackRepository,
    // S016 -- el cupo 80/10/10 deja de ser fijo: exploración y disco
    // ahora se leen en vivo de Ajustes (ver ANNEX_H08.md punto 6,
    // RESUMPTION_POINT.md "Siguiente sesión (H08, cupo configurable)").
    // Se lee el StateFlow.value directamente en basePercent() --
    // función síncrona llamada
    // desde una corrutina ya en marcha (fetchRoundCandidate()), no
    // necesitan collect().
    private val uiPreferencesManager: com.miguelaetxio.mimoo.data.access.UiPreferencesManager,
    // S016, segundo bloque -- historial persistente de artistas de
    // Radio ENTRE sesiones (petición explícita de Miguel Ángel: "que
    // las listas no sean siempre igual"). Preferencia suave, ver
    // RadioSessionHistoryManager.
    private val radioSessionHistoryManager: com.miguelaetxio.mimoo.data.access.RadioSessionHistoryManager,
    // H16 -- Lista Negra ("no me gusta"): exclusión GLOBAL y DURA de
    // artistas/temas en cualquier sesión de Radio, inyectada en las
    // tres cascadas de fetchRoundCandidate() (conocidos/exploración/
    // disco) -- ver ANNEX_H16.md, "Hoja de Ruta para la Siguiente
    // Sesión que retome H16", punto 2.
    private val dislikedArtistRepository: com.miguelaetxio.mimoo.data.local.repository.DislikedArtistRepository,
    private val dislikedTrackRepository: com.miguelaetxio.mimoo.data.local.repository.DislikedTrackRepository,
    // S039 (H15) -- botón «No es de este género», ver GenreMismatchArtist.
    private val genreMismatchArtistRepository: com.miguelaetxio.mimoo.data.local.repository.GenreMismatchArtistRepository,
    // S039 (H15) -- sin cobertura, la pista espera a la red en vez de saltarse.
    private val networkConnectivityChecker: com.miguelaetxio.mimoo.data.backup.NetworkConnectivityChecker,
    // H15 (miMooutCast), S032 -- señal compartida para enrutar el log
    // de depuración entre Radio y miMooutCast en las funciones que
    // ambos comparten. Ver el kdoc de MiMooutcastSessionFlag.
    private val mimooutcastSessionFlag: MiMooutcastSessionFlag,
    // Estadísticas de uso: registro de escuchas (pantalla Estadísticas).
    // Usage statistics: listen log (Statistics screen).
    private val playbackStatsRecorder: com.miguelaetxio.mimoo.data.stats.PlaybackStatsRecorder,
) {

    /**
     * Público (antes privado) para que MiMooPlaybackService pueda
     * envolver esta MISMA instancia en un MediaSession -- al ser
     * PlayerManager un @Singleton de Hilt, el Service y todos los
     * ViewModels comparten exactamente el mismo ExoPlayer, así que
     * nada más en la app necesita cambiar: se sigue llamando a
     * PlayerManager.play()/playQueue() exactamente igual que antes.
     * ---
     * Public (was private) so MiMooPlaybackService can wrap this SAME
     * instance in a MediaSession -- since PlayerManager is a Hilt
     * @Singleton, the Service and every ViewModel share the exact same
     * ExoPlayer, so nothing else in the app needs to change: it's
     * still PlayerManager.play()/playQueue() exactly as before.
     */
    /**
     * S048 -- bug real reportado por Miguel Ángel al cierre de S035: "el
     * volumen se baja solo y hay que estar subiendo el volumen cada vez
     * que otra aplicación toca el volumen". Causa real, sin diagnosticar
     * hasta ahora pese a los comentarios de S046/S047 que ya apuntaban a
     * ella: `ExoPlayer.Builder(appContext).build()` sin
     * `setAudioAttributes()` explícito deja el manejo automático de foco
     * de audio de ExoPlayer ENCENDIDO por defecto (`handleAudioFocus =
     * true` es el valor por defecto de la librería, no algo que este
     * proyecto pidiera). Con eso activo, cualquier sonido transitorio
     * "duckeable" de otra app (notificación, etc.) dispara
     * `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`, y ExoPlayer baja el volumen
     * internamente al 20% en vez de pausar -- exactamente el síntoma
     * descrito, distinto de las pausas que causaba el `AudioFocusRequest`
     * manual ya eliminado en S046.
     *
     * Se desactiva aquí, explícitamente, con `setHandleAudioFocus =
     * false`: MiMoo vuelve a sonar igual pase lo que pase con el foco de
     * cualquier otra app, sin pausas ni bajadas de volumen -- mismo
     * criterio ya aplicado en S046 para las notificaciones, ahora
     * también para el ducking.
     */
    val player: ExoPlayer = ExoPlayer.Builder(appContext)
        .setAudioAttributes(
            androidx.media3.common.AudioAttributes.DEFAULT,
            /* handleAudioFocus = */ false,
        )
        // S039 -- resolución perezosa del audio (H15): las pistas
        // `mimoo-yt://{id}` se resuelven al abrirlas, no al encolarlas.
        .setMediaSourceFactory(LazyYoutubeDataSource.mediaSourceFactory(appContext, streamResolver))
        .build()

    /**
     * S037 -- petición de Miguel Ángel: cuando se DESCONECTA el último
     * dispositivo externo (Bluetooth, cable) y la música pasaría a sonar
     * por el altavoz del móvil, se pausa. Cambiar de un dispositivo a
     * otro (auriculares -> coche) no pausa: mientras quede otra salida
     * externa conectada, sigue sonando.
     */
    private val audioDeviceCallback = object : android.media.AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out android.media.AudioDeviceInfo>) {
            val removedExternal = removedDevices.any { isExternalOutput(it) }
            if (!removedExternal || !player.playWhenReady) return
            val remaining = connectedExternalOutputs()
            val before = remaining + removedDevices.filter { isExternalOutput(it) }.mapNotNull { outputKey(it) }
            StreamingDebugLogger.log(
                appContext,
                "salida de audio desconectada -- quedan externas=$remaining isPlaying=${player.isPlaying}",
            )
            if (remaining.isEmpty()) {
                player.pause()
                // S039 (H15) -- ver handleTelephonyCallStateChanged().
                outputDisconnectPauseAtMs = android.os.SystemClock.elapsedRealtime()
                outputsBeforeDisconnectPause = before
                StreamingDebugLogger.log(appContext, "salida de audio: pausado para no sonar por el altavoz del móvil")
            }
        }
    }

    init {
        try {
            val am = appContext.getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
            am?.registerAudioDeviceCallback(audioDeviceCallback, android.os.Handler(android.os.Looper.getMainLooper()))
        } catch (e: Exception) {
            StreamingDebugLogger.log(appContext, "salida de audio: FALLÓ registrar callback -- ${e.message}")
        }
    }

    private val _state = MutableStateFlow(PlaybackState())
    val state: StateFlow<PlaybackState> = _state

    /**
     * La cola de sesión en sí, expuesta para QueueScreen -- ver el
     * comentario de clase. Solo en memoria, nunca en Room. Siempre en
     * el mismo orden que la playlist real de `player`.
     * ---
     * The session queue itself, exposed for QueueScreen -- see the
     * class comment. In memory only, never in Room. Always in the same
     * order as `player`'s real playlist.
     */
    private val _queue = MutableStateFlow<List<QueueItem>>(emptyList())
    val queue: StateFlow<List<QueueItem>> = _queue

    /**
     * Copia 1:1 de `_queue.value` como lista mutable, para poder
     * insertar/quitar/mover en el mismo índice que
     * player.addMediaItems()/removeMediaItem()/moveMediaItem() sin
     * tener que reconstruir MediaItems desde `_queue` en cada
     * operación. SIEMPRE se muta en el mismo bloque que la playlist
     * real del player -- nunca por separado.
     * ---
     * 1:1 copy of `_queue.value` as a mutable list, so we can
     * insert/remove/move at the same index as
     * player.addMediaItems()/removeMediaItem()/moveMediaItem() without
     * rebuilding MediaItems from `_queue` on every operation. ALWAYS
     * mutated in the same block as the player's real playlist -- never
     * separately.
     */
    private val queueItems: MutableList<QueueItem> = mutableListOf()

    /**
     * H08 PARTE 2 (S009) -- CoroutineScope propio, no viewModelScope
     * (PlayerManager no es un ViewModel), para la búsqueda de "artista
     * relacionado" + resolución de stream al terminar la cola.
     * SupervisorJob: un fallo en una continuación de Radio no debe
     * cancelar la capacidad de disparar la siguiente. Cancelado en
     * release().
     * ---
     * H08 PARTE 2 (S009) -- own CoroutineScope, not viewModelScope
     * (PlayerManager isn't a ViewModel), for the "related artist"
     * search + stream resolution when the queue ends. SupervisorJob:
     * a failure in one Radio continuation must not cancel the ability
     * to fire the next one. Cancelled in release().
     */
    private val managerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * S046 -- petición explícita de Miguel Ángel: *"quiero volver a
     * ponerlo como antes, quiero quitar lo del foco de la música...
     * cuando empezamos con el tema del foco, eso lo hemos roto por
     * completo. Antes, cuando sonaba una notificación, la música
     * seguía sonando igual. No se cortaba, no bajaba el volumen."*
     *
     * El mecanismo de `AudioFocusRequest` manual (S036-S041) se ha
     * quitado por completo -- pedir el foco de audio hacía que
     * CUALQUIER sonido transitorio de otra app (una notificación
     * cualquiera, no solo una llamada) disparase
     * `AUDIOFOCUS_LOSS_TRANSIENT` y pausara MiMoo, exactamente lo que
     * él no quería. Se vuelve al comportamiento original: ExoPlayer
     * sin ningún manejo de foco de audio, sigue sonando pase lo que
     * pase con otras apps.
     *
     * Lo único que se conserva es la detección de llamadas reales vía
     * `TelephonyManager` (S043-S044, ver `handleTelephonyCallStateChanged()`
     * más abajo) -- esa NO pide foco de audio en ningún momento, solo
     * escucha el estado real de la llamada telefónica, así que una
     * notificación de otra app nunca la dispara. `pausedByCallState`
     * es la bandera que usa, solo esa.
     */
    private var pausedByCallState = false

    /**
     * S039 (H15) -- log del 11/12 15:23: el manos libres del coche
     * (BT-CAR Kit) se desconectó 2 s antes de que la llamada pasara a
     * activa; MiMoo pausó «para no sonar por el altavoz» y, al colgar,
     * «IDLE sin pausa nuestra, no se reanuda»: se quedó parado. Si esa
     * pausa por desconexión ocurre poco antes de la llamada, cuenta
     * como pausa de la llamada.
     * ---
     * S039 (H15) -- an output-disconnect pause right before a call now
     * counts as the call's pause, so playback resumes after hanging up.
     */
    private var outputDisconnectPauseAtMs = 0L
    private var outputsBeforeDisconnectPause: Set<String> = emptySet()

    /**
     * S037 -- true while MiMooPlaybackService is alive (set by its own
     * onCreate()/onDestroy(), both on the main thread, same as every
     * caller here). Gates the startForegroundService() call above: it
     * is only needed to actually (re)start the service, never to ping
     * one that is already running.
     * ---
     * S037 -- true mientras MiMooPlaybackService está vivo (lo fija su
     * propio onCreate()/onDestroy(), ambos en el hilo principal, igual
     * que todo lo demás aquí). Sirve de compuerta para la llamada a
     * startForegroundService() de arriba: solo hace falta para
     * arrancar de verdad el servicio, nunca para hacer ping a uno que
     * ya está en marcha.
     */
    private var isServiceAlive = false

    /** Llamado por MiMooPlaybackService.onCreate(). */
    fun markServiceAlive() {
        isServiceAlive = true
    }

    /** Llamado por MiMooPlaybackService.onDestroy(). */
    fun markServiceDestroyed() {
        isServiceAlive = false
    }

    init {
        // S039 (H15) -- cambio de calidad del vídeo en directo en Ajustes.
        managerScope.launch(Dispatchers.Main) {
            uiPreferencesManager.videoStreamMaxHeight.drop(1).collect { onVideoStreamQualityChanged() }
        }
        // S037 -- petición explícita de Miguel Ángel: la nivelación de
        // audio en tiempo real (Opción A de 2026-08-23, DynamicsProcessing
        // en AudioNormalizer.kt, ya eliminado) se ha quitado por
        // completo. En la práctica el compresor de banda ancha subía
        // el volumen en los valles de UN MISMO tema -- "cargándose los
        // temas" -- sin conseguir que sonaran todos al mismo volumen
        // entre sí, que era el objetivo real (eso exigiría analizar y
        // guardar la ganancia de cada pista por adelantado, la Opción B
        // ya descartada en su día). Mejor dejar que cada tema conserve
        // sus propios altibajos de volumen.
        player.addListener(object : Player.Listener {
            // S039 (H15) -- proporción del vídeo para el reproductor.
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                val ratio = if (videoSize.width > 0 && videoSize.height > 0) {
                    videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                } else {
                    0f
                }
                _state.value = _state.value.copy(videoAspectRatio = ratio)
            }

            // S037 -- quién pausa/reanuda y por qué (asistente de voz, foco, ruido, usuario).
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                StreamingDebugLogger.log(
                    appContext,
                    "reproductor: playWhenReady=$playWhenReady motivo=$reason " +
                        "(1=usuario/app 2=foco 3=auricular 4=remoto 5=fin 6=salida suprimida) " +
                        "pausedByCallState=$pausedByCallState hilo=${Thread.currentThread().name} " +
                        StreamingDebugLogger.audioSnapshot(appContext),
                )
                val sinceResume = android.os.SystemClock.elapsedRealtime() - callResumeAtMs
                if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST &&
                    callResumeAtMs > 0L && sinceResume < 4_000L && !pausedByCallState
                ) {
                    // Una sola vez por llamada: pausa ajena nada más colgar, se reanuda.
                    callResumeAtMs = 0L
                    StreamingDebugLogger.log(
                        appContext,
                        "llamada: pausa ajena a ${sinceResume} ms de reanudar -- se vuelve a reanudar",
                    )
                    managerScope.launch {
                        kotlinx.coroutines.delay(500)
                        kotlinx.coroutines.withContext(Dispatchers.Main) { player.play() }
                    }
                }
            }

            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                StreamingDebugLogger.log(appContext, "reproductor: supresión=$playbackSuppressionReason")
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playbackStatsRecorder.onPlayingChanged(isPlaying)
                // Bug real reportado por Miguel Ángel (2026-08-24):
                // "a veces reanuda antes [de que acabe la llamada] y lo
                // hace durante la llamada". Causa real: no hay ningún
                // código propio de foco de audio en todo el proyecto --
                // se depende enteramente del manejo automático de
                // ExoPlayer (`ExoPlayer.Builder(appContext).build()`,
                // sin `setAudioAttributes()` explícito). Caso conocido
                // de Android: al contestar una llamada, puede haber un
                // hueco muy breve entre que el tono deja el foco y la
                // llamada en sí lo reclama -- ExoPlayer, en modo
                // automático, puede reanudar justo en ese hueco.
                //
                // Red de seguridad, sin pedir ningún permiso nuevo
                // (nada de READ_PHONE_STATE): `AudioManager.getMode()`
                // es de lectura libre, y devuelve MODE_IN_CALL /
                // MODE_IN_COMMUNICATION mientras hay una llamada
                // (normal o VoIP) en curso -- verificado contra la API
                // real antes de usarla. Si ExoPlayer reanuda mientras
                // el modo indica llamada activa, se vuelve a pausar al
                // instante, sin propagar siquiera el isPlaying=true al
                // resto de la app.
                // ---
                // Real bug reported by Miguel Ángel (2026-08-24):
                // "sometimes resumes early [before the call ends] and
                // does it during the call" -- ver el historial de
                // commits S036-S047 para la evolución completa de este
                // mecanismo. Estado actual: handleTelephonyCallStateChanged()
                // es el ÚNICO mecanismo de pausa/reanudación de
                // llamadas de toda la app (S046) -- ver su kdoc real.
                //
                // S047 -- bug real reportado por Miguel Ángel: "cuando
                // cuelgo, la música no vuelve a sonar". Causa real:
                // aquí mismo vivía una red de seguridad vieja (de la
                // época del mecanismo de AudioFocusRequest, ya
                // eliminado en S046) que se quedó por error -- cuando
                // handleTelephonyCallStateChanged() reanuda de verdad
                // al colgar (CALL_STATE_IDLE), llama a player.play(),
                // que dispara ESTE mismo onIsPlayingChanged(true) -- si
                // en ese instante exacto TelephonyManager.callState
                // todavía no se había actualizado a IDLE (aunque el
                // EVENTO ya hubiera llegado), esa red volvía a pausar,
                // DESHACIENDO la reanudación real -- y como no tocaba
                // `pausedByCallState`, esa bandera se quedaba en
                // `false` para siempre, así que nadie volvía a
                // intentar reanudar nunca más. Quitada por completo.
                _state.value = _state.value.copy(isPlaying = isPlaying)
                // S037 -- bug real reportado por Miguel Ángel: colgar
                // una llamada con MiMoo sonando en segundo plano dejaba
                // la app "cerrada" al terminar. Investigado con
                // notification_debug.txt real: el servicio NUNCA se
                // destruía durante la llamada (ninguna línea onDestroy()
                // entre el onCreate() de esa sesión y horas después,
                // misma instancia de ExoPlayer todo el rato) -- así que
                // la vieja suposición de este bloque ("llamar a
                // startForegroundService() con el servicio ya arrancado
                // es idempotente, no hace nada malo") era la raíz real
                // del bug, no una mitigación válida: Android 12+ (S)
                // evalúa la restricción de fondo en la LLAMADA misma,
                // no en si el servicio de destino ya existe, así que
                // repetirla desde un callback de telefonía (sin
                // Activity visible) la rechazaba igual --
                // ForegroundServiceStartNotAllowedException-- aunque el
                // servicio siguiera vivo y en primer plano todo el
                // tiempo. El try/catch de esa misma sesión evitaba el
                // crash, pero player.play() ya había reanudado el
                // ExoPlayer sin que la reanudación tuviera ningún
                // efecto real -- exactamente lo que Miguel Ángel
                // describió como "la aplicación está cerrada".
                //
                // Arreglo real: solo llamar a startForegroundService()
                // cuando el servicio NO está ya vivo (isServiceAlive,
                // fijado por MiMooPlaybackService.onCreate()/onDestroy()
                // más abajo). Si sigue vivo -- que es exactamente el
                // caso de colgar una llamada -- no hace falta ninguna
                // llamada al framework de servicios: el servicio ya
                // tiene la notificación puesta y la MediaSession
                // conectada, y basta con que el propio player() ya
                // reanudado (arriba) la actualice sola.
                // ---
                // S037 -- real bug reported by Miguel Ángel: ending a
                // call with MiMoo playing in the background left the
                // app "closed" afterward. Investigated with real
                // notification_debug.txt: the service was NEVER
                // destroyed during the call (no onDestroy() line
                // between that session's onCreate() and hours later,
                // same ExoPlayer instance throughout) -- so this
                // block's old assumption ("calling
                // startForegroundService() with the service already
                // running is idempotent, does nothing harmful") was the
                // actual root cause, not a valid mitigation: Android
                // 12+ (S) evaluates the background-start restriction on
                // the CALL itself, not on whether the target service
                // already exists, so repeating it from a telephony
                // callback (no visible Activity) got rejected just the
                // same -- ForegroundServiceStartNotAllowedException --
                // even though the service had been alive and foreground
                // the whole time. That same session's try/catch avoided
                // the crash, but player.play() had already resumed the
                // ExoPlayer with the resume having no real effect --
                // exactly what Miguel Ángel described as "the app is
                // closed".
                //
                // Real fix: only call startForegroundService() when the
                // service is NOT already alive (isServiceAlive, set by
                // MiMooPlaybackService.onCreate()/onDestroy() below). If
                // it's still alive -- exactly the hang-up-a-call case --
                // no service-framework call is needed at all: the
                // service already has its notification up and the
                // MediaSession connected, and the player itself (already
                // resumed above) updates it on its own.
                if (isPlaying && !isServiceAlive) {
                    try {
                        ContextCompat.startForegroundService(
                            appContext,
                            Intent(appContext, MiMooPlaybackService::class.java),
                        )
                    } catch (e: Exception) {
                        NotificationDebugLogger.log(
                            appContext, storageManager,
                            "onIsPlayingChanged() -- startForegroundService() rechazado: " +
                                "${e::class.java.simpleName}: ${e.message}",
                        )
                    }
                }
            }

            // onMediaItemTransition/onTimelineChanged cubren TODOS los
            // casos en que cambia la pista actual o el tamaño de la
            // playlist -- avance automático al terminar una pista
            // (ExoPlayer lo hace solo con una playlist real, ya no
            // hace falta el hack manual de "STATE_ENDED -> playNext()"
            // de antes), seekToNextMediaItem()/seekToPreviousMediaItem()
            // llamados desde la notificación del sistema, o cualquier
            // cambio disparado desde esta misma clase.
            // ---
            // onMediaItemTransition/onTimelineChanged cover ALL cases
            // where the current track or the playlist size changes --
            // automatic advance when a track ends (ExoPlayer does this
            // on its own with a real playlist, no longer needs the old
            // manual "STATE_ENDED -> playNext()" hack),
            // seekToNextMediaItem()/seekToPreviousMediaItem() called
            // from the system notification, or any change triggered
            // from this same class.
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                syncStateFromPlayer()
                // S037 -- diagnóstico de "repite temas en aleatorio": sin log
                // no se puede probar si el reproductor repite o si es la cola.
                StreamingDebugLogger.log(
                    appContext,
                    "cola: transición reason=$reason idx=${player.currentMediaItemIndex}/${queueItems.size} " +
                        "shuffle=${player.shuffleModeEnabled} repeat=${player.repeatMode} " +
                        "id=${queueItems.getOrNull(player.currentMediaItemIndex)?.youtubeId} " +
                        "título='${queueItems.getOrNull(player.currentMediaItemIndex)?.title}'",
                )
                playbackStatsRecorder.onItemChanged(
                    item = if (mediaItem == null) null else queueItems.getOrNull(player.currentMediaItemIndex),
                    isPlayingNow = player.isPlaying,
                    mimooutcastActive = manualAnchorActive,
                )
                // H08 PARTE 2 (S009, corrección tras prueba real --
                // el autoplay seguía sin funcionar). Se repone en dos
                // casos, no solo uno:
                //   - la pista que empieza a sonar es ya de Radio
                //     (reposición continua, igual que antes).
                //   - la pista que empieza a sonar es la ÚLTIMA de la
                //     cola (aunque sea la única, aunque no sea de
                //     Radio todavía) -- esto es lo que faltaba: en vez
                //     de esperar a STATE_ENDED para reaccionar
                //     (reactivo, y ExoPlayer no reanuda solo desde ahí
                //     de forma fiable), se empieza a rellenar la Radio
                //     EN CUANTO arranca la última pista (proactivo),
                //     mientras todavía está sonando. Así, cuando esa
                //     pista termina, ExoPlayer ya tiene la siguiente
                //     en su propia lista y avanza solo -- el mismo
                //     mecanismo de avance automático que ya funciona
                //     siempre para cualquier cola normal, sin
                //     necesitar resucitar el player desde
                //     STATE_ENDED.
                // ---
                // H08 PARTE 2 (S009, fix after real-device test --
                // autoplay still wasn't working). Tops up in two
                // cases now, not just one:
                //   - the track that starts playing is already a
                //     Radio one (same continuous top-up as before).
                //   - the track that starts playing is the LAST one
                //     in the queue (even if it's the only one, even if
                //     it isn't Radio yet) -- this was the missing
                //     piece: instead of waiting for STATE_ENDED to
                //     react (reactive, and ExoPlayer doesn't reliably
                //     resume from there on its own), Radio starts
                //     filling in AS SOON AS the last track starts
                //     (proactive), while it's still playing. So by the
                //     time that track finishes, ExoPlayer already has
                //     the next one in its own list and advances on its
                //     own -- the same auto-advance mechanism that
                //     already works for any normal queue, no need to
                //     resurrect the player from STATE_ENDED.
                val currentIndex = player.currentMediaItemIndex
                val currentItem = queueItems.getOrNull(currentIndex)
                // S034 -- la pista que acaba de empezar a sonar es una
                // ENCONTRADA EN VIVO (no de la semilla,
                // `mimooutcastSeedGenre == null`) dentro de una sesión
                // de miMooutCast que sí tiene una semilla activa para
                // este género (`mimooutcastSeedGenre` de sesión, no
                // confundir con el campo del mismo nombre en
                // `QueueItem`) -- se anota como sustituto del último
                // enlace roto sin sustituto todavía de ese género.
                // No-op limpio si no hay ningún roto pendiente (caso
                // normal: la mayoría de pistas en vivo no sustituyen
                // nada).
                if (manualAnchorActive &&
                    currentItem?.isFromRadio == true &&
                    currentItem.mimooutcastSeedGenre == null &&
                    mimooutcastSeedGenre != null &&
                    currentItem.youtubeId != null
                ) {
                    mimooutcastBrokenLinksLogger.recordReplacement(
                        genre = mimooutcastSeedGenre!!,
                        youtubeId = currentItem.youtubeId,
                        artist = currentItem.artist ?: "",
                        title = currentItem.title,
                    )
                }
                val isLastItem = queueItems.isNotEmpty() && currentIndex == queueItems.lastIndex
                // Bug real reportado por Miguel Ángel (2026-08-03) --
                // ver el comentario de QueueItem.isRadioStation. Una
                // emisora ShoutCast en directo nunca siembra ni
                // resetea el ancla de Radio: no tiene artista, no
                // tiene "canción siguiente", y NUNCA termina, así que
                // no hay ningún "después" que planificar.
                //
                // H15 (miMooutCast), S032 -- BLINDAJE EXPLÍCITO añadido
                // tras un bug real reportado por Miguel Ángel: "se nos
                // mete Radio" en medio de una sesión de miMooutCast --
                // confirmado con log real (`resolveAnchorWithFallbacks()`
                // disparándose con nombres sueltos ajenos al ancla, ver
                // ANNEX_H15.md, "COMPLETADAS EN S032" punto 14). Orden
                // explícita: *"hay que deshabilitar la radio cuando se
                // hace el minuscast"*. `!manualAnchorActive` hace que
                // este bloque -- cuyo único propósito es detectar "el
                // usuario acaba de arrancar una pista propia, hay que
                // resetear y re-anclar Radio desde ella" -- quede
                // completamente inerte mientras miMooutCast está en
                // marcha, sin depender de que `isFromRadio` llegue
                // siempre a tiempo en el ítem que dispara la transición
                // (no se ha podido reproducir el timing exacto del fallo
                // original, pero este blindaje es correcto de todos
                // modos: este bloque no tiene ningún propósito legítimo
                // mientras `manualAnchorActive` es `true`).
                if (isLastItem &&
                    !manualAnchorActive &&
                    currentItem?.isFromRadio != true &&
                    currentItem?.isRadioStation != true
                ) {
                    // H08 (S009, corrección tras corte a los 3 temas)
                    // -- se fija el "ancla": el artista que de verdad
                    // arrancó la Radio. Si la cadena de "relacionados"
                    // llega a un callejón sin salida más adelante
                    // (artista sin géneros en MusicBrainz), se
                    // reintenta desde aquí en vez de rendirse del
                    // todo -- ver topUpRadioQueueIfNeeded().
                    // ---
                    // H08 (S009, fix after cutting off at 3 tracks) --
                    // sets the "anchor": the artist that actually
                    // started Radio. If the "related" chain hits a
                    // dead end later on (an artist with no genres in
                    // MusicBrainz), it retries from here instead of
                    // giving up entirely -- see
                    // topUpRadioQueueIfNeeded().
                    // S025 -- EL NOMBRE DEL CANAL NO ENTRA EN EL ANCLA.
                    // NUNCA, POR NINGUNA VÍA.
                    //
                    // Orden de Miguel Ángel, sin matices: *"el canal no
                    // tiene absolutamente nada que ver con el ancla.
                    // ¿Qué vamos a anclar, con el nombre del canal?
                    // Esto va de canciones, títulos de canciones y
                    // nombres de grupos y artistas. No va de nombres de
                    // canales."*
                    //
                    // S024 retiró el canal de la CASCADA de intentos
                    // (ver resolveAnchorWithFallbacks), pero lo dejó
                    // vivo aquí, que es donde de verdad nacía: era la
                    // SEMILLA de la identidad del ancla. Consecuencias
                    // reales, medidas en el log de S024:
                    //
                    //   1. El log entero decía ancla='OlvidadasCanciones'
                    //      -- el nombre de un canal de recopilaciones --
                    //      cuando el tema era de Pistones.
                    //   2. Peor que cosmético: ese nombre es el que
                    //      alimenta `anchorExclusion` en
                    //      fetchRoundCandidate(). Se estaba excluyendo
                    //      de la radio a un artista que no existe,
                    //      mientras el ancla real quedaba libre para
                    //      volver a salir sorteada en su propia radio.
                    //
                    // La identidad se siembra ahora solo de lo que
                    // describe el CONTENIDO del vídeo: el artista
                    // estructurado de H05 y, si no lo hay, el artista
                    // partido del propio título ("Artista - Canción").
                    // Si no hay ninguno de los dos, no hay ancla y la
                    // Radio no arranca sobre este tema -- mismo
                    // principio ya establecido más abajo: antes no
                    // arrancar que anclar en ruido.
                    // ---
                    // S025 -- the channel name is never part of the
                    // anchor, by any route. Identity is seeded only from
                    // what describes the video's CONTENT: H05's
                    // structured artist, else the artist parsed from the
                    // title. Neither means no anchor, and Radio simply
                    // doesn't start on this track.
                    // S027 -- MARCADOR DE SESIÓN. Orden de Miguel Ángel
                    // al ver el log mezclar tres anclas seguidas
                    // (Led Zeppelin, Beethoven, Ilegales) sin separación
                    // ninguna: cada vez que una pista propia nueva podría
                    // arrancar Radio es el punto natural para marcar el
                    // corte -- se sepa todavía si va a haber ancla o no.
                    //
                    // CORRECCIÓN EN LA MISMA SESIÓN: `onMediaItemTransition`
                    // es un callback SÍNCRONO de ExoPlayer.Listener, corre
                    // en el hilo principal -- no una suspend function. La
                    // primera versión de este log llamaba directamente
                    // a `RadioDebugLogger.log()`, que hace lectura+escritura
                    // de fichero bloqueante (SAF), en el hilo principal.
                    // Miguel Ángel reportó justo después "ya no loguea" --
                    // se lanza ahora en `managerScope` (Dispatchers.IO),
                    // igual que el resto de llamadas a este mismo log en
                    // toda la clase.
                    val sessionTrackTitle = currentItem?.title
                    managerScope.launch {
                        RadioDebugLogger.log(
                            appContext, storageManager,
                            "=== NUEVA SESIÓN DE RADIO -- pista propia: '$sessionTrackTitle' ===",
                        )
                    }
                    radioAnchorArtist = currentItem?.artist?.takeIf { it.isNotBlank() }
                        ?: parseArtistFromTitle(currentItem?.title)
                    // S025 -- el artista estructurado de H05 es el
                    // primer peldaño de la cascada y se guarda SIEMPRE.
                    // Antes se guardaba solo si difería del nombre del
                    // canal; con el canal fuera, esa condición dejaría
                    // el peldaño vacío justo cuando el dato es bueno
                    // (radioAnchorArtist ya sería ese mismo artista).
                    // ---
                    // S025 -- H05's structured artist is the cascade's
                    // first step and is now always stored.
                    radioAnchorArtistFallback = currentItem?.artist?.takeIf { it.isNotBlank() }
                    radioAnchorTrackTitle = currentItem?.title
                    // S010 -- nueva sesión de Radio: invalida el
                    // género+país cacheado y la lista de ya-usados de
                    // la sesión anterior, se recalculan de cero desde
                    // este nuevo artista en el próximo topUp.
                    // ---
                    // S010 -- new Radio session: invalidates the
                    // cached genre+country and the previous session's
                    // used-artists list, recalculated from scratch
                    // from this new artist on the next top-up.
                    radioAnchor = null
                    youtubeMixPending.clear()
                    youtubeMixSeeds.clear()
                    youtubeRelatedExhausted = false
                    // S039 -- Miguel Ángel, 27/12: con música, los
                    // relacionados de YouTube repiten artistas y temas y
                    // meten recopilatorios; la Radio por artistas de
                    // antes iba mejor. Con documentales y vídeos
                    // temáticos los relacionados sí van bien. Así que:
                    // tema con artista identificado -> Radio por
                    // artistas; sin artista (no es música) ->
                    // relacionados de YouTube.
                    // S039 -- Miguel Ángel, 27/12 20:30: probar los
                    // relacionados también con música, pero cribando lo
                    // repetido. Con artista identificado se criba
                    // (artista en los últimos 10, tema ya sonado,
                    // recopilatorios/mixes/versiones); sin artista
                    // (documentales) van tal cual.
                    radioUsesYoutubeRelated = true
                    // S039 -- 27/12 23:18: un documental de Júpiter salió
                    // con «artista» (Weyder) y se cribó como música: se
                    // tiraron todos los relacionados por durar más de
                    // 15 min y la Radio se paró. Lo que decide es la
                    // categoría que da el propio YouTube («Music»); si
                    // aún no se conoce, artista identificado y que el
                    // tema no pase de 15 min.
                    val seedCategory = streamResolver.categoryOf(currentItem?.youtubeId)
                    val seedSeconds = player.duration.takeIf { it > 0 }?.div(1000)
                    radioRelatedMusicMode = if (seedCategory != null) {
                        seedCategory.equals("Music", ignoreCase = true)
                    } else {
                        !currentItem?.artist.isNullOrBlank() &&
                            (seedSeconds == null || seedSeconds <= RADIO_MAX_TRACK_SECONDS)
                    }
                    val radioMode = if (radioRelatedMusicMode) {
                        "relacionados de YouTube cribados para música " +
                            "(categoría=${seedCategory ?: "?"}, artista: ${currentItem?.artist}, ${seedSeconds ?: "?"} s)"
                    } else {
                        "relacionados de YouTube sin criba, no es música " +
                            "(categoría=${seedCategory ?: "?"}, artista: ${currentItem?.artist}, ${seedSeconds ?: "?"} s)"
                    }
                    managerScope.launch {
                        RadioDebugLogger.log(appContext, storageManager, "Radio: modo $radioMode")
                    }
                    // H15 -- una pista propia nueva del usuario vuelve
                    // siempre al modo automático, aunque la sesión
                    // anterior fuera de ancla manual.
                    manualAnchorActive = false
                    // H15 (miMooutCast), S032 -- mismo motivo que en
                    // clearQueue(): una corrutina de reposición de la
                    // sesión anterior, si seguía viva (atascada en
                    // red), debe cancelarse aquí también, no solo en
                    // clearQueue().
                    topUpJob?.cancel()
                    isRadioTopUpRunning = false
                    // H15 (miMooutCast), S032 -- una pista propia nueva
                    // SIEMPRE puede continuar con normalidad, aunque un
                    // vaciado de cola anterior hubiera dejado
                    // `radioStayStopped = true`. Ver `clearQueue(stayStopped)`.
                    radioStayStopped = false
                    radioUsedArtists.clear()
                    miMooutCastRecentArtists.clear()
                    radioRecentArtists.clear()
                    radioTracksAccepted = 0
                    radioPortionUsed.clear()
                    radioPortionExhausted.clear()
                    radioUsedSongs.clear()
                    radioUsedTitles.clear()
                    radioUnusableArtistsThisRound.clear()
                    radioRoundKnownCount = 0
                    radioRoundDiscoCount = 0
                    radioRoundUnknownCount = 0
                    radioRoundArtists.clear()
                    radioPendingKnown.clear()
                    radioPendingDisco.clear()
                    radioPendingUnknown.clear()
                    radioClassicalDiscoExhausted = false
                    // S027 -- bug real reportado por Miguel Ángel: "The
                    // Logical Song" de Supertramp, la propia pista que
                    // arranca la sesión de Radio, volvía a sonar más
                    // tarde en la misma sesión. `fetchFromKnown()`
                    // empieza agotando los TEMAS CATALOGADOS del propio
                    // ancla -- si esta pista está en el diccionario de
                    // éxitos de Supertramp (lo normal, es su tema más
                    // conocido), podía volver a salir como si fuera
                    // nueva porque nunca se había añadido a
                    // `radioUsedSongs`/`radioUsedTitles`: esos
                    // conjuntos solo se rellenaban con lo que la
                    // propia Radio iba sirviendo, nunca con la pista de
                    // origen. Se añade aquí, justo tras limpiarlos, para
                    // que la pista ancla cuente como "ya sonada" desde
                    // el primer momento.
                    currentItem?.title?.let { title ->
                        titleKey(title).takeIf { it.isNotBlank() }?.let { radioUsedTitles.add(it) }
                        radioAnchorArtist?.takeIf { it.isNotBlank() }?.let { anchorArtist ->
                            radioUsedSongs.add(knownHitsRepository.songKey(anchorArtist, title))
                            // S027 -- bug real reportado por Miguel
                            // Ángel: la propia semilla (Radio Futura)
                            // no volvía a sonar en TODA la sesión,
                            // mientras Soda Stereo se repetía sin
                            // límite -- porque `anchorExclusion` en
                            // `fetchRoundCandidate()` excluía al ancla
                            // PARA SIEMPRE de ser candidato, en vez de
                            // solo dentro de la ronda como cualquier
                            // otro artista. Orden textual: *"antes de
                            // repetir Soda Stereo, repite Radio
                            // Futura, que ha sido la semilla"*. Se
                            // registra aquí en `radioRoundArtists`
                            // -- la misma exclusión de ronda que
                            // todos, ni más ni menos -- y se quita la
                            // exclusión permanente de más abajo.
                            radioRoundArtists.add(anchorArtist.lowercase())
                        }
                    }
                    radioUnknownOffset = 0
                    miMooutCastOffset = 0
                    miMooutCastTracksServed = 0
                    classicalTopGenreCache.clear()
                    classicalValidatedOrder = emptyList()
                    classicalValidatedIndex = 0
                    miMooutCastQueueTarget = RADIO_QUEUE_SIZE
                    radioKnownSongsExhausted = false
                    radioDiscoArtistsExhausted = false
                    radioLibraryArtistProfileCache.clear()
                    // S027 -- nueva pista propia: cualquier aviso de
                    // "¿quién es el artista?" pendiente de una pista
                    // anterior queda obsoleto, se limpia. Si esta
                    // pista tampoco tiene ancla, topUpRadioQueueIfNeeded()
                    // (llamado justo abajo) lo volverá a mostrar con el
                    // título correcto.
                    radioArtistPromptPending = false
                    _state.value = _state.value.copy(radioArtistPromptTrackTitle = null)
                }
                // Mismo motivo que el bloque de arriba: una emisora en
                // directo nunca dispara "qué suena después".
                //
                // S050 -- isLastItem se excluye en modo aleatorio
                // (mismo criterio que el STATE_ENDED de más abajo,
                // ver ese comentario para la causa real): la última
                // pista de una cola mezclada es arbitraria, no tiene
                // sentido disparar Radio de forma anticipada al
                // llegar a ella. isFromRadio NO se toca -- si ya
                // estamos DENTRO de una sesión de Radio en marcha,
                // seguir sirviéndola no es "disparar" Radio, es
                // continuarla.
                if (currentItem?.isRadioStation != true &&
                    (currentItem?.isFromRadio == true ||
                        (isLastItem && !player.shuffleModeEnabled))
                ) {
                    topUpRadioQueueIfNeeded()
                }
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                syncStateFromPlayer()
            }

            // H07 PARTE 3 -- si repeat/shuffle cambian por cualquier
            // vía (nuestros propios toggleRepeatMode()/
            // toggleShuffleMode(), o en el futuro un control nativo de
            // la notificación), el estado expuesto se sincroniza
            // igual que con la cola -- una única fuente de verdad
            // (player.repeatMode/player.shuffleModeEnabled), nunca un
            // booleano mantenido a mano por separado.
            // ---
            // H07 PART 3 -- if repeat/shuffle change through any path
            // (our own toggleRepeatMode()/toggleShuffleMode(), or in
            // the future a native notification control), the exposed
            // state is synced the same way as the queue -- a single
            // source of truth (player.repeatMode/
            // player.shuffleModeEnabled), never a hand-kept separate
            // boolean.
            override fun onRepeatModeChanged(repeatMode: Int) {
                syncStateFromPlayer()
            }

            override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
                syncStateFromPlayer()
            }

            /**
             * H08 PARTE 2 (S009) -- disparo de Radio: cuando la cola
             * termina de verdad (Player.STATE_ENDED, que ExoPlayer solo
             * alcanza al terminar la última pista SIN que haya
             * cíclico activado -- con REPEAT_MODE_ALL nunca se llega
             * a este estado, vuelve a la primera pista en su lugar).
             * Decisión explícita de Miguel Ángel: se dispara al acabar
             * la última canción, sin cíclico, sin ningún control
             * aparte que activar/desactivar.
             *
             * S050 -- excepción explícita añadida: en modo aleatorio
             * NUNCA se dispara Radio al terminar, sea cual sea el
             * tamaño de la cola ("da igual, no debe dispararse").
             * Causa real que llevó a esta decisión
             * (radio_relacionados_debug.txt, 2026-09-04): una cola
             * grande en aleatorio terminó en una pista acreditada a
             * 'Various Artists' -- resolveAnchor() la descarta a
             * propósito (no ancla Radio en un origen basura), el
             * fallback chocó con fallos de red reales, y
             * topUpRadioQueueIfNeeded() se rindió con backlog 0 -- la
             * reproducción se paró sin nada que sonar después. En vez
             * de arreglar la resolución de ancla para ESE caso
             * concreto, se corta el disparo entero en aleatorio: la
             * última pista de una cola mezclada es arbitraria por
             * diseño, no tiene sentido anclar Radio en ella.
             * ---
             * H08 PART 2 (S009) -- Radio trigger: when the queue
             * truly ends (Player.STATE_ENDED, which ExoPlayer only
             * reaches after the last track finishes WITHOUT cyclic
             * enabled -- with REPEAT_MODE_ALL this state is never
             * reached, it goes back to the first track instead).
             * Explicit decision from Miguel Ángel: fires when the last
             * song ends, no cyclic, no separate control to turn it on
             * or off.
             *
             * S050 -- explicit exception added: in shuffle mode Radio
             * NEVER fires on queue end, regardless of queue size.
             * Real cause behind this decision
             * (radio_relacionados_debug.txt, 2026-09-04): a large
             * shuffled queue ended on a track credited to 'Various
             * Artists' -- resolveAnchor() deliberately discards it,
             * the fallback hit real network failures, and
             * topUpRadioQueueIfNeeded() gave up with backlog 0 --
             * playback just stopped with nothing queued next. Rather
             * than fixing anchor resolution for that one case, the
             * trigger itself is cut entirely in shuffle: the last
             * track of a shuffled queue is arbitrary by design.
             */
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED &&
                    player.repeatMode == Player.REPEAT_MODE_OFF &&
                    !player.shuffleModeEnabled
                ) {
                    topUpRadioQueueIfNeeded()
                }
            }

            /**
             * S010 -- reportado por Miguel Ángel: tras rellenar la cola
             * de Radio con éxito (10 pistas, confirmado en
             * radio_relacionados_debug.txt), al terminar el primer
             * tema el indicador de "sonando ahora" saltaba a la
             * segunda pista pero no llegaba a sonar nada -- y ni
             * siquiera el botón "Siguiente" conseguía arrancarla.
             *
             * Causa real: este listener nunca implementaba
             * `onPlayerError()`. Cuando una URL de stream falla (una
             * de las pistas de Radio venía de una búsqueda de YouTube
             * dudosa -- "Charli xcx - Wink Wink" en vez del DJ "Wink"
             * buscado, posible causa del fallo de stream aunque no
             * confirmada), ExoPlayer dispara `onPlayerError` y pasa a
             * `Player.STATE_IDLE` -- un estado terminal del que
             * `player.play()` solo no saca al player, exactamente el
             * mismo problema ya documentado para `STATE_ENDED`
             * (`prepare()` obligatorio para reanudar, ver
             * `topUpRadioQueueIfNeeded()` más abajo). Como nadie
             * escuchaba el error, el player se quedaba callado sin
             * ningún aviso, y `playNext()` (que solo llama a
             * `seekToNextMediaItem()`, sin `prepare()`/`play()`)
             * tampoco lo resucitaba.
             *
             * Recuperación automática: se registra el error (con el
             * título de la pista que falló) y, si hay una pista
             * siguiente en la cola, se salta a ella y se fuerza
             * `prepare()` + `play()` -- mismo patrón exacto que el
             * fix de autoplay de S009. Así una URL rota no deja la
             * Radio muda entera, sigue con la siguiente pista sola.
             * ---
             * S010 -- reported by Miguel Ángel: after successfully
             * filling the Radio queue (10 tracks, confirmed in
             * radio_relacionados_debug.txt), when the first track
             * ended the "now playing" indicator jumped to the second
             * track but nothing actually played -- and not even the
             * "Next" button could get it going.
             *
             * Real cause: this listener never implemented
             * `onPlayerError()`. When a stream URL fails, ExoPlayer
             * fires `onPlayerError` and moves to `Player.STATE_IDLE` --
             * a terminal state that `player.play()` alone can't
             * recover from, the exact same gotcha already documented
             * for `STATE_ENDED`. Since nothing listened for the error,
             * the player just went silent with no warning, and
             * `playNext()` (which only calls `seekToNextMediaItem()`,
             * no `prepare()`/`play()`) couldn't resurrect it either.
             *
             * Automatic recovery: logs the error (with the title of
             * the track that failed) and, if there's a next track in
             * the queue, skips to it and forces `prepare()` + `play()`
             * -- the exact same pattern as the S009 autoplay fix. This
             * way one broken URL doesn't leave all of Radio silent, it
             * just continues with the next track on its own.
             */
            override fun onPlayerError(error: PlaybackException) {
                val failedIndex = player.currentMediaItemIndex
                val failedItem = queueItems.getOrNull(failedIndex)
                NotificationDebugLogger.log(
                    appContext, storageManager,
                    "onPlayerError() -- pista='${failedItem?.title}' " +
                        "isFromRadio=${failedItem?.isFromRadio} -- " +
                        "${error.errorCodeName}: ${error.message}",
                )
                run {
                    var cause: Throwable? = error.cause
                    val chain = StringBuilder()
                    var depth = 0
                    while (cause != null && depth < 4) {
                        chain.append(" <- ${cause.javaClass.simpleName}: ${cause.message?.take(200)}")
                        cause = cause.cause
                        depth++
                    }
                    StreamingDebugLogger.log(
                        appContext,
                        "onPlayerError() pista='${failedItem?.title}' youtubeId=${failedItem?.youtubeId} " +
                            "host=${runCatching { java.net.URI(failedItem?.uri.toString()).host }.getOrNull()} " +
                            "refreshAttempted=${failedItem?.refreshAttempted} -- ${error.errorCodeName}$chain",
                    )
                }
                // S039 -- YouTube limitó la sesión de yt-dlp: no se salta
                // la pista (cada siguiente fallaría igual y se vaciaría la
                // cola en segundos); se queda parada y se avisa.
                // ---
                // S039 -- rate-limited: stay on this track and warn.
                if (generateSequence(error as Throwable) { it.cause }
                        .any { it is YoutubeRateLimitedException }
                ) {
                    reportYoutubeRateLimited("reproducción de '${failedItem?.title}'")
                    return
                }
                // S039 -- pista perezosa con URL caducada (403): se olvida
                // la URL guardada y se vuelve a abrir una vez; el propio
                // reproductor la resuelve de nuevo.
                // ---
                // S039 -- lazy item with an expired URL: drop the cached
                // URL and reopen once.
                if (error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS &&
                    failedItem != null && failedItem.youtubeId != null &&
                    !failedItem.refreshAttempted && failedIndex >= 0 &&
                    StreamResolver.youtubeIdOfLazyUri(failedItem.uri) != null
                ) {
                    streamResolver.invalidate(failedItem.youtubeId)
                    val refreshed = failedItem.copy(refreshAttempted = true)
                    queueItems[failedIndex] = refreshed
                    player.replaceMediaItem(failedIndex, toMediaItem(refreshed))
                    sharedResolveLog(
                        "onPlayerError() -- URL perezosa caducada, se vuelve a resolver: '${failedItem.title}'",
                    )
                    player.prepare()
                    player.play()
                    return
                }
                // S038 -- ver el kdoc real de `QueueItem.refreshAttempted`.
                // ERROR_CODE_IO_BAD_HTTP_STATUS con un youtubeId conocido
                // es la señal de una URL de streaming caducada (cola
                // dejada horas sin reproducir), no necesariamente de un
                // vídeo roto de verdad -- se reintenta UNA vez con una
                // URL fresca antes de darlo por perdido y anotarlo como
                // enlace roto.
                if (error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS &&
                    failedItem != null && failedItem.youtubeId != null &&
                    !failedItem.refreshAttempted && failedIndex >= 0
                ) {
                    managerScope.launch {
                        val refreshedUri = try {
                            streamResolver.resolveAudioStreamUrl("https://youtu.be/${failedItem.youtubeId}")
                        } catch (e: Exception) {
                            null
                        }
                        withContext(Dispatchers.Main) {
                            // La cola pudo cambiar mientras se resolvía
                            // (el usuario borró/reordenó) -- se comprueba
                            // que la pista siga siendo la misma en ese
                            // índice antes de tocar nada.
                            if (refreshedUri != null && queueItems.getOrNull(failedIndex)?.uri == failedItem.uri) {
                                val refreshed = failedItem.copy(uri = refreshedUri, refreshAttempted = true)
                                queueItems[failedIndex] = refreshed
                                player.replaceMediaItem(failedIndex, toMediaItem(refreshed))
                                sharedResolveLog(
                                    "onPlayerError() -- URL caducada, refrescada con éxito: '${failedItem.title}'",
                                )
                                StreamingDebugLogger.log(appContext, "URL refrescada para '${failedItem.title}'")
                                player.prepare()
                                player.play()
                            } else {
                                sharedResolveLog(
                                    "onPlayerError() -- refresco de URL falló también: '${failedItem.title}', se descarta",
                                )
                                StreamingDebugLogger.log(
                                    appContext,
                                    "refresco de URL falló: '${failedItem.title}' (nueva URL=${refreshedUri != null}), se descarta",
                                )
                                skipPastError(failedItem)
                            }
                        }
                    }
                    return
                }
                // S039 (H15) -- log del 07/12: sin cobertura, cada pista
                // fallaba tras 1-6 min y se saltaba (unas 10 perdidas en
                // una hora). Con fallo de red, la pista espera a que
                // vuelva la conexión y se reintenta, sin saltar.
                if (failedItem != null && failedIndex >= 0 && isNetworkFailure(error)) {
                    waitForNetworkAndRetry(failedItem, failedIndex)
                    return
                }
                skipPastError(failedItem)
            }
        })
    }

    /** S039 (H15) -- pista que está esperando a la red, y reintentos con red presente. */
    private var networkWaitJob: Job? = null
    private var networkWaitYoutubeId: String? = null
    private var networkWaitRetriesWithConnection = 0

    /**
     * S039 (H15) -- ¿el error de reproducción es por falta de red (DNS,
     * conexión, tiempo agotado) y no por la pista?
     * ---
     * S039 (H15) -- is the playback error a network failure rather than
     * a problem with the track itself?
     */
    private fun isNetworkFailure(error: PlaybackException): Boolean {
        if (error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT
        ) {
            return true
        }
        return generateSequence(error as Throwable) { it.cause }.any { cause ->
            cause is java.net.UnknownHostException ||
                cause is java.net.SocketTimeoutException ||
                cause is java.net.ConnectException ||
                NETWORK_ERROR_MARKERS.any { marker -> cause.message?.contains(marker, ignoreCase = true) == true }
        }
    }

    /**
     * S039 (H15) -- sin conexión, la pista se queda donde está hasta que
     * vuelve la red y entonces se reintenta (sin límite). Si el móvil
     * SÍ tiene red pero la pista sigue dando fallo de red, se reintenta
     * cada 10 s hasta [NETWORK_WAIT_MAX_RETRIES_WITH_CONNECTION] veces y
     * luego se salta, para no quedarse atascado en una pista mala.
     * ---
     * S039 (H15) -- offline, the track waits for the network and is
     * retried; with network but repeated network errors, it is retried
     * a few times and then skipped.
     */
    private fun waitForNetworkAndRetry(failedItem: QueueItem, failedIndex: Int) {
        val wasPlaying = player.playWhenReady
        if (networkWaitYoutubeId != failedItem.youtubeId) {
            networkWaitYoutubeId = failedItem.youtubeId
            networkWaitRetriesWithConnection = 0
        }
        networkWaitJob?.cancel()
        networkWaitJob = managerScope.launch {
            if (networkConnectivityChecker.isConnected()) {
                networkWaitRetriesWithConnection++
                if (networkWaitRetriesWithConnection > NETWORK_WAIT_MAX_RETRIES_WITH_CONNECTION) {
                    StreamingDebugLogger.log(
                        appContext,
                        "fallo de red con conexión presente en '${failedItem.title}' " +
                            "${networkWaitRetriesWithConnection - 1} veces: se salta",
                    )
                    withContext(Dispatchers.Main) {
                        skipPastError(failedItem)
                    }
                    return@launch
                }
                StreamingDebugLogger.log(
                    appContext,
                    "fallo de red en '${failedItem.title}' con conexión presente: reintento " +
                        "$networkWaitRetriesWithConnection de $NETWORK_WAIT_MAX_RETRIES_WITH_CONNECTION en 10 s",
                )
                kotlinx.coroutines.delay(NETWORK_RETRY_DELAY_MS)
            } else {
                StreamingDebugLogger.log(
                    appContext,
                    "sin conexión: '${failedItem.title}' espera a que vuelva la red, sin saltar",
                )
                val waitStart = System.currentTimeMillis()
                while (!networkConnectivityChecker.isConnected()) kotlinx.coroutines.delay(NETWORK_POLL_MS)
                StreamingDebugLogger.log(
                    appContext,
                    "vuelve la red tras ${(System.currentTimeMillis() - waitStart) / 1000} s: " +
                        "se reintenta '${failedItem.title}'",
                )
                kotlinx.coroutines.delay(NETWORK_SETTLE_MS)
            }
            withContext(Dispatchers.Main) {
                if (player.currentMediaItemIndex != failedIndex ||
                    queueItems.getOrNull(failedIndex)?.youtubeId != failedItem.youtubeId
                ) {
                    return@withContext
                }
                failedItem.youtubeId?.let { streamResolver.invalidate(it) }
                player.prepare()
                if (wasPlaying) player.play()
            }
        }
    }

    /**
     * S038 -- extraído de `onPlayerError()` para poder llamarse tanto
     * directamente (error que no es de URL caducada) como tras un
     * intento de refresco fallido. Anota el enlace roto de la semilla
     * si aplica (S034) y avanza a la siguiente pista.
     */
    private fun skipPastError(failedItem: QueueItem?) {
        networkWaitYoutubeId = null
        networkWaitRetriesWithConnection = 0
        val seedGenre = failedItem?.mimooutcastSeedGenre
        val brokenYoutubeId = failedItem?.youtubeId
        if (seedGenre != null && brokenYoutubeId != null) {
            mimooutcastBrokenLinksLogger.recordBroken(
                genre = seedGenre,
                youtubeId = brokenYoutubeId,
                artist = failedItem.artist ?: "",
                title = failedItem.title,
            )
        }
        if (player.hasNextMediaItem()) {
            // S039 -- con la resolución perezosa, una cola restaurada en
            // pausa (app recién abierta) puede fallar al prepararse; saltar
            // no debe ponerla a sonar sola. Si ya sonaba, sigue sonando.
            // ---
            // S039 -- skipping keeps the previous play/pause intent.
            val wasPlaying = player.playWhenReady
            player.seekToNextMediaItem()
            player.prepare()
            if (wasPlaying) player.play()
        }
    }

    /**
     * H08 PARTE 2 (S009, corrección tras prueba real de Miguel Ángel).
     * Dos fallos del primer diseño (una sola pista añadida al llegar
     * a STATE_ENDED):
     *
     * 1. **No reanudaba sola.** `player.play()` no basta para salir
     *    de `Player.STATE_ENDED` -- Media3 documenta que hay que
     *    volver a llamar a `prepare()` para reanudar desde ese
     *    estado terminal. Sin esto, la pista se añadía a la cola
     *    pero se quedaba esperando a que Miguel Ángel pulsara
     *    reproducir a mano.
     * 2. **Una sola pista no es "radio".** Petición explícita tras
     *    probarlo: mantener siempre hasta `RADIO_QUEUE_SIZE` (10)
     *    pistas de Radio por delante en la cola, reponiendo una cada
     *    vez que la que suena termina -- no esperar a quedarse sin
     *    nada para buscar la siguiente.
     *
     * `topUpRadioQueueIfNeeded()` se llama desde dos sitios del
     * listener de ExoPlayer:
     *   - `onPlaybackStateChanged` en STATE_ENDED -- arranque inicial,
     *     cuando la cola de verdad se queda sin nada.
     *   - `onMediaItemTransition`, pero SOLO si la pista a la que se
     *     acaba de saltar es ella misma de Radio (`isFromRadio`) --
     *     así nunca se dispara mientras todavía queda contenido propio
     *     del usuario en cola, sin necesitar ningún flag de modo
     *     aparte: "estamos reproduciendo algo que puso la Radio" ya
     *     es la señal de que estamos en territorio de Radio.
     *
     * `isRadioTopUpRunning` evita relanzar la corrutina de reposición
     * si ya hay una en marcha (p.ej. el propio seekTo() del primer
     * disparo provoca un onMediaItemTransition que llamaría otra vez).
     * ---
     * H08 PARTE 2 (S009, fix after Miguel Ángel's real-device test).
     * Two failures of the first design (a single track added on
     * reaching STATE_ENDED):
     *
     * 1. **Didn't resume on its own.** `player.play()` alone isn't
     *    enough to leave `Player.STATE_ENDED` -- Media3 documents
     *    that `prepare()` must be called again to resume from that
     *    terminal state. Without this, the track got added to the
     *    queue but sat waiting for Miguel Ángel to tap play by hand.
     * 2. **A single track isn't "radio".** Explicit request after
     *    testing it: always keep up to `RADIO_QUEUE_SIZE` (10) Radio
     *    tracks queued ahead, replenishing one every time the
     *    currently-playing one finishes -- don't wait to run
     *    completely dry before looking for the next one.
     *
     * `topUpRadioQueueIfNeeded()` is called from two places in
     * ExoPlayer's listener:
     *   - `onPlaybackStateChanged` on STATE_ENDED -- initial kickoff,
     *     when the queue truly has nothing left.
     *   - `onMediaItemTransition`, but ONLY if the track just jumped
     *     to is itself a Radio one (`isFromRadio`) -- this way it
     *     never fires while the user's own content is still queued,
     *     with no separate mode flag needed: "we're playing something
     *     Radio added" is itself the signal that we're in Radio
     *     territory.
     *
     * `isRadioTopUpRunning` avoids relaunching the top-up coroutine if
     * one is already running (e.g. the first trigger's own seekTo()
     * causes an onMediaItemTransition that would call it again).
     */
    private var isRadioTopUpRunning = false
    /**
     * H15 (miMooutCast), S032 -- ver el kdoc completo de
     * `clearQueue(stayStopped: Boolean)`. `true` mientras el último
     * vaciado de cola fue explícito (botón "vaciar cola") y no el
     * arranque de una sesión nueva -- en ese estado,
     * `topUpRadioQueueIfNeeded()` no debe intentar continuar nada, ni
     * para miMooutCast ni para la Radio.
     */
    private var radioStayStopped = false
    /**
     * H15 (miMooutCast), S032 -- referencia cancelable de la corrutina
     * de `topUpRadioQueueIfNeeded()`. Ver el comentario junto a su
     * `managerScope.launch{}` y `clearQueue()`, que la cancela.
     */
    private var topUpJob: Job? = null

    /**
     * H15 (miMooutCast), S032 -- ver el kdoc completo junto a
     * `startRadioFromManualAnchor()` y `cancelMimooutcastSearch()`.
     * `Job` de la búsqueda del primer tema, para que se pueda cancelar
     * de verdad si el usuario deja de esperar (botón "dejar de
     * buscar") o si empieza a sonar cualquier otra cosa (`playQueue()`
     * la cancela al principio).
     */
    private var initialSearchJob: Job? = null

    /**
     * H08 (S009) -- el artista que arrancó la Radio (el último tema
     * "propio" del usuario, no de Radio, antes de que empezara a
     * reponer).
     *
     * `radioAnchor` (S010, rediseño de sesión-ancla) -- género+país
     * calculados UNA SOLA VEZ a partir de `radioAnchorArtist`, ver
     * RadioRepository.resolveAnchor(). Se cachea aquí para no volver a
     * resolverlo en cada salto de la cadena -- justo el bug que
     * arregla este rediseño (antes se recalculaba el género del
     * artista recién añadido en cada salto, y "derivaba" con el
     * tiempo: Jeff Mills, techno, acababa en Led Zeppelin, rock,
     * varios saltos después).
     *
     * `radioUsedArtists` -- nombres ya sugeridos en esta sesión, para
     * no repetir siempre el mismo puñado de candidatos del mismo
     * género+país fijo.
     *
     * Los tres se resetean juntos cuando arranca una sesión de Radio
     * genuinamente nueva (ver onMediaItemTransition más arriba).
     * ---
     * H08 (S009) -- the artist that started Radio.
     *
     * `radioAnchor` (S010, anchor-session redesign) -- genre+country
     * computed ONCE from `radioAnchorArtist`. Cached here so it's not
     * re-resolved on every hop of the chain.
     *
     * `radioUsedArtists` -- names already suggested this session.
     *
     * All three get reset together when a genuinely new Radio session
     * starts.
     */
    private var radioAnchorArtist: String? = null
    private var radioAnchorArtistFallback: String? = null
    private var radioAnchorTrackTitle: String? = null
    private var radioAnchor: RadioAnchor? = null

    /**
     * H15 (miMooutCast) -- `true` cuando la sesión de Radio en curso
     * arrancó desde un ancla elegida A MANO (género/origen/década,
     * `PlayerManager.startRadioFromManualAnchor()`), no desde una
     * pista propia sonando. Orden explícita de Miguel Ángel: nada de
     * cupos ni de rondas de 10 aquí -- es simplemente ir poniendo
     * temas que encajen, uno detrás de otro, sin repetir. Cuando es
     * `true`, `fetchOneRadioTrack()` llama a
     * `fetchSimpleManualCandidate()` en vez de a
     * `fetchRoundCandidate()` (el motor de cupos de la Radio
     * automática) -- mismo resto de la maquinaria de arranque/relleno
     * de cola (`topUpRadioQueueIfNeeded()`), solo cambia CÓMO se
     * encuentra cada candidato.
     */
    // H15 (miMooutCast), S032 -- delega en `mimooutcastSessionFlag`
    // como ÚNICA fuente de verdad, en vez de mantener un booleano
    // propio en paralelo que podría desincronizarse. Ver el kdoc de
    // MiMooutcastSessionFlag -- RadioRepository/AnchorDictionary leen
    // la misma bandera para enrutar su propio log de depuración.
    private var manualAnchorActive: Boolean
        get() = mimooutcastSessionFlag.active
        set(value) {
            mimooutcastSessionFlag.active = value
            // S039 (H15) -- botón «No es de este género».
            val genre = if (value) radioAnchor?.genre?.takeIf { it.isNotBlank() } else null
            _state.value = _state.value.copy(miMooutCastGenre = genre)
        }

    /** S039 (H15) -- artistas vetados para el género de la sesión de miMooutCast, en minúsculas. */
    private var genreMismatchArtistsLower: Set<String> = emptySet()

    /**
     * S039 (H15) -- botón «No es de este género» del reproductor: el
     * artista deja de salir en el género de la sesión de miMooutCast
     * en curso (y solo en ese), y se quitan de la cola los temas suyos
     * que aún no han sonado. Queda en el log de miMooutCast para
     * pasarlo a la lista de vetos de la app. Devuelve `true` si se
     * vetó.
     * ---
     * S039 (H15) -- "not this genre": removes the artist from the
     * current miMooutCast genre only, and drops its pending queue
     * items. Logged so it can be folded into the app's veto asset.
     */
    suspend fun markArtistNotInMiMooutCastGenre(artist: String): Boolean {
        val genre = radioAnchor?.genre?.takeIf { manualAnchorActive && it.isNotBlank() } ?: return false
        if (artist.isBlank()) return false
        genreMismatchArtistRepository.add(artist, genre)
        genreMismatchArtistsLower = genreMismatchArtistRepository.artistsLowerForGenre(genre)
        val artistLower = artist.lowercase()
        var removed = 0
        withContext(Dispatchers.Main) {
            val current = player.currentMediaItemIndex
            for (i in queueItems.indices.reversed()) {
                if (i > current && queueItems[i].artist?.lowercase() == artistLower) {
                    queueItems.removeAt(i)
                    player.removeMediaItem(i)
                    removed++
                }
            }
            syncStateFromPlayer()
        }
        MimooutcastDebugLogger.log(
            appContext, storageManager,
            "VETO DE GÉNERO (usuario): artista='$artist' género='${com.miguelaetxio.mimoo.data.local.repository.GenreMismatchArtistRepository.normalizeGenre(genre)}' " +
                "-- quitados $removed temas suyos de la cola",
        )
        return true
    }

    /**
     * S086 -- petición explícita de Miguel Ángel, decisión final tras
     * el bug real de la Radio parándose en aleatorio con temas
     * "Various Artists" de una lista en streaming: "la radio la vamos
     * a anular cuando se reproduce una lista. Anulada por completo."
     * En vez de perseguir cada resquicio por el que la Radio podía
     * colarse pese al bloqueo de aleatorio (S050) -- el chequeo de
     * `isFromRadio == true` en el disparo anticipado, por ejemplo,
     * saltaba ESE bloqueo por completo -- se corta de raíz: mientras
     * esto sea `true`, `topUpRadioQueueIfNeeded()` no hace nada, sea
     * cual sea el modo aleatorio/cíclico o cualquier otra condición.
     *
     * Se pone a `true` SOLO desde `playQueue(..., isPlaylist = true)`
     * (usado en exclusiva por
     * `PlaylistRepository.playPlaylistById()`), y a `false` en
     * cualquier otro arranque de reproducción "desde cero" (álbum,
     * artista, favoritos, Radio manual, emisora en directo...) -- así
     * no se queda pegado a `true` si se pasa de reproducir una lista a
     * cualquier otra cosa sin pasar por clearQueue().
     */
    private var currentQueueIsPlaylist: Boolean = false

    /**
     * H15 (miMooutCast), S032 -- `resolveYoutubeCandidate()` es
     * compartida por Radio y miMooutCast; sus propias trazas deben ir
     * al archivo de quien la está usando de verdad, nunca mezclarse.
     * Orden explícita y repetida de Miguel Ángel: el debug de Radio no
     * debe tocarse en absoluto mientras se usa miMooutCast.
     */
    /**
     * S039 -- inicio de la búsqueda del primer tema de miMooutCast
     * (`elapsedRealtime`), para `logFirstTrackStep()`.
     */
    @Volatile
    private var miMooutCastFirstSearchStartMs = 0L

    /**
     * S039 -- log del móvil del 06/12: el primer tema de Años 80 tardó
     * 9.396 ms (tope 10 s) y 4,7 s pasaron antes de resolver el audio
     * sin ninguna línea que diga en qué. Marca cada paso del primer
     * tema con los ms desde el inicio; solo en la búsqueda del primer
     * tema (`EagerStreamResolution`), no en el relleno.
     * ---
     * S039 -- timing of each step of the first miMooutCast track.
     */
    private suspend fun logFirstTrackStep(step: String) {
        if (!manualAnchorActive) return
        if (kotlin.coroutines.coroutineContext[EagerStreamResolution] == null) return
        val ms = android.os.SystemClock.elapsedRealtime() - miMooutCastFirstSearchStartMs
        MimooutcastDebugLogger.log(appContext, storageManager, "primer tema, +$ms ms: $step")
    }

    private fun sharedResolveLog(line: String) {
        if (manualAnchorActive) {
            MimooutcastDebugLogger.log(appContext, storageManager, line)
        } else {
            RadioDebugLogger.log(appContext, storageManager, line)
        }
    }

    /**
     * S026 -- true tras un `TrackExistence.NetworkUnavailable` tratando
     * de verificar un candidato de la Radio. Gatea `topUpRadioQueueIfNeeded()`
     * (ver ahí) hasta que el usuario pulse "reintentar" -- ver
     * `dismissRadioNetworkLost()`.
     */
    @Volatile
    private var radioNetworkLost = false

    /**
     * S027 -- true cuando `topUpRadioQueueIfNeeded()` se ha detenido
     * porque la pista propia que arrancaría la Radio no tiene ancla
     * (ni artista estructurado ni "Artista - Canción" en el título) y
     * está esperando la respuesta del modal "¿Quién es el artista?".
     * Gatea `topUpRadioQueueIfNeeded()` igual que `radioNetworkLost`,
     * hasta que el usuario responda -- ver `submitRadioArtist()` -- o
     * cancele -- ver `dismissRadioArtistPrompt()`.
     */
    @Volatile
    private var radioArtistPromptPending = false

    /**
     * S027 -- pista de streaming en espera de que el usuario responda
     * al modal "¿Quién es el artista?" disparado por `play()`. Nunca
     * lleva `channelTitle` -- el canal no interviene en este flujo.
     */
    @Volatile
    private var pendingStreamPlayback: QueueItem? = null

    /**
     * S020 -- las TRES porciones de la Radio, tal como las cerró
     * Miguel Ángel (ver `DOCS/ANNEX_H08.md`, "Las TRES porciones y el
     * reparto dinámico"):
     *
     * - `KNOWN`  -- 1º temas conocidos, 2º artistas conocidos con
     *               temas no catalogados.
     * - `DISCO`  -- 1º artistas de la biblioteca local, 2º más temas
     *               de esos mismos artistas.
     * - `UNKNOWN`-- artistas sin éxito catalogado, vía MusicBrainz.
     */
    private enum class RadioPortion { KNOWN, DISCO, UNKNOWN }

    /**
     * `radioTracksAccepted` cuenta TODAS las pistas que Radio ha
     * añadido de verdad esta sesión; `radioPortionUsed`, cuántas ha
     * puesto cada porción. Se reinician junto con `radioAnchor`.
     *
     * `radioPortionExhausted` -- porciones muertas. Su porcentaje se
     * reparte a partes iguales entre las vivas, ver
     * `effectiveQuotaPercent()`.
     *
     * `radioUsedSongs` -- **exclusión DURA**, claves `artista|canción`
     * ya servidas (ver `KnownHitsRepository.songKey`). S020, orden
     * textual: *"si hay que repetir artista se repite. Mientras, no se
     * repite canción hasta que no quede más remedio."*
     *
     * `radioUsedArtists` -- **preferencia SUAVE** desde S020. Hasta
     * entonces excluía artistas de forma dura, y eso era lo que
     * forzaba las degradaciones de género que había que eliminar.
     */
    private var radioTracksAccepted = 0
    private val radioPortionUsed = mutableMapOf<RadioPortion, Int>()
    private val radioPortionExhausted = mutableSetOf<RadioPortion>()
    private val radioUsedArtists = mutableSetOf<String>()
    private val radioUsedSongs = mutableSetOf<String>()

    /**
     * S037 -- bug real encontrado en el propio log de Miguel Ángel:
     * con "Conocido en España" encendido, un candidato del diccionario
     * que falla la resolución de YouTube ("0 de 6 resultados pasaron
     * el filtro") podía volver a salir sorteado por `randomHit()` una y
     * otra vez dentro de la MISMA sesión -- "Platero y Tú", "Boikot",
     * "Celtas Cortos", "La Frontera" se repitieron 3-4 veces cada una
     * en un solo log, siempre fallando igual. `radioUsedSongs` solo
     * excluye lo YA SERVIDO con éxito, nunca lo intentado y fallido --
     * de ahí que `excludeSongKeys` no bastara.
     *
     * Este set marca "artista+canción que YA se intentó resolver esta
     * sesión y no dio nada verificable" -- se pasa SUMADO a
     * `radioUsedSongs` como `excludeSongKeys` de `randomHit()`, para
     * que el mismo callejón sin salida no se vuelva a intentar nunca
     * dentro de la misma sesión.
     */
    private val radioUnresolvableSongs = mutableSetOf<String>()

    /**
     * H15 (miMooutCast) -- ventana DURA de no-repetición de artista,
     * EXCLUSIVA de este modo. Instrucción explícita y repetida de
     * Miguel Ángel (2026-08-07), tras un malentendido previo sobre
     * "biblioteca local"/cupos que NO aplican a miMooutCast: *"la
     * única regla es no repetir tema jamás y no repetir artista en
     * una ventana de 10 temas"*. A diferencia de `radioUsedArtists`
     * (preferencia blanda, toda la sesión, EXCLUSIVO de la Radio
     * automática -- nunca tocar su comportamiento desde aquí), aquí
     * el veto es DURO dentro de la ventana y desaparece pasados 10
     * temas: `fetchSimpleManualCandidate()` descarta cualquier
     * candidato cuyo artista esté en esta cola, sin excepción ni
     * "hasta que no quede más remedio". Un `ArrayDeque` de tamaño
     * máximo 10, FIFO -- ver `rememberMiMooutCastArtist()`.
     * ---
     * H15 (miMooutCast) -- HARD artist-repeat window, EXCLUSIVE to
     * this mode. Explicit, repeated instruction from Miguel Ángel
     * (2026-08-07): "the only rule is never repeat a song, and never
     * repeat an artist within a window of 10 tracks." Unlike
     * `radioUsedArtists` (soft, session-wide, EXCLUSIVE to automatic
     * Radio -- never touch its behavior from here), the veto here is
     * HARD within the window and disappears after 10 tracks:
     * `fetchSimpleManualCandidate()` discards any candidate whose
     * artist is in this queue, no exceptions, no "unless there's
     * truly nothing else." A max-size-10 FIFO `ArrayDeque` -- see
     * `rememberMiMooutCastArtist()`.
     */
    private val miMooutCastRecentArtists = ArrayDeque<String>()

    private fun rememberMiMooutCastArtist(artist: String?) {
        if (artist.isNullOrBlank()) return
        miMooutCastRecentArtists.addLast(artist)
        while (miMooutCastRecentArtists.size > 10) {
            miMooutCastRecentArtists.removeFirst()
        }
    }

    /**
     * S027 -- artistas cuyos temas encontrados ya se comprobaron
     * TODOS de década distinta a la del ancla, esta sesión. Caso real
     * reportado por Miguel Ángel con log: sesión anclada en AC/DC
     * (1990), 'Thin Lizzy' propuesto 11 veces, 'Them' 11 veces, 'The
     * Spencer Davis Group' 10 veces, 'Status Quo' 10 veces -- 42 de
     * ~45 sugerencias de la sesión fueron repetir los mismos cuatro
     * artistas ya fallidos, porque `triedNames` en `fetchFromUnknown()`
     * es una variable LOCAL que se reinicia en cada ronda, sin memoria
     * de una ronda a la siguiente. El diccionario local no guarda
     * década por artista (solo género y país), así que
     * `suggestRelatedArtist()` no puede saber de antemano que un
     * artista no encaja en década -- pero una vez que
     * `resolveYoutubeCandidate()` lo comprueba y falla, no hay motivo
     * para volver a proponerlo en la misma sesión: su catálogo no
     * cambia entre una ronda y la siguiente. Se rellena en
     * `resolveYoutubeCandidate()`, se limpia junto con
     * `radioUsedSongs`/`radioUsedTitles` al arrancar sesión.
     */
    private val radioUnusableArtistsThisRound = mutableSetOf<String>()

    /**
     * H16 -- Lista Negra: nombres de artista tal cual guardados en
     * `disliked_artists`, en minúsculas -- MISMO criterio de
     * comparación que el resto de esta clase usa para excludeArtists/
     * avoidArtists/radioRoundArtists (`.lowercase()`, no
     * `SearchNormalizer.normalizeArtistName()`), para no introducir un
     * segundo criterio de igualdad de nombres dentro de la misma
     * cascada. Releído al empezar cada `fetchRoundCandidate()`
     * (`refreshDislikedSnapshots()`) -- barato (consulta Room local) y
     * hace que un "no me gusta" añadido a mitad de sesión surta efecto
     * en la vuelta siguiente, sin esperar a una sesión de Radio nueva.
     * EXCLUSIÓN DURA: se mezcla en los mismos sets ya usados como
     * exclusión dura (nunca en los `avoid*`, que son preferencia
     * blanda) -- si eso deja una cuota sin candidatos, la cuota se
     * queda sin candidatos, misma degradación normal que ya usa el
     * resto de la cascada 80/10/10.
     */
    private var dislikedArtistNamesLower: Set<String> = emptySet()

    /** H16 -- ver el kdoc de `dislikedArtistNamesLower`. Claves de `DislikedTrackRepository.key()`, listas para comparar contra `DislikedTrackRepository.key(item.artist, item.title)`. */
    private var dislikedTrackKeysSnapshot: Set<String> = emptySet()

    /** H16 -- releído al principio de cada `fetchRoundCandidate()`. */
    private suspend fun refreshDislikedSnapshots() {
        dislikedArtistNamesLower = dislikedArtistRepository.getAll().first().map { it.artist.lowercase() }.toSet()
        dislikedTrackKeysSnapshot = dislikedTrackRepository.normalizedKeysSnapshot()
    }

    /**
     * H16, S039 -- bug real reportado por Miguel Ángel con texto exacto:
     * *"si ya estamos buscando una cadena y tienen que coincidir
     * completa, ahí está el error... cuando coincida que el nombre se
     * encuentra dentro del título, no tiene por qué coincidir entero."*
     * Sergio Dalma, en su Lista Negra, seguía sonando -- causa real:
     * todas las comprobaciones de artista vetado en esta clase usaban
     * pertenencia a un `Set` (`artist.lowercase() in
     * dislikedArtistNamesLower`), que exige coincidencia EXACTA. Si el
     * nombre de artista que de verdad llega a estas funciones trae
     * texto de más (colaboraciones, "feat.", variaciones del propio
     * parseo del título del vídeo), la coincidencia exacta nunca se
     * produce aunque el artista vetado esté ahí dentro.
     *
     * Comprueba CONTENCIÓN en vez de igualdad, con límite de palabra
     * (`\b`, vía frontera `\W`) para no dar falsos positivos -- "Dalma"
     * no debe colar dentro de un nombre que solo lo contenga como
     * fragmento de otra palabra. Se usa ADEMÁS de (no en sustitución
     * de) las comprobaciones exactas ya existentes contra `windowLower`
     * y equivalentes, que siguen cubriendo el caso normal de forma más
     * barata.
     *
     * S042 -- ampliada con `title`, con dos capturas reales de Miguel
     * Ángel delante: "Julio Iglesias, Diana Ross - All Of You" seguía
     * sonando con Julio Iglesias vetado -- el campo `artist` guardado
     * para ese tema era solo "Diana Ross" (el dueto se resolvió a un
     * único artista, perdiendo el segundo nombre), así que
     * `containsDislikedArtist("Diana Ross")` nunca iba a encontrar a
     * Julio Iglesias ahí, por mucho que comprobara contención en vez
     * de igualdad -- el problema no era CÓMO se comparaba, era que el
     * nombre vetado ni siquiera estaba en la cadena que se comparaba.
     * El TÍTULO del vídeo, en cambio, sí suele traer ambos nombres en
     * una colaboración -- se comprueba también, opcionalmente.
     */
    private fun containsDislikedArtist(name: String?, title: String? = null): Boolean {
        if (dislikedArtistNamesLower.isEmpty()) return false
        if (containsAnyDislikedArtist(name)) return true
        return containsAnyDislikedArtist(title)
    }

    private fun containsAnyDislikedArtist(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val normalized = text.lowercase()
        return dislikedArtistNamesLower.any { disliked ->
            disliked.isNotBlank() &&
                Regex("(^|\\W)" + Regex.escape(disliked) + "(\\W|$)").containsMatchIn(normalized)
        }
    }

    /** H16 -- ¿este tema concreto está en la Lista Negra? Cualquier versión (directo/remasterizado/estudio), ver `DislikedTrackRepository.key()`. */
    private fun isTrackDisliked(artist: String?, title: String?): Boolean {
        if (artist.isNullOrBlank() || title.isNullOrBlank()) return false
        return com.miguelaetxio.mimoo.data.local.repository.DislikedTrackRepository.key(artist, title) in dislikedTrackKeysSnapshot
    }

    /**
     * S027 -- REDISEÑO COMPLETO del reparto de Radio, orden textual de
     * Miguel Ángel tras el desastre de AC/DC. Sustituye por completo
     * al sistema de porcentajes con reparto al agotarse (`basePercent`/
     * `effectiveQuotaPercent`/`portionsDueThisRound`/`exhaustPortion`
     * para KNOWN/DISCO -- UNKNOWN sigue sin agotarse jamás, eso no
     * cambia).
     *
     * Ya NO hay tres búsquedas separadas (Conocidos/Disco/Desconocidos)
     * intentadas una tras otra. Hay UN solo flujo: se pide a
     * MusicBrainz un candidato que cumpla género, origen y década del
     * ancla, y SOLO DESPUÉS de comprobar eso se decide en qué cuota
     * cuenta -- conocido en España, en la biblioteca local, o ninguna
     * de las dos.
     *
     * Cuota FIJA por cada bloque de 10 canciones (no ya un % que se
     * reparte cuando algo se agota): `radioKnownQuotaPerTen`/
     * `radioDiscoQuotaPerTen` en Ajustes, desconocidos el resto.
     * `radioRoundKnownCount`/`radioRoundDiscoCount`/
     * `radioRoundUnknownCount` cuentan lo aceptado en la ronda de 10
     * actual; al llegar a 10 se reinician los tres Y
     * `radioRoundArtists` (para que un artista pueda repetirse en la
     * ronda siguiente, nunca dentro de la misma) -- las colas
     * pendientes NO se reinician, cruzan de una ronda a la siguiente.
     *
     * `radioPendingKnown`/`radioPendingDisco`/`radioPendingUnknown` --
     * un candidato que cumple todo pero cuya cuota ya está cubierta
     * ESTA ronda no se descarta: se guarda aquí (FIFO, el más antiguo
     * sale primero) para cubrir esa misma cuota en cuanto haya hueco,
     * sin volver a preguntar a MusicBrainz. Orden textual: *"tenemos
     * candidatos guardados para cuota de ronda? no entonces
     * preguntamos a MusicBrainz."*
     */
    private var radioRoundKnownCount = 0
    private var radioRoundDiscoCount = 0
    private var radioRoundUnknownCount = 0
    private val radioRoundArtists = mutableSetOf<String>()
    private val radioPendingKnown = ArrayDeque<QueueItem>()
    private val radioPendingDisco = ArrayDeque<QueueItem>()
    private val radioPendingUnknown = ArrayDeque<QueueItem>()

    /**
     * Petición explícita de Miguel Ángel (2026-08-02) -- ver el
     * comentario en `fetchRoundCandidate()`. A diferencia de
     * `radioRoundDiscoCount` (se reinicia CADA ronda de 10), esto es
     * PERMANENTE para el resto de la SESIÓN: una vez que la
     * biblioteca local se queda sin ningún tema clásico nuevo, no
     * tiene sentido volver a intentarlo ronda tras ronda -- el
     * catálogo local no cambia a mitad de sesión.
     * ---
     * Explicit request from Miguel Ángel (2026-08-02) -- see the
     * comment in `fetchRoundCandidate()`. Unlike `radioRoundDiscoCount`
     * (resets EVERY round of 10), this is PERMANENT for the rest of
     * the SESSION: once the local library runs out of any new
     * classical track, there's no point trying again round after
     * round -- the local catalog doesn't change mid-session.
     */
    private var radioClassicalDiscoExhausted = false

    /**
     * S025 -- TÍTULOS ya sonados, sin mirar el artista.
     *
     * Red de seguridad última y deliberadamente tonta. La clave
     * `artista|canción` de `radioUsedSongs` falla en cuanto el artista
     * llega escrito de dos formas distintas -- 'Wings' y
     * 'Paul McCartney & Wings' son el mismo 'Band on the Run' --, y
     * entonces el tema vuelve a sonar.
     *
     * Miguel Ángel, sobre esto: *"lo único es que el título no se
     * repita. No se puede repetir el puto título."* Así que aquí no se
     * mira nada más: título normalizado, y si ya sonó, fuera. Que dos
     * canciones distintas compartan título exacto y una se pierda es un
     * precio ridículo comparado con volver a oír la misma doce veces.
     */
    private val radioUsedTitles = mutableSetOf<String>()

    /**
     * S025 -- por dónde va la exploración en el catálogo de MusicBrainz.
     *
     * La porción de desconocidos no se agota: cuando una página no da
     * nada nuevo se pasa a la siguiente, indefinidamente. Es la cuota
     * que sostiene la Radio cuando el diccionario se queda sin temas
     * sin estrenar, tal y como lo diseñó Miguel Ángel.
     */
    private var radioUnknownOffset = 0

    /** Cuánto avanza la exploración cuando una página no da nada. */
    private val UNKNOWN_PAGE_SIZE = 25

    /**
     * H15 (miMooutCast), S032 -- MISMO PRINCIPIO que
     * `radioUnknownOffset`, pero EXCLUSIVO de miMooutCast (nunca
     * tocar `radioUnknownOffset` desde aquí). Orden explícita de
     * Miguel Ángel, al ver que el ancla se daba por agotada tras un
     * puñado de intentos: *"no son 25 candidatos, es que hay miles de
     * candidatos... cientos de miles de temas de minimal techno... no
     * somos capaces de poner 15 o 20 de cientos de miles."*
     * MusicBrainz tiene dos millones de artistas -- si una página no
     * trae nada nuevo, es que se ha llegado al final de ESA página,
     * no al final del catálogo. Se resetea a 0 en los mismos puntos
     * que `radioUnknownOffset` -- los dos límites de sesión,
     * `clearQueue()` y el bloque de "nueva sesión" de
     * `onMediaItemTransition()`.
     */
    private var miMooutCastOffset = 0

    /**
     * H15 (miMooutCast), S032 -- botón transversal (afecta a género,
     * década y origen por igual) de la pantalla de miMooutCast. Orden
     * explícita de Miguel Ángel: *"activar o desactivar las listas de
     * éxitos españolas y comparar contra estas listas de éxitos. En
     * géneros nicho la desactivamos para tener candidatos, y en
     * décadas como los 90 o en géneros como hard rock, podemos activar
     * conocido en España."* Se fija en cada
     * `startRadioFromManualAnchor()`, no se resetea en `clearQueue()`
     * -- un valor que quede aquí mientras ninguna sesión de
     * miMooutCast está activa es inerte, solo importa cuando
     * `fetchSimpleManualCandidate()` lo consulta.
     */
    private var miMooutCastRequireKnownInSpain = false

    /**
     * S039 (H15) -- Miguel Ángel, 07/12 (opción 1): con «Conocido en
     * España» y género, «Conocido» es «primero lo conocido». Cuando el
     * diccionario de éxitos no da más (o solo artistas de los últimos
     * 10 temas), se marca a `true` y la cascada sigue con el resto de
     * la semilla del género y la búsqueda en vivo, para que la cola no
     * deje de crecer. Se pone a `false` al iniciar cada sesión.
     * ---
     * S039 -- with known-in-Spain + genre, known tracks go first; once
     * exhausted, the cascade continues with the rest of the genre.
     */
    private var miMooutCastKnownExhausted = false

    /**
     * S039 (H15) -- log del 16/12: en Electrónica la búsqueda en vivo
     * siguió preguntando a MusicBrainz más de 4.000 veces en casi tres
     * horas sin añadir ningún tema (desplazamiento pasado del final y
     * todo lo del principio ya usado), con la cola llena. Tras
     * [MIMOOUTCAST_LIVE_MAX_MISSES] vueltas seguidas sin tema en una
     * misma búsqueda, la búsqueda en vivo se pausa
     * [MIMOOUTCAST_LIVE_PAUSE_MS] y vuelve a empezar desde el principio.
     * ---
     * S039 (H15) -- after many consecutive live misses, pause the live
     * search for a while instead of looping against MusicBrainz.
     */
    private var miMooutCastLivePausedUntilMs = 0L

    /**
     * H15 (miMooutCast), S032 -- orden barajado del recopilatorio de
     * enlaces YA VALIDADOS de clásica para ESTA sesión (ver
     * `ClassicalValidatedLinksRepository`). Se baraja una vez al
     * arrancar la sesión y se recorre sin repetir --
     * `classicalValidatedIndex` es el siguiente que falta por probar.
     * Cada entrada ya trae un `youtubeId` comprobado -- resolverla es
     * solo sacar la URL de streaming del vídeo, sin buscar ni
     * verificar nada, mucho más rápido que el resto de fuentes.
     * Reseteados en los mismos dos límites de sesión que
     * `miMooutCastOffset`.
     */
    private var classicalValidatedOrder: List<com.miguelaetxio.mimoo.data.remote.ClassicalValidatedLinksRepository.ValidatedWork> =
        emptyList()
    private var classicalValidatedIndex = 0

    /**
     * S034 -- mismo patrón que `classicalValidatedOrder`/
     * `classicalValidatedIndex`, generalizado a cualquier género (no
     * solo clásica) desde `mimooutcast_seed.json`. Barajado una vez al
     * arrancar la sesión, hasta 100 pistas -- orden de Miguel Ángel:
     * *"ya tenemos links para encolar, 100 en concreto, al azar"*.
     * `mimooutcastSeedGenre` es el género exacto de la semilla usado
     * en esta sesión (para anotar bien el enlace roto si hace falta,
     * ver `onPlayerError()`) -- `null` si no había semilla para el
     * género elegido, caso en el que esta rama nunca se usa.
     */
    private var mimooutcastSeedOrder: List<com.miguelaetxio.mimoo.data.remote.MimooutcastSeedRepository.SeedTrack> =
        emptyList()
    private var mimooutcastSeedIndex = 0
    private var mimooutcastSeedGenre: String? = null

    /**
     * S037 -- diseño definitivo confirmado por Miguel Ángel, aplicable
     * a TODA sesión de miMooutCast por igual (no solo década): *"esto
     * sirve para todo. Barajamos la lista que ya tenemos... se baraja
     * y se ponen seguidos... y lo que se vaya descubriendo se pone al
     * final de la lista."* Mismo mecanismo que ya usa la semilla de
     * género (`mimooutcastSeedOrder`, arriba) -- este campo es su
     * equivalente para "década sola" (sin género ni origen), que no
     * tiene semilla bundleada propia: se pre-carga y BARAJA el
     * diccionario de éxitos completo de esa década al arrancar la
     * sesión (`KnownHitsRepository.allHitsForDecade()`), se agota
     * antes de cualquier llamada de red -- lo que se descubra en vivo
     * después (`suggestArtistFromDecade()`) se añade sin más al final
     * de la MISMA cola ya en marcha, nunca antes.
     *
     * S036 -- esto ya había existido una vez esta sesión y se revirtió
     * a petición de Miguel Ángel (fusión de dos ideas distintas:
     * "usar el diccionario por defecto" + "prioridad sobre el botón de
     * España"). Esta vez es distinto: es una petición explícita y
     * general de diseño ("esto sirve para todo"), no un atajo
     * puntual -- se reconstruye igual que entonces (bloque intl+es sin
     * filtrar por género vía `KnownHitsRepository.allHitsForDecade()`)
     * pero como pieza definitiva del diseño.
     */
    private var decadeHitsOrder: List<com.miguelaetxio.mimoo.data.remote.KnownHitsRepository.KnownHit> =
        emptyList()
    private var decadeHitsIndex = 0

    /**
     * S037 -- semilla de década VALIDADA (con `youtubeId` real, ver
     * `MimooutcastDecadeSeedRepository`). Cuando existe para la década
     * elegida, tiene PRIORIDAD sobre `decadeHitsOrder` (el diccionario
     * sin validar, arriba) -- arranca al instante igual que la semilla
     * de género, sin necesidad de buscar/verificar nada en vivo. Lo que
     * NO esté todavía validado (la semilla se construye
     * incrementalmente vía `tools/validate_decade_hits.py`) cae, sin
     * código extra, en `decadeHitsOrder` primero y en la búsqueda en
     * vivo después -- exactamente la misma cascada de tres niveles que
     * ya usan clásica y género.
     */
    private var decadeSeedOrder: List<com.miguelaetxio.mimoo.data.remote.MimooutcastDecadeSeedRepository.SeedTrack> =
        emptyList()
    private var decadeSeedIndex = 0

    /**
     * H15 (miMooutCast), S032 -- objetivo de cola para ESTA sesión.
     * Orden explícita de Miguel Ángel para clásica: *"nunca se para de
     * buscar hasta tener 200 temas en cola."* `RADIO_QUEUE_SIZE` (10)
     * es el de siempre, compartido con la Radio automática -- este
     * campo lo sobreescribe SOLO para la sesión de miMooutCast en
     * curso (clásica lo sube a 200 en `startRadioFromManualAnchor()`,
     * el resto de géneros/década/origen se quedan en el de siempre).
     * Nunca se toca `RADIO_QUEUE_SIZE` en sí.
     */
    private var miMooutCastQueueTarget = RADIO_QUEUE_SIZE

    /**
     * H15 (miMooutCast), S032 -- cuántos temas se han servido YA en
     * esta sesión de miMooutCast. Diseño explícito de Miguel Ángel:
     * *"entre los primeros 5 en el primer tema, entre los 10 en el
     * segundo, 15, 20, 25... aumentando hasta que lleguemos al tope de
     * artistas en ese género. Así, aunque de sesión en sesión se
     * terminen repitiendo los artistas en el primer tema, el tema sí
     * será aleatorio... la aleatoriedad está asegurada entre
     * sesiones."* Se resetea en los mismos dos puntos que
     * `miMooutCastOffset` -- los dos límites de sesión.
     */
    private var miMooutCastTracksServed = 0

    /**
     * S038 -- géneros principales de MusicBrainz por artista (en
     * minúsculas) ya consultados en esta sesión de Clásica; solo se
     * guardan las consultas que respondieron. Se vacía en los mismos
     * puntos que `miMooutCastTracksServed`.
     * ---
     * S038 -- per-session cache of MusicBrainz top genres.
     */
    private val classicalTopGenreCache = java.util.concurrent.ConcurrentHashMap<String, Set<String>>()

    /** H15 (miMooutCast), S032 -- ventana del tema `miMooutCastTracksServed + 1`: 5, 10, 15, 20... ver el kdoc de `miMooutCastTracksServed`. */
    private fun currentMiMooutCastWindow(): Int = (miMooutCastTracksServed + 1) * 5

    private fun titleKey(title: String?): String =
        SearchNormalizer.tight(SearchNormalizer.songTitleKey(title.orEmpty()))

    /**
     * Peldaño interno agotado dentro de una porción que sigue viva:
     * `radioKnownSongsExhausted` (Conocidos ya no tiene temas
     * catalogados y sirve artistas conocidos con temas libres) y
     * `radioDiscoArtistsExhausted` (Disco ya usó todos sus artistas y
     * pasa a sacar más temas de ellos). Agotar un peldaño NO agota la
     * porción -- para eso deben fallar los dos.
     */
    private var radioKnownSongsExhausted = false
    private var radioDiscoArtistsExhausted = false

    /**
     * Últimos artistas servidos, en orden y con tope
     * `RADIO_ARTIST_WINDOW`. S022: es la ventana que impide que un
     * artista suene dos veces demasiado cerca. `radioUsedArtists` no
     * sirve para esto -- es un `Set` sin orden, así que sabe *si* un
     * artista sonó, pero no *hace cuánto*, y desde S020 además es solo
     * preferencia suave.
     */
    private val radioRecentArtists = ArrayDeque<String>()

    /**
     * S013/S014, punto 8.2 -- caché en memoria de género/país/década
     * por artista de biblioteca local, dentro de UNA sesión de Radio
     * (para no repetir la consulta a MusicBrainz si el mismo artista
     * de disco vuelve a salir candidato). Se resetea junto con
     * radioAnchor.
     */
    private val radioLibraryArtistProfileCache =
        mutableMapOf<String, com.miguelaetxio.mimoo.data.remote.RadioRepository.ArtistProfile?>()

    /**
     * S023 -- ¿falló alguna consulta de perfil por red durante la
     * última pasada de `pickDiscoCandidate()`?
     *
     * No basta con mirar `radioRepository.lastFailureWasTransient` al
     * final: ese indicador se reinicia con cada éxito, así que si la
     * última consulta salió bien tapa los diez 503 anteriores. Aquí se
     * recuerda si hubo ALGUNO, que es lo que decide si la porción
     * puede darse por agotada.
     */
    private var radioDiscoLookupFailedTransiently = false

    private fun topUpRadioQueueIfNeeded() {
        // S086 -- petición explícita de Miguel Ángel, decisión final:
        // "la radio la vamos a anular cuando se reproduce una lista.
        // Anulada por completo." Chequeo único, al principio de todo,
        // antes que cualquier otra condición -- así ningún resquicio
        // (el bypass de `isFromRadio == true` en el disparo anticipado
        // que ignoraba el bloqueo de aleatorio de S050, cualquier otro
        // que pudiera aparecer) puede saltárselo. Ver el kdoc completo
        // de `currentQueueIsPlaylist`.
        if (currentQueueIsPlaylist) {
            RadioDebugLogger.log(
                appContext, storageManager,
                "topUpRadioQueueIfNeeded() -- ANULADO: la cola actual es una lista de " +
                    "reproducción, la Radio no continúa nada aquí",
            )
            return
        }
        if (player.repeatMode != Player.REPEAT_MODE_OFF) return
        if (isRadioTopUpRunning) return
        // H15 (miMooutCast), S032 -- ver el kdoc de `clearQueue(stayStopped)`.
        // Un vaciado explícito de cola no tiene "después" que
        // planificar, sea cual sea el modo que estuviera activo -- ni
        // se busca música nueva para miMooutCast, ni se pregunta
        // "¿quién es el artista?" para la Radio.
        if (radioStayStopped) return
        // Blindaje adicional al de onMediaItemTransition() -- ver el
        // comentario de QueueItem.isRadioStation. Si por cualquier
        // otro camino se llegara a llamar aquí con una emisora en
        // directo sonando, esto lo corta igual: nunca hay un
        // "después" que planificar para un stream que no termina.
        if (queueItems.getOrNull(player.currentMediaItemIndex)?.isRadioStation == true) return
        // H15 (miMooutCast), S032 -- orden final de Miguel Ángel, tras
        // el método completo (100 obras pre-validadas encoladas de
        // golpe, luego búsqueda continua): *"sin límites. Cuando
        // tienes los cien primeros luego ya es non stop. Mientras que
        // el usuario no borre la cola de reproducción, cierre la
        // aplicación o cancele la búsqueda."* Ya no hay ningún tamaño
        // de cola que pare esto para miMooutCast -- solo esos tres
        // motivos, ninguno de tamaño. Radio (`!manualAnchorActive`)
        // sigue parándose en `RADIO_QUEUE_SIZE` (10, de siempre), sin
        // tocar.
        if (!manualAnchorActive && currentRadioBacklog() >= miMooutCastQueueTarget) return
        // S026 -- si la última vuelta se detuvo por falta de red para
        // verificar un candidato, no se reintenta sola: espera a que
        // el usuario pulse "reintentar" en el aviso (o vuelva a poner
        // un tema propio, que reinicia el ancla). Ver
        // dismissRadioNetworkLost().
        if (radioNetworkLost) return
        // S027 -- si ya se está esperando la respuesta del modal
        // "¿Quién es el artista?", no se reintenta solo: espera a
        // submitRadioArtist() (o a dismissRadioArtistPrompt(), que
        // simplemente lo deja sin arrancar) o a que una pista propia
        // nueva reinicie el ancla.
        if (radioArtistPromptPending) return

        isRadioTopUpRunning = true
        // H15 (miMooutCast), S032 -- BUG REAL DE FONDO, encontrado con
        // el log fechado de Miguel Ángel: `isRadioTopUpRunning` era
        // solo un booleano de reentrancia, nunca cancelaba la
        // corrutina de una sesión ANTERIOR al arrancar una nueva. Si
        // esa corrutina vieja se quedaba atascada reintentando contra
        // MusicBrainz caído (503 en cadena, visto en el log real:
        // `resolveAnchor('Beethoven, Ludwig van')`,
        // `resolveAnchor('Juan Carlos Carrillo')` sonando DENTRO de
        // una sesión de "Minimal Techno" con fecha de hoy) seguía viva
        // de fondo -- y como `isRadioTopUpRunning` seguía en `true`
        // hasta que ella misma terminara, el relleno de la sesión
        // NUEVA quedaba bloqueado hasta que la vieja, tarde o
        // temprano, se rindiera. `topUpJob` guarda la corrutina para
        // poder cancelarla explícitamente -- ver `clearQueue()`.
        topUpJob = managerScope.launch {
            try {
                while (true) {
                    // S039 -- YouTube limitó la sesión: se deja de
                    // rellenar (búsquedas y resoluciones) y se avisa.
                    if (streamResolver.isRateLimited()) {
                        reportYoutubeRateLimited("relleno de la cola")
                        break
                    }
                    val (shouldContinue, backlogNow) = withContext(Dispatchers.Main) {
                        val backlog = currentRadioBacklog()
                        // H15 (miMooutCast), S032 -- mismo motivo que
                        // la puerta de entrada de arriba: sin tope de
                        // tamaño para miMooutCast, solo Radio.
                        val keepGoing = player.repeatMode == Player.REPEAT_MODE_OFF &&
                            (manualAnchorActive || backlog < miMooutCastQueueTarget)
                        keepGoing to backlog
                    }
                    if (!shouldContinue) {
                        sharedResolveLog(
                            if (manualAnchorActive) {
                                "topUpRadioQueueIfNeeded() -- parado: repeatMode cambió (backlog actual: " +
                                    "$backlogNow, sin tope de tamaño para miMooutCast)"
                            } else {
                                "topUpRadioQueueIfNeeded() -- parado: repeatMode cambió o backlog ya " +
                                    "llegó a $miMooutCastQueueTarget (backlog actual: $backlogNow)"
                            },
                        )
                        break
                    }
                    // S039 (H15) -- Miguel Ángel, 27/12: la Radio (un tema
                    // suelto, audio o vídeo) sigue como YouTube, con sus
                    // relacionados. Si YouTube no da nada (sin id, sin
                    // red...), sigue la Radio de siempre por artistas.
                    if (!manualAnchorActive && radioUsesYoutubeRelated && !youtubeRelatedExhausted) {
                        val mixItem = fetchYoutubeMixTrack()
                        if (mixItem == null) {
                            youtubeRelatedExhausted = true
                            sharedResolveLog(
                                "topUpRadioQueueIfNeeded() -- relacionados de YouTube sin más: sigue la " +
                                    "Radio por artistas",
                            )
                            continue
                        }
                        withContext(Dispatchers.Main) {
                            val needsResume = player.playbackState == Player.STATE_ENDED ||
                                player.playerError != null
                            val insertIndex = queueItems.size
                            queueItems.add(mixItem)
                            player.addMediaItems(listOf(toMediaItem(mixItem)))
                            if (needsResume) {
                                player.prepare()
                                player.seekTo(insertIndex, 0)
                                player.play()
                            }
                            syncStateFromPlayer()
                        }
                        continue
                    }
                    val anchorArtistName = radioAnchorArtist
                    if (anchorArtistName == null) {
                        // S027 -- antes se rendía en silencio. Orden
                        // explícita de Miguel Ángel: si no hay artista,
                        // se pregunta -- nunca el nombre del canal como
                        // sustituto. Publica el aviso para que la UI
                        // muestre el modal "¿Quién es el artista?" con
                        // el título del vídeo como contexto; queda
                        // esperando a submitRadioArtist().
                        sharedResolveLog(
                            "topUpRadioQueueIfNeeded() -- parado: no hay artista ancla (la última " +
                                "pista propia del usuario no tiene 'artist'), se pregunta al usuario",
                        )
                        radioArtistPromptPending = true
                        withContext(Dispatchers.Main) {
                            _state.value = _state.value.copy(
                                radioArtistPromptTrackTitle = radioAnchorTrackTitle,
                            )
                        }
                        break
                    }

                    // S010 (rediseño de ancla de sesión) -- ya NO se
                    // encadena desde el artista recién añadido en cada
                    // vuelta (eso era la causa real de la deriva de
                    // género, ver RadioRepository). fetchOneRadioTrack()
                    // resuelve el ancla (género+país) UNA SOLA VEZ, la
                    // cachea en radioAnchor, y la reutiliza en todas las
                    // vueltas siguientes de esta misma sesión.
                    // ---
                    // S010 (anchor-session redesign) -- no longer
                    // chains from the just-added artist each round.
                    // fetchOneRadioTrack() resolves the anchor ONCE,
                    // caches it, and reuses it every following round of
                    // this same session.
                    val newItem = fetchOneRadioTrack(anchorArtistName)
                    if (newItem == null) {
                        val backlogFinal = withContext(Dispatchers.Main) { currentRadioBacklog() }
                        sharedResolveLog(
                            "topUpRadioQueueIfNeeded() -- parado del todo: sin más candidatos para " +
                                "el ancla de '$anchorArtistName' -- backlog final: $backlogFinal",
                        )
                        // H15 (miMooutCast), S032 -- solo cuando el
                        // agotamiento es REAL (las tres fuentes sin
                        // nada, no una pérdida de red -- ese caso ya
                        // tiene su propio aviso vía `radioNetworkLost`
                        // más arriba en `fetchOneRadioTrack()`). El
                        // ancla nunca se relaja, así que no hay nada
                        // más que ofrecer -- avisar en vez de silencio.
                        // S039 -- log del móvil del 06/12 (Rock + Conocido):
                        // el aviso «Sin más música» salió a las 13:15:57,
                        // en el segundo tema, con 385 temas aún en la
                        // cola. El relleno sin candidatos no es «sin
                        // música»: el aviso espera a que la cola se acabe
                        // de verdad (STATE_ENDED vuelve a llamar aquí).
                        // ---
                        // S039 -- notice only when nothing is left to play.
                        if (manualAnchorActive && !radioNetworkLost && backlogFinal > 0) {
                            MimooutcastDebugLogger.log(
                                appContext, storageManager,
                                "topUpRadioQueueIfNeeded() -- ancla '$anchorArtistName' sin más " +
                                    "candidatos; quedan $backlogFinal temas en la cola, el aviso " +
                                    "espera a que se acaben",
                            )
                        }
                        if (manualAnchorActive && !radioNetworkLost && backlogFinal == 0) {
                            MimooutcastDebugLogger.log(
                                appContext, storageManager,
                                "topUpRadioQueueIfNeeded() -- AVISO EN PANTALLA: ancla " +
                                    "'$anchorArtistName' agotada de verdad en las tres fuentes",
                            )
                            withContext(Dispatchers.Main) {
                                _state.value = _state.value.copy(
                                    miMooutCastAnchorExhausted = anchorArtistName,
                                )
                            }
                        }
                        break
                    }
                    // S020 -- el registro real (porción, totales,
                    // artista suave y tema duro) lo hace
                    // acceptRadioItem() dentro de la vuelta. Aquí solo
                    // queda la red de seguridad del artista, por si la
                    // pista llegó por un camino que no pasa por allí --
                    // SOLO para Radio: `radioUsedArtists` no significa
                    // nada en miMooutCast, y escribir ahí durante una
                    // sesión de ancla manual solo contaminaría el
                    // estado de la Radio (H15, S032).
                    if (manualAnchorActive) {
                        rememberMiMooutCastArtist(newItem.artist)
                    } else {
                        newItem.artist?.let { radioUsedArtists.add(it) }
                    }
                    radioUsedSongs.add(knownHitsRepository.songKey(newItem.artist, newItem.title))

                    withContext(Dispatchers.Main) {
                        // S010 -- reportado por Miguel Ángel con log real
                        // (notification_debug.txt: onPlayerError para
                        // "Radio Futura - Escuela de Calor",
                        // ERROR_CODE_IO_BAD_HTTP_STATUS): si el error de
                        // reproducción llega ANTES de que la Radio haya
                        // añadido nada a la cola, onPlayerError() no
                        // podía recuperarse solo (hasNextMediaItem() era
                        // false, no había nada a lo que saltar todavía).
                        // Cuando topUpRadioQueueIfNeeded() por fin
                        // añadía las pistas nuevas, esta comprobación
                        // solo miraba STATE_ENDED -- el player seguía en
                        // estado de ERROR, no en ENDED, así que nunca se
                        // le decía que arrancara con las pistas recién
                        // insertadas: se quedaban ahí sin sonar. Ahora
                        // también se reanuda si hay un error pendiente,
                        // no solo si terminó de forma normal.
                        // ---
                        // S010 -- reported by Miguel Ángel with a real
                        // log: if the playback error arrives BEFORE
                        // Radio has added anything to the queue,
                        // onPlayerError() couldn't recover on its own
                        // (hasNextMediaItem() was false, nothing to jump
                        // to yet). When topUpRadioQueueIfNeeded()
                        // finally added the new tracks, this check only
                        // looked at STATE_ENDED -- the player was still
                        // in an ERROR state, not ENDED, so it was never
                        // told to start with the newly inserted tracks:
                        // they just sat there unplayed. Now it also
                        // resumes if there's a pending error, not just
                        // on a normal end.
                        val needsResume = player.playbackState == Player.STATE_ENDED ||
                            player.playerError != null
                        val insertIndex = queueItems.size
                        queueItems.add(newItem)
                        player.addMediaItems(listOf(toMediaItem(newItem)))
                        if (needsResume) {
                            // Fix del fallo de autoplay -- ver docstring.
                            player.prepare()
                            player.seekTo(insertIndex, 0)
                            // S038 -- log real 2026-12-02 08:36: la
                            // llamada entró con la cola terminada; la
                            // pista nueva se ponía a sonar en plena
                            // llamada. Si la pausa es de la llamada, se
                            // deja preparada y la reanuda el colgar.
                            // ---
                            // S038 -- if paused by a call, leave it
                            // prepared; hanging up resumes it.
                            if (!pausedByCallState) player.play()
                        }
                        syncStateFromPlayer()
                    }
                }
            } finally {
                withContext(Dispatchers.Main) {
                    isRadioTopUpRunning = false
                }
            }
        }
    }

    /** Pistas de Radio (isFromRadio) que quedan por sonar, sin contar la actual. */
    private fun currentRadioBacklog(): Int {
        val currentIndex = player.currentMediaItemIndex
        if (currentIndex < 0) return 0
        return queueItems.drop(currentIndex + 1).count { it.isFromRadio }
    }

    /**
     * S025 -- TRES intentos en cadena para fijar el ancla de una
     * sesión de Radio, todos sobre fuentes que describen el CONTENIDO
     * del vídeo. Cada uno se prueba solo si el anterior no encontró
     * NADA en MusicBrainz (un fallo de RED no baja de peldaño: ver
     * `lastFailureWasTransient` más abajo):
     *   1. Artista estructurado de H05 (dato real de la pista;
     *      emparejamiento heurístico contra MusicBrainz por título,
     *      puede no existir para esa pista en absoluto).
     *   2. Parseado del propio título del vídeo, patrón
     *      "Artista - Canción" -- extremadamente común en YouTube,
     *      y funciona incluso en resubidas de canales ajenos.
     *   3. Búsqueda por palabras del título (S023, idea de Miguel
     *      Ángel tras el caso "Led Zeppelin Immigrant song", que no
     *      lleva " - " y por tanto el peldaño 2 no sabía leer).
     *
     * Si los tres fallan, la función devuelve `null` y la Radio no
     * arranca sobre este tema. NUNCA se rellena con un género fijo
     * (fuera desde S016) ni con un artista sorteado de la biblioteca
     * local (fuera desde S024): las dos veces que se intentó, el
     * resultado fue una radio sin relación con lo que sonaba.
     *
     * HISTÓRICO -- el nombre del canal de YouTube fue peldaño 1 en
     * S010, peldaño 3 en S023, se retiró de esta cascada en S024 y
     * dejó de ser semilla de la identidad del ancla en S025. No
     * vuelve: describe a QUIEN SUBIÓ el vídeo, no QUÉ ES.
     * ---
     * S025 -- THREE chained attempts to fix a Radio session's anchor,
     * all on sources that describe the video's CONTENT: H05's
     * structured artist, the artist parsed from the title, and a
     * word-by-word title lookup. If all three fail, Radio doesn't
     * start on this track -- never a fixed genre, never a random
     * artist from the local library. The YouTube channel name was
     * removed from this cascade in S024 and from anchor identity
     * altogether in S025.
     */
    private suspend fun resolveAnchorWithFallbacks(anchorArtistName: String): RadioAnchor? {
        // H15 (miMooutCast), S032 -- BLINDAJE DIRECTO EN LA FUNCIÓN,
        // no en cada sitio que la llama. Orden explícita y repetida de
        // Miguel Ángel: la Radio no puede saltar NUNCA durante
        // miMooutCast. Esta función es el motor de anclaje de artista
        // de la Radio automática -- si por cualquier vía (una que ya
        // se blindó, o una que todavía no se ha encontrado) se llega
        // aquí con una sesión de ancla manual activa, se niega a
        // ejecutar en vez de fiarse de que el llamante ya lo comprobó.
        if (manualAnchorActive) {
            MimooutcastDebugLogger.log(
                appContext, storageManager,
                "resolveAnchorWithFallbacks() -- BLOQUEADO: se ha llamado con una sesión de " +
                    "miMooutCast activa (ancla='$radioAnchorArtist'), argumento recibido " +
                    "'$anchorArtistName' -- rechazado, la Radio no puede anclar nada aquí",
            )
            return null
        }
        // Histórico. S010 dio un respaldo para canales que NO son un
        // artista ("OldGuitar8", sin resultados en MusicBrainz): solo
        // saltaba cuando el canal FALLABA. S023 descubrió el agujero
        // con "Radio Futura - Divina" subido por un canal llamado
        // 'Kurt Cobain': un artista real, que resuelve perfectamente, y
        // por eso nunca se llegaba al título -- donde estaba el dato
        // bueno. Aquella sesión devolvió The Strokes, R.E.M. y The
        // Smiths. S023 bajó el canal a último peldaño.
        //
        // S024 -- EL CANAL NO ES FUENTE DE ANCLA. NUNCA.
        //
        // Orden de Miguel Ángel, sin matices: *"el canal no puede ser
        // objeto de ancla nunca. ¿Qué vamos a anclar por canal? Los
        // nombres de los canales, ¿qué tienen que ver? De hecho, lo
        // que estamos es contaminando las anclas si metemos los
        // nombres de los canales."*
        //
        // S023 ya lo había bajado a último peldaño tras el caso "Radio
        // Futura - Divina" subido por un canal llamado 'Kurt Cobain',
        // que ancló la sesión en grunge estadounidense. Bajarlo no
        // bastó: en S024 volvió a colarse en cuanto el peldaño bueno
        // falló por un timeout de red, y la radio sirvió Lou Reed.
        //
        // La razón de fondo es de fuente, no de orden: el canal
        // describe a QUIEN SUBIÓ el vídeo, no QUÉ ES. Un dato que solo
        // acierta por casualidad -- cuando el canal resulta ser el
        // artista -- no es un dato, es ruido con suerte. Se retira.
        //
        // Quedan las tres fuentes que describen el contenido: el
        // artista estructurado (H05, dato real de la pista), el
        // artista partido del título, y la búsqueda por palabras del
        // título de más abajo.
        val attempts = buildList {
            add("artista estructurado" to radioAnchorArtistFallback)
            add("título del tema" to parseArtistFromTitle(radioAnchorTrackTitle))
        }

        val tried = mutableSetOf<String>()
        for ((source, candidate) in attempts) {
            val name = candidate?.takeIf { it.isNotBlank() } ?: continue
            if (!tried.add(name.lowercase())) continue
            radioRepository.resolveAnchor(name, radioAnchorTrackTitle)?.let {
                RadioDebugLogger.log(
                    appContext, storageManager,
                    "resolveAnchorWithFallbacks() -- ancla fijada desde $source: '$name' " +
                        "(título='$radioAnchorTrackTitle')",
                )
                // S023 -- adoptar el nombre que de verdad resolvió. Sin
                // esto, el resto de la sesión seguía arrastrando el del
                // canal: el log entero decía ancla='Kurt Cobain' cuando
                // el ancla era Radio Futura, lo que costó tiempo de
                // diagnóstico. Y no era solo cosmético -- la exclusión
                // del artista del ancla estaba excluyendo al canal, así
                // que el artista real podía volver a salir sorteado en
                // su propia radio.
                radioAnchorArtist = name
                return it
            }
            // S024 -- UN FALLO DE RED NO AUTORIZA A BAJAR DE PELDAÑO.
            //
            // Verificado en log real, y es el caso que reporta Miguel
            // Ángel al ver aparecer a Lou Reed:
            //
            //   resolveAnchor('Radio Futura') -- EXCEPCIÓN: SocketTimeout
            //   resolveAnchor('Kurt Cobain') -- ...
            //   ancla fijada: género='grunge', país=US, década=null
            //
            // El peldaño bueno -- el título, 'Radio Futura' -- no falló
            // por no resolver: falló porque MusicBrainz no contestó a
            // tiempo. Y la cascada lo trató igual que un "este artista
            // no existe" y se fue al canal, que se llamaba 'Kurt
            // Cobain'. De ahí en cadena: ancla grunge/US/sin década ->
            // el diccionario no sirve nada -> KNOWN agotada al segundo
            // -> su 80% se reparte a DISCO -> Lou Reed, que en una
            // radio de grunge estadounidense encaja perfectamente.
            //
            // Es la lección de S022 escrita en `fetch_json()` de las
            // herramientas -- *"un 503 no es 'este artista no tiene
            // géneros', es 'ahora no'"* -- que aquí no se estaba
            // aplicando pese a existir ya el indicador.
            //
            // Sin ancla no se arranca: la siguiente vuelta reintenta, y
            // el orden por fiabilidad de fuente se respeta de verdad.
            if (radioRepository.lastFailureWasTransient) {
                RadioDebugLogger.log(
                    appContext, storageManager,
                    "resolveAnchorWithFallbacks() -- '$name' ($source) falló por RED, no por no " +
                        "resolver. No se baja al siguiente peldaño: se reintentará. " +
                        "Anclar en una fuente peor por un timeout es como se coló 'Kurt Cobain' " +
                        "en una radio de Radio Futura.",
                )
                return null
            }
        }

        // S023 -- BÚSQUEDA POR PALABRAS, idea de Miguel Ángel tras ver
        // fallar el caso "Led Zeppelin Immigrant song".
        //
        // Ese título no lleva " - ", así que `parseArtistFromTitle()`
        // devolvió null y los tres intentos de arriba se quedaron sin
        // nada. El artista y la canción estaban los dos delante, en el
        // propio título, y la sesión acabó anclándose en un artista
        // sorteado al azar de la biblioteca local.
        //
        // La lección: no es que el dato no estuviera, es que no
        // sabíamos leerlo. Si el título no viene partido, se parte por
        // palabras y se pregunta -- del prefijo más largo al más corto,
        // porque buscar primero lo corto encontraría 'Led' y perdería
        // 'Led Zeppelin'.
        radioRepository.identifyFromTitleWords(radioAnchorTrackTitle)?.let { identified ->
            radioRepository.resolveAnchor(identified.artist, identified.song)?.let {
                RadioDebugLogger.log(
                    appContext, storageManager,
                    "resolveAnchorWithFallbacks() -- ancla fijada partiendo el título por palabras: " +
                        "'${identified.artist}' (canción='${identified.song}', título='$radioAnchorTrackTitle')",
                )
                radioAnchorArtist = identified.artist
                return it
            }
        }

        // S022 -- un 503 o un timeout NO significan "este artista no
        // existe". Miguel Ángel puso un tema de Alaska y Dinarama, el
        // `resolveAnchor` se comió un HTTP 503, se probó el nombre del
        // canal ('Chapuzasmix') que lógicamente tampoco existe, y la
        // sesión acabó anclada en 'Quentin Gas & Los Zíngaros'
        // (flamenco/2010) porque era lo que salió de la biblioteca
        // local. Antes no arrancar Radio que anclarla en un artista
        // arbitrario: sin ancla, la siguiente ronda lo reintenta.
        if (radioRepository.lastFailureWasTransient) {
            RadioDebugLogger.log(
                appContext, storageManager,
                "fetchOneRadioTrack() -- NO se deriva ancla de disco: el fallo fue de red " +
                    "(MusicBrainz no responde), no que el artista no exista. Se reintentará.",
            )
            return null
        }
        // S024 -- aquí ya NO se deriva ancla de la biblioteca local.
        //
        // Miguel Ángel puso la 9ª de Beethoven. La cascada entera falló
        // (el nombre venía como 'Beethoven, Ludwig van', y 'American
        // Bach Soloists' existe en MusicBrainz pero sin géneros
        // propios), se sorteó la biblioteca, salió The Offspring, y la
        // Radio de una sinfonía sirvió INXS, The Smiths, Depeche Mode,
        // Def Leppard y The Cure.
        //
        // `resolveAnchorFromDisco()` recorría los artistas descargados
        // en orden ALEATORIO (`.shuffled()`) y anclaba en el primero
        // que resolviera perfil. Desde el asiento del usuario eso es
        // exactamente un artista arbitrario -- justo lo que el propio
        // código decía querer evitar dos guardas más arriba ("antes no
        // arrancar Radio que anclarla en un artista arbitrario").
        // La guarda existía, pero solo saltaba si el fallo había sido
        // de red; cuando el ancla de verdad no resolvía, se sorteaba.
        //
        // Sin ancla no hay Radio: la siguiente ronda lo reintenta.
        RadioDebugLogger.log(
            appContext, storageManager,
            "fetchOneRadioTrack() -- ancla '$anchorArtistName' sin resultado en NINGUNO de los " +
                "intentos (H05, título, palabras del título) -- NO se sortea la biblioteca: " +
                "la Radio no arranca sobre este tema",
        )
        return null
    }

    /**
     * "Artista - Canción" -- patrón de nombrado extremadamente común
     * en YouTube. Solo el primer " - " cuenta (un título como "AC/DC
     * - Back In Black - Live" debe dar "AC/DC", no cortar por el
     * segundo guion). Se descarta si el resultado es sospechosamente
     * corto (1-2 caracteres) o si no hay separador en absoluto.
     * ---
     * "Artist - Song" -- extremely common YouTube naming pattern. Only
     * the first " - " counts. Discarded if the result is suspiciously
     * short or if there's no separator at all.
     */
    /**
     * H12 (S018) -- visibilidad ampliada de `private` a `internal`
     * para que PlayerBarViewModel la reutilice en el menú de tres
     * puntos ("Ver artista"), sin duplicar esta lógica de parseo.
     * Comportamiento sin cambios respecto a su uso original en Radio.
     * ---
     * H12 (S018) -- visibility widened from `private` to `internal` so
     * PlayerBarViewModel can reuse it for the three-dot menu ("View
     * artist"), without duplicating this parsing logic. Behavior
     * unchanged from its original use in Radio.
     */
    internal fun parseArtistFromTitle(title: String?): String? {
        if (title.isNullOrBlank()) return null
        val separatorIndex = title.indexOf(" - ")
        if (separatorIndex <= 0) return null
        val candidate = title.substring(0, separatorIndex).trim()
        return candidate.takeIf { it.length > 2 }
    }

    /**
     * S013/S014 -- punto de entrada de un ciclo de reposición de
     * Radio. Resuelve el ancla (una sola vez por sesión) y delega en
     * fetchRoundCandidate() el reparto de cupo 80/10/10. Nunca lanza.
     */
    private suspend fun fetchOneRadioTrack(anchorArtistName: String): QueueItem? =
        try {
            val resolvedAnchor = radioAnchor ?: resolveAnchorWithFallbacks(anchorArtistName)
            val anchor = if (resolvedAnchor != null && !resolvedAnchor.decadeUnknownDueToNetwork) {
                radioAnchor = resolvedAnchor
                resolvedAnchor
            } else {
                resolvedAnchor
            }
            if (anchor == null) {
                null
            } else if (anchor.decadeUnknownDueToNetwork && !anchor.isClassical) {
                // S027 -- bug real reportado por Miguel Ángel con
                // captura: sesión anclada en 'Radio Futura' (España,
                // años 80) sirvió Dani Martín, Sôber, Arde Bogotá,
                // Mónica Naranjo -- todo de 2000-2020, ni un tema de
                // los 80. Causa: no había red al fijar el ancla,
                // `resolveOriginalDecade()` devolvió año y década
                // nulos, y la sesión entera quedó SIN NINGÚN FILTRO
                // TEMPORAL. Orden textual: *"cuando falta conectividad
                // pones un cartel de sin conexión cuando finalice la
                // cola de reproducción. Nunca antes."* -- exactamente
                // el mecanismo que ya existe para `radioNetworkLost`
                // (deja sonar lo que hay en cola, solo avisa cuando se
                // acaba). No se pide NINGÚN candidato nuevo con un
                // ancla que no sabe distinguir una época de otra.
                sharedResolveLog(
                    "fetchOneRadioTrack(ancla='$anchorArtistName') -- RADIO DETENIDA: sin red al fijar " +
                        "la década del ancla, no se arranca una sesión sin control temporal",
                )
                radioNetworkLost = true
                withContext(Dispatchers.Main) {
                    _state.value = _state.value.copy(radioNetworkLost = true)
                }
                null
            } else {
                // S025 -- aprovechando que estamos con red por otra
                // búsqueda, se vacía un poco el cajón de lo que quedó
                // pendiente por no tenerla. Orden de Miguel Ángel:
                // *"llegar y decir: vale, tengo que buscar este, tengo
                // red, voy a ver en la cola de los que fallamos porque
                // no teníamos red."* No influye en lo que suena; solo
                // engorda el diccionario de la tarjeta.
                radioRepository.reconcilePending()
                logFirstTrackStep("ancla lista y conciliación hecha")
                // H15 (miMooutCast) -- sesión de ancla manual: SIN
                // CUPOS, ver el kdoc de `manualAnchorActive` y de
                // `fetchSimpleManualCandidate()`.
                if (manualAnchorActive) {
                    fetchSimpleManualCandidate(anchor, anchorArtistName)
                } else {
                    fetchRoundCandidate(anchor, anchorArtistName)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            sharedResolveLog(
                "fetchOneRadioTrack(ancla='$anchorArtistName') -- EXCEPCIÓN: ${e::class.java.simpleName}: ${e.message}",
            )
            null
        }

    /**
     * S013/S014 -- un ciclo completo de selección de cupo (ver
     * ANNEX_H08.md sección "S013" puntos 6-8): 10% disco (si toca y no
     * está agotado para el origen de esta sesión) -> 10% exploración
     * vía MusicBrainz (si toca) -> 80% diccionario (por defecto) ->
     * cascada de fallback final (punto 7) si los tres fallan en la
     * misma vuelta. Nunca lanza.
     */
    /**
     * S027 -- REDISEÑO COMPLETO, ver el kdoc de `radioRoundKnownCount`
     * más arriba para el porqué. Un único flujo de candidatos en vez
     * de tres búsquedas por porción:
     *
     * 1. Si al bloque de 10 actual le queda hueco de conocidos o
     *    disco y hay algo guardado en la cola pendiente
     *    correspondiente, se usa eso -- sin preguntar a MusicBrainz.
     * 2. Si no, se pide a MusicBrainz (dictamen local primero, red
     *    después -- eso ya lo hace `suggestRelatedArtist()`) UN
     *    candidato que cumpla género y origen del ancla.
     * 3. Se busca un tema real de ese candidato y se comprueba su
     *    década contra la del ancla -- si no coincide, se descarta el
     *    CANDIDATO entero (no se prueba otro tema suyo) y se pide otro
     *    distinto a todos los ya probados.
     * 4. Con género+origen+década ya comprobados, se mira si el
     *    artista es conocido en España. Si lo es y el cupo de
     *    conocidos de esta ronda tiene hueco, se pone. Si el cupo ya
     *    está cubierto, se guarda para conocidos de la ronda
     *    siguiente, Y ADEMÁS se comprueba si está en la biblioteca
     *    local: si lo está y el cupo de disco tiene hueco, se pone
     *    como disco; si también está cubierto, se guarda para disco.
     * 5. Si no es conocido: se pone YA como desconocido solo si
     *    conocidos Y disco ya están cubiertos esta ronda; si no, se
     *    guarda en la cola de desconocidos (FIFO) para cuando de
     *    verdad no quede nada más.
     */
    private suspend fun fetchRoundCandidate(anchor: RadioAnchor, anchorArtistName: String): QueueItem? {
        // H15 (miMooutCast), S032 -- mismo blindaje directo que
        // resolveAnchorWithFallbacks(): este es el motor de cupos
        // 80/10/10 de la Radio automática. Si se llega aquí con una
        // sesión de miMooutCast activa, se rechaza sin ejecutar nada
        // -- ese motor de cupos no tiene ningún papel en miMooutCast
        // (regla explícita y repetida de Miguel Ángel).
        if (manualAnchorActive) {
            MimooutcastDebugLogger.log(
                appContext, storageManager,
                "fetchRoundCandidate() -- BLOQUEADO: se ha llamado con una sesión de miMooutCast " +
                    "activa (ancla='$radioAnchorArtist'), argumento recibido '$anchorArtistName' -- " +
                    "rechazado, el motor de cupos de Radio no puede ejecutar aquí",
            )
            return null
        }
        rollRadioRoundIfComplete()
        refreshDislikedSnapshots()

        val avoidNames = radioSessionHistoryManager.recentlyUsedLower()
        val knownQuota = uiPreferencesManager.radioKnownQuotaPerTen.value
        val discoQuota = uiPreferencesManager.radioDiscoQuotaPerTen.value

        // Paso 1 -- colas pendientes de rondas anteriores, sin preguntar a MusicBrainz.
        takeFromPendingIfRoomThisRound(radioPendingKnown, radioRoundKnownCount, knownQuota)?.let { item ->
            radioRoundKnownCount++
            registerRoundArtist(item.artist)
            acceptRadioItem(RadioPortion.KNOWN, item)
            RadioDebugLogger.log(
                appContext, storageManager,
                "fetchRoundCandidate(ancla='$anchorArtistName') -> conocidos (de la cola pendiente): " +
                    "'${item.artist}' ('${item.title}') [$radioRoundKnownCount/$knownQuota esta ronda]",
            )
            return item
        }
        takeFromPendingIfRoomThisRound(radioPendingDisco, radioRoundDiscoCount, discoQuota)?.let { item ->
            radioRoundDiscoCount++
            registerRoundArtist(item.artist)
            acceptRadioItem(RadioPortion.DISCO, item)
            RadioDebugLogger.log(
                appContext, storageManager,
                "fetchRoundCandidate(ancla='$anchorArtistName') -> disco (de la cola pendiente): " +
                    "'${item.artist}' ('${item.title}') [$radioRoundDiscoCount/$discoQuota esta ronda]",
            )
            return item
        }

        /**
         * Petición explícita de Miguel Ángel (2026-08-02), tras el
         * arreglo del punto muerto en clásica: "en clásica solo
         * debemos tener en cuenta el cupo de disco... elegimos de
         * disco 3 de cada diez hasta que tengamos que repetir, en ese
         * momento el cupo de disco pasa a 0". El cupo de CONOCIDOS no
         * hace falta tratarlo aparte -- `isKnownInSpain` más abajo ya
         * es `false` siempre para repertorio clásico sin ningún
         * cambio, KnownHitsRepository es un diccionario de éxitos
         * pop/rock.
         *
         * A diferencia del resto de anclas (donde disco SÍ puede
         * repetir tema del mismo artista, "hasta que no quede más
         * remedio", ver `pickDiscoCandidate()`), en clásica NUNCA se
         * repite para mantener el cupo -- `allowRepeat = false`. En
         * cuanto `pickDiscoCandidate()` no encuentra ni un tema nuevo,
         * `radioClassicalDiscoExhausted` se marca a `true` de forma
         * PERMANENTE para el resto de la sesión (no se reinicia por
         * ronda, ver su declaración) -- de ahí en adelante el 100% de
         * los diez huecos van a desconocidos.
         *
         * SEGUNDA ronda de este mismo arreglo (2026-08-02), petición
         * explícita de Miguel Ángel: "vamos a buscar primero las 7/8/9
         * de cada diez [desconocidos]... y luego buscamos las de disco
         * cuando tengamos un colchón". Buscar disco tiene un coste real
         * (`pickDiscoCandidate()` perfila artistas de la biblioteca
         * contra MusicBrainz, aunque ya acotado a
         * `RADIO_CLASSICAL_DISCO_PROFILE_LIMIT`) -- intentarlo ANTES
         * que la exploración (rápida, ver más abajo) bloqueaba el
         * arranque de la reproducción con la búsqueda más lenta de las
         * dos. Ahora solo se intenta disco una vez esta ronda YA tiene
         * llenos sus huecos de desconocidos (`radioRoundUnknownCount
         * >= huecosDesconocidosPorRonda`) -- con esas pistas ya en cola
         * sonando, el usuario nunca nota el coste de ir a buscar disco
         * para las últimas.
         * ---
         * Explicit request from Miguel Ángel (2026-08-02), after the
         * classical deadlock fix: "in classical we should only take
         * the disco quota into account... we pick 3 out of every ten
         * from disco until we'd have to repeat, at that point the
         * disco quota drops to 0". No need to handle the KNOWN quota
         * separately -- `isKnownInSpain` below is already always
         * `false` for classical repertoire with no change needed,
         * KnownHitsRepository is a pop/rock hits dictionary.
         *
         * Unlike every other anchor (where disco CAN repeat a track
         * from the same artist, "until there's no other choice", see
         * `pickDiscoCandidate()`), classical NEVER repeats to keep the
         * quota going -- `allowRepeat = false`. As soon as
         * `pickDiscoCandidate()` can't find a single new track,
         * `radioClassicalDiscoExhausted` gets marked `true`
         * PERMANENTLY for the rest of the session (not reset per
         * round, see its declaration) -- from then on 100% of the ten
         * slots go to unknown.
         *
         * SECOND round of this same fix (2026-08-02), explicit request
         * from Miguel Ángel: "let's search the 7/8/9 out of ten
         * [unknown] first... and only look for disco ones once we have
         * a cushion". Looking for disco has a real cost
         * (`pickDiscoCandidate()` profiles library artists against
         * MusicBrainz, even if already capped at
         * `RADIO_CLASSICAL_DISCO_PROFILE_LIMIT`) -- trying it BEFORE
         * exploration (fast, see below) blocked playback from starting
         * with the slower of the two searches. Now disco is only
         * attempted once this round ALREADY has its unknown slots
         * filled (`radioRoundUnknownCount >= unknownSlotsPerRound`) --
         * with those tracks already queued and playing, the user never
         * notices the cost of going after disco for the last few.
         */
        val unknownSlotsPerRound = (RADIO_ROUND_SIZE - discoQuota).coerceAtLeast(0)
        if (anchor.isClassical && !radioClassicalDiscoExhausted && radioRoundDiscoCount < discoQuota &&
            radioRoundUnknownCount >= unknownSlotsPerRound
        ) {
            val discoItem = pickDiscoCandidate(
                anchor, radioRoundArtists + dislikedArtistNamesLower, avoidNames,
                allowRepeat = false,
                maxArtistsToProfile = RADIO_CLASSICAL_DISCO_PROFILE_LIMIT,
            )
            if (discoItem != null) {
                radioRoundDiscoCount++
                registerRoundArtist(discoItem.artist)
                acceptRadioItem(RadioPortion.DISCO, discoItem)
                RadioDebugLogger.log(
                    appContext, storageManager,
                    "fetchRoundCandidate(ancla='$anchorArtistName') -> disco (clásica): " +
                        "'${discoItem.artist}' ('${discoItem.title}') [$radioRoundDiscoCount/$discoQuota esta ronda]",
                )
                return discoItem
            }
            radioClassicalDiscoExhausted = true
            RadioDebugLogger.log(
                appContext, storageManager,
                "fetchRoundCandidate(ancla='$anchorArtistName') -- cupo de disco de clásica agotado " +
                    "(no queda ningún tema nuevo en la biblioteca sin repetir) -- cupo pasa a 0 para " +
                    "el resto de la sesión",
            )
        }

        // S027 -- CORRECCIÓN EN LA MISMA SESIÓN: bug real reportado por
        // Miguel Ángel -- Soda Stereo repetido cada diez canciones
        // durante media sesión entera, mientras Radio Futura (la
        // propia semilla) o grupos como La Unión apenas sonaban.
        // Orden textual: *"hasta que no encontremos que no tenemos
        // candidato, no se repite... se repite artista cuando ya no
        // quedan ninguna opción... no es obligado repetir, lo
        // obligado es tratar de no repetir el máximo tiempo
        // posible"*.
        //
        // Antes, `radioUsedArtists` (todo lo ya sonado en la sesión,
        // no solo en esta ronda) era solo una preferencia BLANDA
        // (`avoidNames`), aplicada DESPUÉS del filtro de género --
        // con 30-170 candidatos por ancla, en teoría casi nunca se
        // vaciaba... pero cada vuelta descarta muchos candidatos por
        // década/existencia real (registrados en
        // `radioUnusableArtistsThisRound`, que si se reinicia cada
        // ronda), y el resultado observado es que unos pocos artistas
        // con discografía grande y bien documentada (que casi
        // siempre tienen ALGÚN tema dentro de la ventana) acaban
        // llevándose la mayoría de las rondas mientras artistas más
        // pequeños fallan una y otra vez y nunca llegan a sonar.
        //
        // Ahora hay dos fases: primero se busca EXCLUYENDO también a
        // `radioUsedArtists` (duro, toda la sesión) -- solo si esa
        // búsqueda se agota del todo (`suggestRelatedArtist()`
        // devuelve null: ya no queda NINGÚN candidato nuevo que
        // cumpla género+origen) se repite la búsqueda permitiendo
        // artistas ya usados, respetando aún la regla dura de no
        // repetir dentro de esta ronda de 10.
        suspend fun tryCandidate(artist: String): QueueItem? {
            // H16 -- exclusión dura de la Lista Negra. En el flujo
            // principal (searchPhase() más abajo) esto ya está cubierto
            // ANTES de llegar aquí, porque `dislikedArtistNamesLower` se
            // mezcla en el `exclude()` que ve `suggestRelatedArtist()` --
            // pero `tryCandidate()` también se llama desde
            // `resolveFinalFallback()` con artistas que NO pasaron por
            // esa exclusión (el diccionario de éxitos y el disco local
            // tienen sus propios caminos), así que se comprueba también
            // aquí, sin excepción.
            if (artist.lowercase() in dislikedArtistNamesLower || containsDislikedArtist(artist)) {
                RadioDebugLogger.log(
                    appContext, storageManager,
                    "fetchRoundCandidate(ancla='$anchorArtistName') -- candidato '$artist' descartado: artista en la Lista Negra",
                )
                radioUnusableArtistsThisRound.add(artist.lowercase())
                return null
            }
            // S027 -- pregunta de Miguel Ángel: "¿se puede recibir todo
            // el paquete de búsquedas en una sola llamada?" -- sí. Antes
            // de buscar tema a tema, se pide (o ya está en la tarjeta de
            // una vez anterior) la discografía COMPLETA de este
            // candidato: a partir de aquí, cualquier título que
            // resolveYoutubeCandidate() encuentre en YouTube se compara
            // en LOCAL contra esa lista, sin gastar una llamada de red
            // por título. Ver RadioRepository.ensureDiscographyCached().
            radioRepository.ensureDiscographyCached(artist)

            // resolveYoutubeCandidate() ya comprueba género (vía la
            // llamada previa de suggestRelatedArtist), existencia real
            // del tema, y década -- descarta el candidato ENTERO si
            // ninguno de sus temas encontrados es de la década del
            // ancla (registrándolo en `radioUnusableArtistsThisRound`,
            // ver su kdoc), nunca prueba con otra década del mismo
            // artista.
            val item = resolveYoutubeCandidate(
                anchorArtistName, artist, songTitle = null,
                expectedDecadeBegin = if (anchor.isClassical) null else anchor.decadeBegin,
                expectedYear = if (anchor.isClassical) null else anchor.anchorYear,
                genreHint = anchor.genre.ifBlank { null },
            ) ?: return null

            // S042 -- segunda comprobación, ahora con el título real ya
            // resuelto: un dueto/colaboración puede tener el artista
            // vetado en el título del vídeo aunque el campo `artist`
            // guardado sea solo el otro artista (ver el kdoc real de
            // `containsDislikedArtist`).
            if (containsDislikedArtist(item.artist, item.title)) {
                RadioDebugLogger.log(
                    appContext, storageManager,
                    "fetchRoundCandidate(ancla='$anchorArtistName') -- descartado tras resolver: " +
                        "'${item.title}' contiene un artista de la Lista Negra en el título",
                )
                return null
            }

            if (knownHitsRepository.songKey(item.artist, item.title) in radioUsedSongs ||
                titleKey(item.title) in radioUsedTitles
            ) {
                RadioDebugLogger.log(
                    appContext, storageManager,
                    "fetchRoundCandidate(ancla='$anchorArtistName') -- descartado por TEMA ya sonado " +
                        "esta sesión: '${item.artist}' ('${item.title}')",
                )
                return null
            }
            // H16 -- tema concreto en la Lista Negra (cualquier versión
            // de ese tema de ese artista, ver `DislikedTrackRepository`).
            if (isTrackDisliked(item.artist, item.title)) {
                RadioDebugLogger.log(
                    appContext, storageManager,
                    "fetchRoundCandidate(ancla='$anchorArtistName') -- descartado por TEMA en la Lista " +
                        "Negra: '${item.artist}' ('${item.title}')",
                )
                return null
            }

            // S027 -- orden textual: "conocido en españa cumpliendo con
            // la cuota de conocidos que se fija en settings". El
            // diccionario de éxitos de España deja de ser "de dónde
            // saco la siguiente canción" -- pasa a ser "¿este artista
            // cuenta como conocido?", sin mirar década (eso ya se
            // comprobó arriba sobre el TEMA concreto).
            val isKnownInSpain = knownHitsRepository.isKnownArtistAnywhere(item.artist ?: artist)
            if (isKnownInSpain) {
                if (radioRoundKnownCount < knownQuota) {
                    radioRoundKnownCount++
                    registerRoundArtist(item.artist)
                    acceptRadioItem(RadioPortion.KNOWN, item)
                    RadioDebugLogger.log(
                        appContext, storageManager,
                        "fetchRoundCandidate(ancla='$anchorArtistName') -> conocidos: '${item.artist}' " +
                            "('${item.title}') [$radioRoundKnownCount/$knownQuota esta ronda]",
                    )
                    return item
                }
                radioPendingKnown.addLast(item)
                RadioDebugLogger.log(
                    appContext, storageManager,
                    "fetchRoundCandidate(ancla='$anchorArtistName') -- cupo de conocidos ya cubierto " +
                        "esta ronda ($radioRoundKnownCount/$knownQuota): '${item.artist}' guardado " +
                        "para la ronda siguiente",
                )
                if (isArtistInLocalLibrary(item.artist)) {
                    if (radioRoundDiscoCount < discoQuota) {
                        radioRoundDiscoCount++
                        registerRoundArtist(item.artist)
                        acceptRadioItem(RadioPortion.DISCO, item)
                        RadioDebugLogger.log(
                            appContext, storageManager,
                            "fetchRoundCandidate(ancla='$anchorArtistName') -> disco (conocido con cupo " +
                                "lleno, pero está en la biblioteca): '${item.artist}' ('${item.title}') " +
                                "[$radioRoundDiscoCount/$discoQuota esta ronda]",
                        )
                        return item
                    }
                    radioPendingDisco.addLast(item)
                    RadioDebugLogger.log(
                        appContext, storageManager,
                        "fetchRoundCandidate(ancla='$anchorArtistName') -- también está en la " +
                            "biblioteca, pero el cupo de disco también está cubierto " +
                            "($radioRoundDiscoCount/$discoQuota): guardado igualmente",
                    )
                }
                return null
            }

            // No es conocido en España.
            //
            // Bug real reportado por Miguel Ángel (2026-08-02): "la
            // radio está completamente parada, no funciona" con ancla
            // clásica (Beethoven). Causa, confirmada con log real:
            // esta condición exige que los cupos de CONOCIDOS y DISCO
            // ya estén llenos esta ronda antes de aceptar un
            // desconocido -- pero con repertorio clásico esos dos
            // cupos NUNCA se llenan (KnownHitsRepository es un
            // diccionario de éxitos pop/rock; Daniel Barenboim no está
            // ahí, ni suele estar en la biblioteca local). El
            // resultado es un punto muerto real: cada candidato
            // clásico se encuentra, se verifica, se confirma -- y se
            // aparca en `radioPendingUnknown` para siempre, porque la
            // condición para aceptarlo nunca llega a cumplirse.
            // `radioRoundUnknownCount` tampoco sube nunca, así que la
            // ronda ni siquiera se completa para intentarlo de nuevo
            // -- ver `rollRadioRoundIfComplete()`.
            //
            // En ancla clásica no tiene sentido esperar a que se
            // llenen esos cupos -- prácticamente todo lo que sale de
            // la Exploración en clásica es "desconocido" por
            // definición. Se acepta directamente, sin la puerta de
            // cupos.
            // ---
            // Real bug reported by Miguel Ángel (2026-08-02): "Radio
            // is completely stopped, doesn't work" with a classical
            // anchor (Beethoven). Cause, confirmed with a real log:
            // this condition requires the KNOWN and DISCO quotas to
            // already be full this round before accepting an unknown
            // -- but with classical repertoire those two quotas NEVER
            // fill up (KnownHitsRepository is a pop/rock hits
            // dictionary; Daniel Barenboim isn't in it, nor usually in
            // the local library). The result is a genuine deadlock:
            // every classical candidate gets found, verified,
            // confirmed -- and parked in `radioPendingUnknown`
            // forever, because the condition to accept it never gets
            // met. `radioRoundUnknownCount` never climbs either, so
            // the round doesn't even complete to try again -- see
            // `rollRadioRoundIfComplete()`.
            //
            // On a classical anchor there's no point waiting for those
            // quotas to fill -- practically everything Exploration
            // turns up in classical is "unknown" by definition.
            // Accepted directly, no quota gate.
            if (anchor.isClassical || (radioRoundKnownCount >= knownQuota && radioRoundDiscoCount >= discoQuota)) {
                radioRoundUnknownCount++
                registerRoundArtist(item.artist)
                acceptRadioItem(RadioPortion.UNKNOWN, item)
                RadioDebugLogger.log(
                    appContext, storageManager,
                    "fetchRoundCandidate(ancla='$anchorArtistName') -> desconocidos: '${item.artist}' " +
                        "('${item.title}') [$radioRoundUnknownCount esta ronda]",
                )
                return item
            }
            radioPendingUnknown.addLast(item)
            RadioDebugLogger.log(
                appContext, storageManager,
                "fetchRoundCandidate(ancla='$anchorArtistName') -- desconocido con cupos de " +
                    "conocidos/disco todavía sin cubrir: '${item.artist}' guardado en la cola de " +
                    "desconocidos (${radioPendingUnknown.size} en espera)",
            )
            return null
        }

        /**
         * Bug real reportado por Miguel Ángel (2026-08-02), confirmado
         * con log: bajo ancla clásica, 'Wolfgang Amadeus Mozart' se
         * propuso una y otra vez durante más de TRES MINUTOS seguidos,
         * siempre con el mismo vídeo ("Piano Concerto No. 21 -
         * Andante"), siempre fallando la verificación -- pese a que
         * `resolveYoutubeCandidate()` SÍ lo registraba en
         * `radioUnusableArtistsThisRound` nada más fallar (ver ese
         * bloque más abajo).
         *
         * Causa: `exclude` era un `Set<String>` FIJO, calculado UNA
         * VEZ antes de entrar en el bucle de hasta
         * `RADIO_ROUND_MAX_ATTEMPTS` (15) reintentos -- `Set + Set` en
         * Kotlin crea una foto fija, no una vista que seguía
         * `radioUnusableArtistsThisRound` en vivo. Aunque el artista
         * se registrara como inservible en el intento 1, los intentos
         * 2 al 15 de la MISMA fase seguían usando la foto de antes de
         * empezar, así que `suggestRelatedArtist()` lo seguía
         * proponiendo sin límite real dentro de esa fase.
         *
         * Ahora `exclude` es una función que se vuelve a llamar en
         * CADA intento, así que ve al momento cualquier artista que
         * acabe de fallar.
         * ---
         * Real bug reported by Miguel Ángel (2026-08-02), confirmed
         * with a log: under a classical anchor, 'Wolfgang Amadeus
         * Mozart' kept getting proposed over and over for more than
         * THREE MINUTES straight, always the same video ("Piano
         * Concerto No. 21 - Andante"), always failing verification --
         * even though `resolveYoutubeCandidate()` DID register it in
         * `radioUnusableArtistsThisRound` the moment it failed (see
         * that block below).
         *
         * Cause: `exclude` was a FIXED `Set<String>`, computed ONCE
         * before entering the loop of up to `RADIO_ROUND_MAX_ATTEMPTS`
         * (15) retries -- `Set + Set` in Kotlin creates a snapshot, not
         * a view that tracked `radioUnusableArtistsThisRound` live.
         * Even though the artist got registered as unusable on attempt
         * 1, attempts 2 through 15 of the SAME phase kept using the
         * snapshot from before starting, so `suggestRelatedArtist()`
         * kept proposing it with no real limit within that phase.
         *
         * Now `exclude` is a function that gets called again on EVERY
         * attempt, so it sees any artist that just failed immediately.
         */
        suspend fun searchPhase(exclude: () -> Set<String>, phaseName: String): QueueItem? {
            var attempts = 0
            while (attempts < RADIO_ROUND_MAX_ATTEMPTS) {
                attempts++
                val artist = radioRepository.suggestRelatedArtist(
                    anchor, exclude(), avoidNames,
                    genreMatchThresholdPercent = uiPreferencesManager.radioGenreMatchThresholdPercent.value,
                ) ?: run {
                    RadioDebugLogger.log(
                        appContext, storageManager,
                        "fetchRoundCandidate(ancla='$anchorArtistName') -- fase '$phaseName' agotada: " +
                            "ya no queda ningún candidato nuevo que cumpla género+origen",
                    )
                    return null
                }
                tryCandidate(artist)?.let { return it }
            }
            return null
        }

        // S027 -- orden textual de Miguel Ángel: "que si está puesto,
        // que el ancla, el artista del ancla, no se puede repetir, que
        // lo quites". El ancla ya se registra en `radioRoundArtists`
        // al arrancar la sesión (ver ese bloque) -- se trata como
        // cualquier otro artista, ni más vetado ni menos.
        searchPhase(
            { radioRoundArtists + radioUnusableArtistsThisRound + radioUsedArtists.map { it.lowercase() } + dislikedArtistNamesLower },
            "sin repetir artista de la sesión",
        )?.let { return it }

        // S027 -- fase 2, SOLO si la 1 se agotó de verdad: se permite
        // repetir un artista ya usado en la sesión, pero la regla de
        // no repetir DENTRO de esta ronda de 10 sigue siendo dura --
        // `radioRoundArtists` se mantiene en la exclusión. H16 -- la
        // Lista Negra tampoco se relaja aquí, exclusión dura sin
        // excepción en ninguna fase.
        searchPhase(
            { radioRoundArtists + radioUnusableArtistsThisRound + dislikedArtistNamesLower },
            "repitiendo artista ya usado esta sesión",
        )?.let { return it }

        // S027 -- último recurso: si tras agotar los intentos de esta
        // vuelta no se ha aceptado nada nuevo, se tira de la cola de
        // desconocidos (la única realmente inagotable, orden textual:
        // "desconocidos no se agotará nunca"), el más antiguo primero.
        while (radioPendingUnknown.isNotEmpty()) {
            val item = radioPendingUnknown.removeFirst()
            if (knownHitsRepository.songKey(item.artist, item.title) in radioUsedSongs ||
                titleKey(item.title) in radioUsedTitles ||
                item.artist?.lowercase() in radioRoundArtists ||
                // H16 -- mismo caso que en takeFromPendingIfRoomThisRound():
                // un "no me gusta" puede llegar después de que este item
                // se guardara en la cola de espera.
                item.artist?.lowercase() in dislikedArtistNamesLower ||
                containsDislikedArtist(item.artist, item.title) ||
                isTrackDisliked(item.artist, item.title)
            ) {
                continue
            }
            radioRoundUnknownCount++
            registerRoundArtist(item.artist)
            acceptRadioItem(RadioPortion.UNKNOWN, item)
            RadioDebugLogger.log(
                appContext, storageManager,
                "fetchRoundCandidate(ancla='$anchorArtistName') -> desconocidos (de la cola de " +
                    "espera): '${item.artist}' ('${item.title}')",
            )
            return item
        }

        return resolveFinalFallback(anchor, anchorArtistName, radioUsedArtists.map { it.lowercase() }.toSet() + avoidNames)
    }

    /** S027 -- ver el kdoc de `radioRoundKnownCount`: ronda de 10 completa, se reinician contadores y artistas de la ronda, no las colas pendientes. */
    private fun rollRadioRoundIfComplete() {
        val total = radioRoundKnownCount + radioRoundDiscoCount + radioRoundUnknownCount
        if (total < RADIO_ROUND_SIZE) return
        radioRoundKnownCount = 0
        radioRoundDiscoCount = 0
        radioRoundUnknownCount = 0
        radioRoundArtists.clear()
        // S027 -- CAUSA REAL del corte a los 14 temas / 11 artistas
        // distintos, con un género (Big Beat) que tiene más de diez
        // representantes reales. `radioUnusableArtistsThisRound` (S027,
        // pensado para no reintentar en la MISMA ronda un artista que
        // ya se demostró sin canciones de la década del ancla) nunca
        // se reiniciaba -- ni siquiera al empezar una ronda nueva,
        // solo al empezar SESIÓN. Un artista que falla la década UNA
        // vez (por los 20 resultados concretos que trajo esa búsqueda
        // de YouTube -- no exhaustiva, no es su discografía entera)
        // quedaba descartado para SIEMPRE, aunque tenga temas de la
        // década correcta que una búsqueda distinta sí habría
        // encontrado. Con cada ronda el conjunto disponible se iba
        // reduciendo permanentemente, hasta quedarse corto de verdad
        // aunque el género tuviera artistas de sobra. Se reinicia
        // aquí: una ronda nueva es una oportunidad nueva de búsqueda
        // para ese mismo artista, no una condena perpetua por un
        // muestreo incompleto.
        radioUnusableArtistsThisRound.clear()
    }

    /** S027 -- "ojo con repetir artista en cada ronda de 10": registra el artista para que no se repita hasta la ronda siguiente. */
    private fun registerRoundArtist(artist: String?) {
        artist?.lowercase()?.takeIf { it.isNotBlank() }?.let { radioRoundArtists.add(it) }
    }

    /**
     * S027 -- primer candidato de la cola pendiente que no repite
     * artista dentro de esta ronda ni tema en toda la sesión, si hay
     * hueco de cupo. `null` si no hay hueco, la cola está vacía, o
     * todo lo que hay guardado repetiría algo.
     */
    private fun takeFromPendingIfRoomThisRound(
        pending: ArrayDeque<QueueItem>,
        roundCount: Int,
        quota: Int,
    ): QueueItem? {
        if (roundCount >= quota) return null
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (knownHitsRepository.songKey(item.artist, item.title) in radioUsedSongs ||
                titleKey(item.title) in radioUsedTitles ||
                // H16 -- un "no me gusta" puede llegar a mitad de una
                // sesión de Radio ya en marcha, después de que este
                // item se guardara en la cola pendiente de una ronda
                // anterior. Se descarta aquí igual que un tema ya
                // sonado, en vez de servirlo.
                item.artist?.lowercase() in dislikedArtistNamesLower ||
                containsDislikedArtist(item.artist, item.title) ||
                isTrackDisliked(item.artist, item.title)
            ) {
                iterator.remove()
                continue
            }
            if (item.artist?.lowercase() in radioRoundArtists) continue
            iterator.remove()
            return item
        }
        return null
    }

    /** S027 -- ¿tiene el usuario algo descargado de este artista? Mismo criterio que `pickDiscoCandidate()`. */
    private suspend fun isArtistInLocalLibrary(artist: String?): Boolean {
        if (artist.isNullOrBlank()) return false
        val artistLower = artist.lowercase()
        return searchResultTrackRepository.getAllOnce().any {
            it.downloadStatus == com.miguelaetxio.mimoo.data.local.entity.DownloadStatus.DONE &&
                it.filePath != null &&
                it.artist?.lowercase() == artistLower
        }
    }

    /**
     * S027 -- solo queda la rama DESCONOCIDOS: KNOWN/DISCO usaban esto
     * para marcarse agotadas y repartir su % a las porciones vivas, un
     * mecanismo que el rediseño de cuota fija por ronda de 10 sustituye
     * por completo (ver el kdoc de `radioRoundKnownCount`). Se
     * simplifica en vez de dejar código muerto -- `portionsDueThisRound()`/
     * `basePercent()`/`effectiveQuotaPercent()`/`dueForPortion()`
     * quitadas, ya sin ninguna llamada.
     */
    private fun exhaustPortion(portion: RadioPortion, anchorArtistName: String, reason: String) {
        // S024 -- DESCONOCIDOS NO SE AGOTA JAMÁS.
        //
        // Es diseño de Miguel Ángel, recogido literal en
        // `DOCS/ANNEX_H08.md`: *"Desconocidos: en la práctica no se
        // agota. Es prácticamente imposible agotar el último baremo
        // aunque no repitamos temas."* Y en la escalera de
        // degradación: *"si se agotan los artistas pq no debemos
        // repetir temas, se siguen poniendo de artistas
        // desconocidos"*. Es el peldaño FINAL, el que sostiene la
        // Radio cuando todo lo demás se ha acabado.
        RadioDebugLogger.log(
            appContext, storageManager,
            "fetchFromUnknown(ancla='$anchorArtistName') -- sin resultado esta vuelta " +
                "($reason). La porción DESCONOCIDOS sigue viva: no se agota nunca.",
        )
    }

    /** Contabiliza una pista aceptada: porción, totales, artista (suave) y tema (duro). */
    private fun acceptRadioItem(portion: RadioPortion, item: QueueItem) {
        radioTracksAccepted++
        radioPortionUsed[portion] = (radioPortionUsed[portion] ?: 0) + 1
        registerUsedArtist(item.artist)
        radioUsedSongs.add(knownHitsRepository.songKey(item.artist, item.title))
        titleKey(item.title).takeIf { it.isNotBlank() }?.let { radioUsedTitles.add(it) }
        // S022 -- alimenta la ventana deslizante de artistas recientes.
        item.artist?.lowercase()?.let { name ->
            radioRecentArtists.addLast(name)
            while (radioRecentArtists.size > RADIO_ARTIST_WINDOW) {
                radioRecentArtists.removeFirst()
            }
        }
    }

    /**
     * S026 -- ya no hace falta mapear a un enum aparte: `RadioAnchor`
     * y `KnownHitsRepository` comparten el mismo `OriginGroup`. En
     * clásica se devuelve `null` (sin filtro de origen) aunque
     * `anchor.originGroup` trajera algo -- ver `RadioAnchor.isClassical`.
     */
    private fun anchorOrigin(anchor: RadioAnchor): com.miguelaetxio.mimoo.data.remote.OriginGroup? =
        if (anchor.isClassical) null else anchor.originGroup



    /** Porción DESCONOCIDOS -- artistas sin éxito catalogado, vía MusicBrainz. */
    private suspend fun fetchFromUnknown(
        anchor: RadioAnchor,
        anchorArtistName: String,
        anchorExclusion: Set<String>,
        avoidNames: Set<String>,
        /** S027 -- ver el kdoc de `resolveYoutubeCandidate()`. `resolveFinalFallback()` lo duplica. */
        yearWindow: Int = uiPreferencesManager.radioYearWindow.value,
    ): QueueItem? {
        // S024 -- antes esto pedía UN artista, intentaba UNA resolución
        // en YouTube, y si esa fallaba daba la porción entera por
        // agotada. Verificado en log real sobre la 9ª de Beethoven:
        //
        //   suggestRelatedArtist(...) -> 'Richard Strauss' (10 candidatos)
        //   resolveYoutubeCandidate(query='Richard Strauss') -- 0 de 6 pasaron
        //   exhaustPortion(...) -- porción UNKNOWN AGOTADA
        //
        // Diez candidatos encontrados, uno probado, nueve tirados. Y el
        // motivo que se escribía era falso: MusicBrainz SÍ devolvía
        // artistas nuevos; lo que fallaba era la resolución en YouTube.
        //
        // No es un problema de clásica -- le pasa igual a cualquier
        // ancla cuyo primer candidato no resuelva.
        val triedNames = mutableSetOf<String>()
        var suggestedAny = false
        repeat(UNKNOWN_CANDIDATE_ATTEMPTS) {
            val artist = radioRepository.suggestRelatedArtist(
                anchor,
                anchorExclusion + triedNames + radioUnusableArtistsThisRound + dislikedArtistNamesLower,
                avoidNames,
                genreMatchThresholdPercent = uiPreferencesManager.radioGenreMatchThresholdPercent.value,
            ) ?: return@repeat
            suggestedAny = true
            triedNames += artist
            val item = resolveYoutubeCandidate(
                anchorArtistName, artist, songTitle = null,
                expectedDecadeBegin = if (anchor.isClassical) null else anchor.decadeBegin,
                expectedYear = if (anchor.isClassical) null else anchor.anchorYear,
                yearWindow = yearWindow,
                genreHint = anchor.genre.ifBlank { null },
            )
            if (item != null &&
                knownHitsRepository.songKey(item.artist, item.title) !in radioUsedSongs &&
                titleKey(item.title) !in radioUsedTitles &&
                // H16 -- exclusión dura también en el último recurso de Exploración.
                !isTrackDisliked(item.artist, item.title)
            ) {
                RadioDebugLogger.log(
                    appContext, storageManager,
                    "fetchFromUnknown(ancla='$anchorArtistName') -> desconocido: '$artist'" +
                        (if (triedNames.size > 1) " (tras ${triedNames.size - 1} que no resolvieron)" else ""),
                )
                return item
            }
        }

        // S024 -- los TEMAS no catalogados NO se sirven desde aqui.
        //
        // Se anadieron a esta porcion en esta misma sesion, por
        // impulso, y produjeron el desastre que reporto Miguel Angel:
        // se buscaba en YouTube el nombre del artista a secas y se
        // aceptaba lo que viniera. Con 'Los Locos' vino
        // "Los locos, Presentacion. Carnaval de Cadiz 2026" en una
        // radio anclada en la movida madrilena.
        //
        // El diseno documentado los coloca en CONOCIDOS, no aqui
        // (DOCS/ANNEX_H08.md, tabla de porciones):
        //
        //   Conocidos     1o temas conocidos; 2o artistas conocidos
        //                 con temas NO catalogados
        //   Desconocidos  artistas sin exito catalogado, via MusicBrainz
        //
        // `fetchFromKnown()` ya implementa ese peldano 2. Aqui sobraba.
        // El motivo distingue ahora los dos casos, que exigen arreglos
        // distintos: sin sugerencias es MusicBrainz; con sugerencias que
        // no resuelven es el filtro de YouTube.
        // S025 -- UN FALLO DE RED NO ES UN CUPO AGOTADO.
        //
        // Observación de Miguel Ángel: *"tampoco es cuestión de que se
        // dependa solo de diccionario. MusicBrainz existe."* Tenía
        // razón, y esta es la razón técnica de que pareciera lo
        // contrario. En su log de S025 hay trece llamadas seguidas
        // caídas en dos minutos y medio:
        //
        //   21:46:16  lookupArtistProfile('Jesus and Mary Chain') -- SocketTimeoutException
        //   21:46:27  lookupArtistProfile('Yes')                  -- SocketTimeoutException
        //   ...
        //   21:48:52  lookupArtistProfile('Pink Floyd')           -- HTTP 503
        //
        // `findCandidates()` captura la excepción y devuelve lista
        // vacía, que aquí era indistinguible de "MusicBrainz no tiene
        // más artistas". Se agotaba la porción, y agotada lo está para
        // el RESTO DE LA SESIÓN: una avería de treinta segundos dejaba
        // la Radio dependiendo solo del diccionario durante horas.
        //
        // `RadioRepository` ya sabía distinguirlo -- expone
        // `lastFailureWasTransient`, que usa la cascada del ancla desde
        // S022 para no derivar un ancla falsa por un timeout. Aquí
        // simplemente no se consultaba. Si el último fallo fue de red,
        // la porción se queda VIVA y vuelve a intentarlo en la
        // siguiente vuelta, cuando MusicBrainz haya vuelto.
        // ---
        // S025 -- a network failure is not an exhausted quota. An empty
        // candidate list from a timeout used to be indistinguishable
        // from "no more artists", which killed the portion for the rest
        // of the session over a transient outage. The repository
        // already exposed `lastFailureWasTransient`; this simply asks.
        if (!suggestedAny &&
            (radioRepository.lastFailureWasTransient || radioRepository.isServiceDegraded)
        ) {
            RadioDebugLogger.log(
                appContext, storageManager,
                "fetchFromUnknown(ancla='$anchorArtistName') -- sin candidatos por FALLO DE RED, " +
                    "no por agotamiento: la porción sigue viva y se reintenta en la próxima vuelta",
            )
            return null
        }

        // S025 -- LA EXPLORACIÓN NO SE AGOTA NUNCA.
        //
        // Orden de Miguel Ángel, y es su diseño desde el principio:
        // *"tenemos la cuota de disco, la de desconocidos y la de
        // conocidos. Cuando la de conocidos se acaba, nos queda la de
        // desconocidos, QUE NO SE ACABA EN LA PUTA VIDA."*
        //
        // Aquí se llamaba a `exhaustPortion(UNKNOWN, ...)`, y agotada
        // lo está para el resto de la sesión. Eso es lo que dejaba a la
        // Radio sin nada que servir y lo que empujó a que el fallback
        // repitiera temas. Las dos cosas eran consecuencia del mismo
        // error: dar por agotado lo que es inagotable.
        //
        // MusicBrainz tiene dos millones de artistas. Si una vuelta no
        // trae nada, es que se ha llegado al final de ESTA página, no
        // al final del catálogo: se avanza de página y se sigue. La
        // porción se queda viva siempre.
        radioUnknownOffset += UNKNOWN_PAGE_SIZE
        RadioDebugLogger.log(
            appContext, storageManager,
            "fetchFromUnknown(ancla='$anchorArtistName') -- sin resultado en esta página; " +
                "se avanza a offset $radioUnknownOffset. La exploración NO se agota: " +
                "es la porción que sostiene la Radio cuando el diccionario se acaba",
        )
        return null
    }

    /** S016, segundo bloque -- registra en memoria de sesión Y en el historial persistente entre sesiones. */
    private fun registerUsedArtist(artist: String?) {
        artist?.let {
            radioUsedArtists.add(it)
            radioSessionHistoryManager.registerUsed(it)
        }
    }

    /**
     * S020 -- DESENLACE TERMINAL. Se llega aquí solo cuando las TRES
     * porciones han fallado en la misma vuelta. Orden textual de
     * Miguel Ángel: *"cuando se agota ya es lo que venga respetando
     * género y década y origen"* -- es el único punto en el que deja
     * de importar la procedencia del tema, pero el ancla se sigue
     * respetando entera.
     *
     * Dos últimos intentos, en orden:
     *   1. Repetir artista conocido admitiendo REPETIR TEMA -- es el
     *      "hasta que no quede más remedio" de la regla de
     *      repetición.
     *   2. Biblioteca local sin exigir artista nuevo.
     *
     * Si tampoco eso da nada, la Radio se para con su log habitual en
     * vez de rellenar con música sin relación. Miguel Ángel avisó de
     * que llegar aquí es *"prácticamente imposible"*.
     */
    /**
     * S027 -- CORRECCIÓN: bug real reportado por Miguel Ángel con
     * captura de pantalla -- 'Bon Jovi' sonando dos veces SEGUIDAS
     * (posiciones 5 y 6 de la cola). Rastreado en log: las dos
     * entradas vinieron de AQUÍ, de `resolveFinalFallback()`, que no
     * se tocó al construir el cupo fijo por ronda de 10 (ver kdoc de
     * `radioRoundKnownCount`) -- seguía usando solo `avoidNames`
     * (preferencia BLANDA de sesiones recientes) y nunca miraba
     * `radioRoundArtists` (la exclusión DURA de "no repetir artista
     * en esta ronda de 10"), ni actualizaba los contadores de cupo al
     * aceptar. En cuanto la búsqueda principal de
     * `fetchRoundCandidate()` agotaba sus intentos sin encontrar nada
     * NUEVO, caía aquí dos veces seguidas y podía repetir el mismo
     * artista sin ningún control.
     *
     * Ahora cada candidato que sale de aquí se descarta si su artista
     * ya sonó esta ronda -- la misma regla dura que en el flujo
     * principal, sin excepción incluso en el último recurso -- y, si
     * se acepta, se registra en `radioRoundArtists` y suma en el
     * contador de cupo que le corresponda, para que la ronda siga
     * siendo coherente de cara a la siguiente llamada.
     */
    private suspend fun resolveFinalFallback(
        anchor: RadioAnchor,
        anchorArtistName: String,
        avoidNames: Set<String>,
    ): QueueItem? {
        RadioDebugLogger.log(
            appContext, storageManager,
            "resolveFinalFallback(ancla='$anchorArtistName') -- las TRES porciones agotadas esta vuelta; " +
                "lo que venga respetando género='${anchor.genre}', década=${anchor.decadeBegin}, " +
                "grupo=${anchor.originGroup ?: "?"}",
        )

        // S027 -- REVERTIDO en la misma sesión. Orden textual de
        // Miguel Ángel: *"revierte lo de los diez. No tiene por qué
        // haber menos de diez... lo que está fallando es el algoritmo
        // y no el número de candidatos."* Tenía razón -- con 14 temas
        // puestos y solo 11 artistas distintos, un género con más de
        // diez representantes reales no debería agotarse por ventana.
        // El fallo estaba en otro sitio (ver `radioUnusableArtistsThisRound`
        // más abajo, en `rollRadioRoundIfComplete()`), no aquí.

        // S024 -- primero se intenta SIN repetir nada. Antes se pasaba
        // `excludeSongKeys = emptySet()` directamente, o sea que se
        // repetía aunque hubiera material sin estrenar.
        val fresh = knownHitsRepository.randomHit(
            // H15 (miMooutCast) -- un ancla manual sin género elegido
            // (decisión de década sola) llega con `anchor.genre = ""`
            // (String no nulo, ver `RadioRepository.manualAnchor()`),
            // no `null` -- `.ifBlank { null }` para que sí dispare el
            // camino "sin género" que `randomHit()` ya sabía manejar
            // (`genre: String?`), en vez de buscar literalmente por la
            // cadena vacía.
            anchor.genre.ifBlank { null }, anchor.decadeBegin, anchorOrigin(anchor),
            excludeSongKeys = radioUsedSongs, avoidArtists = avoidNames + radioRoundArtists,
            anchorGenres = anchor.genres,
            classical = anchor.isClassical,
            genreMatchThresholdPercent = uiPreferencesManager.radioGenreMatchThresholdPercent.value,
        )
        // S025 -- NO SE REPITE. PUNTO.
        //
        // Aquí había un segundo intento con `excludeSongKeys =
        // emptySet()` que repetía a propósito cuando no quedaba nada
        // sin estrenar, ordenando por antigüedad. Era la última pieza
        // que incumplía la regla que Miguel Ángel lleva repitiendo toda
        // la semana: *"no se pueden repetir los temas, es lo más
        // básico"*. Tenía razón, y la excusa de "es que si no, la Radio
        // se para" no vale: que se pare.
        val hit = fresh
        // H16 -- `randomHit()` no acepta una exclusión dura de artista
        // (solo `avoidArtists`, preferencia blanda), así que el filtro
        // de Lista Negra se aplica aquí, sobre el resultado, antes de
        // aceptarlo -- igual que ya se hacía con `radioRoundArtists`.
        if (hit != null && hit.artist.lowercase() !in radioRoundArtists &&
            hit.artist.lowercase() !in dislikedArtistNamesLower && !containsDislikedArtist(hit.artist, hit.song)
        ) {
            val item = resolveYoutubeCandidate(anchorArtistName, hit.artist, hit.song)
            if (item != null && !isTrackDisliked(item.artist, item.title)) {
                RadioDebugLogger.log(
                    appContext, storageManager,
                    "resolveFinalFallback(ancla='$anchorArtistName') -> " +
                        (if (fresh != null) "tema sin estrenar: " else "repitiendo el más antiguo: ") +
                        "'${hit.artist}' - '${hit.song}'",
                )
                radioRoundKnownCount++
                registerRoundArtist(item.artist)
                acceptRadioItem(RadioPortion.KNOWN, item)
                return item
            }
        }

        // S025 -- si el diccionario no tiene nada sin estrenar, se tira
        // de la EXPLORACIÓN, que es inagotable. Antes se repetía un
        // tema ya sonado; ahora se busca uno nuevo en MusicBrainz, que
        // es lo que Miguel Ángel lleva pidiendo desde el principio:
        // *"cuando la cuota de conocidos se acaba, nos queda la de
        // desconocidos, que no se acaba en la puta vida."*
        val unknownItem = fetchFromUnknown(
            anchor,
            anchorArtistName,
            anchorExclusion = setOf(anchorArtistName.lowercase()) + radioRoundArtists,
            avoidNames = avoidNames,
            yearWindow = uiPreferencesManager.radioYearWindow.value * 2,
        )
        if (unknownItem != null && unknownItem.artist?.lowercase() !in radioRoundArtists) {
            RadioDebugLogger.log(
                appContext, storageManager,
                "resolveFinalFallback(ancla='$anchorArtistName') -> el diccionario no tiene nada " +
                    "sin estrenar; se sirve de EXPLORACIÓN: '${unknownItem.artist}' - " +
                    "'${unknownItem.title}'",
            )
            radioRoundUnknownCount++
            registerRoundArtist(unknownItem.artist)
            return unknownItem
        }

        val discoItem = pickDiscoCandidate(anchor, dislikedArtistNamesLower, avoidNames + radioRoundArtists)
        if (discoItem != null && discoItem.artist?.lowercase() !in radioRoundArtists) {
            radioRoundDiscoCount++
            registerRoundArtist(discoItem.artist)
            acceptRadioItem(RadioPortion.DISCO, discoItem)
            return discoItem
        }

        RadioDebugLogger.log(
            appContext, storageManager,
            "resolveFinalFallback(ancla='$anchorArtistName') -- ni siquiera repitiendo hay candidatos -- " +
                "la Radio se para en vez de rellenar con música sin relación",
        )
        return null
    }

    /**
     * S013, punto 8 -- 10% de la biblioteca local. Lista artistas ya
     * descargados (misma fuente que Biblioteca), en orden aleatorio,
     * excluyendo los ya usados esta sesión; para cada uno resuelve
     * género/país/década vía MusicBrainz bajo demanda (cacheado por
     * artista dentro de la sesión, ver radioLibraryArtistProfileCache).
     *
     * **Cascada (S020, orden explícita de Miguel Ángel: "el género no
     * debe abandonarse"), idéntica a la del diccionario:**
     *   1. género + década exacta.
     *   2. se agota la década -> se mantiene el GÉNERO, cualquier
     *      década.
     *   3. nada -- `null`. Nunca cae a clásica ni al
     *      extranjero-conocido desde aquí, eso lo decide
     *      fetchRoundCandidate()/resolveFinalFallback() cuando este
     *      cupo devuelve null.
     *
     * El origen SIEMPRE fijo, nunca se relaja aquí.
     *
     * **Historial de los dos peldaños que se han caído.** El diseño
     * original tenía un último escalón ("cualquier pista que cumpla
     * origen") que ignoraba género Y década -- eliminado en S016 por
     * corrección de Miguel Ángel, porque metía Pink Floyd en una
     * sesión de flamenco rock español. La cascada simétrica que lo
     * sustituyó conservaba un escalón que mantenía la década y soltaba
     * el género; eliminado en S020 por la misma razón medida sobre log
     * real, ver `DOCS/ANNEX_H08.md` sección "S020".
     */
    private suspend fun pickDiscoCandidate(
        anchor: RadioAnchor,
        excludeArtists: Set<String>,
        avoidArtists: Set<String>,
        /**
         * Petición explícita de Miguel Ángel (2026-08-02) -- ver el
         * comentario de `radioClassicalDiscoExhausted`. `true` (todas
         * las anclas salvo clásica) conserva el comportamiento de
         * siempre: dentro del artista elegido, si ya sonaron todos sus
         * temas, repite uno ("hasta que no quede más remedio"). `false`
         * (solo clásica) nunca repite -- si no hay ningún tema nuevo
         * del artista elegido, esta función devuelve `null` en vez de
         * repetir, para que el llamante declare agotado el cupo de
         * disco en lugar de reciclar un tema ya sonado.
         */
        allowRepeat: Boolean = true,
        /**
         * Bug real de RENDIMIENTO reportado por Miguel Ángel
         * (2026-08-02): "lleva 3 minutos 20 segundos... y acaba de
         * entrar la primera pista" -- log delante mostrando que 2
         * minutos 39 segundos de esos 3:20 se iban en ESTA función:
         * sin biblioteca con nada de clásica, perfilaba TODOS y cada
         * uno de los artistas descargados (uno por uno, contra
         * MusicBrainz) antes de concluir que ninguno encaja y
         * rendirse. Con `radioClassicalDiscoExhausted` (ver su
         * comentario) el coste solo se paga UNA vez por sesión -- pero
         * esa única vez ya es carísima con una biblioteca grande.
         *
         * `null` (todas las anclas salvo clásica, comportamiento de
         * siempre) no acota nada. Con un número, se perfilan como
         * mucho esos artistas -- si entre ellos no hay ninguno que
         * encaje, esta función se rinde ahí en vez de agotar la
         * biblioteca entera. `candidateArtists` ya viene barajado
         * (`.shuffled()`), así que acotar no favorece siempre a los
         * mismos artistas.
         * ---
         * Real PERFORMANCE bug reported by Miguel Ángel (2026-08-02):
         * "it's been 3 minutes 20 seconds... and the first track just
         * came in" -- log showing 2 minutes 39 seconds out of that
         * 3:20 were spent in THIS function: with no classical content
         * in the library, it profiled EVERY SINGLE downloaded artist
         * (one by one, against MusicBrainz) before concluding none fit
         * and giving up. With `radioClassicalDiscoExhausted` (see its
         * comment) the cost is only paid ONCE per session -- but that
         * single time is already expensive with a large library.
         *
         * `null` (every anchor except classical, behavior as always)
         * doesn't cap anything. With a number, at most that many
         * artists get profiled -- if none of them fit, this function
         * gives up right there instead of exhausting the whole
         * library. `candidateArtists` already comes shuffled, so
         * capping doesn't always favor the same artists.
         */
        maxArtistsToProfile: Int? = null,
    ): QueueItem? {
        val excludeLower = excludeArtists.map { it.lowercase() }.toSet()
        val avoidLower = avoidArtists.map { it.lowercase() }.toSet()
        val downloadedTracks = searchResultTrackRepository.getAllOnce()
            .filter {
                it.downloadStatus == com.miguelaetxio.mimoo.data.local.entity.DownloadStatus.DONE &&
                    it.filePath != null && !it.artist.isNullOrBlank()
            }
        if (downloadedTracks.isEmpty()) return null

        // S020 -- solo se excluye de forma dura el propio artista
        // ancla; los ya usados esta sesión son preferencia suave
        // (`avoidLower`), porque repetir artista es siempre preferible
        // a salirse del ancla.
        val candidateArtists = downloadedTracks
            .mapNotNull { it.artist }
            .distinct()
            .filter { it.lowercase() !in excludeLower }
            .shuffled()
            .let { if (maxArtistsToProfile != null) it.take(maxArtistsToProfile) else it }
        if (candidateArtists.isEmpty()) return null

        data class ProfiledArtist(
            val artist: String,
            val profile: com.miguelaetxio.mimoo.data.remote.RadioRepository.ArtistProfile,
        )

        radioDiscoLookupFailedTransiently = false
        val originMatches = candidateArtists.mapNotNull { artistName ->
            val profile = radioLibraryArtistProfileCache.getOrPut(artistName) {
                radioRepository.lookupArtistProfile(artistName)
            } ?: run {
                // S023 -- distinguir "este artista no encaja" de "no se
                // ha podido preguntar". lookupArtistProfile() devuelve
                // null en los dos casos, y tratarlos igual fue lo que
                // hizo concluir que la biblioteca no tenía nada de pop
                // de los 2000 tras diez 503 seguidos.
                if (radioRepository.lastFailureWasTransient) {
                    radioDiscoLookupFailedTransiently = true
                }
                return@mapNotNull null
            }
            // S020 -- separación dura en los dos sentidos. País
            // desconocido en MusicBrainz cuenta como NO español: con
            // ancla española queda fuera, con ancla extranjera entra.
            //
            // S024 -- salvo en clásica, donde el país no filtra en
            // absoluto: cualquier intérprete de la biblioteca vale,
            // sea de donde sea. Ver `RadioAnchor.isClassical`.
            //
            // S026 -- el origen se compara por GRUPO
            // (Iberoamericana/Anglosajona/Europea/Mundial, ver
            // `OriginGroup`), no por país exacto ni por el binario
            // España/resto de S025. Con ancla Led Zeppelin (GB,
            // Anglosajona), esta porción admite a cualquiera del mismo
            // grupo (EEUU, Australia...), no solo GB -- decisión
            // explícita de Miguel Ángel: *"prefiero que Led Zeppelin me
            // traiga a Van Halen o AC/DC antes que rebuscar en GB."*
            // `originGroup == null` (dato desconocido) no filtra, mismo
            // principio de degradación elegante que el resto de la
            // Radio.
            val originOk = when {
                anchor.isClassical -> true
                anchor.originGroup == null -> true
                else -> com.miguelaetxio.mimoo.data.remote.OriginGroup.of(profile.country) == anchor.originGroup
            }
            if (!originOk) null else ProfiledArtist(artistName, profile)
        }
        if (originMatches.isEmpty()) return null

        // S022 -- INTERSECCIÓN, no igualdad contra el género principal.
        // Antes se comparaba cada género del candidato solo contra
        // `anchor.genre`, es decir contra la única etiqueta que había
        // sobrevivido de las siete que MusicBrainz da del ancla. Ahora
        // se cruzan los dos conjuntos completos: si Dead Can Dance
        // tiene `post-punk` entre los suyos y Joy Division también,
        // encajan -- y Pet Shop Boys, que no comparte ninguno, no.
        //
        // S026 -- la intersección se puntúa por PORCENTAJE de
        // intersección/unión de géneros específicos (ver
        // GenreMatchQuality), configurable en Ajustes -- mismo
        // criterio que Conocidos y Exploración.
        val genreMatchThresholdPercent = uiPreferencesManager.radioGenreMatchThresholdPercent.value
        fun genreQuality(p: ProfiledArtist) =
            radioRepository.genreMatchQuality(anchor, p.profile.genres, genreMatchThresholdPercent)
        fun decadeOk(p: ProfiledArtist) = anchor.decadeBegin == null || p.profile.decadeBegin == anchor.decadeBegin

        /** S016, segundo bloque -- entre los que cumplen `condition`, prefiere los no evitados; si eso vacía la lista, ignora la preferencia. */
        fun pickPreferred(condition: (ProfiledArtist) -> Boolean): String? {
            val matching = originMatches.filter(condition)
            val preferred = matching.filter { it.artist.lowercase() !in avoidLower }
            return preferred.ifEmpty { matching }.firstOrNull()?.artist
        }

        // S020, orden explícita de Miguel Ángel: "el género no debe
        // abandonarse". Desapareció el peldaño intermedio que mantenía
        // la década y soltaba el género (`pickPreferred { decadeOk(it) }`).
        //
        // S021 -- desaparece también el simétrico, que mantenía el
        // género y soltaba la década (`pickPreferred { genreOk(it) }`).
        // Era la cuarta y última fuga de década del motor, y la que
        // hacía que una sesión anclada en los 70 sirviese cualquier
        // cosa del disco con tal de que el género cuadrase. Queda una
        // vuelta ÚNICA: género Y década del ancla, o esta porción
        // devuelve null y se declara agotada -- que es exactamente lo
        // que Miguel Ángel especificó: *"si se pone rock de los setenta
        // y no hay rock de los setenta en el disco, no se pone disco"*.
        // Nótese que `decadeOk()` ya es `true` cuando el ancla no trae
        // década, así que el caso sin ancla de década sigue cubierto.
        // ---
        // S021 -- neither the genre nor the decade is ever abandoned.
        // Single pass: the anchor's genre AND decade, or this quota
        // reports itself exhausted.
        //
        // S026 -- vuelta ÚNICA por porcentaje: género (con el umbral
        // configurado) Y década del ancla, o esta porción se declara
        // agotada. Ya no hay una segunda vuelta de "último recurso" --
        // el umbral decide solo.
        val chosenArtist = pickPreferred { genreQuality(it).matches && decadeOk(it) }
            ?: return null

        // S020 -- dentro del artista elegido, primero los temas que no
        // han sonado esta sesión; solo si todos han sonado se repite
        // uno ("hasta que no quede más remedio"). Este es el segundo
        // peldaño de la porción de disco: más temas de artistas ya
        // usados.
        // H16 -- se excluyen aquí también los temas concretos en la
        // Lista Negra de este artista (el artista en sí no está
        // marcado, o `chosenArtist` no habría llegado hasta aquí --
        // ver `excludeArtists` más arriba).
        val artistTracks = downloadedTracks
            .filter { it.artist.equals(chosenArtist, ignoreCase = true) }
            .filter { !isTrackDisliked(it.artist, it.title) }
        val unheard = artistTracks.filter {
            knownHitsRepository.songKey(it.artist, it.title) !in radioUsedSongs &&
                titleKey(it.title) !in radioUsedTitles
        }
        val track = unheard.randomOrNull()
            ?: (if (allowRepeat) artistTracks.randomOrNull() else null)
            ?: return null
        return QueueItem(
            uri = track.filePath!!,
            title = track.title,
            isLocal = true,
            // S025 -- ya no cae al nombre del canal. Este candidato
            // sale de la biblioteca local y se ha filtrado justo arriba
            // por `it.artist.equals(chosenArtist)`, así que `artist`
            // nunca es nulo aquí; el respaldo era código muerto y a la
            // vez una vía más para que un nombre de canal acabara
            // figurando como artista dentro de una sesión de Radio (y
            // entrando en radioUsedArtists / la ventana de repetición).
            // ---
            // S025 -- no longer falls back to the channel name.
            artist = track.artist,
            isFromRadio = true,
            youtubeId = track.youtubeId,
            channelTitle = track.channelTitle,
            artworkUri = track.coverArtUrl ?: track.thumbnailUrl,
        )
    }

    /**
     * S020 -- comprueba que el vídeo resuelto es DE VERDAD del artista
     * pedido, mirando su título y su canal. Sin esto, el peldaño de
     * artistas desconocidos encolaba a ciegas lo primero que devolviera
     * YouTube: en el log real de Miguel Ángel entraron
     * *"Art & Language -- Conceptual Art, Mirrors and Selfies |
     * TateShots"* (un vídeo de la Tate, buscando un colectivo de arte
     * conceptual que MusicBrainz etiqueta como 'art rock') y, buscando
     * 'Гражданская оборона', un vídeo de NOTICIAS sobre la guerra.
     *
     * Importa más ahora que antes: con el reparto dinámico de S020,
     * esa porción hereda porcentaje cuando otra se agota, así que un
     * candidato basura se repite más.
     *
     * Se compara normalizado (`SearchNormalizer.normalizeArtistName`,
     * que ya quita puntuación y el "The " inicial), y basta con que el
     * nombre aparezca en el título O en el canal -- ser más estricto
     * descartaría vídeos legítimos subidos por sellos o recopilatorios
     * de canal.
     */
    /**
     * S026 -- MODO ESTRICTO para búsquedas "solo artista" (sin canción
     * conocida, `songTitle == null` en `resolveYoutubeCandidate()`).
     *
     * Caso real que lo motiva: la Exploración sugirió 'Free' (grupo
     * real de blues rock británico de los 70) y YouTube devolvió
     * `"Free" | Official Lyric Video | Sony Animation` -- un
     * cortometraje sin relación, cuyo título contiene literalmente la
     * palabra "Free" porque así se llama el corto, no porque hable del
     * grupo. Ni comparar por subcadena ni por PALABRA COMPLETA lo
     * habría descartado: la palabra "Free" está de verdad, entera, en
     * ese título.
     *
     * Lo que sí distingue el vídeo real del falso es el CANAL: un
     * corto de animación de Sony no se sube desde ningún canal que
     * mencione al grupo. Cuando no hay canción conocida que ancle la
     * búsqueda -- justo el caso donde el nombre del artista puede ser
     * una palabra corriente ('Free', 'Yes', 'Kiss', 'Air', 'Chicago',
     * 'America'...) y el título por sí solo no basta -- se exige que
     * el CANAL, no el título, contenga el nombre como palabra completa.
     * Cuando sí hay canción conocida (`strict = false`, viene del
     * diccionario, ya es una búsqueda "artista + canción" mucho más
     * específica) se mantiene el criterio de siempre: título O canal.
     */
    /**
     * S027 -- CANAL FUERA, DEL TODO. Orden textual de Miguel Ángel,
     * repetida muchas veces a lo largo de esta sesión y aquí de forma
     * definitiva: *"no quiero nada de nombres de canales... el ancla
     * es artista, la canción es título, y ya está... que cuando nos
     * dé el canal MusicBrainz, YouTube, quien sea, lo elimines,
     * automáticamente, ponga lo que ponga."* Motivo real, con caso en
     * log: 'Heroica' (electropop real) se confundió con el canal
     * 'Saga Heroica' (heavy/power metal, artista distinto) porque el
     * nombre coincidía dentro del canal -- por muy ajustada que se
     * haga esa comparación (límite de palabra, principio del
     * nombre...), seguir mirando el canal para verificar quién es el
     * artista arrastra este mismo riesgo una y otra vez.
     *
     * Ya no se mira `channelTitle` en ningún punto de esta función.
     * Solo el TÍTULO del vídeo, y solo como filtro previo barato antes
     * de la comprobación de verdad -- `verifyTrackExists()`, que
     * consulta bases de datos reales (diccionarios, MusicBrainz,
     * Discogs, Wikidata) por artista y título, y es quien de verdad
     * decide si el tema existe.
     */
    private fun matchesArtist(artist: String, title: String): Boolean {
        val needle = com.miguelaetxio.mimoo.util.SearchNormalizer.normalizeArtistName(artist)
        if (needle.isBlank()) return true
        val haystack = com.miguelaetxio.mimoo.util.SearchNormalizer.normalizeArtistName(title)
        return haystack.contains(needle)
    }

    /**
     * ¿El ancla de esta sesión es repertorio clásico?
     *
     * Se decide una sola vez, al fijar el ancla en
     * `RadioRepository.resolveAnchor()`, contra `genre_tree.json` y no
     * contra una lista escrita a mano. Aquí solo se lee.
     */
    private fun isClassicalAnchor(): Boolean = radioAnchor?.isClassical == true

    /**
     * ¿El título delata que esto NO es una canción suelta?
     *
     * S024, idea de Miguel Ángel: *"full album o greatest hits podemos
     * descartarlos por nombre igual que interview, chap, capítulo,
     * álbum completo, grandes éxitos, película completa, entrevista"*.
     * El nombre es evidencia directa; la duración era solo un indicio,
     * y uno malo -- dejaba fuera la 9ª de Beethoven entera.
     *
     * **Se compara por PALABRA COMPLETA, no por subcadena.** El filtro
     * anterior hacía `title.contains(hint)` a pelo, y con esa lista
     * ampliada eso habría descartado a Tracy Chap-man por 'chap' y
     * cualquier cosa de Cap-itol Records por 'cap'. Con límite de
     * palabra, 'capitulo' no casa dentro de 'Chapman'.
     *
     * **Se pliegan los acentos** con el mismo normalizador que usa
     * todo lo demás, para que 'álbum completo' case con un título
     * escrito 'Album Completo' o 'ALBUM COMPLETO'.
     *
     * Deliberadamente FUERA de la lista: 'mix' a secas. "Original
     * Mix", "Club Mix" y "Extended Mix" son temas sueltos legítimos en
     * electrónica; solo se descarta 'megamix', que sí delata.
     */
    /**
     * S039 (H15) -- log del 07/12: en EDM, la búsqueda en vivo metía
     * nightcore, versiones ralentizadas o aceleradas, 8D, karaoke y
     * covers en vez del tema. Se descartan por palabra completa en el
     * título de YouTube, salvo que el propio título buscado la lleve.
     * Los remixes se mantienen (en electrónica son temas legítimos).
     * «Cover audio» / «cover art» (vídeo con la portada) no cuenta.
     * ---
     * S039 (H15) -- drop nightcore, slowed/sped-up, 8D, karaoke and
     * cover versions found by the live YouTube search; remixes stay.
     */
    private fun looksLikeDerivativeVersion(title: String, songTitle: String?): Boolean {
        val normalized = com.miguelaetxio.mimoo.util.SearchNormalizer.normalize(title)
        if (normalized.isBlank()) return false
        val wanted = songTitle?.let { com.miguelaetxio.mimoo.util.SearchNormalizer.normalize(it) }.orEmpty()
        fun has(text: String, hint: String) =
            Regex("(^|\\s)" + Regex.escape(hint) + "($|\\s)").containsMatchIn(text)
        if (DERIVATIVE_VERSION_HINTS.any { has(normalized, it) && !has(wanted, it) }) return true
        val coverVersion = Regex("(^|\\s)cover($|\\s(?!audio\\b|art\\b))")
        return coverVersion.containsMatchIn(normalized) && !coverVersion.containsMatchIn(wanted)
    }

    private fun looksLikeNonSong(title: String): Boolean {
        val normalized = com.miguelaetxio.mimoo.util.SearchNormalizer.normalize(title)
        if (normalized.isBlank()) return false
        // S024 -- en repertorio clásico solo se aplica la lista de "esto
        // no es música". Verificado en log real: buscando 'Richard
        // Strauss' pasaron 0 de 6 resultados PESE a haber subido el tope
        // a 45 minutos, o sea que no los tumbaba la duración sino los
        // avisos de compilación. Y es que en clásica "Best of", "Complete
        // Works" o "Full Concert" no delatan una chapuza: son la forma
        // habitual en que se publica el repertorio. Con el tope de 45
        // minutos acotando la duración, dejarlos entrar es preferible a
        // quedarse sin radio.
        val hints = if (isClassicalAnchor()) {
            NOT_MUSIC_TITLE_HINTS
        } else {
            NOT_MUSIC_TITLE_HINTS + COMPILATION_TITLE_HINTS
        }
        return hints.any { hint ->
            Regex("(^|\\s)" + Regex.escape(hint) + "($|\\s)").containsMatchIn(normalized)
        }
    }

    /**
     * Búsqueda gratuita en YouTube + filtro de duración/compilación +
     * resolución de stream -- mismo mecanismo que ya existía antes de
     * S013, ahora reutilizado por los cupos de diccionario,
     * exploración y el fallback final. `songTitle` no nulo
     * (diccionario) hace la búsqueda "artista + canción concreta" --
     * S013 punto 2 -- en vez de solo "artista" (exploración/fallback).
     * Nunca lanza -- cualquier fallo se trata como "no hay pista".
     */
    private suspend fun resolveYoutubeCandidate(
        anchorArtistName: String,
        artist: String,
        songTitle: String?,
        /**
         * S027 -- bug real reportado por Miguel Ángel con captura de
         * pantalla: una sesión anclada en 'Ilegales' (España, década
         * 1980) sirvió "Si yo tuviera una escoba" de Los Sirex (1960s)
         * y varios temas de artistas contemporáneos (Manuel Carrasco,
         * Leiva). `verifyTrackExists()` YA calculaba la década real
         * del vídeo encontrado (`Confirmed(decade)`), pero este
         * método la ignoraba por completo: aceptaba el primer
         * resultado `Confirmed`, sin comparar esa década contra la
         * del ancla. El dato existía, se calculaba, y no se usaba
         * nunca para filtrar -- exactamente el mismo patrón de bug
         * que "género no se abandona nunca": aquí la década SÍ se
         * abandonaba, en silencio.
         *
         * `null` desactiva la comprobación -- usado para clásica (sin
         * década por diseño) y para el peldaño de canción YA CONOCIDA
         * (`songTitle != null`, dato curado del diccionario, no pasa
         * por `verifyTrackExists()` en este método).
         */
        expectedDecadeBegin: Int? = null,
        /**
         * S027 -- CORRECCIÓN EN LA MISMA SESIÓN: comparar por década
         * fija (bloque de 10 años) crea una frontera artificial. Caso
         * real: ancla New Wave de 1979 -- una canción de 1980 queda a
         * UN AÑO de distancia, pero en década "1980" contra el ancla
         * "1970", y se descartaba igual que si fuera de otra era por
         * completo. El New Wave es fundamentalmente un movimiento de
         * los 80, así que anclar por década literal dejaba casi sin
         * candidatos algo que en realidad tenía de sobra a un año de
         * distancia. Orden textual de Miguel Ángel: *"cinco años
         * atrás, cinco años adelante... si vemos que es corto, no pasa
         * nada, diez años hacia adelante, diez años hacia atrás"*.
         *
         * Con año exacto del ancla disponible (`expectedYear`, ver
         * `RadioAnchor.anchorYear`), se compara por ventana en vez de
         * por década: `|año_candidato - año_ancla| <= yearWindow`. Sin
         * año exacto (algunos temas solo tienen década, ver
         * `TrackDecade`), se cae a comparar por década fija como
         * antes -- `expectedDecadeBegin` sigue existiendo para eso.
         */
        expectedYear: Int? = null,
        yearWindow: Int = uiPreferencesManager.radioYearWindow.value,
        /**
         * H15/H08, S032 -- BUG REAL con dos casos en el propio log de
         * Miguel Ángel: ancla 'Minimal Techno', candidatos 'Shed'
         * (cobertizo de jardín en inglés) y 'Scuba' (submarinismo).
         * Buscando solo el nombre pelado, los 20 resultados de YouTube
         * eran vídeos de bricolaje y de buceo -- ninguno era el
         * artista real, porque su nombre es también una palabra
         * inglesa corriente y YouTube no tiene forma de saber que se
         * busca al músico. Con canción conocida (`songTitle != null`)
         * esto no hace falta -- la propia canción ya desambigua. Sin
         * ella, se añade el género del ancla a la consulta ("Shed
         * minimal techno" en vez de "Shed" a secas) para que YouTube
         * tenga con qué distinguir al artista de la palabra suelta.
         * `null`/blank (ancla sin género -- década u origen solos) no
         * añade nada, igual que antes.
         */
        genreHint: String? = null,
        /**
         * H15 (miMooutCast), S032 -- recopilatorio de enlaces YA
         * VALIDADOS de clásica (ver `ClassicalValidatedLinksRepository`).
         * Cuando viene informado, se salta la búsqueda en YouTube por
         * completo -- ya se sabe exactamente qué vídeo es (comprobado
         * de antemano por `tools/validate_classical_links.py`), así
         * que solo hace falta resolver su URL de streaming (que sí
         * caduca y hay que renovar en cada reproducción), no buscar ni
         * verificar nada. Mucho más rápido que el resto de fuentes.
         */
        knownYoutubeId: String? = null,
    ): QueueItem? = try {
        // S039 -- resolución perezosa (hoja de ruta de H15, punto 1):
        // log del 05/12, 458 resoluciones en 27 min (el relleno resolvía
        // el audio de cada tema al encolarlo) y YouTube limitó la sesión.
        // Solo se resuelve aquí si la corrutina lo pide
        // (`EagerStreamResolution`: primer tema bajo el tope de 10 s,
        // generadores de semilla); si no, se encola `mimoo-yt://{id}`
        // y el reproductor lo resuelve al ir a sonar.
        // ---
        // S039 -- lazy resolution unless the coroutine asks for eager.
        val eager = kotlin.coroutines.coroutineContext[EagerStreamResolution] != null
        if (knownYoutubeId != null && streamResolver.isKnownUnavailable(knownYoutubeId)) {
            // S039 (H15) -- vídeo ya visto como no disponible en YouTube.
            sharedResolveLog(
                "resolveYoutubeCandidate(ancla='$anchorArtistName', enlace validado='$knownYoutubeId') -- " +
                    "descartado: YouTube ya dijo que no está disponible",
            )
            return null
        }
        if (knownYoutubeId != null) {
            val streamUrl = if (!eager) {
                StreamResolver.lazyUri(knownYoutubeId)
            } else try {
                streamResolver.resolveAudioStreamUrl("https://youtu.be/$knownYoutubeId")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sharedResolveLog(
                    "resolveYoutubeCandidate(ancla='$anchorArtistName', enlace validado='$knownYoutubeId') -- " +
                        "resolveAudioStreamUrl() falló: ${e::class.java.simpleName}: ${e.message}",
                )
                return null
            }
            sharedResolveLog(
                "resolveYoutubeCandidate(ancla='$anchorArtistName', enlace validado='$knownYoutubeId') -> " +
                    "añadido: '$songTitle'" + if (eager) "" else " (audio sin resolver, perezoso)",
            )
            return QueueItem(
                uri = streamUrl,
                title = songTitle ?: artist,
                isLocal = false,
                artist = artist,
                isFromRadio = true,
                youtubeId = knownYoutubeId,
                // S049 -- bug real reportado por Miguel Ángel: "desde
                // este último build no se ven ni las imágenes en la
                // notificación, ahora todo es logo". Causa real (no
                // era del último commit, ya existía) -- lo que pasó es
                // que el fix de prioridad de la semilla de década
                // (S048, justo antes) hizo que ESTE camino
                // (`knownYoutubeId != null`, semillas de género/década/
                // clásica) pasara a ser el dominante para década sola,
                // sacando a la luz un hueco que llevaba tiempo ahí:
                // este QueueItem nunca fijaba `artworkUri` en absoluto,
                // así que el respaldo del logo (S040) se activaba
                // SIEMPRE para cualquier pista de una semilla, no solo
                // cuando de verdad no había carátula. Miniatura de
                // YouTube real, sin API key ni llamada de red extra --
                // ya se tiene el youtubeId, solo hace falta construir
                // la URL (patrón público estable, verificado antes de
                // usarlo: i.ytimg.com/vi/{id}/hqdefault.jpg, la
                // variante que "siempre existe" a diferencia de
                // maxresdefault). No es tan rica como la carátula real
                // de MusicBrainz (que sigue teniendo prioridad en
                // PlayerBarViewModel, ver S040), pero es infinitamente
                // mejor que el logo genérico para el 100% de estas
                // pistas.
                artworkUri = "https://i.ytimg.com/vi/$knownYoutubeId/hqdefault.jpg",
            )
        }
        val query = when {
            songTitle != null -> "$artist $songTitle"
            !genreHint.isNullOrBlank() -> "$artist $genreHint"
            else -> artist
        }
        // S026 -- LÍMITE MÁS ANCHO para "solo artista" (Exploración, o
        // "artista conocido, tema no catalogado"). Causa real,
        // confirmada contando el propio log de Miguel Ángel: buscar
        // solo el nombre del artista en YouTube devuelve casi siempre
        // el MISMO vídeo en primer lugar (17 de 18 búsquedas de 'Judas
        // Priest' trajeron 'Breaking The Law'; 18 de 18 de 'Motörhead'
        // trajeron 'Ace Of Spades'). Con solo 6 resultados y quedándose
        // con el primero que pasara el filtro, la Radio nunca llegaba a
        // un tema DISTINTO del mismo artista -- encontraba siempre el
        // mismo, lo descartaba por repetido (`radioUsedSongs`), y ahí
        // se acababa ese artista para el resto de la ventana de
        // no-repetición. Con canción conocida (`songTitle != null`) no
        // hace falta -- ya se busca una canción concreta.
        val searchLimit = if (songTitle == null) 20 else 6
        val searchResult = externalLinkResolver.searchYoutube(query, limit = searchLimit)
        // S024 -- el tope de 15 minutos deja fuera el repertorio
        // clásico entero. Miguel Ángel puso la 9ª de Beethoven, que
        // dura 18:34: el ancla NO pasaba su propio filtro, y por eso
        // una radio anclada en ella se quedaba seca en tres temas
        // ("0 de 6 resultados pasaron el filtro" sobre François
        // Couperin). Quince minutos delatan una compilación en pop;
        // en un movimiento sinfónico, una obertura o un concierto no
        // delatan nada.
        val maxSeconds = if (isClassicalAnchor()) {
            RADIO_MAX_CLASSICAL_SECONDS
        } else {
            RADIO_MAX_TRACK_SECONDS
        }
        val filtered = searchResult.tracks.filter { candidate ->
            candidate.durationSeconds in 1..maxSeconds &&
                !looksLikeNonSong(candidate.title) &&
                !looksLikeDerivativeVersion(candidate.title, songTitle) &&
                matchesArtist(artist, candidate.title) &&
                // S026 -- fuera los que ya sonaron esta sesión, para que
                // la búsqueda ancha de más arriba sirva de algo: sin
                // esto, la vuelta se paraba en el primer resultado (casi
                // siempre el mismo, ver más arriba) y nunca probaba con
                // el segundo o el tercero de la lista.
                knownHitsRepository.songKey(artist, candidate.title) !in radioUsedSongs &&
                titleKey(candidate.title) !in radioUsedTitles
        }

        // S026 -- SIN CANCIÓN CONOCIDA (Exploración, o "artista
        // conocido, tema no catalogado"): el filtro de canal ya
        // descarta vídeos que ni siquiera dicen ser del artista, pero
        // no basta -- hace falta comprobar que el TEMA existe de
        // verdad. Orden explícita de Miguel Ángel: *"el título del
        // vídeo tiene que ser de un artista y de un tema de ese
        // artista... si no coincide con ningún título de ese artista,
        // se desecha. Y si no hay red no hay radio."* Con canción
        // conocida (viene del diccionario, ya es un dato curado) no
        // hace falta -- ver la rama `else`.
        val track = if (songTitle == null) {
            var confirmed: com.miguelaetxio.mimoo.data.remote.dto.ExternalLinkTrack? = null
            var networkLost = false
            // S027 -- CORRECCIÓN EN LA MISMA SESIÓN: la primera versión
            // de la comprobación de década logueaba una línea POR CADA
            // candidato descartado. Con MAX_LINES=300 y sesiones como
            // la de 'Squeeze' generando 113 rechazos en una sola
            // ronda, eso vaciaba el log de eventos reales anteriores
            // (una adición real de 'Siouxsie and the Banshees' quedó
            // rotada fuera, Miguel Ángel no pudo verla). Se cuenta en
            // vez de loguear cada uno, y se resume en una sola línea
            // al final de la búsqueda.
            var decadeRejectedCount = 0
            // H15/H08, S032 -- BUG REAL DE VELOCIDAD, medido con log
            // real: candidato 'dai' (nombre que colisiona con una
            // canción del Mundial de Shakira/Burna Boy) tardó 4
            // minutos 19 segundos -- 19 comprobaciones de
            // `verifyTrackExists()` UNA DETRÁS DE OTRA sobre los hasta
            // 20 resultados de YouTube. Orden de Miguel Ángel: *"todo
            // lo que sea tardar más de 10 segundos... lo voy a
            // considerar fracaso."* Se comprueban ahora por LOTES de
            // `YOUTUBE_VERIFY_BATCH_SIZE` en paralelo (`async`) en vez
            // de uno a uno -- ni todos los 20 a la vez (podría saturar
            // MusicBrainz, ya de por sí inestable con 503) ni
            // estrictamente secuencial. Dentro de cada lote se
            // conserva el orden original de YouTube para decidir cuál
            // vale si varios confirman a la vez.
            outer@ for (batch in filtered.chunked(YOUTUBE_VERIFY_BATCH_SIZE)) {
                val batchResults = coroutineScope {
                    batch.map { candidate ->
                        async {
                            candidate to radioRepository.verifyTrackExists(
                                artist,
                                candidate.title,
                                // Arreglo real pedido por Miguel Ángel (2026-08-02) --
                                // ver el comentario de verifyTrackExists(). Solo tiene
                                // efecto en ancla clásica; radioAnchorArtist es la
                                // misma identidad (compositor) que fijó el ancla.
                                composerFallback = if (isClassicalAnchor()) radioAnchorArtist else null,
                            )
                        }
                    }.map { it.await() }
                }
                for ((candidate, existence) in batchResults) {
                    when (existence) {
                        is RadioRepository.TrackExistence.Confirmed -> {
                            // S027 -- ventana de años cuando hay año exacto
                            // del ancla Y del candidato; si falta cualquiera
                            // de los dos, se cae a comparar por década fija
                            // (comportamiento anterior).
                            val rejected = if (expectedYear != null && existence.exactYear != null) {
                                kotlin.math.abs(existence.exactYear - expectedYear) > yearWindow
                            } else {
                                expectedDecadeBegin != null && existence.decadeBegin != expectedDecadeBegin
                            }
                            if (rejected) {
                                decadeRejectedCount++
                                continue
                            }
                            confirmed = candidate
                            break@outer
                        }
                        RadioRepository.TrackExistence.NotFound -> continue
                        RadioRepository.TrackExistence.NetworkUnavailable -> {
                            networkLost = true
                            break@outer
                        }
                    }
                }
            }
            if (networkLost) {
                sharedResolveLog(
                    "resolveYoutubeCandidate(ancla='$anchorArtistName', query='$query') -- " +
                        "RADIO DETENIDA: sin red para verificar si el candidato es un tema real de '$artist'",
                )
                radioNetworkLost = true
                withContext(Dispatchers.Main) {
                    _state.value = _state.value.copy(radioNetworkLost = true)
                }
                return null
            }
            if (confirmed == null && decadeRejectedCount > 0) {
                val criterio = if (expectedYear != null) {
                    "fuera de la ventana de ±$yearWindow años sobre $expectedYear"
                } else {
                    "de década distinta de $expectedDecadeBegin"
                }
                sharedResolveLog(
                    "resolveYoutubeCandidate(ancla='$anchorArtistName', query='$query') -- " +
                        "$decadeRejectedCount confirmados pero $criterio: descartados",
                )
                // S027 -- ver el kdoc de `radioUnusableArtistsThisRound`:
                // este artista tiene temas reales, pero NINGUNO de la
                // década del ancla. Su catálogo no va a cambiar en la
                // siguiente ronda -- se registra para no volver a
                // proponerlo esta sesión.
                radioUnusableArtistsThisRound.add(artist.lowercase())
            }
            confirmed
        } else {
            filtered.firstOrNull()
        }

        // S027 -- CORRECCIÓN EN LA MISMA SESIÓN, bug real reportado por
        // Miguel Ángel ("ya no funciona con nada, más de 3 temas no es
        // capaz de poner"): `radioUnusableArtistsThisRound` solo se
        // rellenaba cuando el artista SÍ tenía temas reales pero de
        // década equivocada (`decadeRejectedCount > 0`). Un artista
        // que falla por CUALQUIER OTRO motivo -- ninguno de sus vídeos
        // pasa el filtro de duración/canal/existencia real, como
        // 'Pignoise' y 'Cabaret Pop' en el log -- nunca se registraba,
        // así que `suggestRelatedArtist()` lo seguía proponiendo una y
        // otra vez sin límite, monopolizando toda la ronda mientras el
        // resto de artistas del género ni se llegaban a probar.
        // Se registra ahora ante CUALQUIER fallo con `songTitle ==
        // null` (Desconocidos / "artista conocido, tema no
        // catalogado"), sea cual sea el motivo -- su resultado no va a
        // cambiar en lo que dure esta ronda.
        if (track == null && songTitle == null) {
            radioUnusableArtistsThisRound.add(artist.lowercase())
        }

        if (track == null) {
            sharedResolveLog(
                "resolveYoutubeCandidate(ancla='$anchorArtistName', query='$query') -- 0 de " +
                    "${searchResult.tracks.size} resultados pasaron el filtro" +
                    (if (songTitle == null) " (duración/compilación/canal/existencia real)" else " de duración/compilación"),
            )
            null
        } else {
            val streamUrl = if (!eager) {
                StreamResolver.lazyUri(track.youtubeId)
            } else try {
                streamResolver.resolveAudioStreamUrl("https://youtu.be/${track.youtubeId}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sharedResolveLog(
                    "resolveYoutubeCandidate(ancla='$anchorArtistName', query='$query') -- " +
                        "resolveAudioStreamUrl() falló: ${e::class.java.simpleName}: ${e.message}",
                )
                return null
            }
            sharedResolveLog(
                "resolveYoutubeCandidate(ancla='$anchorArtistName', query='$query') -> añadido: '${track.title}'" +
                    if (eager) "" else " (audio sin resolver, perezoso)",
            )
            // Datos del log de Miguel Ángel (2026-10-15): "Wilfred y la Ganga -
            // La abuela" sonó 8 veces en una sesión. El tema se registraba
            // solo con el título del VÍDEO ('*MI ABUELA* - ...'), pero el
            // diccionario lo comprueba con SU título ('La abuela'): claves
            // distintas, nunca excluido. Se registra también la clave del
            // título del diccionario.
            if (songTitle != null) {
                radioUsedSongs.add(knownHitsRepository.songKey(artist, songTitle))
            }
            QueueItem(
                uri = streamUrl,
                title = track.title,
                isLocal = false,
                artist = artist,
                isFromRadio = true,
                youtubeId = track.youtubeId,
                channelTitle = track.channelTitle,
                artworkUri = track.thumbnailUrl,
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        sharedResolveLog(
            "resolveYoutubeCandidate(ancla='$anchorArtistName', artist='$artist') -- EXCEPCIÓN: " +
                "${e::class.java.simpleName}: ${e.message}",
        )
        null
    }

    private fun syncStateFromPlayer() {
        val index = player.currentMediaItemIndex
        val item = queueItems.getOrNull(index)
        _queue.value = queueItems.toList()
        _state.value = _state.value.copy(
            currentTitle = item?.title,
            currentYoutubeId = item?.youtubeId,
            currentArtist = item?.artist,
            currentChannelTitle = item?.channelTitle,
            currentIsRadioStation = item?.isRadioStation ?: false,
            currentOriginLabel = item?.originLabel,
            isLocal = item?.isLocal ?: false,
            queueIndex = if (queueItems.isEmpty()) -1 else index,
            queueSize = queueItems.size,
            repeatModeEnabled = player.repeatMode == Player.REPEAT_MODE_ALL,
            shuffleModeEnabled = player.shuffleModeEnabled,
            // H08 -- durationMs ya existía en PlaybackState pero nunca
            // se rellenaba aquí; positionMs se deja tal cual (0L) --
            // cambia continuamente mientras suena, así que se consulta
            // por sondeo desde la UI (currentPositionMs()), no por
            // este StateFlow que solo se actualiza en eventos puntuales.
            // ---
            // H08 -- durationMs already existed in PlaybackState but
            // was never populated here; positionMs is left as-is (0L)
            // -- it changes continuously while playing, so it's
            // polled from the UI (currentPositionMs()) instead of
            // through this StateFlow, which only updates on discrete
            // events.
            durationMs = player.duration.coerceAtLeast(0L),
        )
    }

    /**
     * S039 (H15) -- selector Audio | Vídeo. Rehace la pista actual y las
     * siguientes con o sin vídeo, sin cambiar de tema ni de segundo.
     * ---
     * S039 (H15) -- Audio | Video toggle: rebuilds the current and
     * upcoming items with or without video, keeping position.
     */
    fun setVideoMode(enabled: Boolean) {
        if (videoMode == enabled) return
        videoMode = enabled
        if (!enabled) streamResolver.clearVideoWanted()
        _state.value = _state.value.copy(videoMode = enabled, videoAspectRatio = 0f)
        applyVideoTrackEnabled()
        val current = player.currentMediaItemIndex
        val count = player.mediaItemCount
        if (current < 0 || count == 0 || queueItems.size != count) return
        val position = player.currentPosition
        val wasPlaying = player.playWhenReady
        val rebuilt = (current until count).map { toMediaItem(queueItems[it]) }
        player.replaceMediaItems(current, count, rebuilt)
        player.seekTo(current, position)
        player.prepare()
        player.playWhenReady = wasPlaying
        StreamingDebugLogger.log(
            appContext,
            "modo ${if (enabled) "VÍDEO" else "AUDIO"}: rehechas ${count - current} pistas desde la actual, " +
                "seguimos en ${position / 1000} s",
        )
    }

    /**
     * S039 (H15) -- al cambiar la calidad del vídeo en directo en
     * Ajustes, el vídeo que suena se vuelve a pedir con la nueva.
     */
    fun onVideoStreamQualityChanged() {
        if (!videoMode) return
        player.currentMediaItem?.mediaId?.takeIf { it.isNotBlank() }?.let { streamResolver.invalidate(it) }
        setVideoMode(false)
        setVideoMode(true)
    }

    /** S039 (H15) -- Mix de YouTube pendiente de encolar y semillas ya usadas. */
    private val youtubeMixPending = ArrayDeque<StreamResolver.MixEntry>()
    /** S039 (H15) -- los relacionados no dieron más en esta sesión de Radio. */
    private var youtubeRelatedExhausted = false
    /** S039 -- la sesión de Radio sigue los relacionados (solo si el tema no es música identificada). */
    @Volatile private var radioUsesYoutubeRelated = false
    /** S039 -- la sesión de Radio es de música: los relacionados se criban. */
    @Volatile private var radioRelatedMusicMode = false
    /**
     * S039 -- temas ya puestos por la Radio de relacionados en música
     * (clave de título, sin artista), de esta sesión y de las
     * anteriores: los últimos RELATED_MUSIC_HISTORY_MAX, guardados en
     * preferencias para que no vuelvan de una sesión a otra.
     */
    private val relatedMusicHistory: ArrayDeque<String> by lazy {
        val raw = appContext.getSharedPreferences(RELATED_MUSIC_PREFS, android.content.Context.MODE_PRIVATE)
            .getString(RELATED_MUSIC_HISTORY_KEY, null).orEmpty()
        ArrayDeque(raw.split('\n').filter { it.isNotBlank() })
    }

    private fun rememberRelatedMusicSong(key: String) {
        if (key.isBlank()) return
        relatedMusicHistory.remove(key)
        relatedMusicHistory.addLast(key)
        while (relatedMusicHistory.size > RELATED_MUSIC_HISTORY_MAX) relatedMusicHistory.removeFirst()
        appContext.getSharedPreferences(RELATED_MUSIC_PREFS, android.content.Context.MODE_PRIVATE)
            .edit().putString(RELATED_MUSIC_HISTORY_KEY, relatedMusicHistory.joinToString("\n")).apply()
    }

    private fun songKeyOf(title: String, artist: String?): String =
        com.miguelaetxio.mimoo.util.SearchNormalizer.songTitleKey(
            com.miguelaetxio.mimoo.util.YoutubeTitleCleaner.clean(title), artist,
        )

    private fun artistKeyOf(artist: String): String =
        com.miguelaetxio.mimoo.util.SearchNormalizer.tight(
            com.miguelaetxio.mimoo.util.SearchNormalizer.normalizeArtistName(artist),
        )

    /**
     * S039 -- criba de un relacionado en modo música. Devuelve el motivo
     * del descarte, o null si vale. Sin artista en el título se descarta:
     * el nombre del canal no cuenta como artista.
     */
    private fun relatedMusicRejection(
        entry: StreamResolver.MixEntry,
        artist: String?,
        recentArtistKeys: Set<String>,
        queuedSongKeys: Set<String>,
    ): String? {
        if (entry.durationSec > RADIO_MAX_TRACK_SECONDS) return "dura ${entry.durationSec / 60} min"
        if (looksLikeNonSong(entry.title) || looksLikeDerivativeVersion(entry.title, null)) {
            return "recopilatorio, versión o no es un tema"
        }
        val normalized = com.miguelaetxio.mimoo.util.SearchNormalizer.normalize(entry.title)
        if (RELATED_MUSIC_EXTRA_HINTS.any { Regex("(^|\\s)" + Regex.escape(it) + "($|\\s)").containsMatchIn(normalized) }) {
            return "mix o recopilatorio"
        }
        if (artist == null) return "sin artista en el título"
        if (artistKeyOf(artist) in recentArtistKeys) return "artista '$artist' en los últimos 10"
        val key = songKeyOf(entry.title, artist)
        if (key in queuedSongKeys) return "tema ya en la cola"
        if (key in relatedMusicHistory) return "tema ya sonado en la Radio"
        return null
    }
    private val youtubeMixSeeds = mutableSetOf<String>()

    /**
     * S039 (H15) -- siguiente tema del Mix de YouTube. La semilla es el
     * último tema de YouTube de la cola: al agotarse un Mix se pide el
     * del último que entró, así la lista va derivando como en YouTube.
     * Se saltan los que ya están en la cola, los vetados y los no
     * disponibles.
     */
    private suspend fun fetchYoutubeMixTrack(): QueueItem? {
        refreshDislikedSnapshots()
        repeat(4) {
            while (true) {
                val entry = youtubeMixPending.removeFirstOrNull() ?: break
                val inQueue = withContext(Dispatchers.Main) { queueItems.any { it.youtubeId == entry.id } }
                if (inQueue || streamResolver.isKnownUnavailable(entry.id)) continue
                val channel = entry.channel.removeSuffix(" - Topic").trim()
                // S039 -- el canal nunca cuenta como artista en la Radio.
                val artist = parseArtistFromTitle(entry.title)
                if (containsDislikedArtist(artist, entry.title)) continue
                if (radioRelatedMusicMode) {
                    val (recentArtistKeys, queuedSongKeys) = withContext(Dispatchers.Main) {
                        queueItems.takeLast(10).mapNotNull { item ->
                            (item.artist?.takeIf { it.isNotBlank() } ?: parseArtistFromTitle(item.title))
                                ?.let { artistKeyOf(it) }
                        }.toSet() to queueItems.map { songKeyOf(it.title, it.artist) }.toSet()
                    }
                    val rejection = relatedMusicRejection(entry, artist, recentArtistKeys, queuedSongKeys)
                    if (rejection != null) {
                        sharedResolveLog("Radio: relacionado descartado ($rejection): '${entry.title}' (${entry.id})")
                        continue
                    }
                    rememberRelatedMusicSong(songKeyOf(entry.title, artist))
                }
                sharedResolveLog("Radio: de los relacionados de YouTube -> añadido '${entry.title}' (${entry.id})")
                return QueueItem(
                    uri = StreamResolver.lazyUri(entry.id),
                    title = entry.title.ifBlank { artist ?: entry.id },
                    isLocal = false,
                    artist = artist,
                    isFromRadio = true,
                    youtubeId = entry.id,
                    channelTitle = channel.ifBlank { null },
                    artworkUri = "https://i.ytimg.com/vi/${entry.id}/hqdefault.jpg",
                )
            }
            val seedItem = withContext(Dispatchers.Main) {
                queueItems.asReversed().firstOrNull { !it.youtubeId.isNullOrBlank() && it.youtubeId !in youtubeMixSeeds }
            } ?: return null
            val seed = seedItem.youtubeId!!
            youtubeMixSeeds += seed
            val entries = try {
                val (found, diag) = streamResolver.youtubeMix(seed, seedItem.title)
                sharedResolveLog("Radio: relacionados de YouTube de $seed -- intentos: $diag")
                found
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sharedResolveLog("Radio: relacionados de YouTube de $seed fallaron: ${e.javaClass.simpleName}: ${e.message?.take(200)}")
                if (waitIfOffline()) youtubeMixSeeds -= seed
                emptyList()
            }
            sharedResolveLog("Radio: relacionados de YouTube de $seed -> ${entries.size} vídeos")
            youtubeMixPending.addAll(entries.filter { it.id != seed })
        }
        return null
    }

    /** S039 (H15) -- superficies de vídeo en pantalla (reproductor y pantalla completa). */
    private val videoTextureViews = mutableListOf<android.view.TextureView>()

    /** La UI muestra el vídeo en [view]; si no hay ninguna, no se decodifica ni se pide vídeo. */
    fun attachVideoView(view: android.view.TextureView) {
        StreamingDebugLogger.log(appContext, "modo vídeo: superficie enganchada (${videoTextureViews.size + 1} en pantalla)")
        videoTextureViews.remove(view)
        videoTextureViews += view
        player.setVideoTextureView(view)
        applyVideoTrackEnabled()
    }

    fun detachVideoView(view: android.view.TextureView) {
        StreamingDebugLogger.log(appContext, "modo vídeo: superficie soltada")
        val wasActive = videoTextureViews.lastOrNull() === view
        videoTextureViews.remove(view)
        if (wasActive) {
            player.clearVideoTextureView(view)
            videoTextureViews.lastOrNull()?.let { player.setVideoTextureView(it) }
        }
        applyVideoTrackEnabled()
    }

    /**
     * Con la pantalla apagada o el reproductor cerrado no hay superficie:
     * la pista de vídeo se desactiva y solo se carga el audio.
     */
    private fun applyVideoTrackEnabled() {
        val disable = !videoMode || videoTextureViews.isEmpty()
        val params = player.trackSelectionParameters
        if (params.disabledTrackTypes.contains(androidx.media3.common.C.TRACK_TYPE_VIDEO) == disable) return
        player.trackSelectionParameters = params.buildUpon()
            .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_VIDEO, disable)
            .build()
    }

    /**
     * S039 (H15) -- modo vídeo (Miguel Ángel, 26/12). Las pistas de
     * YouTube se marcan con `customCacheKey` + `mediaId` = id de YouTube
     * para que LazyYoutubeDataSource las monte como audio + vídeo.
     */
    @Volatile
    private var videoMode = false

    private fun toMediaItem(item: QueueItem): MediaItem =
        MediaItem.Builder()
            .setUri(item.uri)
            .apply {
                val videoId = item.youtubeId
                // S039 (H15) -- también temas descargados: audio del
                // archivo y vídeo de YouTube en directo (26/12).
                if (videoMode && !videoId.isNullOrBlank()) {
                    setMediaId(videoId)
                    setCustomCacheKey(LazyYoutubeDataSource.VIDEO_MODE_CACHE_KEY)
                }
            }
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(item.title)
                    .setDisplayTitle(item.title)
                    .apply {
                        if (!item.artist.isNullOrBlank()) setArtist(item.artist)
                        // Petición explícita de Miguel Ángel (2026-08-26):
                        // "cuando no haya carátula, por ejemplo emisoras
                        // de radio online, metemos el logo como
                        // carátula" -- antes, sin carátula real, este
                        // campo se quedaba sin poner del todo, así que
                        // la notificación/pantalla de bloqueo se
                        // quedaban sin ninguna imagen. `android.resource://`
                        // es el esquema estándar de Android para
                        // referenciar un recurso empaquetado (aquí,
                        // `R.mipmap.ic_launcher`, el mismo icono del
                        // lanzador) como si fuera una URI cualquiera --
                        // MediaSession/las notificaciones ya saben
                        // resolverlo.
                        val artworkUri = if (!item.artworkUri.isNullOrBlank()) {
                            item.artworkUri
                        } else {
                            "android.resource://${appContext.packageName}/${com.miguelaetxio.mimoo.R.mipmap.ic_launcher}"
                        }
                        setArtworkUri(android.net.Uri.parse(artworkUri))
                    }
                    .build()
            )
            .build()

    /**
     * Reproduce una pista puntual -- misma semántica de inserción que
     * playQueue() (ver comentario de clase), con una lista de un solo
     * elemento. Usado por el botón de reproducción individual de
     * SearchScreen/Biblioteca.
     *
     * S027 -- segunda corrección: la primera versión solo comprobaba
     * `artist.isNullOrBlank()`, pero los llamantes seguían resolviendo
     * `track.artist ?: track.channelTitle` ANTES de llamar aquí, así
     * que `artist` nunca llegaba vacío -- el canal se colaba disfrazado
     * de artista y la comprobación no hacía nada ("se lo traga con
     * papas"). Orden explícita de Miguel Ángel: primero hay que
     * PARSEAR el artista y comprobar que existe en MusicBrainz, no
     * limitarse a mirar si el campo está vacío. Ahora, si no llega un
     * artista estructurado ya resuelto, se intenta
     * `RadioRepository.identifyFromTitleWords(title)` -- parsea
     * candidatos del propio título del vídeo y los VERIFICA contra
     * MusicBrainz antes de aceptarlos, no es un parseo a ciegas. Solo
     * si eso tampoco encuentra nada se pregunta. El nombre del canal
     * de YouTube no entra en esta función en ningún punto -- ni como
     * fuente de identidad, ni leído, ni guardado.
     * ---
     * Plays a single ad-hoc track -- same insertion semantics as
     * playQueue() (see class comment), with a one-item list. Used by
     * the individual play button in SearchScreen/Biblioteca.
     *
     * S027 -- second fix: the first version only checked
     * `artist.isNullOrBlank()`, but callers were still resolving
     * `track.artist ?: track.channelTitle` BEFORE calling here, so
     * `artist` was never actually blank -- the channel name slipped in
     * disguised as the artist and the check did nothing. Explicit
     * order from Miguel Ángel: PARSE the artist first and verify it
     * exists in MusicBrainz, don't just check if the field is empty.
     * Now, if no already-resolved structured artist arrives, it tries
     * `RadioRepository.identifyFromTitleWords(title)` -- parses
     * candidates from the video's own title and VERIFIES them against
     * MusicBrainz before accepting, not a blind parse. Only if that
     * also finds nothing does it ask. YouTube's channel name never
     * enters this function, not as an identity source, not read, not
     * stored.
     */
    /**
     * Bug real reportado por Miguel Ángel (2026-08-03), con captura de
     * pantalla: al pulsar reproducir en la emisora ShoutCast "LOS40
     * Classic" salía el modal "¿Quién es el artista?" -- pensado para
     * canciones sueltas en streaming, sin sentido para una emisora de
     * radio en directo, que POR DEFINICIÓN no tiene artista. Causa:
     * `RadioBrowserViewModel.playStation()` llamaba a la función
     * genérica `play()` (de una sesión anterior, no de hoy) que
     * SIEMPRE exige artista para cualquier streaming no local -- las
     * emisoras nunca pasaron por un camino propio.
     *
     * Camino dedicado para emisoras: construye la cola directamente y
     * arranca, sin pasar en ningún momento por
     * `streamArtistPromptVideoTitle`/`pendingStreamPlayback`. El
     * nombre de la emisora es el título que se muestra; no hay
     * artista que identificar, nunca lo habrá.
     * ---
     * Real bug reported by Miguel Ángel (2026-08-03), with a
     * screenshot: tapping play on the ShoutCast station "LOS40
     * Classic" brought up the "Who's the artist?" modal -- meant for
     * individual streaming songs, nonsensical for a live radio
     * station, which by DEFINITION has no artist. Cause:
     * `RadioBrowserViewModel.playStation()` was calling the generic
     * `play()` function (from an earlier session, not today's) that
     * ALWAYS requires an artist for any non-local streaming --
     * stations never had a path of their own.
     *
     * Dedicated path for stations: builds the queue directly and
     * starts, never going through
     * `streamArtistPromptVideoTitle`/`pendingStreamPlayback` at all.
     * The station's name is the title shown; there's no artist to
     * identify, there never will be.
     */
    /**
     * H15 (miMooutCast) -- arranca una sesión de Radio nueva anclada
     * A MANO (género, origen o década elegidos por el usuario -- una
     * única dimensión, S029 -- sin partir de ninguna pista sonando).
     *
     * SIN CUPOS. Orden explícita de Miguel Ángel: nada de porcentajes
     * 80/10/10 ni de rondas de 10 -- eso es exclusivo de la Radio
     * automática (H08), que SÍ necesita repartir entre conocidos/
     * disco/desconocidos porque el ancla es un artista real con toda
     * esa maquinaria alrededor. Aquí es sencillo: streaming continuo
     * de temas que encajen con la elección, sin repetir, cada uno
     * buscado por `fetchSimpleManualCandidate()` (MusicBrainz en vivo
     * -> biblioteca local, el primero que encuentre algo -- SIN
     * diccionario de éxitos, ver su kdoc; sin contar cuotas de nada).
     *
     * `radioAnchor` se fija DIRECTAMENTE y `manualAnchorActive = true`
     * hace que `fetchOneRadioTrack()` -- reutilizado tal cual, junto
     * con `topUpRadioQueueIfNeeded()` para el relleno en segundo
     * plano -- llame a `fetchSimpleManualCandidate()` en vez de al
     * motor de cupos.
     *
     * Devuelve `false` si no se encontró NI UN SOLO candidato para
     * arrancar (combinación demasiado restrictiva) -- la pantalla de
     * miMooutCast decide qué mostrar en ese caso, la cola no se toca.
     */
    suspend fun startRadioFromManualAnchor(
        anchor: RadioAnchor,
        displayLabel: String,
        /**
         * H15 (miMooutCast), S032 -- botón transversal de la pantalla
         * de miMooutCast. Ver el kdoc completo de
         * `miMooutCastRequireKnownInSpain`.
         */
        requireKnownInSpain: Boolean = false,
    ): Boolean {
        val startEntryMs = android.os.SystemClock.elapsedRealtime()
        // S039 -- con YouTube limitando la sesión no se intenta nada:
        // cada intento fallaría y solo alargaría el bloqueo.
        if (streamResolver.isRateLimited()) {
            reportYoutubeRateLimited("inicio de miMooutCast '$displayLabel'")
            return false
        }
        miMooutCastRequireKnownInSpain = requireKnownInSpain
        miMooutCastKnownExhausted = false
        miMooutCastLivePausedUntilMs = 0L
        // H15 (miMooutCast), S032 -- `stayStopped = false` explícito:
        // esta llamada a `clearQueue()` es la preparación de una
        // sesión NUEVA (justo debajo se busca el primer tema) y no un
        // vaciado a secas -- ver el kdoc de `clearQueue()`. Con el
        // valor por defecto (`true`) esta sesión nueva se habría
        // suprimido a sí misma antes de encontrar el primer tema.
        clearQueue(stayStopped = false)
        // H15 (miMooutCast), S032 -- clásica prueba primero el
        // recopilatorio de enlaces YA VALIDADOS (ver
        // `ClassicalValidatedLinksRepository`), método completo de
        // Miguel Ángel: *"tienes esos links... se resuelven todos sin
        // principio [búsqueda]... se encolan estos 100 links
        // funcionales y conocidos de forma aleatoria [y] se van
        // buscando los otros [cien] intercalándose a medida que se
        // van encontrando."* Barajado una vez aquí, al arrancar la
        // sesión -- `fetchSimpleManualCandidate()` lo recorre en este
        // orden sin repetir, y en cuanto se agota cae en la búsqueda
        // dinámica de género de siempre (ver el punto de la condición
        // más abajo). Si el asset todavía no existe (el workflow de
        // GitHub no se ha ejecutado nunca), `works` es una lista
        // vacía y esto no hace nada -- cae directo a la búsqueda
        // dinámica, sin romper nada.
        if (anchor.isClassical) {
            classicalValidatedOrder = classicalValidatedLinksRepository.works.shuffled()
            classicalValidatedIndex = 0
        }
        // S034 -- mismo método, generalizado al resto de géneros
        // (clásica ya tiene el suyo propio, arriba, no se toca).
        // Orden de Miguel Ángel, palabras textuales: *"se elige el
        // género en miMooutCast y ya tenemos links para encolar, 100
        // en concreto, al azar, pero nada más empezar, no dejamos
        // parar el tiempo sino que comenzamos a buscar más temas y
        // los vamos encolando a continuación del tema que está
        // sonando."* El "seguir buscando en paralelo" no necesita
        // código nuevo -- ya lo hace `topUpRadioQueueIfNeeded()` para
        // cualquier sesión de miMooutCast, exactamente igual que para
        // clásica.
        if (!anchor.isClassical && anchor.genre.isNotBlank()) {
            val seed = mimooutcastSeedRepository.tracksForGenre(anchor.genre)
            // S039 (H15, punto 4) -- los temas que Gemini marcó como
            // conocidos del género van delante; el resto, detrás.
            // ---
            // S039 -- known tracks of the genre first, the rest after.
            val knownIds = mimooutcastSeedRepository.knownTracksForGenre(anchor.genre)
                .map { it.youtubeId }.toSet()
            val (knownSeed, otherSeed) = seed.partition { it.youtubeId in knownIds }
            mimooutcastSeedOrder = (knownSeed.shuffled() + otherSeed.shuffled()).take(100)
            mimooutcastSeedIndex = 0
            mimooutcastSeedGenre = anchor.genre.takeIf { seed.isNotEmpty() }
        } else {
            mimooutcastSeedOrder = emptyList()
            mimooutcastSeedIndex = 0
            mimooutcastSeedGenre = null
        }
        // S037 -- mismo método que la semilla de género de arriba,
        // aplicado a "década sola" (sin género ni origen) desde el
        // diccionario de éxitos local SIN VALIDAR. Se pre-carga solo
        // cuando "Conocido en España" está apagado -- si está
        // encendido, `miMooutCastRequireKnownInSpain` ya cubre ese
        // caso con su propia lógica en vivo.
        val anchorIsDecadeOnly = anchor.genre.isBlank() && anchor.originGroup == null && anchor.decadeBegin != null
        if (anchorIsDecadeOnly && !requireKnownInSpain) {
            decadeHitsOrder = knownHitsRepository.allHitsForDecade(anchor.decadeBegin!!).shuffled()
            decadeHitsIndex = 0
        } else {
            decadeHitsOrder = emptyList()
            decadeHitsIndex = 0
        }
        // S048 -- bug real encontrado tras una captura de pantalla de
        // Miguel Ángel: "Años 90" con "Conocido en España" ENCENDIDO
        // daba "no se ha encontrado ningún tema" -- tras semanas
        // cosechando la semilla de década VALIDADA (2.815 canciones
        // reales, S037-S038) para que esto arrancara al instante. Causa
        // real: `decadeSeedOrder` (la semilla validada) solo se
        // precargaba `if (anchorIsDecadeOnly && !requireKnownInSpain)`
        // -- con el interruptor ENCENDIDO, la semilla ni se tocaba, la
        // búsqueda caía entera en `miMooutCastRequireKnownInSpain`
        // (randomHit() en vivo, el camino lento y con fallos que
        // llevamos toda la sesión arreglando). Sin sentido: la semilla
        // se construyó validando el MISMO diccionario `known_hit_artists.json`
        // (bloques es + intl, ver `tools/validate_decade_hits.py`) --
        // no es "menos conocida en España" que el diccionario sin
        // validar, es la versión VALIDADA de exactamente ese mismo
        // dato. Se precarga ahora para CUALQUIER década sola, sin
        // depender del interruptor -- y se comprueba ANTES que
        // `miMooutCastRequireKnownInSpain` en la cascada de
        // `fetchSimpleManualCandidate()` (ver más abajo), así que
        // manda ella primero siempre, arranque instantáneo real, sea
        // cual sea la posición del interruptor.
        // S038 -- logs reales 2026-12-02 10:09-10:15 (Anglosajona,
        // Hispanoamérica): "origen solo" no tenía semilla; el primer
        // tema iba siempre por MusicBrainz + YouTube sin título (hasta
        // 80 s) y el tope de 10 s de la primera búsqueda lo cortaba:
        // nunca sonaba nada. Misma semilla validada de las décadas,
        // todas juntas, filtrada por el país del artista.
        // ---
        // S038 -- origin-only now preloads the validated decade seed
        // (all decades) filtered by the artist's origin group.
        val anchorIsOriginOnly = !anchor.isClassical && anchor.genre.isBlank() &&
            anchor.decadeBegin == null && anchor.originGroup != null
        if (anchorIsDecadeOnly) {
            decadeSeedOrder = mimooutcastDecadeSeedRepository.tracksForDecade(anchor.decadeBegin).shuffled()
            decadeSeedIndex = 0
        } else if (anchorIsOriginOnly) {
            decadeSeedOrder = mimooutcastDecadeSeedRepository.allTracks()
                .filter { knownHitsRepository.originGroupOfKnownArtist(it.artist) == anchor.originGroup }
                .distinctBy { it.youtubeId }
                .shuffled()
            decadeSeedIndex = 0
        } else if (requireKnownInSpain && !anchor.isClassical && anchor.genre.isNotBlank()) {
            // S038 -- log real 2026-12-04 19:53-19:54 (Pop + «Conocido
            // en España», build 823): 4 intentos cortados por el tope de
            // 10 s sin llegar a resolver ningún enlace -- este caso iba
            // siempre por el diccionario SIN enlace (búsqueda en YouTube
            // en vivo). Ahora se precarga la semilla validada de décadas
            // (todas) filtrada por los géneros del artista en el mismo
            // diccionario: Pop ~1.070 temas con enlace ya comprobado.
            // ---
            // S038 -- genre + known-in-Spain preloads the validated
            // decade seed filtered by the artist's dictionary genres.
            val genreKey = anchor.genre.lowercase().trim()
            // S039 (H15, punto 4) -- simulador: 269 géneros + Conocido no
            // tenían ni un tema con enlace (ningún artista del
            // diccionario lleva ese género). Se suman los temas de la
            // semilla del género que Gemini marcó como conocidos.
            // ---
            // S039 -- plus the genre-seed tracks marked as known.
            val knownGenreSeed = mimooutcastSeedRepository.knownTracksForGenre(anchor.genre)
                .map {
                    com.miguelaetxio.mimoo.data.remote.MimooutcastDecadeSeedRepository.SeedTrack(
                        it.artist, it.title, it.youtubeId,
                    )
                }
            decadeSeedOrder = (
                mimooutcastDecadeSeedRepository.allTracks()
                    .filter { genreKey in knownHitsRepository.genresOfKnownArtist(it.artist) } +
                    knownGenreSeed
                )
                .distinctBy { it.youtubeId }
                .shuffled()
            decadeSeedIndex = 0
        } else {
            decadeSeedOrder = emptyList()
            decadeSeedIndex = 0
        }
        // H15 (miMooutCast), S032 -- objetivo de cola. Para toda
        // sesión de miMooutCast en general ya no se usa (ver
        // `topUpRadioQueueIfNeeded()`, sin tope de tamaño desde la
        // orden final de Miguel Ángel: *"sin límites... ya es non
        // stop"*) -- se deja fijado por si algún día vuelve a hacer
        // falta un tope real, pero hoy es inerte para miMooutCast.
        miMooutCastQueueTarget = 200
        // H15 (miMooutCast), S032 -- QUITADO. Orden directa de Miguel
        // Ángel: *"quita el puto loop de los cojones."* Antes sonaba
        // aquí mientras se buscaba el primer tema (petición de Miguel
        // Ángel, 2026-08-06) -- con el buscador tardando más de lo
        // esperado en la práctica, dejó de ser "rellenar un hueco de
        // unos segundos" para convertirse en el propio problema.
        // `playOpeningLoopIfAvailable()` se queda en el archivo (podría
        // hacer falta en otro sitio en el futuro) pero ya no se llama
        // desde aquí -- miMooutCast ya no reproduce nada mientras
        // busca, silencio hasta que aparece la primera pista real (o
        // el tope de `MIMOOUTCAST_INITIAL_SEARCH_TIMEOUT_MS`, o el
        // botón "Dejar de buscar").
        radioAnchor = anchor
        manualAnchorActive = true
        // S038 -- logs reales 2026-12-02 10:38 y 11:33: al abrir la app,
        // la cola restaurada (pista sin artista) dejaba pendiente el
        // aviso "¿quién es el artista?"; `topUpRadioQueueIfNeeded()`
        // sale en silencio mientras está pendiente, y miMooutCast se
        // quedaba en el primer tema. Una sesión con ancla elegida a mano
        // ya tiene ancla: el aviso queda obsoleto.
        // ---
        // S038 -- a manual anchor makes the pending artist prompt
        // obsolete; it was silently blocking every top-up.
        radioArtistPromptPending = false
        withContext(Dispatchers.Main) {
            _state.value = _state.value.copy(radioArtistPromptTrackTitle = null)
        }
        radioAnchorArtist = displayLabel
        radioAnchorArtistFallback = displayLabel
        radioAnchorTrackTitle = displayLabel
        // H15 (miMooutCast), S032 -- BUG REAL, dos quejas juntas de
        // Miguel Ángel: el loop de apertura sonaba varios MINUTOS
        // (para eso no se diseñó -- "eso era por rellenar un hueco de
        // unos segundos"), y si mientras tanto se ponía a escuchar
        // otra cosa, la búsqueda vieja -- que seguía viva de fondo,
        // sin nadie rastreándola -- acababa apareciendo de golpe
        // encima de lo nuevo ("te salta lo que estaba buscando").
        // Antes, `fetchOneRadioTrack()` se llamaba en la propia
        // corrutina del ViewModel, sin ningún `Job` que otra parte del
        // código pudiera cancelar -- ahora se lanza en `managerScope`
        // (vive con el propio `PlayerManager`, no con la pantalla) y
        // se guarda en `initialSearchJob`, para que
        // `cancelMimooutcastSearch()` (botón nuevo "dejar de buscar")
        // y `playQueue()` (cualquier otra cosa que empiece a sonar) la
        // puedan matar de verdad.
        //
        // Repetido dos veces por Miguel Ángel tras esto: el botón
        // ayuda, pero no basta si nadie se acuerda de pulsarlo --
        // `MIMOOUTCAST_INITIAL_SEARCH_TIMEOUT_MS` para automáticamente
        // en vez de depender de que el usuario se dé cuenta y actúe.
        // `job.cancel()` en el `finally`, siempre, pase lo que pase
        // (éxito, cancelación manual, o tope de tiempo) -- cancelar un
        // `Job` ya terminado es una operación seura y sin efecto, así
        // que no hace falta bifurcar la lógica según el motivo.
        // S038 -- logs 2026-12-02 10:38: "Anglosajona + Conocido en
        // España" encontró tema (10:38:28) pero no llegó a sonar, sin
        // constancia de cuándo empezó la búsqueda ni de si la cortó el
        // tope. Se registran inicio y resultado.
        // ---
        // S038 -- log start and outcome of the first search.
        MimooutcastDebugLogger.log(
            appContext, storageManager,
            "inicio miMooutCast '$displayLabel' conocidoEnEspaña=$requireKnownInSpain " +
                "semillaDécadas/origen=${decadeSeedOrder.size}",
        )
        // S039 -- ARRANQUE DESDE LA LISTA PREHECHA. Miguel Ángel, 06/12:
        // *"si no somos capaces de poner un tema en 10 segundos con
        // listas predefinidas [...] Dije que para ser rápidos, que
        // hiciéramos listas prehechas y la pusiéramos en modo
        // aleatorio [...] y ya, a raíz de ahí vamos buscando lo que
        // sea, en los 2 o 3 minutos que dura el tema."* Los 10 s eran
        // la vara de medir, no un corte. El arranque ya no pasa por
        // `fetchOneRadioTrack()` (búsqueda, conciliación de MusicBrainz,
        // resolución en el acto): se toma el primer tema de la lista
        // barajada (sin red), se encola perezoso y suena; el
        // reproductor resuelve su audio y el relleno sigue detrás.
        // ---
        // S039 -- start straight from the pre-made shuffled list.
        // S039 -- log del 06/12: con 5 temas de golpe, el primero esperó
        // 2 s a los otros cuatro antes de sonar. Suena en cuanto se
        // elige; el relleno trae los siguientes de la misma lista en
        // menos de un segundo, mientras el reproductor resuelve su
        // audio (3-5 s), así que si su enlace falla ya hay siguiente.
        // ---
        // S039 -- play the first pick at once; the fill brings the rest.
        val seedFirst = fetchSimpleManualCandidate(anchor, displayLabel, seedOnly = true)
        if (seedFirst != null) {
            rememberMiMooutCastArtist(seedFirst.artist)
            radioUsedSongs.add(knownHitsRepository.songKey(seedFirst.artist, seedFirst.title))
            withContext(Dispatchers.Main) {
                player.repeatMode = Player.REPEAT_MODE_OFF
                playQueue(listOf(seedFirst))
            }
            MimooutcastDebugLogger.log(
                appContext, storageManager,
                "primer tema miMooutCast '$displayLabel' desde la lista prehecha: " +
                    "'${seedFirst.title}' a sonar en " +
                    "${android.os.SystemClock.elapsedRealtime() - startEntryMs} ms desde el botón " +
                    "(falta resolver su audio)",
            )
            topUpRadioQueueIfNeeded()
            return true
        }
        val searchStartMs = android.os.SystemClock.elapsedRealtime()
        miMooutCastFirstSearchStartMs = searchStartMs
        // S039 -- el primer tema sí se resuelve en el acto: es el que va
        // a sonar y el tope de 10 s lo mide entero (ver
        // `EagerStreamResolution`).
        val job = managerScope.async(EagerStreamResolution()) { fetchOneRadioTrack(displayLabel) }
        initialSearchJob = job
        // S039 -- sin corte: Miguel Ángel, 06/12, *"Y eso se tomó como
        // que si en 10 segundos no se ponía un tema, se cortaba. Que yo
        // no sé quién coño dijo eso."* Solo llegan aquí las anclas sin
        // lista prehecha; la búsqueda sigue hasta encontrar o agotar, y
        // el botón «dejar de buscar» la cancela.
        val first = try {
            job.await()
        } catch (e: CancellationException) {
            null
        } finally {
            job.cancel()
            if (initialSearchJob === job) initialSearchJob = null
        }
        MimooutcastDebugLogger.log(
            appContext, storageManager,
            "primer tema miMooutCast '$displayLabel': " +
                (first?.let { "'${it.title}'" } ?: "ninguno") +
                " en ${android.os.SystemClock.elapsedRealtime() - searchStartMs} ms",
        )
        if (first == null && streamResolver.isRateLimited()) {
            reportYoutubeRateLimited("primer tema de miMooutCast '$displayLabel'")
        }
        if (first == null) {
            // Sin esto, el loop de batería (REPEAT_MODE_ONE) se
            // quedaría sonando en bucle para siempre -- nunca llega a
            // sonar una pista real que lo corte.
            withContext(Dispatchers.Main) { stopOpeningLoopIfActive() }
            return false
        }
        // H15 (miMooutCast) -- SOLO la ventana propia. `radioUsedArtists`
        // es de la Radio automática, `fetchSimpleManualCandidate()` no
        // la lee para nada -- escribir ahí no aportaría nada a
        // miMooutCast y solo contaminaría el estado de la Radio si se
        // cambia de modo sin pasar por clearQueue().
        rememberMiMooutCastArtist(first.artist)
        radioUsedSongs.add(knownHitsRepository.songKey(first.artist, first.title))
        withContext(Dispatchers.Main) {
            // Causa real, log de Miguel Ángel 2026-11-22 (Clásica/Bach):
            // con "repetir toda la lista" ya activo de antes (repeat=2 en
            // todo el log), `topUpRadioQueueIfNeeded()` sale en silencio
            // (exige REPEAT_MODE_OFF) y miMooutCast se quedaba con UN solo
            // tema para siempre. Una radio no tiene "repetir lista": se
            // apaga al arrancar, igual que ya hace el loop de apertura.
            player.repeatMode = Player.REPEAT_MODE_OFF
            playQueue(listOf(first))
        }
        topUpRadioQueueIfNeeded()
        return true
    }

    /**
     * H15 (miMooutCast), S032 -- botón "dejar de buscar" pedido por
     * Miguel Ángel: *"cuando ya veo que no encuentra absolutamente
     * nada y voy a escuchar otra cosa, te salta lo que estaba
     * buscando."* Cancela la búsqueda del primer tema si sigue en
     * marcha (ver `initialSearchJob`) y para el loop de apertura --
     * sin esto último, el loop (`REPEAT_MODE_ONE`) se quedaría sonando
     * para siempre, ya que nunca llegaría una pista real que lo corte.
     */
    fun cancelMimooutcastSearch() {
        initialSearchJob?.cancel()
        initialSearchJob = null
        stopOpeningLoopIfActive()
    }

    /**
     * H15 (miMooutCast) -- busca UN candidato para el ancla manual,
     * sin cupos: prueba en orden MusicBrainz en vivo -> biblioteca
     * local, se queda con el primero que encuentre algo. Reutiliza
     * `radioUsedSongs` (no repetir tema jamás en la sesión, compartido
     * con la Radio automática solo como generador de clave, sin ningún
     * significado de "éxito") y el mismo filtro de Lista Negra de H16
     * (`dislikedArtistNamesLower`/`isTrackDisliked()`), releído en
     * cada llamada. La ventana de no-repetición de artista
     * (`miMooutCastRecentArtists`, 10 temas) es EXCLUSIVA de
     * miMooutCast -- nunca `radioUsedArtists`, que es de toda la
     * sesión y solo pertenece a la Radio automática.
     *
     * BUG REAL, S030 -- reportado por Miguel Ángel: temas de Soundgarden
     * sonando dentro de una sesión anclada en "minimal techno". Causa:
     * los `return` de esta función devolvían el `QueueItem` de
     * `resolveYoutubeCandidate()`/`pickDiscoCandidate()` TAL CUAL, sin
     * `isFromRadio = true` -- el flag que el bloque de
     * `onMediaItemTransition` (más arriba en esta clase) usa para
     * distinguir "esto lo añadió la propia Radio" de "esto es una
     * pista propia nueva del usuario". Sin el flag, en cuanto la
     * reproducción alcanzaba el último item de la cola, ese bloque
     * interpretaba CADA pista de miMooutCast como si el usuario
     * acabara de elegirla a mano -- reseteaba `radioAnchor = null` y
     * `manualAnchorActive = false`, y la siguiente búsqueda caía en el
     * motor automático de H08, anclado en lo que sonaba en ese momento
     * en vez de en la elección original. `.copy(isFromRadio = true)`
     * en los retornos, igual que ya hace el motor de cupos en sus
     * dos puntos de construcción del `QueueItem` final.
     *
     * H15 (miMooutCast), S032 -- BUG REAL DE FONDO, corregido: esta
     * función probaba primero el diccionario de éxitos
     * (`knownHitsRepository.randomHit()`) -- un concepto de la Radio
     * automática, curado con música POPULAR, que no tiene ningún papel
     * en miMooutCast. Orden explícita y repetida de Miguel Ángel, hasta
     * agotar la paciencia: *"esto no tiene nada que ver con la radio...
     * aquí no hay éxitos, que aquí no hay cuota... lo único que hay que
     * hacer es cumplir el ancla, y el ancla solamente va por una cosa: o
     * género, o década, o origen. Y ya está. No repetir temas y no
     * repetir artista en una ventana de diez temas."* Quitado el
     * peldaño del diccionario -- solo quedan las dos fuentes que
     * comprueban género/década/origen de verdad contra metadatos
     * reales (MusicBrainz, biblioteca local), sin ningún filtro de "es
     * un éxito conocido". El diccionario SIGUE existiendo tal cual en
     * `fetchRoundCandidate()` (Radio automática) -- esto es exclusivo
     * de miMooutCast.
     */
    /**
     * H15 (miMooutCast), S032 -- BUG REAL DE FONDO, corregido: se
     * quita por completo el peldaño de biblioteca local
     * (`pickDiscoCandidate()`). Orden explícita de Miguel Ángel:
     * *"eliminemos por completo la búsqueda local... miMooutCast es
     * únicamente en streaming... es una pérdida de tiempo."*
     * miMooutCast solo tiene una fuente: MusicBrainz en vivo.
     *
     * BUG REAL DE FONDO, S032 -- el más grave de todos: esta función
     * probaba UN SOLO candidato por llamada y, si fallaba, devolvía
     * `null` -- y `topUpRadioQueueIfNeeded()` interpreta CUALQUIER
     * `null` como agotamiento TOTAL del ancla, mostrando el aviso "Sin
     * más música" con un solo fallo. Caso real del propio log de
     * Miguel Ángel: `suggestRelatedArtist()` ya tenía 25 candidatos en
     * su propia bolsa para 'minimal techno'; se probó 'Altinbas'
     * (encontrado, añadido), después 'Marco Carola' (0 de 20
     * resultados de YouTube pasaron el filtro) -- y ahí, con UN solo
     * fallo, se declaró el ancla agotada "de verdad", sin haber
     * probado ni una fracción de los otros 23+ candidatos disponibles.
     * Mismo patrón que `resolveFinalFallback()`/`UNKNOWN_CANDIDATE_ATTEMPTS`
     * ya usa para la Radio automática -- aquí no existía ningún
     * reintento equivalente. Se le puso primero un tope de intentos
     * (8, luego 40) -- Miguel Ángel rechazó la propia idea de un
     * número inventado: *"no quiero límite. Quién cojones dijo de
     * poner esa mierda?"* Con razón: cada intento ya explora una
     * región NUEVA del catálogo (el offset avanza de verdad), así que
     * un número de intentos nunca fue una medida honesta de
     * agotamiento. Ahora prueba SIN LÍMITE, cada fallo se añade a
     * `windowLower` SOLO para esta llamada (para que
     * `suggestRelatedArtist()` no vuelva a sugerir el mismo) -- solo
     * se para cuando encuentra un tema válido, o por cancelación
     * externa (cambio de sesión, "Dejar de buscar"). Clásica prueba
     * primero el recopilatorio de enlaces YA VALIDADOS
     * (`ClassicalValidatedLinksRepository`, rápido, sin buscar), y en
     * cuanto se agota cae en la misma búsqueda dinámica sin límite que
     * usa cualquier otro género.
     */
    /**
     * H15 (miMooutCast), S032 -- resultado de `findValidatedTrackForGenre()`:
     * artista, título y `youtubeId` YA verificados de verdad -- sin la
     * URL de streaming (esa caduca, nunca se guarda a largo plazo, ver
     * `ClassicalValidatedLinksRepository`).
     */
    data class ValidatedGenreTrack(val artist: String, val title: String, val youtubeId: String)

    /**
     * H15 (miMooutCast), S032 -- versión PÚBLICA y AUTÓNOMA (sin
     * estado de sesión, a diferencia de `fetchSimpleManualCandidate()`)
     * de la búsqueda de género, para que
     * `MimooutcastDatabaseBuilder` pueda llamarla repetidamente y
     * construir un recopilatorio de enlaces validados para CUALQUIER
     * género -- no solo clásica. Orden explícita de Miguel Ángel:
     * *"Vas a montar el script en la propia aplicación... esto lo
     * vamos a hacer con todos y cada uno de los géneros."* Reutiliza
     * exactamente la misma lógica que ya usa
     * `fetchSimpleManualCandidate()` en vivo durante una sesión real
     * (`suggestWorkForGenre()` con respaldo de dos pasos, luego
     * `resolveYoutubeCandidate()`) -- desde el propio teléfono, con
     * las mismas rutinas ya probadas, no un script aparte sin cookies
     * ni la IP real del dispositivo.
     */
    suspend fun findValidatedTrackForGenre(
        genre: String,
        excludeArtists: Set<String>,
        offset: Int,
    ): ValidatedGenreTrack? {
        val fast = radioRepository.suggestWorkForGenre(
            genre = genre,
            excludeArtists = excludeArtists,
            offset = offset,
        )
        val (artistName, knownTitle) = if (fast != null) {
            fast.artist to fast.title
        } else {
            val fallbackArtist = radioRepository.suggestRelatedArtist(
                anchor = RadioAnchor(genre = genre, genres = setOf(genre), country = null),
                excludeArtists = excludeArtists,
                offset = offset,
                useLocalDictionary = false,
            ) ?: return null
            fallbackArtist to null
        }
        if (artistName.lowercase() in excludeArtists) return null
        // S039 -- el generador valida enlaces: necesita resolver de verdad.
        val item = withContext(EagerStreamResolution()) {
            resolveYoutubeCandidate(
                anchorArtistName = "generador-bd: $genre",
                artist = artistName,
                songTitle = knownTitle,
                genreHint = genre,
            )
        } ?: return null
        return ValidatedGenreTrack(item.artist ?: artistName, item.title, item.youtubeId ?: return null)
    }

    /**
     * S037 -- validador de UN candidato YA CONOCIDO del diccionario de
     * éxitos (`KnownHitsRepository`), para el generador en dispositivo
     * de la semilla de década. Más simple que
     * `findValidatedTrackForGenre()`: aquí ya se tiene artista+canción
     * exactos del diccionario, no hace falta descubrir nada primero --
     * se llama directamente a `resolveYoutubeCandidate()` con
     * `songTitle` informado, que además salta la comprobación de
     * década (dato ya curado, ver el kdoc real de `expectedDecadeBegin`
     * ahí mismo).
     */
    suspend fun findValidatedTrackForDecadeHit(artist: String, song: String): ValidatedGenreTrack? {
        // S039 -- el generador valida enlaces: necesita resolver de verdad.
        val item = withContext(EagerStreamResolution()) {
            resolveYoutubeCandidate(
                anchorArtistName = "generador-bd-decada",
                artist = artist,
                songTitle = song,
            )
        } ?: return null
        return ValidatedGenreTrack(item.artist ?: artist, item.title, item.youtubeId ?: return null)
    }

    private suspend fun fetchSimpleManualCandidate(
        anchor: RadioAnchor,
        anchorLabel: String,
        /**
         * S039 -- solo de la lista prehecha (semillas con enlace ya
         * validado): devuelve `null` en cuanto el siguiente candidato
         * necesitaría buscar en la red. Lo usa el arranque.
         */
        seedOnly: Boolean = false,
    ): QueueItem? {
        refreshDislikedSnapshots()
        genreMismatchArtistsLower = if (anchor.genre.isNotBlank()) {
            genreMismatchArtistRepository.artistsLowerForGenre(anchor.genre)
        } else {
            emptySet()
        }
        val baseWindowLower = miMooutCastRecentArtists.map { it.lowercase() }.toSet() + dislikedArtistNamesLower
        val triedThisCall = mutableSetOf<String>()

        // H15 (miMooutCast), S032 -- SIN LÍMITE. Orden directa de
        // Miguel Ángel, rechazando el propio concepto de un número
        // inventado: *"no quiero límite. Quién cojones dijo de poner
        // esa mierda?"* Nadie lo pidió -- lo puse yo, y estaba mal
        // razonado (ver el punto 42 del anexo). Quitado del todo: este
        // bucle ya no cuenta intentos, sigue intentando hasta que la
        // propia fuente dice honestamente que no hay nada más --
        // `classicalValidatedIndex >= classicalValidatedOrder.size`
        // hace que clásica pase de los enlaces ya validados a la
        // búsqueda dinámica de género (sin límite tampoco), o hasta
        // que se cancele desde fuera (cambio de sesión, "Dejar de
        // buscar") para el resto, cuyo catálogo real en MusicBrainz es
        // demasiado grande para tener un final práctico.
        // S039 (H15) -- vueltas de búsqueda en vivo sin tema en esta llamada.
        var liveMissesThisCall = 0
        while (true) {
            val windowLower = baseWindowLower + triedThisCall
            // H15 (miMooutCast), S032 -- ventana creciente pedida por
            // Miguel Ángel: 5 candidatos en el primer tema de la
            // sesión, 10 en el segundo, 15, 20... hasta el tope de lo
            // que MusicBrainz devuelva para este ancla. Se calcula UNA
            // vez por tema (no por cada intento de este bucle -- todos
            // los intentos de encontrar EL MISMO tema comparten la
            // misma ventana).
            val window = currentMiMooutCastWindow()
            // "década sola" (sin género ni origen):
            // `suggestRelatedArtist()` no tiene ningún término real que
            // mandar a MusicBrainz y devuelve `null` limpio siempre --
            // por diseño (ver `buildGenreQuery()`, MusicBrainz no tiene
            // un campo fiable de "década de actividad" a nivel de
            // artista). Se busca en su lugar directamente por fecha de
            // primera edición del disco -- ver `suggestArtistFromDecade()`,
            // que además de artista devuelve el TÍTULO del disco
            // encontrado, para que la búsqueda de más abajo sea tan
            // precisa como "artista + canción" en vez de "solo artista"
            // a ciegas por toda su discografía (incluidas décadas
            // ajenas).
            val isDecadeOnly = anchor.genre.isBlank() && anchor.originGroup == null && anchor.decadeBegin != null
            val artistName: String?
            val knownTitle: String?
            // H15 (miMooutCast), S032 -- distinto de `knownTitle`:
            // cuando viene informado, `resolveYoutubeCandidate()` se
            // salta la búsqueda entera, ver su kdoc. Solo lo rellena
            // la rama del recopilatorio de clásica ya validado, más
            // abajo -- el resto de fuentes se queda en `null`, sin
            // ningún cambio de comportamiento.
            var knownYoutubeId: String? = null
            // S034 -- distinto de `knownYoutubeId`: cuando viene
            // informado, el candidato actual salió de
            // `mimooutcast_seed.json` bajo este género exacto -- se
            // pasa hasta el `QueueItem` final (`mimooutcastSeedGenre`)
            // para que `onPlayerError()` sepa bajo qué género anotar
            // el enlace roto si este vídeo ya no existe.
            var candidateSeedGenre: String? = null
            // S038 -- candidato de Clásica sacado de MusicBrainz en vivo
            // (no de los enlaces validados): se filtra abajo.
            var liveClassicalCandidate = false
            // S039 (H15) -- true si el candidato sale de la búsqueda en vivo.
            var liveSource = false
            // H15 (miMooutCast), S032 -- solo para década sola: año
            // central de la década ±5, propuesta de Miguel Ángel tras
            // ver que el rango de 10 años completo hacía la búsqueda
            // demasiado ancha y lenta. Reutiliza el mecanismo YA
            // EXISTENTE de `expectedYear`/`yearWindow` de
            // `resolveYoutubeCandidate()` (el mismo que usa la Radio
            // automática al anclar en un tema concreto, S027) en vez
            // de la comprobación de década rígida
            // (`expectedDecadeBegin`) que sigue usando género/origen
            // sin ningún cambio.
            val decadeYearWindow = 5
            val decadeCentralYear = anchor.decadeBegin?.let { it + 5 }
            // S039 -- arranque desde la lista prehecha: sin semilla con
            // enlace, nada de red aquí.
            if (seedOnly) {
                val seedLeft =
                    (anchor.isClassical && classicalValidatedIndex < classicalValidatedOrder.size) ||
                        decadeSeedIndex < decadeSeedOrder.size ||
                        (
                            !miMooutCastRequireKnownInSpain && mimooutcastSeedGenre != null &&
                                mimooutcastSeedIndex < mimooutcastSeedOrder.size
                            )
                if (!seedLeft) return null
            }
            if (anchor.isClassical && classicalValidatedIndex < classicalValidatedOrder.size) {
                // H15 (miMooutCast), S032 -- petición original de
                // Miguel Ángel: *"tienes esos links [validados por el
                // script de GitHub], se resuelven todos sin buscar...
                // se encolan estos 100 links funcionales y conocidos de
                // forma aleatoria [y luego] se van buscando los
                // otros."* `classicalValidatedOrder` ya viene barajado
                // desde `startRadioFromManualAnchor()` -- aquí solo se
                // avanza el índice. `knownYoutubeId` hace que la
                // llamada de más abajo se salte la búsqueda entera,
                // solo resuelva la URL de streaming (que sí caduca) de
                // un vídeo YA comprobado.
                //
                // NOTA REAL, S037 (aclarado con Miguel Ángel tras
                // dudar si esto seguía intercalando lo antiguo con lo
                // nuevo): el comportamiento real NUNCA intercala.
                // `topUpRadioQueueIfNeeded()` llama a esta función una
                // vez por tema y AÑADE cada resultado al final real de
                // la cola (`queueItems.add(...)`, nunca en mitad) --
                // así que los ~100 validados salen TODOS primero, en
                // orden, y solo cuando `classicalValidatedIndex >=
                // classicalValidatedOrder.size` la condición de esta
                // rama deja de cumplirse y el flujo cae, sin código
                // extra, en la rama de género de más abajo
                // (`anchor.genre.isNotBlank()`, cierto para clásica
                // igual que cualquier otro género), que sigue buscando
                // por MusicBrainz de verdad sin límite -- orden de
                // Miguel Ángel: *"cien es el tamaño real, pero eso no
                // significa rendirse ahí."* Mismo patrón "baraja,
                // encola todo, lo descubierto va al final" ya
                // confirmado y generalizado en S037 para género y
                // década.
                val next = classicalValidatedOrder[classicalValidatedIndex]
                classicalValidatedIndex++
                artistName = next.artist
                knownTitle = next.title
                knownYoutubeId = next.youtubeId
            } else if (decadeSeedIndex < decadeSeedOrder.size) {
                // S048 -- semilla de década VALIDADA (con youtubeId
                // real, ver su kdoc completo junto a `decadeSeedOrder`
                // más arriba), movida AQUÍ, ANTES de
                // `miMooutCastRequireKnownInSpain` -- a diferencia de la
                // semilla de género (mimooutcastSeedGenre, más abajo,
                // sin validar contra España), esta semilla SÍ se
                // construyó validando el diccionario de éxitos completo
                // (es + intl), así que no hay ningún motivo para que el
                // interruptor "Conocido en España" la deje de lado --
                // manda siempre para década sola, sea cual sea su
                // posición. Arranca al instante -- solo hay que
                // resolver la URL de streaming, nunca buscar ni
                // verificar nada en vivo.
                val next = decadeSeedOrder[decadeSeedIndex]
                decadeSeedIndex++
                artistName = next.artist
                knownTitle = next.title
                knownYoutubeId = next.youtubeId
            } else if (miMooutCastRequireKnownInSpain && !miMooutCastKnownExhausted) {
                // H15 (miMooutCast), S032 -- botón "Conocido en
                // España" encendido: se busca DIRECTAMENTE dentro del
                // diccionario de éxitos (mismo mecanismo que la Radio,
                // `KnownHitsRepository.randomHit()`), no en
                // MusicBrainz con un filtro a posteriori. Primer
                // intento de este botón, bug real con log delante:
                // buscar un artista al azar en todo MusicBrainz y
                // comprobar DESPUÉS si por casualidad está en la
                // lista de éxitos casi nunca coincide -- "Años 90"
                // encontró 9 artistas reales, 1 solo coincidía
                // ('Nena'), agotado tras 8 intentos. Con el
                // diccionario como fuente directa, cada resultado YA
                // es "conocido en España" por construcción -- sin
                // ningún filtro posterior que hacer.
                //
                // BUG REAL, S035 (2026-08-23): esta rama vivía DESPUÉS
                // de la de la semilla bundleada (S034,
                // `mimooutcastSeedGenre != null`), así que con
                // "Conocido en España" encendido Y semilla disponible
                // para el género elegido, los primeros 100 temas
                // salían de la semilla -- construida sin ningún filtro
                // de éxitos en España, ver
                // `PlayerManager.findValidatedTrackForGenre()` -- sin
                // pasar nunca por el diccionario hasta agotarla.
                // Reportado por Miguel Ángel: *"no estamos usando para
                // nada que sean éxitos en España... ponemos mierda de
                // música que la conocerán en Tailandia."* La semilla
                // (S034) se diseñó pensando solo en "arranque
                // instantáneo", sin tener en cuenta la interacción con
                // este botón (S032) -- movida aquí, ANTES de la
                // semilla, para que el filtro de éxitos mande siempre
                // que esté encendido, sea cual sea el género.
                val hit = knownHitsRepository.randomHit(
                    anchor.genre.ifBlank { null }, anchor.decadeBegin, anchorOrigin(anchor),
                    // S037 -- radioUnresolvableSongs suma lo YA
                    // intentado y fallido esta sesión, ver su kdoc.
                    excludeSongKeys = radioUsedSongs + radioUnresolvableSongs, avoidArtists = windowLower,
                    relaxGenre = anchor.genre.isBlank(),
                    anchorGenres = anchor.genres,
                    classical = anchor.isClassical,
                    genreMatchThresholdPercent = uiPreferencesManager.radioGenreMatchThresholdPercent.value,
                    allDecadesWhenNoDecade = true,
                )
                artistName = hit?.artist
                knownTitle = hit?.song
                // S039 -- simulador de la cascada: con el diccionario de
                // éxitos agotado para esta ancla, `artistName == null`
                // hacía `continue` para siempre sin suspender (ni el tope
                // de 10 s lo cortaba). El ancla no se relaja: se agota y
                // se avisa («Sin más música»).
                // ---
                // S039 -- dictionary exhausted: the anchor is exhausted.
                if (hit == null) {
                    MimooutcastDebugLogger.log(
                        appContext, storageManager,
                        "fetchSimpleManualCandidate(miMooutCast='$anchorLabel') -- diccionario de " +
                            "éxitos agotado para esta ancla con «Conocido en España»",
                    )
                    // S039 -- con género, sigue con el resto del género.
                    if (anchor.genre.isNotBlank()) {
                        miMooutCastKnownExhausted = true
                        MimooutcastDebugLogger.log(
                            appContext, storageManager,
                            "fetchSimpleManualCandidate(miMooutCast='$anchorLabel') -- se acabó lo " +
                                "conocido: sigue con el resto de la lista del género y la búsqueda en vivo",
                        )
                        continue
                    }
                    return null
                }
                // S039 -- log del móvil del 06/12 (Rock + Conocido): con
                // el diccionario casi agotado, `randomHit()` devuelve un
                // artista de la ventana cuando no queda otro; el
                // `continue` de más abajo volvía a pedir lo mismo sin
                // suspender y el relleno se quedó girando 26 min sin
                // escribir nada. Si solo quedan artistas de los últimos
                // 10 temas, el ancla está agotada.
                // ---
                // S039 -- only window artists left: anchor exhausted.
                if (hit.artist.lowercase() in windowLower) {
                    MimooutcastDebugLogger.log(
                        appContext, storageManager,
                        "fetchSimpleManualCandidate(miMooutCast='$anchorLabel') -- en el diccionario " +
                            "solo quedan artistas de los últimos 10 temas ('${hit.artist}'): ancla agotada",
                    )
                    // S039 -- con género, sigue con el resto del género.
                    if (anchor.genre.isNotBlank()) {
                        miMooutCastKnownExhausted = true
                        MimooutcastDebugLogger.log(
                            appContext, storageManager,
                            "fetchSimpleManualCandidate(miMooutCast='$anchorLabel') -- se acabó lo " +
                                "conocido: sigue con el resto de la lista del género y la búsqueda en vivo",
                        )
                        continue
                    }
                    return null
                }
            } else if (mimooutcastSeedGenre != null && mimooutcastSeedIndex < mimooutcastSeedOrder.size) {
                // S034 -- mismo mecanismo que la rama de clásica de
                // arriba, generalizado al resto de géneros desde
                // `mimooutcast_seed.json`. En cuanto se agota
                // (`mimooutcastSeedIndex >= mimooutcastSeedOrder.size`)
                // esta condición deja de cumplirse y cae, sin código
                // extra, en la búsqueda dinámica de género de más
                // abajo -- exactamente el mismo "cien es el tamaño
                // real, pero eso no significa rendirse ahí" que ya
                // vale para clásica.
                //
                // S035 -- movida DESPUÉS de `miMooutCastRequireKnownInSpain`,
                // ver el comentario real del bug en esa rama, arriba.
                val next = mimooutcastSeedOrder[mimooutcastSeedIndex]
                mimooutcastSeedIndex++
                artistName = next.artist
                knownTitle = next.title
                knownYoutubeId = next.youtubeId
                candidateSeedGenre = mimooutcastSeedGenre
            } else if (decadeHitsIndex < decadeHitsOrder.size) {
                // S037 -- mismo mecanismo que la rama de la semilla de
                // género de arriba: fuente local pre-cargada y
                // barajada al arrancar la sesión, se agota antes de
                // tocar la red. Ver el kdoc real de `decadeHitsOrder`
                // -- diseño definitivo confirmado por Miguel Ángel. En
                // cuanto se agota (`decadeHitsIndex >=
                // decadeHitsOrder.size`) esta condición deja de
                // cumplirse y cae, sin código extra, en `isDecadeOnly`
                // de más abajo (MusicBrainz en vivo) -- lo que se
                // descubra ahí se añade sin más al final de la MISMA
                // cola ya en marcha.
                val next = decadeHitsOrder[decadeHitsIndex]
                decadeHitsIndex++
                artistName = next.artist
                knownTitle = next.song
            } else if (isDecadeOnly) {
                liveSource = true
                if (System.currentTimeMillis() < miMooutCastLivePausedUntilMs) return null
                // "década sola" (sin género ni origen):
                // `suggestRelatedArtist()` no tiene ningún término
                // real que mandar a MusicBrainz y devuelve `null`
                // limpio siempre -- por diseño (ver
                // `buildGenreQuery()`, MusicBrainz no tiene un campo
                // fiable de "década de actividad" a nivel de
                // artista). Se busca en su lugar directamente por
                // fecha de primera edición del disco -- ver
                // `suggestArtistFromDecade()`, que además de artista
                // devuelve el TÍTULO del disco encontrado, para que
                // la búsqueda de más abajo sea tan precisa como
                // "artista + canción" en vez de "solo artista" a
                // ciegas por toda su discografía (incluidas décadas
                // ajenas).
                val candidate = radioRepository.suggestArtistFromDecade(
                    decadeBegin = anchor.decadeBegin!!,
                    excludeArtists = windowLower,
                    offset = miMooutCastOffset,
                    resultWindowLimit = window,
                )
                artistName = candidate?.artist
                knownTitle = candidate?.title
            } else if (anchor.genre.isNotBlank()) {
                liveSource = true
                if (System.currentTimeMillis() < miMooutCastLivePausedUntilMs) return null
                // H15/H08, S032 -- REDISEÑO DE FONDO, orden directa de
                // Miguel Ángel tras rechazar el tope de tiempo como
                // solución: *"si no eres capaz de encontrar un
                // algoritmo que sea capaz de poner uno de los cientos
                // de miles de temas de clásica en menos de 10
                // segundos, que te estés quieto y elimines toda la
                // funcionalidad de miMooutCast."* Antes, con género,
                // eran DOS peticiones en serie: `suggestRelatedArtist()`
                // (un artista) y, solo para clásica, un segundo viaje
                // a `suggestWorkForArtist()` (una obra suya). Ahora,
                // con género, se prueba primero UNA sola petición --
                // `suggestWorkForGenre()` busca directamente obras
                // etiquetadas con el género y devuelve artista Y
                // título A LA VEZ del mismo resultado.
                //
                // RED DE SEGURIDAD, misma sesión: probado en
                // dispositivo real, "Clásica" no encontró NADA con
                // este camino -- las etiquetas de género en discos
                // (`release-group`) están mucho menos pobladas en
                // MusicBrainz que en artistas, aunque el campo
                // `tag:` en sí sea válido para los dos (confirmado
                // contra la documentación oficial). En vez de
                // rendirse, si el camino rápido no da nada, cae al
                // camino de dos pasos que SÍ sabíamos que funcionaba
                // (aunque más lento): `suggestRelatedArtist()` (un
                // artista) y, si es clásica, `suggestWorkForArtist()`
                // (una obra suya). Mejor lento-pero-fiable de reserva
                // que rápido-pero-vacío sin ninguna alternativa.
                liveClassicalCandidate = anchor.isClassical
                val fast = radioRepository.suggestWorkForGenre(
                    genre = anchor.genre,
                    excludeArtists = windowLower,
                    offset = miMooutCastOffset,
                    resultWindowLimit = window,
                )
                if (fast != null) {
                    artistName = fast.artist
                    knownTitle = fast.title
                } else {
                    val fallbackArtist = radioRepository.suggestRelatedArtist(
                        anchor, windowLower, emptySet(),
                        offset = miMooutCastOffset,
                        genreMatchThresholdPercent = uiPreferencesManager.radioGenreMatchThresholdPercent.value,
                        useLocalDictionary = false,
                        resultWindowLimit = window,
                    )
                    artistName = fallbackArtist
                    knownTitle = if (anchor.isClassical && fallbackArtist != null) {
                        radioRepository.suggestWorkForArtist(fallbackArtist)
                    } else {
                        null
                    }
                }
            } else {
                liveSource = true
                if (System.currentTimeMillis() < miMooutCastLivePausedUntilMs) return null
                // Origen SOLO (sin género): no hay ninguna etiqueta de
                // género que buscar en release-group, así que
                // `suggestWorkForGenre()` no puede hacer nada aquí --
                // se mantiene el camino de siempre, "solo artista" vía
                // país/región.
                //
                // MusicBrainz en vivo. Con género O con origen (aunque
                // sea sin el otro) hay término real que buscar -- ver
                // `RadioRepository.buildGenreQuery()`.
                //
                // `useLocalDictionary = false` -- orden explícita y
                // repetida de Miguel Ángel: *"todo en streaming...
                // te limpiaste el culo con eso y la semilla de un
                // diccionario local."* `AnchorDictionary` es
                // exactamente eso -- base local aprendida, sin red --
                // y es correcta para la Radio (S025) pero no para
                // miMooutCast. (Distinta de `KnownHitsRepository`, el
                // diccionario de ÉXITOS -- ese sí se usa arriba, pero
                // solo cuando el usuario enciende el botón a propósito.)
                //
                // `offset = miMooutCastOffset` -- SIN esto, cada
                // intento consultaba la MISMA región del catálogo (con
                // solo un pequeño desplazamiento aleatorio interno de
                // `findCandidates()`, 0-90). Orden de Miguel Ángel:
                // *"no son 25 candidatos, hay cientos de miles de
                // temas de minimal techno"* -- MusicBrainz tiene dos
                // millones de artistas, y esta ancla no se agota nunca
                // de verdad mientras queden páginas por delante.
                artistName = radioRepository.suggestRelatedArtist(
                    anchor, windowLower, emptySet(),
                    offset = miMooutCastOffset,
                    genreMatchThresholdPercent = uiPreferencesManager.radioGenreMatchThresholdPercent.value,
                    useLocalDictionary = false,
                    resultWindowLimit = window,
                )
                knownTitle = null
            }
            if (artistName == null) {
                // Página sin nada nuevo -- se avanza y se sigue,
                // mismo principio que `radioUnknownOffset` en la Radio
                // automática ("la exploración no se agota nunca").
                // (Con el diccionario de éxitos como fuente, avanzar
                // el offset no tiene efecto real -- `randomHit()` no
                // pagina -- pero tampoco hace daño, así que se deja
                // igual para no bifurcar la lógica de reintento.)
                if (waitIfOffline()) continue
                if (liveSource && ++liveMissesThisCall >= MIMOOUTCAST_LIVE_MAX_MISSES) {
                    pauseMiMooutCastLiveSearch(anchorLabel)
                    return null
                }
                miMooutCastOffset += MIMOOUTCAST_PAGE_SIZE
                continue
            }
            triedThisCall += artistName.lowercase()

            // Veto DURO de la ventana -- las funciones de arriba solo
            // la tratan como preferencia blanda internamente, así que
            // se repite la comprobación aquí antes de aceptar nada.
            // S039 -- containsDislikedArtist() añadida aparte, ver su
            // kdoc: la Lista Negra necesita contención, no solo
            // igualdad exacta contra `windowLower`.
            if (artistName.lowercase() in windowLower || containsDislikedArtist(artistName, knownTitle)) continue
            // S039 (H15) -- botón «No es de este género».
            if (artistName.lowercase() in genreMismatchArtistsLower) {
                MimooutcastDebugLogger.log(
                    appContext, storageManager,
                    "descartado artista '$artistName' -- marcado por el usuario como no de '${anchor.genre}'",
                )
                continue
            }
            // S038 -- decisión de Miguel Ángel (opción 2), log real
            // 2026-12-02: la búsqueda en vivo de Clásica encolaba a The
            // Beatles, Ariana Grande, Wynton Marsalis... porque llevan
            // la etiqueta "classical" en MusicBrainz entre otras. Solo
            // se acepta el artista si clásica es su género con MÁS
            // votos (empate incluido); si no, o si no se puede
            // consultar, se descarta.
            // ---
            // S038 -- live Classical candidates are accepted only if
            // classical is the artist's top-voted genre.
            // S038 -- ver `isArtistRejectedForGenre()`: un artista cuyos
            // enlaces Gemini rechazó todos para este género no se busca
            // (homónimos como Harissa o Holy Moses).
            // ---
            // S038 -- skip artists Gemini rejected entirely for the genre.
            if (anchor.genre.isNotBlank() && knownYoutubeId == null &&
                mimooutcastSeedRepository.isArtistRejectedForGenre(anchor.genre, artistName)
            ) {
                MimooutcastDebugLogger.log(
                    appContext, storageManager,
                    "descartado artista '$artistName' -- Gemini rechazó todos sus enlaces para '${anchor.genre}'",
                )
                continue
            }
            if (liveClassicalCandidate) {
                // S038 -- log real 2026-12-04 07:45-07:58: de 38
                // descartes, la mayoría eran 503 de MusicBrainz al
                // consultar el perfil (Massenet, Smetana, Schubert,
                // Sibelius...) y otros eran clásica con subgénero como
                // principal (Verdi "opera", Czerny "classical period").
                // Se cachea por sesión, se reintenta una vez a los 2 s
                // y cuenta como clásica cualquier género principal que
                // contenga "classical" o sea de la familia clásica.
                // ---
                // S038 -- cache per session, retry once, accept
                // classical subgenres as the top genre.
                val key = artistName.lowercase()
                val top = classicalTopGenreCache[key] ?: run {
                    val profile = radioRepository.lookupArtistProfile(artistName) ?: run {
                        kotlinx.coroutines.delay(2_000)
                        radioRepository.lookupArtistProfile(artistName)
                    }
                    profile?.topGenres?.also { classicalTopGenreCache[key] = it }
                }
                if (top == null) {
                    MimooutcastDebugLogger.log(
                        appContext, storageManager,
                        "Clásica: se descarta '$artistName' -- MusicBrainz no responde (2 intentos)",
                    )
                    continue
                }
                // S038 -- log 2026-12-04 08:30: entró «Andrea Bocelli,
                // Ariana Grande - E Più Ti Penso»; "classical crossover"
                // lleva "classical" pero es pop con orquesta: no cuenta.
                // ---
                // S038 -- "crossover" genres do not count as classical.
                val isClassicalTop = top.any { genre ->
                    !genre.contains("crossover") &&
                        (genre.contains(anchor.genre.lowercase()) || genre in CLASSICAL_FAMILY_GENRES)
                }
                if (isClassicalTop) {
                    MimooutcastDebugLogger.log(
                        appContext, storageManager,
                        "Clásica: se acepta '$artistName' -- género principal en MusicBrainz=" +
                            "[${top.joinToString()}]",
                    )
                } else {
                    MimooutcastDebugLogger.log(
                        appContext, storageManager,
                        "Clásica: se descarta '$artistName' -- género principal en MusicBrainz=" +
                            "[${top.joinToString()}]",
                    )
                    continue
                }
            }
            logFirstTrackStep("candidato elegido: '$artistName' (enlace validado: ${knownYoutubeId != null})")
            val item = resolveYoutubeCandidate(
                anchorLabel, artistName, songTitle = knownTitle,
                expectedDecadeBegin = if (isDecadeOnly || anchor.isClassical) null else anchor.decadeBegin,
                expectedYear = if (isDecadeOnly) decadeCentralYear else anchor.anchorYear,
                yearWindow = if (isDecadeOnly) decadeYearWindow else uiPreferencesManager.radioYearWindow.value,
                genreHint = anchor.genre.ifBlank { null },
                knownYoutubeId = knownYoutubeId,
            )
            // S042 -- segunda comprobación, ahora con el título real ya
            // resuelto (puede traer un dueto con el artista vetado que
            // `knownTitle`/`artistName` por sí solos no revelaban) --
            // ver el kdoc real de `containsDislikedArtist`.
            if (item != null && containsDislikedArtist(item.artist, item.title)) {
                sharedResolveLog(
                    "fetchSimpleManualCandidate() -- descartado tras resolver: '${item.title}' " +
                        "contiene un artista de la Lista Negra en el título",
                )
                continue
            }
            // S038 -- log real 2026-12-04 17:44-17:55 (Big Beat, build
            // 819): agotada la semilla limpia, la búsqueda en vivo
            // volvía a traer vídeos que Gemini había rechazado para ese
            // género (WALK THE MOON «Shut Up and Dance», Jenna Nicholls
            // «Holy Moses»). Se descartan aquí.
            // ---
            // S038 -- skip videos Gemini rejected for this genre.
            val itemYoutubeId = item?.youtubeId
            if (anchor.genre.isNotBlank() && itemYoutubeId != null &&
                mimooutcastSeedRepository.isRejectedForGenre(anchor.genre, itemYoutubeId)
            ) {
                MimooutcastDebugLogger.log(
                    appContext, storageManager,
                    "descartado: '${item?.title}' -- Gemini lo rechazó para '${anchor.genre}'",
                )
                continue
            }
            // S034 -- el candidato de la semilla no resolvió (vídeo
            // caído/retirado, `resolveAudioStreamUrl()` falló dentro
            // de `resolveYoutubeCandidate()`) -- se anota como roto
            // AQUÍ, sin esperar a que llegue a sonar de verdad: si
            // nunca se encoló, `onPlayerError()` nunca lo vería.
            if (item == null && candidateSeedGenre != null) {
                val broken = mimooutcastSeedOrder.getOrNull(mimooutcastSeedIndex - 1)
                if (broken != null) {
                    mimooutcastBrokenLinksLogger.recordBroken(
                        genre = candidateSeedGenre,
                        youtubeId = broken.youtubeId,
                        artist = broken.artist,
                        title = broken.title,
                    )
                }
            }
            // S037 -- ver el kdoc de `radioUnresolvableSongs`: un
            // candidato del diccionario de éxitos que falla la
            // resolución de YouTube no debe volver a salir sorteado
            // esta sesión. `knownTitle != null` distingue este camino
            // (diccionario/canción conocida) del de "solo artista" en
            // vivo (`suggestWorkForGenre()`/`suggestRelatedArtist()`,
            // sin canción concreta, donde reintentar el MISMO artista
            // con otra canción sí tiene sentido).
            if (item == null && knownTitle != null) {
                radioUnresolvableSongs.add(knownHitsRepository.songKey(artistName, knownTitle))
            }
            if (item != null &&
                knownHitsRepository.songKey(item.artist, item.title) !in radioUsedSongs &&
                !isTrackDisliked(item.artist, item.title)
            ) {
                // H15 (miMooutCast), S032 -- un tema servido más: la
                // ventana del SIGUIENTE tema crece 5 puestos.
                miMooutCastTracksServed++
                MimooutcastDebugLogger.log(
                    appContext, storageManager,
                    "fetchSimpleManualCandidate(miMooutCast='$anchorLabel') -> " +
                        "${if (miMooutCastRequireKnownInSpain) "diccionario de éxitos" else "MusicBrainz"}: " +
                        "'${item.artist}' - '${item.title}' (ventana usada: $window)",
                )
                // S034 -- `candidateSeedGenre` marca la pista devuelta
                // como salida de la semilla bajo ese género exacto
                // (`null` para cualquier otra fuente -- clásica, éxitos,
                // década sola, búsqueda en vivo). Ver el kdoc de
                // `QueueItem.mimooutcastSeedGenre`.
                return item.copy(isFromRadio = true, mimooutcastSeedGenre = candidateSeedGenre)
            }
            // Este candidato concreto no dio nada verificable en
            // YouTube -- se avanza también la página, para que el
            // SIGUIENTE intento (dentro de esta llamada, o en la
            // próxima vuelta de topUpRadioQueueIfNeeded()) no vuelva a
            // caer en la misma región estrecha del catálogo una y otra
            // vez.
            if (waitIfOffline()) continue
            if (liveSource && ++liveMissesThisCall >= MIMOOUTCAST_LIVE_MAX_MISSES) {
                pauseMiMooutCastLiveSearch(anchorLabel)
                return null
            }
            miMooutCastOffset += MIMOOUTCAST_PAGE_SIZE
        }
    }

    /** S039 (H15) -- ver [miMooutCastLivePausedUntilMs]. */
    private fun pauseMiMooutCastLiveSearch(anchorLabel: String) {
        miMooutCastLivePausedUntilMs = System.currentTimeMillis() + MIMOOUTCAST_LIVE_PAUSE_MS
        val offsetWas = miMooutCastOffset
        miMooutCastOffset = 0
        MimooutcastDebugLogger.log(
            appContext, storageManager,
            "fetchSimpleManualCandidate(miMooutCast='$anchorLabel') -- $MIMOOUTCAST_LIVE_MAX_MISSES vueltas " +
                "seguidas de búsqueda en vivo sin tema (offset $offsetWas): se pausa " +
                "${MIMOOUTCAST_LIVE_PAUSE_MS / 60_000} min y luego vuelve a empezar desde el principio",
        )
    }

    /**
     * S037 -- sin internet no se avanza el offset ni se martillea
     * MusicBrainz: se espera a que vuelva la red (sin tope de
     * intentos, solo espera) y se reintenta la MISMA página.
     */
    private suspend fun waitIfOffline(): Boolean {
        if (!radioRepository.isOfflineNow()) return false
        StreamingDebugLogger.log(appContext, "miMooutCast: sin internet, espera 5 s sin avanzar offset=$miMooutCastOffset")
        kotlinx.coroutines.delay(5_000)
        return true
    }

    fun playRadioStation(streamUrl: String, title: String, artworkUri: String? = null) {
        playQueue(
            listOf(
                QueueItem(
                    uri = streamUrl,
                    title = title,
                    isLocal = false,
                    artist = null,
                    isRadioStation = true,
                    artworkUri = artworkUri,
                ),
            ),
            startIndex = 0,
        )
    }

    /**
     * Petición explícita de Miguel Ángel (2026-08-03): "podríamos
     * poner un tema a modo de opening de mix... que se corte en
     * cuanto se ejecute el primer tema" -- generar un popurrí de
     * Favoritos sigue tardando ~30 segundos en arrancar de verdad
     * (tiempo real, "no está mal" según sus propias palabras, dado lo
     * que hace) -- esto rellena esa espera con un sonido de apertura
     * en vez de silencio.
     *
     * Busca el recurso POR NOMBRE en tiempo de ejecución
     * (`getIdentifier`), no por referencia `R.raw.popurri_opening` --
     * así el código compilaba YA antes de que el archivo existiera.
     * Ya existe (`bouncy-trap-drums-angry-hitting-beat_160bpm.wav`,
     * copiado como `app/src/main/res/raw/popurri_opening.wav`) -- un
     * loop de batería de ~3 segundos, NO una pista larga. Sin el
     * archivo, sigue sin hacer nada (silencio, como antes).
     *
     * SEGUNDA VUELTA sobre el diseño original: al ser un loop tan
     * corto, si sonara una sola vez se cortaría solo mucho antes de
     * que la resolución real termine -- hace falta repetirlo de
     * verdad. `player.repeatMode = REPEAT_MODE_ONE` mientras suena el
     * opening, y `stopOpeningLoopIfActive()` lo devuelve a
     * `REPEAT_MODE_OFF` en cuanto arranca la pista real
     * (`playQueue()`/`playQueueShuffled()` ya lo llaman solos, ver sus
     * comentarios) -- si no se hiciera, la primera pista real del
     * popurrí se quedaría repitiéndose para siempre en vez de avanzar
     * a la segunda.
     *
     * `openingLoopActive` es lo que distingue "el bucle está sonando,
     * hay que restaurar el modo cíclico" de "el usuario ya tenía
     * puesto reproducción cíclica por su cuenta, eso no se toca" --
     * este mecanismo nunca activa ni desactiva el cíclico del usuario,
     * solo el suyo propio.
     *
     * Marcado `isRadioStation = true` -- mismo motivo que las emisoras
     * ShoutCast (ver ese comentario): esto no es una pista real, no
     * tiene artista, y va a cortarse en segundos -- nunca debe sembrar
     * ni resetear el ancla de Radio.
     * ---
     * Explicit request from Miguel Ángel (2026-08-03): "we could add a
     * track as a mix opening... that cuts off as soon as the first
     * track plays" -- generating a Favorites popurrí still takes ~30
     * real seconds to actually start ("not bad" in his own words,
     * given what it does) -- this fills that wait with an opening
     * sound instead of silence.
     *
     * Looks up the resource BY NAME at runtime (`getIdentifier`), not
     * by `R.raw.popurri_opening` reference -- so the code already
     * compiled before the file existed. It now exists
     * (`bouncy-trap-drums-angry-hitting-beat_160bpm.wav`, copied as
     * `app/src/main/res/raw/popurri_opening.wav`) -- a ~3-second drum
     * loop, NOT a long track. Without the file, still does nothing
     * (silence, as before).
     *
     * SECOND ROUND on the original design: being such a short loop, if
     * it only played once it would end well before real resolution
     * finishes -- it genuinely needs to repeat. `player.repeatMode =
     * REPEAT_MODE_ONE` while the opening plays, and
     * `stopOpeningLoopIfActive()` restores `REPEAT_MODE_OFF` as soon
     * as the real track starts (`playQueue()`/`playQueueShuffled()`
     * already call it themselves, see their comments) -- without this,
     * the popurrí's first real track would keep looping forever
     * instead of advancing to the second.
     *
     * `openingLoopActive` is what distinguishes "the loop is playing,
     * repeat mode needs restoring" from "the user already had their
     * own cyclic playback on, don't touch that" -- this mechanism
     * never turns the user's own cyclic mode on or off, only its own.
     *
     * Marked `isRadioStation = true` -- same reason as ShoutCast
     * stations (see that comment): this isn't a real track, has no
     * artist, and will be cut off within seconds -- it must never seed
     * or reset Radio's anchor.
     */
    private var openingLoopActive = false

    /**
     * Índice en la cola donde quedó insertado el opening -- `playQueue()`
     * INSERTA, no reemplaza (ver su comentario), así que la pista real
     * que lo sustituye se añade DESPUÉS de él en la cola en vez de
     * borrarlo -- sin esto, el opening se saltaría bien (el `seekTo()`
     * de `playQueue()` ya salta a la pista nueva) pero se quedaría
     * como un hueco extraño en "Cola de reproducción", visible si el
     * usuario pulsa "anterior". `stopOpeningLoopIfActive()` lo borra de
     * verdad, no solo lo salta.
     * ---
     * Index in the queue where the opening ended up inserted --
     * `playQueue()` INSERTS, doesn't replace (see its comment), so the
     * real track that replaces it gets added AFTER it in the queue
     * instead of erasing it -- without this, the opening would get
     * skipped fine (`playQueue()`'s `seekTo()` already jumps to the new
     * track) but would linger as a strange gap in "Cola de
     * reproducción", visible if the user taps "previous".
     * `stopOpeningLoopIfActive()` actually deletes it, not just skips
     * it.
     */
    private var openingLoopQueueIndex: Int? = null

    fun playOpeningLoopIfAvailable(context: Context) {
        val resId = context.resources.getIdentifier("popurri_opening", "raw", context.packageName)
        if (resId == 0) return
        val insertedAt = queueItems.size
        val uri = "android.resource://${context.packageName}/$resId"
        playQueue(
            listOf(
                QueueItem(
                    uri = uri,
                    title = "Preparando tu mezcla…",
                    isLocal = true,
                    isRadioStation = true,
                ),
            ),
        )
        player.repeatMode = Player.REPEAT_MODE_ONE
        openingLoopActive = true
        openingLoopQueueIndex = insertedAt
    }

    /** Ver el comentario de `playOpeningLoopIfAvailable()`. Llamado automáticamente por `playQueue()`/`playQueueShuffled()`. */
    private fun stopOpeningLoopIfActive() {
        if (openingLoopActive) {
            player.repeatMode = Player.REPEAT_MODE_OFF
            openingLoopActive = false
            openingLoopQueueIndex?.let { index -> removeFromQueue(index) }
            openingLoopQueueIndex = null
        }
    }

    fun play(
        streamUrl: String,
        title: String,
        isLocal: Boolean = false,
        artist: String? = null,
        youtubeId: String? = null,
        channelTitle: String? = null,
        artworkUri: String? = null,
    ) {
        if (isLocal) {
            playQueue(
                listOf(
                    QueueItem(
                        streamUrl,
                        title,
                        true,
                        artist,
                        youtubeId = youtubeId,
                        channelTitle = channelTitle,
                        artworkUri = artworkUri,
                    )
                ),
                startIndex = 0,
            )
            return
        }
        val structuredArtist = artist?.takeIf { it.isNotBlank() }
        if (structuredArtist != null) {
            // El artista ya viene de la búsqueda/pantalla desde la que se
            // pulsó reproducir: no se vuelve a preguntar (petición de
            // Miguel Ángel, 2026-10-25). El modal "¿Quién es el artista?"
            // queda solo para cuando NO hay artista.
            // Solo se quita el prefijo "Artista - " si coincide con el
            // artista; el resto del título se deja tal cual.
            val cleanTitle = title.split(" - ", " – ", " — ", limit = 2).let { parts ->
                val normalize = com.miguelaetxio.mimoo.util.SearchNormalizer::normalizeArtistName
                if (parts.size == 2 && normalize(parts[0]).replace(" ", "") ==
                    normalize(structuredArtist).replace(" ", "") && parts[1].isNotBlank()
                ) parts[1].trim() else title
            }
            StreamingDebugLogger.log(
                appContext,
                "play() streaming -- artista conocido='$structuredArtist' título='$cleanTitle' " +
                    "(original='$title'), sin modal",
            )
            playQueue(
                listOf(
                    QueueItem(
                        streamUrl,
                        cleanTitle,
                        false,
                        structuredArtist,
                        youtubeId = youtubeId,
                        artworkUri = artworkUri,
                    ),
                ),
                startIndex = 0,
            )
            return
        }
        managerScope.launch {
            val identified = try {
                radioRepository.identifyFromTitleWords(title)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            withContext(Dispatchers.Main) {
                pendingStreamPlayback = QueueItem(
                    uri = streamUrl,
                    title = identified?.song ?: title,
                    isLocal = false,
                    artist = identified?.artist,
                    youtubeId = youtubeId,
                    artworkUri = artworkUri,
                )
                _state.value = _state.value.copy(
                    streamArtistPromptVideoTitle = title,
                    streamArtistPromptPrefilledArtist = identified?.artist,
                    streamArtistPromptPrefilledTitle = identified?.song ?: title,
                )
            }
        }
    }

    /**
     * S027 -- respuesta del modal "¿Quién es el artista?" (siempre
     * disparado por `play()` en streaming, ver
     * `PlaybackState.streamArtistPromptVideoTitle`). Arranca la
     * reproducción con Artista y Título de la canción confirmados --
     * sean los precargados aceptados tal cual, o corregidos a mano.
     * Son los dos únicos datos que se usan, el canal no interviene en
     * ningún punto.
     */
    fun submitStreamArtist(artistName: String, songTitle: String) {
        val trimmedArtist = artistName.trim()
        val trimmedTitle = songTitle.trim()
        val pending = pendingStreamPlayback
        if (trimmedArtist.isEmpty() || trimmedTitle.isEmpty() || pending == null) return
        pendingStreamPlayback = null
        _state.value = _state.value.copy(
            streamArtistPromptVideoTitle = null,
            streamArtistPromptPrefilledArtist = null,
            streamArtistPromptPrefilledTitle = null,
        )
        playQueue(
            listOf(pending.copy(title = trimmedTitle, artist = trimmedArtist)),
            startIndex = 0,
        )
    }

    /**
     * S027 -- se cancela el modal: no arranca ningún streaming. Ni
     * streaming, ni nada de nada -- mismo principio ya aplicado a la
     * falta de red en Radio.
     */
    fun dismissStreamArtistPrompt() {
        pendingStreamPlayback = null
        _state.value = _state.value.copy(
            streamArtistPromptVideoTitle = null,
            streamArtistPromptPrefilledArtist = null,
            streamArtistPromptPrefilledTitle = null,
        )
    }

    /**
     * Inserta `items` justo después de la pista actual en la cola de
     * sesión y salta a reproducirlos de inmediato -- NUNCA sustituye
     * la cola entera. Lo que quedaba en cola después de la pista que
     * sonaba antes se conserva intacto justo después de estos nuevos
     * items, y seguirá sonando en cuanto termine este bloque nuevo.
     * `startIndex` elige por cuál de los `items` insertados empezar
     * (0 = el primero, comportamiento por defecto de todos los
     * llamantes actuales).
     *
     * Petición explícita de Miguel Ángel (2026-07-05): "si voy ahora a
     * otro álbum y le digo reproducir ahora, me lo mete justo en la
     * lista de reproducción. Cuando ese álbum acabe, seguirá con lo
     * que quedaba del álbum anterior".
     * ---
     * Inserts `items` right after the current track in the session
     * queue and jumps to playing them immediately -- NEVER replaces
     * the whole queue. Whatever was queued after the previously-
     * playing track is kept intact right after these new items, and
     * will keep playing once this new block finishes. `startIndex`
     * picks which of the inserted `items` to start from (0 = the
     * first one, the default behavior of every current caller).
     *
     * Explicit request from Miguel Ángel (2026-07-05): "if I go to
     * another album now and hit play now, it gets inserted right into
     * the playback queue. When that album ends, it'll continue with
     * what was left of the previous album".
     */
    /**
     * S027 -- resuelve (verificado, nunca desde el canal de YouTube)
     * un candidato de streaming a un QueueItem reproducible, o null si
     * no se pudo identificar el artista de ninguna manera. No
     * reproduce nada por sí misma -- pensada para encajar en el mismo
     * `mapNotNull` que ya usan PlaylistDetailViewModel.playAll(),
     * LibraryViewModel.playResolvedFavorites() e
     * ImportLinkViewModel.playSelected() para tratar los fallos de
     * red de streamResolver, tratando "sin artista identificable"
     * como el mismo tipo de fallo -- la pista se excluye del lote, no
     * se inventa nada.
     *
     * Cascada: artista estructurado si viene ya resuelto (no
     * nulo/blanco) -- si no, `RadioRepository.identifyFromTitleWords()`,
     * que parsea candidatos del propio título del vídeo y los VERIFICA
     * contra MusicBrainz antes de aceptarlos.
     */
    suspend fun resolveStreamItem(
        streamUrl: String,
        videoTitle: String,
        structuredArtist: String?,
        youtubeId: String?,
        artworkUri: String?,
        channelArtist: String? = null,
    ): QueueItem? {
        val structured = structuredArtist?.takeIf { it.isNotBlank() }
        if (structured != null) {
            return QueueItem(
                streamUrl,
                videoTitle,
                false,
                structured,
                youtubeId = youtubeId,
                artworkUri = artworkUri,
            )
        }
        // Enlaces de YouTube Music: el título ("Get Lucky (Radio Edit)")
        // no trae el artista, que es el canal ("Daft Punk"). Adivinarlo
        // con las primeras palabras del título daba "Get" / "Instant".
        // Si el título no es del tipo "Artista - Tema" y el canal es un
        // artista que existe en MusicBrainz (o MusicBrainz no responde),
        // se usa el canal. Si MusicBrainz dice que NO existe, se cae a
        // la cascada de siempre.
        val channel = channelArtist?.trim()?.takeIf { it.isNotBlank() }
        if (channel != null && !videoTitle.contains(" - ")) {
            val known = radioRepository.isKnownArtistName(channel)
            StreamingDebugLogger.log(
                appContext,
                "resolveStreamItem('$videoTitle') canal='$channel' conocido=$known",
            )
            if (known != false) {
                return QueueItem(
                    streamUrl,
                    videoTitle,
                    false,
                    channel,
                    youtubeId = youtubeId,
                    artworkUri = artworkUri,
                )
            }
        }
        val identified = try {
            radioRepository.identifyFromTitleWords(videoTitle)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        return identified?.let {
            QueueItem(
                streamUrl,
                it.song ?: videoTitle,
                false,
                it.artist,
                youtubeId = youtubeId,
                artworkUri = artworkUri,
            )
        }
    }

    /**
     * S086 -- `isPlaylist = true` SOLO desde
     * `PlaylistRepository.playPlaylistById()` -- ver el kdoc completo
     * de `currentQueueIsPlaylist`. Por defecto `false`: cualquier otro
     * llamante existente (álbum, artista, favoritos...) sigue
     * limpiando el estado de "estoy reproduciendo una lista" de una
     * sesión anterior sin tener que tocar ni una línea de su propia
     * llamada.
     */
    fun playQueue(items: List<QueueItem>, startIndex: Int = 0, isPlaylist: Boolean = false) {
        if (items.isEmpty()) return
        currentQueueIsPlaylist = isPlaylist
        // H15 (miMooutCast), S032 -- ver el kdoc de `initialSearchJob`.
        // Si esta llamada viene DEL PROPIO `startRadioFromManualAnchor()`
        // tras encontrar la primera pista, `initialSearchJob` ya está
        // en `null` (se limpia en su `finally` antes de llegar aquí) --
        // esto solo tiene efecto real cuando lo que empieza a sonar es
        // OTRA cosa (una pista propia, un favorito...) mientras una
        // búsqueda de miMooutCast seguía viva de fondo sin que nadie
        // la parara.
        initialSearchJob?.cancel()
        initialSearchJob = null
        stopOpeningLoopIfActive()
        val insertAt = if (queueItems.isEmpty()) {
            0
        } else {
            (player.currentMediaItemIndex + 1).coerceIn(0, queueItems.size)
        }
        queueItems.addAll(insertAt, items)
        player.addMediaItems(insertAt, items.map { toMediaItem(it) })
        player.prepare()
        player.seekTo(insertAt + startIndex.coerceIn(0, items.lastIndex), 0)
        player.play()
        syncStateFromPlayer()
    }

    /**
     * "Reproducir en aleatorio" desde Biblioteca -- SUSTITUYE al
     * patrón anterior (`playQueue(items.shuffled())`, una mezcla
     * manual de la lista de Kotlin, ajena por completo al modo
     * aleatorio real de ExoPlayer). Aquí los `items` se insertan en
     * su orden ORIGINAL y se activa `player.shuffleModeEnabled` --
     * así es el propio ExoPlayer quien decide el orden real (y lo
     * recalcula al saltar pistas, no una mezcla fija de un solo
     * uso), y `PlaybackState.shuffleModeEnabled` -- y por tanto la
     * chapita del reproductor -- queda sincronizado de verdad.
     *
     * Fallo real reportado por Miguel Ángel (S019): "escoger el modo
     * aleatorio desde la biblioteca implica no saber qué modo de
     * reproducción se está ejecutando" -- con el mezclado manual, el
     * reproductor mostraba "aleatorio desactivado" mientras en
     * realidad se escuchaba una lista mezclada, sin ninguna forma de
     * saberlo desde la UI.
     * ---
     * "Play shuffled" from Library -- REPLACES the previous pattern
     * (`playQueue(items.shuffled())`, a manual Kotlin-list shuffle
     * completely unrelated to ExoPlayer's real shuffle mode). Here
     * `items` are inserted in their ORIGINAL order and
     * `player.shuffleModeEnabled` is turned on -- so ExoPlayer itself
     * decides the real play order (and recalculates it when skipping
     * tracks, not a fixed one-off shuffle), and
     * `PlaybackState.shuffleModeEnabled` -- and therefore the
     * player's chip -- stays genuinely in sync.
     *
     * Real bug reported by Miguel Ángel (S019): "choosing shuffle mode
     * from the Library means not knowing which playback mode is
     * running" -- with the manual shuffle, the player showed "shuffle
     * off" while a shuffled list was actually playing, with no way to
     * tell from the UI.
     */
    fun playQueueShuffled(items: List<QueueItem>) {
        playQueue(items)
        if (!player.shuffleModeEnabled) {
            player.shuffleModeEnabled = true
        }
    }

    /**
     * "Reproducir a continuación" -- inserta `items` justo después de
     * la pista actual, SIN interrumpir lo que suena ahora mismo:
     * sonarán en cuanto termine la pista actual, antes que lo que ya
     * hubiera después en la cola. Distinto de playQueue() (interrumpe
     * y salta ya) y de addToQueue() (va al final). Petición explícita
     * de Miguel Ángel (2026-07-05): "reproducir ahora, reproducir a
     * continuación, añadir al final" como tres acciones separadas.
     * ---
     * "Play next" -- inserts `items` right after the current track,
     * WITHOUT interrupting whatever is playing right now: they'll
     * play as soon as the current track ends, ahead of whatever was
     * already queued after it. Distinct from playQueue() (interrupts
     * and jumps immediately) and addToQueue() (goes to the end).
     * Explicit request from Miguel Ángel (2026-07-05): "play now, play
     * next, add to the end" as three separate actions.
     */
    fun insertNext(items: List<QueueItem>) {
        if (items.isEmpty()) return
        val insertAt = if (queueItems.isEmpty()) {
            0
        } else {
            (player.currentMediaItemIndex + 1).coerceIn(0, queueItems.size)
        }
        queueItems.addAll(insertAt, items)
        player.addMediaItems(insertAt, items.map { toMediaItem(it) })
        syncStateFromPlayer()
    }

    /**
     * Añade `items` al FINAL de la cola de sesión sin interrumpir lo
     * que suena ahora mismo -- "añadir a la lista de reproducción
     * actual" pedido por Miguel Ángel (2026-07-05), distinto de
     * playQueue()/"reproducir ahora".
     * ---
     * Appends `items` to the END of the session queue without
     * interrupting whatever is currently playing -- "add to the
     * current playback queue" requested by Miguel Ángel (2026-07-05),
     * distinct from playQueue()/"play now".
     */
    fun addToQueue(items: List<QueueItem>) {
        if (items.isEmpty()) return
        queueItems.addAll(items)
        player.addMediaItems(items.map { toMediaItem(it) })
        syncStateFromPlayer()
    }

    /**
     * Avanza a la siguiente pista de la cola, si la hay -- delega en
     * el seekToNextMediaItem() real de ExoPlayer (2026-07-05, ver
     * comentario de clase).
     *
     * `prepare()` + `play()` añadidos en S010 -- defensa adicional
     * ante cualquier estado terminal del player (STATE_ENDED,
     * STATE_IDLE tras un onPlayerError sin gestionar como el
     * reportado por Miguel Ángel esta sesión): sin esto, pulsar
     * "Siguiente" cambiaba la pista marcada como actual pero no
     * arrancaba nada. `prepare()` es seguro de llamar aunque el
     * player ya esté preparado -- no reinicia nada si no hace falta.
     * ---
     * Advances to the next queue item, if any -- delegates to
     * ExoPlayer's real seekToNextMediaItem() (2026-07-05, see class
     * comment).
     *
     * `prepare()` + `play()` added in S010 -- extra defense against
     * any terminal player state (STATE_ENDED, STATE_IDLE after an
     * unhandled onPlayerError like the one reported by Miguel Ángel
     * this session): without this, pressing "Next" changed which
     * track was marked current but nothing actually started.
     * `prepare()` is safe to call even if the player is already
     * prepared -- it's a no-op in that case.
     */
    fun playNext() {
        if (player.hasNextMediaItem()) {
            player.seekToNextMediaItem()
            player.prepare()
            player.play()
        }
    }

    /**
     * H08 -- si no hay una pista anterior de verdad en la cola (p.ej.
     * un único tema suelto, o la primera de la cola sin cíclico),
     * reinicia la actual desde el principio en vez de no hacer nada.
     * Petición explícita de Miguel Ángel tras probar la Radio con un
     * solo tema: "no aparece el control de ir atrás... pero debería
     * aparecer para poder escuchar el tema desde el principio".
     * ---
     * H08 -- if there's no real previous track in the queue (e.g. a
     * single lone track, or the first one with cyclic off), restarts
     * the current one from the beginning instead of doing nothing.
     * Explicit request from Miguel Ángel after testing Radio with a
     * single track: "the back control doesn't show up... but it
     * should, to be able to listen to the track from the start".
     */
    fun playPrevious() {
        if (player.hasPreviousMediaItem()) {
            player.seekToPreviousMediaItem()
        } else {
            player.seekTo(0)
        }
        // S010 -- mismo refuerzo defensivo que playNext(): si el
        // player estaba en un estado terminal (STATE_ENDED,
        // STATE_IDLE tras un error sin gestionar), un seek solo no
        // basta para que vuelva a sonar.
        // ---
        // S010 -- same defensive reinforcement as playNext(): if the
        // player was in a terminal state, a seek alone isn't enough
        // to make it play again.
        player.prepare()
        player.play()
    }

    /**
     * H08 -- seek manual, para la barra de progreso arrastrable de
     * PlayerBar. Sin comprobación de límites: ExoPlayer ya recorta
     * solo a [0, duración] si se pasa un valor fuera de rango.
     * ---
     * H08 -- manual seek, for PlayerBar's draggable progress bar. No
     * bounds checking: ExoPlayer already clamps to [0, duration] on
     * out-of-range values.
     */
    fun seekTo(positionMs: Long) {
        player.seekTo(positionMs)
    }

    /**
     * Salta directamente a una posición concreta de la cola --
     * gestión manual desde QueueScreen (tocar una pista de la lista).
     * ---
     * Jumps directly to a specific queue position -- manual management
     * from QueueScreen (tapping a track in the list).
     */
    fun playAtIndex(index: Int) {
        if (index in queueItems.indices) {
            player.seekTo(index, 0)
            player.play()
        }
    }

    /**
     * Quita una pista de la cola por posición -- gestión manual desde
     * QueueScreen. Si se quita la que estaba sonando, ExoPlayer sigue
     * solo con la que ocupa ahora su misma posición (la que era la
     * siguiente); si la cola queda vacía, para la reproducción.
     * ---
     * Removes a track from the queue by position -- manual management
     * from QueueScreen. If the one playing gets removed, ExoPlayer
     * continues on its own with whatever now occupies that same
     * position (what was next); if the queue ends up empty, stops
     * playback.
     */
    fun removeFromQueue(index: Int) {
        if (index !in queueItems.indices) return
        queueItems.removeAt(index)
        player.removeMediaItem(index)
        if (queueItems.isEmpty()) {
            player.stop()
        }
        syncStateFromPlayer()
    }

    /**
     * Mueve una pista de `fromIndex` a `toIndex` dentro de la cola --
     * reordenar manualmente desde QueueScreen.
     * ---
     * Moves a track from `fromIndex` to `toIndex` within the queue --
     * manual reordering from QueueScreen.
     */
    fun moveInQueue(fromIndex: Int, toIndex: Int) {
        if (fromIndex !in queueItems.indices || toIndex !in queueItems.indices) return
        val moved = queueItems.removeAt(fromIndex)
        queueItems.add(toIndex, moved)
        player.moveMediaItem(fromIndex, toIndex)
        syncStateFromPlayer()
    }

    /**
     * Vacía la cola entera y para la reproducción -- acción explícita
     * de gestión desde QueueScreen.
     * ---
     * Empties the whole queue and stops playback -- explicit
     * management action from QueueScreen.
     */
    /**
     * S010 -- petición explícita de Miguel Ángel: al vaciar la cola
     * también hay que borrar la sesión de Radio (ancla de género+país,
     * artista de respaldo, título, y los ya-usados), no solo dejarla
     * viva a la espera de que el próximo topUp reutilice un ancla
     * vieja que ya no tiene ningún sentido con nada de lo que suene a
     * partir de ahora. Sin este reseteo, vaciar la cola no bastaba
     * para "empezar otra Radio" de verdad -- la siguiente vez que la
     * Radio topara con el final de la cola, seguiría anclada al
     * artista de la sesión anterior.
     * ---
     * S010 -- explicit request from Miguel Ángel: clearing the queue
     * must also clear the Radio session (genre+country anchor,
     * fallback artist, title, and already-used artists), not just
     * leave it alive waiting for the next top-up to reuse a stale
     * anchor that no longer makes sense with anything played from now
     * on. Without this reset, clearing the queue wasn't really enough
     * to "start another Radio" -- the next time Radio hit the end of
     * the queue, it would still be anchored to the previous session's
     * artist.
     */
    /**
     * H15 (miMooutCast), S032 -- Miguel Ángel, orden explícita tras un
     * bug real (log con timestamps: `clearQueue()` a las 11:33:15.474,
     * `topUpRadioQueueIfNeeded() -- parado: no hay artista ancla...
     * se pregunta al usuario` a las 11:33:15.677, 200ms después): al
     * vaciar la cola a mano (botón "vaciar cola" de `QueueScreen`,
     * general para toda la app), el reproductor quedaba sin ancla, y
     * el siguiente `topUpRadioQueueIfNeeded()` -- disparado
     * automáticamente por el cambio de estado del player, no por
     * ninguna acción del usuario -- caía en la lógica de continuación
     * de la Radio ("¿quién es el artista?"), aunque lo que se acabara
     * de vaciar fuera una sesión de miMooutCast. *"El arreglo es que,
     * cuando se vacía la cola, si lo que había activo era miMooutCast,
     * el reproductor simplemente se pare -- sin preguntar nada, sin
     * tocar ninguna lógica de la Radio en absoluto."* Confirmado por
     * Miguel Ángel.
     *
     * `stayStopped = true` por defecto: vaciar la cola SIEMPRE deja el
     * reproductor parado del todo, sin intentar continuar nada -- ni
     * para miMooutCast ni para la Radio, da igual cuál estuviera
     * activa; un vaciado explícito no tiene "después" que planificar
     * en ningún caso. `startRadioFromManualAnchor()` pasa `false`
     * explícitamente, porque ESA llamada a `clearQueue()` es la
     * preparación de una sesión NUEVA que sí necesita seguir buscando
     * temas justo después -- no un vaciado a secas.
     */
    fun clearQueue(stayStopped: Boolean = true) {
        radioStayStopped = stayStopped
        // H15 (miMooutCast), S032 -- BUG REAL DE FONDO: se cancela
        // aquí, ANTES que ninguna otra cosa, la corrutina de reposición
        // de una sesión anterior si seguía viva -- ver el comentario
        // completo junto a `topUpJob` y `topUpRadioQueueIfNeeded()`.
        // Sin esto, una corrutina vieja atascada en red (MusicBrainz
        // caído, reintentos con espera) sigue corriendo de fondo tras
        // `clearQueue()`, con `isRadioTopUpRunning` todavía en `true`
        // hasta que ella misma termine -- bloqueando el relleno de la
        // sesión NUEVA mientras tanto, y generando líneas de log
        // (`resolveAnchor(...)`, `lookupArtistProfile(...)`) que
        // parecían "Radio metiéndose" en la sesión nueva sin serlo de
        // verdad: eran una sesión ANTERIOR, todavía sin cancelar.
        topUpJob?.cancel()
        isRadioTopUpRunning = false

        // DIAGNÓSTICO, S032 -- mismo bug que la traza de
        // onMediaItemTransition() más arriba: si esto se llama con una
        // sesión de miMooutCast todavía activa, es la otra vía posible
        // por la que se pierden `radioAnchor`/`manualAnchorActive` a
        // mitad de sesión. La pila de llamada (`Throwable().stackTrace`,
        // solo para el log, nunca se lanza) dice quién la invocó.
        if (manualAnchorActive) {
            val wasManualAnchor = radioAnchorArtist
            val caller = Throwable().stackTrace.getOrNull(1)?.toString()
            managerScope.launch {
                MimooutcastDebugLogger.log(
                    appContext, storageManager,
                    "clearQueue() -- RESET SOSPECHOSO: se interrumpe una sesión de ancla manual " +
                        "('$wasManualAnchor') -- llamante: $caller",
                )
            }
        }
        // S045 -- petición explícita de Miguel Ángel: "cuando se borra
        // la cola la canción que hay puesta se corta" -- no debería.
        // Antes: `queueItems.clear(); player.clearMediaItems();
        // player.stop()` vaciaba TODO, incluida la pista en curso,
        // cortándola de raíz. Ahora: si hay una pista sonando/pausada
        // en este momento, se conserva -- solo se quita el RESTO de la
        // cola (`player.removeMediaItems()` por rango, nunca toca la
        // posición de reproducción de lo que no se elimina). Se quita
        // primero lo de DESPUÉS del índice actual y luego lo de ANTES
        // -- si se hiciera al revés, los índices de después se
        // desplazarían y el primer removeMediaItems() apuntaría a la
        // pista equivocada.
        val currentIndex = player.currentMediaItemIndex
        val keepCurrent = currentIndex in queueItems.indices
        if (keepCurrent) {
            if (currentIndex + 1 < player.mediaItemCount) {
                player.removeMediaItems(currentIndex + 1, player.mediaItemCount)
            }
            if (currentIndex > 0) {
                player.removeMediaItems(0, currentIndex)
            }
            val current = queueItems[currentIndex]
            queueItems.clear()
            queueItems.add(current)
        } else {
            queueItems.clear()
            player.clearMediaItems()
            player.stop()
        }
        radioAnchorArtist = null
        radioAnchorArtistFallback = null
        radioAnchorTrackTitle = null
        radioAnchor = null
        youtubeMixPending.clear()
        youtubeMixSeeds.clear()
        youtubeRelatedExhausted = false
        manualAnchorActive = false
        radioUsedArtists.clear()
        miMooutCastRecentArtists.clear()
        radioRecentArtists.clear()
        radioTracksAccepted = 0
        radioPortionUsed.clear()
        radioPortionExhausted.clear()
        radioUsedSongs.clear()
        radioUsedTitles.clear()
        radioUnusableArtistsThisRound.clear()
        radioRoundKnownCount = 0
        radioRoundDiscoCount = 0
        radioRoundUnknownCount = 0
        radioRoundArtists.clear()
        radioPendingKnown.clear()
        radioPendingDisco.clear()
        radioPendingUnknown.clear()
        radioClassicalDiscoExhausted = false
        radioUnknownOffset = 0
        miMooutCastOffset = 0
        miMooutCastTracksServed = 0
        classicalTopGenreCache.clear()
        classicalValidatedOrder = emptyList()
        classicalValidatedIndex = 0
        mimooutcastSeedOrder = emptyList()
        mimooutcastSeedIndex = 0
        mimooutcastSeedGenre = null
        miMooutCastQueueTarget = RADIO_QUEUE_SIZE
        radioKnownSongsExhausted = false
        radioDiscoArtistsExhausted = false
        radioLibraryArtistProfileCache.clear()
        syncStateFromPlayer()
    }

    fun pause() = player.pause()

    /**
     * S088 -- bug real reportado por Miguel Ángel: "cuando me quedo
     * sin cobertura el tema que llega a cortarse se queda que no me
     * deja pasar al siguiente y ni siquiera reanudarlo." Causa real:
     * `resume()` llamaba a `player.play()` a secas. Cuando un error de
     * reproducción real (p.ej. la pista en streaming se corta por
     * falta de red) mete al player en `Player.STATE_IDLE`, Media3
     * exige `prepare()` antes de que `play()` haga absolutamente nada
     * -- sin eso, tocar "reanudar" no tenía ningún efecto, dejando el
     * reproductor completamente bloqueado hasta cerrar y reabrir la
     * app. Mismo arreglo defensivo que ya se aplicó en S010 para el
     * botón "Siguiente" (ver el kdoc de `topUpRadioQueueIfNeeded()`) --
     * `prepare()` es seguro de llamar aunque el player ya esté
     * preparado, no reinicia nada si no hace falta.
     */
    fun resume() {
        player.prepare()
        player.play()
    }

    /**
     * Cíclico: al llegar al final de la cola, vuelve a empezar por la
     * primera pista -- Player.REPEAT_MODE_ALL cubre exactamente esto
     * de forma nativa (verificado en línea, S008): repite la playlist
     * entera, no solo la pista actual (eso sería REPEAT_MODE_ONE, que
     * no es lo que pidió Miguel Ángel). Caso descrito explícitamente
     * por Miguel Ángel: cola construida añadiendo pistas sueltas
     * (p.ej. 200 canciones) -- al llegar a la última, vuelve a la
     * primera y repite la cola completa en el mismo orden.
     * ---
     * Cyclic: on reaching the end of the queue, starts again from the
     * first track -- Player.REPEAT_MODE_ALL covers exactly this
     * natively (verified online, S008): repeats the whole playlist,
     * not just the current track (that would be REPEAT_MODE_ONE,
     * which isn't what Miguel Ángel asked for). Case explicitly
     * described by Miguel Ángel: a queue built by adding loose tracks
     * (e.g. 200 songs) -- on reaching the last one, goes back to the
     * first and repeats the whole queue in the same order.
     */
    fun toggleRepeatMode() {
        player.repeatMode = if (player.repeatMode == Player.REPEAT_MODE_ALL) {
            Player.REPEAT_MODE_OFF
        } else {
            Player.REPEAT_MODE_ALL
        }
    }

    /**
     * S026 -- botón "Reintentar" del aviso de "Radio detenida, sin
     * conexión" (ver `radioNetworkLost` y `PlaybackState.radioNetworkLost`).
     * Limpia el flag y relanza el reparto de la cola -- si sigue sin
     * haber red, la próxima verificación volverá a marcarlo.
     */
    fun dismissRadioNetworkLost() {
        radioNetworkLost = false
        _state.value = _state.value.copy(radioNetworkLost = false)
        topUpRadioQueueIfNeeded()
    }

    /**
     * H15 (miMooutCast), S032 -- descarta el aviso de ancla agotada.
     * A diferencia de `dismissRadioNetworkLost()`, NO reintenta la
     * búsqueda: el ancla nunca se relaja (regla explícita de Miguel
     * Ángel), así que sin contenido nuevo (una descarga nueva, un
     * dictionario ampliado...) se agotaría de inmediato otra vez --
     * reintentar aquí solo repetiría el mismo aviso en bucle.
     */
    fun dismissMiMooutCastAnchorExhausted() {
        _state.value = _state.value.copy(miMooutCastAnchorExhausted = null)
    }

    /**
     * S039 -- logs YouTube's limit once in the miMooutCast log and
     * shows the on-screen notice. Safe from any thread.
     * ---
     * S039 -- registra el límite de YouTube en el log de miMooutCast y
     * muestra el aviso en pantalla. Se puede llamar desde cualquier
     * hilo.
     */
    private fun reportYoutubeRateLimited(where: String) {
        managerScope.launch {
            MimooutcastDebugLogger.log(
                appContext, storageManager,
                "YOUTUBE HA LIMITADO LAS PETICIONES (rate-limited) -- detectado en " +
                    "$where: se deja de resolver y se avisa en pantalla",
            )
            withContext(Dispatchers.Main) {
                _state.value = _state.value.copy(youtubeRateLimited = true)
            }
        }
    }

    /**
     * S039 -- closes the YouTube-limit notice. It does not retry: the
     * block lasts until YouTube lifts it (see `StreamResolver`).
     * ---
     * S039 -- cierra el aviso del límite de YouTube. No reintenta: el
     * bloqueo dura hasta que YouTube lo levante (ver `StreamResolver`).
     */
    fun dismissYoutubeRateLimited() {
        _state.value = _state.value.copy(youtubeRateLimited = false)
    }

    /**
     * S027 -- respuesta del modal "¿Quién es el artista?" (ver
     * `PlaybackState.radioArtistPromptTrackTitle`). Solo dos datos
     * entran en juego: artista y título de la canción. El nombre del
     * canal de YouTube no se usa ni se guarda en ningún punto de este
     * flujo -- orden explícita de Miguel Ángel, sin matices. Fija el
     * ancla con lo respondido y relanza el reparto de la cola.
     */
    fun submitRadioArtist(artist: String, songTitle: String) {
        val trimmedArtist = artist.trim()
        val trimmedTitle = songTitle.trim()
        if (trimmedArtist.isEmpty() || trimmedTitle.isEmpty()) return
        radioAnchorArtist = trimmedArtist
        radioAnchorArtistFallback = trimmedArtist
        radioAnchorTrackTitle = trimmedTitle
        radioArtistPromptPending = false
        _state.value = _state.value.copy(radioArtistPromptTrackTitle = null)
        topUpRadioQueueIfNeeded()
    }

    /**
     * S027 -- el usuario cancela el modal sin responder: la Radio no
     * arranca sobre esta pista, mismo principio ya establecido para
     * la falta de red ("si no hay artista no hay ancla").
     */
    fun dismissRadioArtistPrompt() {
        radioArtistPromptPending = false
        _state.value = _state.value.copy(radioArtistPromptTrackTitle = null)
    }

    /**
     * Aleatorio: orden aleatorio dentro de la cola actual. Por sí
     * solo (shuffleModeEnabled=true, repeatMode=OFF), ExoPlayer SÍ se
     * para al agotar la cola -- igual que en orden normal, solo
     * cambia el orden, no si para al final. El "no para nunca" que
     * describe Miguel Ángel es la combinación de shuffle + cíclico
     * activados a la vez (ver toggleRepeatMode()), no un modo
     * separado -- verificado en línea (S008) el comportamiento real
     * de ExoPlayer/Media3 antes de asumirlo.
     * ---
     * Shuffle: random order within the current queue. On its own
     * (shuffleModeEnabled=true, repeatMode=OFF), ExoPlayer DOES stop
     * once the queue is exhausted -- same as normal order, only the
     * order changes, not whether it stops at the end. The "never
     * stops" Miguel Ángel describes is the combination of shuffle +
     * cyclic both enabled at once (see toggleRepeatMode()), not a
     * separate mode -- verified online (S008) ExoPlayer/Media3's real
     * behavior before assuming it.
     */
    fun toggleShuffleMode() {
        player.shuffleModeEnabled = !player.shuffleModeEnabled
    }

    fun currentPositionMs(): Long = player.currentPosition

    fun durationMs(): Long = player.duration.coerceAtLeast(0L)

    /** S043 -- referencia al callback/listener real registrado, para no registrar dos veces. `Any?` porque el tipo real difiere según la versión de Android (ver `onPhoneStatePermissionGranted()`). */
    private var telephonyCallStateListener: Any? = null

    /**
     * S043 -- petición explícita de Miguel Ángel tras tres intentos
     * fallidos con `AudioManager.mode`/eventos de foco de audio
     * (ninguno bastante fiable en la práctica): *"la música se activa
     * sola, en mitad de la llamada."* Se pasa al mecanismo estándar y
     * robusto -- `TelephonyManager`, con el estado REAL de la llamada
     * telefónica, en vez de inferirlo indirectamente.
     *
     * Llamado desde `MainActivity` en cuanto `READ_PHONE_STATE` está
     * concedido (ya al arrancar si ya lo estaba de antes, o justo tras
     * aceptarlo en el diálogo). `TelephonyCallback` (API 31+, la API
     * moderna, no deprecada) o `PhoneStateListener` por debajo (el
     * proyecto tiene `minSdk 26`) -- verificados ambos contra
     * documentación y ejemplos reales antes de escribir esto.
     *
     * Reacciona a CALL_STATE_RINGING/OFFHOOK pausando y a
     * CALL_STATE_IDLE reanudando (ver `handleTelephonyCallStateChanged()`,
     * `pausedByCallState`). S046 -- este es ahora el ÚNICO mecanismo de
     * pausa/reanudación automática de toda la app; el de
     * `AudioFocusRequest` (S036-S041) se quitó por completo a petición
     * de Miguel Ángel, porque pedir el foco de audio hacía que
     * cualquier sonido transitorio de OTRA app (una notificación
     * cualquiera, no solo una llamada) pausara MiMoo -- este mecanismo
     * NO pide foco en ningún momento, solo escucha el estado real de
     * la llamada telefónica, así que no le pasa lo mismo.
     */
    fun onPhoneStatePermissionGranted() {
        if (telephonyCallStateListener != null) {
            StreamingDebugLogger.log(appContext, "llamada: listener ya registrado")
            return
        }
        try {
            val telephonyManager = appContext.getSystemService(android.content.Context.TELEPHONY_SERVICE)
                as? android.telephony.TelephonyManager ?: return
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                val callback = object : android.telephony.TelephonyCallback(),
                    android.telephony.TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) {
                        handleTelephonyCallStateChanged(state)
                    }
                }
                telephonyManager.registerTelephonyCallback(appContext.mainExecutor, callback)
                telephonyCallStateListener = callback
            } else {
                @Suppress("DEPRECATION")
                val listener = object : android.telephony.PhoneStateListener() {
                    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                        handleTelephonyCallStateChanged(state)
                    }
                }
                @Suppress("DEPRECATION")
                telephonyManager.listen(listener, android.telephony.PhoneStateListener.LISTEN_CALL_STATE)
                telephonyCallStateListener = listener
            }
            StreamingDebugLogger.log(appContext, "llamada: listener de telefonía registrado")
        } catch (e: Exception) {
            StreamingDebugLogger.log(appContext, "llamada: FALLÓ registrar listener -- ${e.javaClass.simpleName}: ${e.message}")
            // Nunca dejar que esto rompa nada -- S046, ya no hay
            // ningún mecanismo de respaldo (el AudioFocusRequest se
            // quitó por completo): si esto falla, MiMoo simplemente
            // no pausa/reanuda para llamadas, igual que si el permiso
            // no se hubiera concedido nunca -- nunca rompe la
            // reproducción en sí.
            telephonyCallStateListener = null
        }
    }

    private fun isExternalOutput(d: android.media.AudioDeviceInfo): Boolean = when (d.type) {
        android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
        android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
        android.media.AudioDeviceInfo.TYPE_USB_DEVICE -> true
        else -> android.os.Build.VERSION.SDK_INT >= 31 && d.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
    }

    /** Salidas de audio externas (Bluetooth, cable, USB) de antes de la llamada. */
    private var outputsBeforeCall: Set<String> = emptySet()
    // S037 -- logs 2026-11-28/29: tras reanudar al colgar, algo externo (no nuestro
    // código) vuelve a pausar a los 1,2-2,5 s y la música no arranca sola.
    private var callResumeAtMs: Long = 0L

    /**
     * Identificadores de las salidas externas conectadas ahora. Los
     * Bluetooth se identifican por dirección (A2DP y SCO del mismo
     * aparato cuentan como uno: durante la llamada el audio cambia de
     * perfil).
     */
    private fun connectedExternalOutputs(): Set<String> {
        val am = appContext.getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager
            ?: return emptySet()
        val result = mutableSetOf<String>()
        for (d in am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)) {
            if (!isExternalOutput(d)) continue
            outputKey(d)?.let { result += it }
        }
        return result
    }

    /** Clave de una salida externa, la misma que usa connectedExternalOutputs(). */
    private fun outputKey(d: android.media.AudioDeviceInfo): String? = when (d.type) {
        android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bt:" + (
            if (android.os.Build.VERSION.SDK_INT >= 28) d.address else d.productName.toString()
        )
        android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
        android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
        android.media.AudioDeviceInfo.TYPE_USB_DEVICE -> "cable:${d.type}:${d.productName}"
        else -> if (android.os.Build.VERSION.SDK_INT >= 31 &&
            d.type == android.media.AudioDeviceInfo.TYPE_BLE_HEADSET
        ) "ble:${d.address}" else null
    }

    private fun handleTelephonyCallStateChanged(state: Int) {
        StreamingDebugLogger.log(
            appContext,
            "llamada: estado=$state isPlaying=${player.isPlaying} playbackState=${player.playbackState} " +
                "playWhenReady=${player.playWhenReady} pausedByCallState=$pausedByCallState",
        )
        when (state) {
            android.telephony.TelephonyManager.CALL_STATE_RINGING,
            android.telephony.TelephonyManager.CALL_STATE_OFFHOOK -> {
                // S037 -- bug real (logs 2026-11-15 20:16): con la música
                // YA parada, la llamada marcaba pausedByCallState y al
                // colgar se ponía a sonar. Ahora solo se marca (y luego se
                // reanuda) si MiMoo estaba sonando de verdad. El segundo
                // evento de la misma llamada (RINGING -> OFFHOOK) no
                // cambia nada: pausedByCallState ya vale lo que tocaba.
                if (!pausedByCallState && player.playWhenReady) {
                    outputsBeforeCall = connectedExternalOutputs()
                    StreamingDebugLogger.log(appContext, "llamada: salidas externas antes=$outputsBeforeCall")
                    pausedByCallState = true
                    player.pause()
                } else if (!pausedByCallState && !player.playWhenReady &&
                    android.os.SystemClock.elapsedRealtime() - outputDisconnectPauseAtMs <= CALL_OUTPUT_DISCONNECT_WINDOW_MS
                ) {
                    // S039 (H15) -- el coche soltó el audio por la llamada.
                    outputsBeforeCall = outputsBeforeDisconnectPause
                    outputDisconnectPauseAtMs = 0L
                    pausedByCallState = true
                    StreamingDebugLogger.log(
                        appContext,
                        "llamada: la pausa por desconexión de salida fue por la llamada -- se reanudará al " +
                            "colgar; salidas externas antes=$outputsBeforeCall",
                    )
                }
            }
            android.telephony.TelephonyManager.CALL_STATE_IDLE -> {
                if (pausedByCallState) {
                    pausedByCallState = false
                    val before = outputsBeforeCall
                    managerScope.launch {
                        // Al colgar, el audio Bluetooth tarda un instante en
                        // volver de llamada (SCO) a música (A2DP): se
                        // reconsulta una vez antes de dar el dispositivo por
                        // desconectado.
                        // Solo se bloquea si había salida externa y ya no queda
                        // ninguna (cambiar de dispositivo no cuenta).
                        // S039 (H15) -- un manos libres de coche puede tardar
                        // varios segundos en volver a música: se espera
                        // hasta 15 s, consultando cada segundo.
                        var missing = if (connectedExternalOutputs().isEmpty()) before else emptySet()
                        var waitedMs = 0L
                        while (missing.isNotEmpty() && waitedMs < CALL_OUTPUT_RETURN_WAIT_MS) {
                            kotlinx.coroutines.delay(1_000)
                            waitedMs += 1_000
                            missing = if (connectedExternalOutputs().isEmpty()) before else emptySet()
                        }
                        if (waitedMs > 0 && missing.isEmpty()) {
                            StreamingDebugLogger.log(
                                appContext,
                                "llamada: la salida externa volvió tras ${waitedMs / 1000} s",
                            )
                        }
                        kotlinx.coroutines.withContext(Dispatchers.Main) {
                            if (missing.isNotEmpty()) {
                                StreamingDebugLogger.log(
                                    appContext,
                                    "llamada: NO se reanuda -- el dispositivo de salida cambió/desconectó: $missing",
                                )
                            } else {
                                player.play()
                                callResumeAtMs = android.os.SystemClock.elapsedRealtime()
                                StreamingDebugLogger.log(
                                    appContext,
                                    "llamada: reanudado -- isPlaying=${player.isPlaying} playbackState=${player.playbackState}",
                                )
                            }
                        }
                    }
                } else {
                    StreamingDebugLogger.log(appContext, "llamada: IDLE sin pausa nuestra, no se reanuda")
                }
            }
        }
    }

    fun release() {
        managerScope.cancel()
        try {
            (appContext.getSystemService(android.content.Context.AUDIO_SERVICE) as? android.media.AudioManager)
                ?.unregisterAudioDeviceCallback(audioDeviceCallback)
        } catch (_: Exception) {
        }
        try {
            telephonyCallStateListener?.let { listener ->
                val telephonyManager = appContext.getSystemService(android.content.Context.TELEPHONY_SERVICE)
                    as? android.telephony.TelephonyManager
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S &&
                    listener is android.telephony.TelephonyCallback
                ) {
                    telephonyManager?.unregisterTelephonyCallback(listener)
                } else if (listener is android.telephony.PhoneStateListener) {
                    @Suppress("DEPRECATION")
                    telephonyManager?.listen(listener, android.telephony.PhoneStateListener.LISTEN_NONE)
                }
            }
        } catch (e: Exception) {
            // Ídem.
        }
        player.release()
    }

    // ------------------------------------------------------------
    // Persistencia de la cola (Miguel Ángel, 2026-10-18): "abro la
    // aplicación, pongo una lista, voy en el coche, paro, entro en un
    // comercio, vuelvo y otra vez tengo que poner la lista". Del log:
    // MediaSession.onCreate() de nuevo con el mismo player a las 10:21
    // y a las 11:09, y ningún onDestroy() -- el proceso muere en
    // pausa y la cola solo vivía en memoria. Ahora se guarda en disco
    // (con un pequeño retardo para no escribir en cada cambio) y se
    // restaura en pausa al arrancar el proceso.
    // ---
    // Queue persistence: the queue used to live only in memory, so a
    // process kill while paused lost it. It is now saved (debounced)
    // and restored paused on process start.
    // ------------------------------------------------------------
    private val queueStateStore = QueueStateStore(appContext)
    private var queueSaveJob: Job? = null
    private var queueRestoreDone = false

    private fun snapshotQueueForSave(): SavedQueue? {
        if (!queueRestoreDone) return null
        if (queueItems.isEmpty()) return null
        val index = player.currentMediaItemIndex.coerceIn(0, queueItems.lastIndex)
        val current = queueItems[index]
        return SavedQueue(
            items = queueItems.toList(),
            index = index,
            positionMs = if (current.isRadioStation) 0L else player.currentPosition.coerceAtLeast(0L),
            shuffle = player.shuffleModeEnabled,
            repeatMode = player.repeatMode,
        )
    }

    private fun scheduleQueueSave() {
        queueSaveJob?.cancel()
        queueSaveJob = managerScope.launch {
            kotlinx.coroutines.delay(1_500)
            val snapshot = withContext(Dispatchers.Main) { snapshotQueueForSave() }
            if (snapshot != null) {
                queueStateStore.save(snapshot)
            } else if (queueRestoreDone) {
                queueStateStore.clear()
            }
        }
    }

    /**
     * S038 -- cierre TOTAL (botón "Cerrar aplicación"). Petición de
     * Miguel Ángel: "para que cuando abra esté virgen" -- sin cola ni
     * tema. Para la búsqueda, vacía la cola (también el tema actual) y
     * borra la cola guardada en disco, para que el siguiente arranque
     * no la restaure. El cierre "a medias" (quitarla de recientes) no
     * pasa por aquí y conserva la cola como siempre.
     * ---
     * S038 -- full close: stop searching, empty the whole queue and
     * delete the saved queue so the next start is clean.
     */
    fun resetForFullClose() {
        queueSaveJob?.cancel()
        initialSearchJob?.cancel()
        topUpJob?.cancel()
        isRadioTopUpRunning = false
        manualAnchorActive = false
        player.pause()
        queueItems.clear()
        player.clearMediaItems()
        player.stop()
        queueStateStore.clear()
    }

    private fun restoreSavedQueue() {
        managerScope.launch {
            val saved = queueStateStore.load()
            withContext(Dispatchers.Main) {
                try {
                    if (saved != null && saved.items.isNotEmpty() &&
                        queueItems.isEmpty() && player.mediaItemCount == 0
                    ) {
                        queueItems.addAll(saved.items)
                        val index = saved.index.coerceIn(0, saved.items.lastIndex)
                        val resumeAt = if (saved.items[index].isRadioStation) 0L else saved.positionMs
                        player.setMediaItems(saved.items.map { toMediaItem(it) }, index, resumeAt)
                        player.shuffleModeEnabled = saved.shuffle
                        player.repeatMode = saved.repeatMode
                        player.playWhenReady = false
                        player.prepare()
                        syncStateFromPlayer()
                    }
                } catch (e: Exception) {
                    queueItems.clear()
                    player.clearMediaItems()
                } finally {
                    queueRestoreDone = true
                }
            }
        }
    }

    init {
        restoreSavedQueue()
        player.addListener(object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                scheduleQueueSave()
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                scheduleQueueSave()
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                scheduleQueueSave()
            }
        })
        managerScope.launch {
            while (true) {
                kotlinx.coroutines.delay(15_000)
                val playing = withContext(Dispatchers.Main) { player.isPlaying }
                if (playing) scheduleQueueSave()
            }
        }
    }

    private companion object {
        /**
         * S022 -- ventana, en canciones, dentro de la cual un mismo
         * artista no puede volver a sonar. Criterio literal de Miguel
         * Ángel: *"si ponemos un artista, 20 canciones, ponemos otra
         * vez, no pasa nada, pero cada diez o dos veces cada diez, si
         * ya estamos incurriendo en repetición, se hace repetitivo"*.
         * Reincidir dentro de la ventana no solo descarta el
         * candidato: agota a ese artista para el resto de la sesión.
         */
        private const val RADIO_ARTIST_WINDOW = 10

        /**
         * S027 -- ver el kdoc de `resolveYoutubeCandidate()`. Ventana
         * de años, no década fija: caso real, ancla New Wave de 1979 --
         * comparar por década ("1970") dejaba fuera casi todo, porque
         * el New Wave es un movimiento fundamentalmente de los 80. El
         * valor en sí ya NO es constante -- QUITADAS `RADIO_YEAR_WINDOW`/
         * `RADIO_YEAR_WINDOW_WIDE`, sustituidas por
         * `UiPreferencesManager.radioYearWindow` (configurable en
         * Ajustes, 5 o 10, por defecto 10). Caso real que motivó subir
         * el valor por defecto de 5 a 10: PISTONES (España, new wave,
         * 1984) tardaba más de un minuto por canción porque con ±5 casi
         * todo lo que YouTube devolvía de cada candidato quedaba fuera
         * de la ventana. `resolveFinalFallback()` la duplica sobre lo
         * que esté configurado en vez de usar un valor fijo aparte.
         */

        /**
         * S027 -- tamaño del bloque de reparto del rediseño de cuota
         * fija (ver kdoc de `radioRoundKnownCount`). Fijo a 10, "de
         * cada 10 canciones" en palabras textuales de Miguel Ángel --
         * lo configurable son los repartos DENTRO de esas 10
         * (`radioKnownQuotaPerTen`/`radioDiscoQuotaPerTen` en Ajustes),
         * no el tamaño del bloque en sí.
         */
        private const val RADIO_ROUND_SIZE = 10

        /**
         * S027 -- tope de candidatos nuevos a pedir a MusicBrainz en
         * una sola llamada a `fetchRoundCandidate()` antes de rendirse
         * y caer a la cola de desconocidos pendiente o al fallback
         * final. Evita un bucle sin fin si el ancla es genuinamente
         * imposible de servir (género+origen+década sin ningún
         * candidato real).
         */
        private const val RADIO_ROUND_MAX_ATTEMPTS = 15

        /**
         * Bug real de rendimiento (2026-08-02) -- ver el comentario de
         * `maxArtistsToProfile` en `pickDiscoCandidate()`. Perfilar
         * como mucho estos artistas de la biblioteca local antes de
         * rendirse con el cupo de disco de clásica, en vez de la
         * biblioteca entera.
         */
        private const val RADIO_CLASSICAL_DISCO_PROFILE_LIMIT = 25

        /**
         * H08 PARTE 2 (S009) -- cuántas pistas de Radio se mantienen
         * siempre por delante en la cola. Petición explícita de
         * Miguel Ángel tras probar la primera versión (una sola
         * pista): "iría añadiendo temas hasta 10 más... manteniendo
         * 10 más siempre".
         * ---
         * H08 PARTE 2 (S009) -- how many Radio tracks are always kept
         * queued ahead. Explicit request from Miguel Ángel after
         * testing the first version (a single track): "I'd keep
         * adding tracks up to 10 more... always keeping 10 more".
         */
        const val RADIO_QUEUE_SIZE = 10

        /**
         * S038 -- géneros de MusicBrainz de la familia clásica que no
         * llevan "classical" en el nombre (además vale cualquiera que
         * lo lleve: "romantic classical", "classical period"...).
         * ---
         * S038 -- classical-family genres without "classical" in name.
         */
        private val CLASSICAL_FAMILY_GENRES = setOf(
            "opera", "baroque", "renaissance", "medieval", "early music", "choral",
        )

        /**
         * H08 -- por encima de esto, un resultado de búsqueda se
         * descarta como candidato de Radio por sospecha de ser una
         * compilación, no una canción suelta. 15 min es generoso a
         * propósito, ver docstring de fetchOneRadioTrack().
         * ---
         * H08 -- above this, a search result is discarded as a Radio
         * candidate on suspicion of being a compilation, not a single
         * song. 15 min is deliberately generous, see
         * fetchOneRadioTrack()'s docstring.
         */
        const val RADIO_MAX_TRACK_SECONDS = 15 * 60

        /**
         * S024 -- tope propio para repertorio clásico.
         *
         * Los 15 minutos de [RADIO_MAX_TRACK_SECONDS] se pusieron para
         * cazar "Full Album" y "Greatest Hits" en música popular,
         * donde esa duración delata una compilación. En clásica no
         * delata nada: la 9ª de Beethoven que puso Miguel Ángel dura
         * 18:34, o sea que el propio tema del ancla no pasaba el
         * filtro, y su radio se quedaba seca en tres temas.
         *
         * Cuarenta y cinco minutos cubren movimientos, sinfonías
         * completas y conciertos, y siguen dejando fuera la ópera
         * íntegra y las recopilaciones de tres horas. Los avisos de
         * compilación del título siguen aplicando igual.
         */
        const val RADIO_MAX_CLASSICAL_SECONDS = 45 * 60

        /**
         * H08 -- palabras en el título que delatan una compilación
         * (álbum completo, mejores éxitos, playlist ajena) en vez de
         * una canción suelta. Detectado en pruebas reales (S009):
         * "Elvis Presley Greatest Hits Playlist Full Album", "The
         * Beatles - Greatest Hits Full Album", "Led Zeppelin -
         * Mothership (Full Album)". Complementa el filtro de
         * duración, no lo sustituye -- una compilación corta (p.ej.
         * un "Top 10" de 14 minutos) podría colarse solo por
         * duración.
         * ---
         * H08 -- title words that give away a compilation (full
         * album, greatest hits, someone else's playlist) instead of a
         * single song. Found in real testing (S009): "Elvis Presley
         * Greatest Hits Playlist Full Album", "The Beatles - Greatest
         * Hits Full Album", "Led Zeppelin - Mothership (Full Album)".
         * Complements the duration filter, doesn't replace it -- a
         * short compilation (e.g. a 14-minute "Top 10") could slip
         * through on duration alone.
         */
        /**
         * Recopilaciones y discos enteros. En repertorio clásico NO se
         * aplican -- ver `looksLikeNonSong()`.
         */
        /** S039 (H15) -- ver looksLikeDerivativeVersion(). Ya normalizadas (minúsculas, sin acentos). */
        /** S039 -- criba de relacionados en música: mixes y recopilatorios que no pilla COMPILATION_TITLE_HINTS. Normalizadas. */
        val RELATED_MUSIC_EXTRA_HINTS = listOf(
            "mix", "videomix", "mixes", "hits", "essential", "collection",
            "legends", "clasicos", "musica de los", "lo mejor del", "mejores canciones",
            "en vivo completo", "live full", "full show", "remix compilation",
        )
        const val RELATED_MUSIC_PREFS = "radio_relacionados"
        const val RELATED_MUSIC_HISTORY_KEY = "temas_sonados"
        const val RELATED_MUSIC_HISTORY_MAX = 300

        val DERIVATIVE_VERSION_HINTS = listOf(
            "nightcore", "slowed", "sped up", "speed up", "8d", "8d audio",
            "karaoke", "bass boosted", "daycore", "reverb",
        )

        /** S039 (H15) -- textos de error que delatan falta de red. */
        val NETWORK_ERROR_MARKERS = listOf(
            "Errno 7", "No address associated with hostname", "Errno 101",
            "Network is unreachable", "TransportError", "timed out",
            "Failed to resolve", "Unable to resolve host",
        )
        const val NETWORK_WAIT_MAX_RETRIES_WITH_CONNECTION = 3
        /** S039 (H15) -- ver miMooutCastLivePausedUntilMs. */
        const val MIMOOUTCAST_LIVE_MAX_MISSES = 40
        const val MIMOOUTCAST_LIVE_PAUSE_MS = 30 * 60_000L
        /** S039 (H15) -- pausa por desconexión de salida hasta 15 s antes de la llamada = pausa de la llamada. */
        const val CALL_OUTPUT_DISCONNECT_WINDOW_MS = 15_000L
        /** S039 (H15) -- espera máxima a que vuelva la salida externa al colgar. */
        const val CALL_OUTPUT_RETURN_WAIT_MS = 15_000L
        const val NETWORK_RETRY_DELAY_MS = 10_000L
        const val NETWORK_POLL_MS = 5_000L
        const val NETWORK_SETTLE_MS = 3_000L

        val COMPILATION_TITLE_HINTS = listOf(
            // ingles
            "full album",
            "greatest hits",
            "playlist",
            "compilation",
            "best songs of",
            "best of",
            "all songs",
            "complete works",
            "full concert",
            "megamix",
            "top 10",
            "top 20",
            "top 50",
            "top 100",
            // castellano
            "album completo",
            "disco completo",
            "grandes exitos",
            "sus mejores",
            "lo mejor de",
            "los mejores",
            "recopilacion",
            "recopilatorio",
            "concierto completo",
            "exitos",
        )

        /**
         * Contenido que directamente NO es música. Se aplica siempre,
         * también en clásica: una entrevista o un capítulo de podcast no
         * pintan nada en ninguna radio.
         */
        /**
         * Bug real reportado por Miguel Ángel (2026-08-02), con log
         * como prueba: bajo un ancla clásica (Beethoven), tras casi 20
         * minutos rechazando cada candidato real de Daniel Barenboim
         * (ver el comentario de `verifyTrackExists()`/`resolveYoutubeCandidate()`
         * sobre el problema de fondo, todavía sin arreglar), acabó
         * aceptando "5 Minutes On... Chopin - Nocturnes Op. 27 No. 2
         * (Db major) | Daniel Barenboim [subtitulado]" -- un vídeo
         * EXPLICATIVO/de análisis de la obra, no una interpretación.
         * Ninguno de los patrones existentes lo detectaba. Se añaden
         * aquí los patrones de "esto es un tutorial/análisis, no una
         * canción" -- mismo criterio que el resto de la lista.
         * ---
         * Real bug reported by Miguel Ángel (2026-08-02), with a log as
         * proof: under a classical anchor (Beethoven), after nearly 20
         * minutes rejecting every real Daniel Barenboim candidate (see
         * `verifyTrackExists()`/`resolveYoutubeCandidate()`'s comment
         * about the underlying problem, still unfixed), it ended up
         * accepting "5 Minutes On... Chopin - Nocturnes Op. 27 No. 2
         * (Db major) | Daniel Barenboim [subtitulado]" -- an
         * EXPLAINER/analysis video about the piece, not a performance.
         * None of the existing patterns caught it. Adding "this is a
         * tutorial/analysis, not a song" patterns here -- same criterion
         * as the rest of the list.
         */
        val NOT_MUSIC_TITLE_HINTS = listOf(
            "interview",
            "entrevista",
            "chapter",
            "capitulo",
            "episode",
            "episodio",
            "podcast",
            "documentary",
            "documental",
            "audiobook",
            "audiolibro",
            "full movie",
            "pelicula completa",
            "tutorial",
            "how to play",
            "como tocar",
            "cómo tocar",
            "lesson",
            "leccion",
            "lección",
            "explained",
            "explicado",
            "explicada",
            "analysis",
            "análisis",
            "breakdown",
            "masterclass",
            "reaction",
            "reacciona",
            "minutes on",
            // H15/H08, S032 -- añadidos con log real: sesión "Clásica"
            // rechazando decenas de candidatos válidos por gastar
            // tiempo comprobando contenido que nunca iba a coincidir
            // con ninguna obra catalogada -- "JOHN ZORN Composer
            // Portrait", "The Orchestral Woodwind Section: An
            // Introduction". Frecuentes en canales de clásica/jazz
            // (perfiles de compositor, vídeos educativos por
            // instrumento), no delatan una chapuza de audio como
            // "Best of"/"Full Concert" (que sí se dejan pasar en
            // clásica, ver el comentario de `looksLikeNonSong()`) --
            // esto es directamente contenido hablado/educativo, nunca
            // una obra concreta.
            "portrait",
            "retrato",
            "an introduction",
            "una introducción",
            // H15, S032 -- orden explícita y airada de Miguel Ángel:
            // *"esto es un popurrí de temas, de putos temas, y no de
            // obras completas, no de obras full. miMooutCast es para
            // poner popurrís de temas, nunca de obras completas."*
            // Un vídeo etiquetado "[Full]" en clásica normalmente
            // significa la obra ENTERA (una sinfonía de 40+ minutos,
            // no un tema suelto) -- exactamente lo contrario de lo que
            // miMooutCast tiene que servir. Palabra completa, igual
            // que el resto de la lista (nunca a trozo de texto) --
            // "Original Mix"/"Extended Mix" siguen sin verse afectados
            // por esta lista, "full" no tiene ese mismo problema de
            // ambigüedad que se descartó a propósito para "mix" (ver
            // ANNEX_H08.md, "Filtro por nombre de lo que no es una
            // canción").
            "full",
            "integral",
            "obra completa",
            "sinfonia completa",
        )

        /**
         * Candidatos distintos que se prueban en la porción de
         * exploración antes de darla por agotada (S024).
         *
         * Antes era uno implícito: se pedía un artista, se intentaba
         * resolverlo en YouTube, y si fallaba se cerraba la porción
         * entera aunque MusicBrainz hubiera devuelto diez candidatos.
         * Cuatro acota el coste -- son cuatro búsquedas de YouTube en el
         * peor caso, solo cuando los anteriores fallan.
         */
        const val UNKNOWN_CANDIDATE_ATTEMPTS = 4

        /** H15 (miMooutCast), S032 -- mismo tamaño que `UNKNOWN_PAGE_SIZE` de la Radio, ver `miMooutCastOffset`. */
        const val MIMOOUTCAST_PAGE_SIZE = 25


        /**
         * H15/H08, S032 -- tamaño del lote de `verifyTrackExists()` en
         * paralelo dentro de `resolveYoutubeCandidate()`. Ni 1 (lo de
         * antes -- secuencial, hasta 4 minutos para un candidato
         * problemático) ni 20 (todos a la vez -- MusicBrainz ya es
         * inestable de por sí con 503, saturarla con 20 peticiones
         * simultáneas por cada UNA de las tres fuentes -- 60 llamadas
         * a la vez -- lo pondría peor, no mejor). 5 es un término
         * medio razonable, sin dato que lo afine más por ahora.
         */
        const val YOUTUBE_VERIFY_BATCH_SIZE = 5
    }
}

/**
 * S039 -- marks a coroutine whose YouTube candidates must be resolved
 * right away (first miMooutCast track under the 10 s cap, on-device
 * seed builders that validate links). Without it, candidates are
 * queued lazily (`mimoo-yt://{id}`) and resolved when played.
 * ---
 * S039 -- marca una corrutina cuyos candidatos de YouTube se resuelven
 * en el acto (primer tema de miMooutCast bajo el tope de 10 s,
 * generadores de semilla en el móvil que validan enlaces). Sin ella,
 * los candidatos se encolan perezosos (`mimoo-yt://{id}`) y se
 * resuelven al sonar.
 */
internal class EagerStreamResolution :
    kotlin.coroutines.AbstractCoroutineContextElement(EagerStreamResolution) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<EagerStreamResolution>
}
