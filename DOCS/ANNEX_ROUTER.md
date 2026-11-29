# MIMOO — ENRUTADOR DE ANEXOS

*Vive en `DOCS/ANNEX_ROUTER.md`. Editar y commitear como cualquier otro
archivo del proyecto, vía `newflow-android-edit`.*

---

## 1. Función

**Modelo de trabajo vigente desde 2026-11-29, decisión de Miguel Ángel:
sesiones por tarea, no por hito.** Ya no hay un hito «EN PROGRESO» ni
«PAUSADO»: todos los hitos están abiertos y cada sesión trabaja en una
tarea (y sus tareas relacionadas), que puede caer en uno o varios
hitos. Varias sesiones pueden estar abiertas a la vez (las antiguas
«invasoras»).

Este archivo es ahora:

1. **El índice de hitos** (tabla de abajo): qué anexo corresponde a
   cada hito. `DOCS/MASTER_DOCUMENT.md` sigue siendo la descripción de
   cada hito.
2. **El puntero a las sesiones abiertas:** las sesiones abiertas son las
   bitácoras de `DOCS/SESSION/BITACORAS/` (una por sesión, ver su
   `README.md`). La carpeta es la «bitácora general»: no hay un archivo
   compartido que editen todas, para que dos sesiones a la vez no
   choquen en git.

Al arrancar, cada sesión clasifica su tarea en el hito que le toca; cada
tarea relacionada que surja, en el suyo (existente o nuevo, ver sección
5), aunque sea distinto del de la tarea inicial.

---

## 2. Tabla de Enrutamiento

| Hito | Título resumido | Anexo |
|---|---|---|
| H01 | Buscar y Escuchar: Streaming de Audio bajo Demanda | `DOCS/ANNEX_H01.md` |
| H02 | Descarga a Local: yt-dlp + Opus + Queue | `DOCS/ANNEX_H02.md` |
| H03 | Biblioteca Local: Reproducción Offline, CRUD, Favoritos y Carátulas | `DOCS/ANNEX_H03.md` |
| H04 | Listas de Reproducción Locales | `DOCS/ANNEX_H04.md` |
| H05 | Búsqueda de Álbumes Completos vía MusicBrainz | `DOCS/ANNEX_H05.md` |
| H06 | Exportar/Importar Repositorio de Música vía Google Drive | `DOCS/ANNEX_H06.md` |
| H07 | Persistencia de Enlaces + Sincronización Automática + Actualizaciones In-App + Controles de Reproducción | `DOCS/ANNEX_H07.md` |
| H08 | Búsqueda de Listas de Reproducción + Música Relacionada ("Radio") | `DOCS/ANNEX_H08.md` |
| H09 | Radios Online del Mundo por Género/Tema/Década (Radio-Browser.info) | `DOCS/ANNEX_H09.md` |
| H10 | Hash de Compartición de Contenido | `DOCS/ANNEX_H10.md` |
| H11 | Canales — Suscripciones y Descarga Automática | `DOCS/ANNEX_H11.md` |
| H12 | Directorio de Música (Artista/Álbum/Canción) + Favoritos sin Descarga | `DOCS/ANNEX_H12.md` |
| H13 | UX del Reproductor (ExoPlayer) — Estado Visual de Controles | `DOCS/ANNEX_H13.md` |
| H14 | Almacenamiento de la Biblioteca — Carpeta Configurable y Traslado | `DOCS/ANNEX_H14.md` |
| H15 | miMooutCast — Radio de Ancla a la Carta (Géneros/Décadas) | `DOCS/ANNEX_H15.md` |
| H16 | Lista Negra ("No me gusta") de Artistas y Temas | `DOCS/ANNEX_H16.md` |
| H17 | Karaoke & Lyrics | `DOCS/ANNEX_H17.md` |
| H18 | Play y Ordenación de Listas de Items | `DOCS/ANNEX_H18.md` |
| H19 | Resolución de Problemas (incidencias reales en dispositivo) | `DOCS/ANNEX_H19.md` |

---

## 3. Histórico del modelo anterior (hito EN PROGRESO, hasta S037)

- **2026-08-17** — PCH explícito de Miguel Ángel a mitad de sesión:
  **H18 pasa a PAUSADO** (sin incidencia nueva propia -- toda la
  sesión desde su apertura en S032 se fue en una cascada de
  incidencias reales sobre el generador de base de datos de H15,
  documentada entera en `DOCS/ANNEX_H15.md` puntos 51-56; H18 no
  recibió trabajo de implementación, su hoja de ruta de diseño queda
  intacta, sin tocar). **H12 (Directorio de Música + Favoritos sin
  Descarga) abierto EN PROGRESO** -- dos fallos reales reportados por
  Miguel Ángel sobre lo que S018 dio por construido: cita textual,
  *\"tenemos un problema en el explorador, lo primero es que carece de
  campo búsqueda para buscar en musicbrainz, por otro lado cuando
  añado favoritos, tanto artistas como álbumes, no persisten\"*. Sin
  diagnóstico todavía -- ver `DOCS/ANNEX_H12.md`, hoja de ruta nueva a
  ejecutar leyendo primero el código real (`ExplorerScreen` o
  equivalente, pantalla de búsqueda unificada, `FavoriteArtist`/
  `FavoriteAlbumRepository`) antes de suponer la causa.

  De paso, orden explícita de Miguel Ángel para la propia sesión:
  esperar a que termine el recorrido en curso del generador de
  miMooutCast (iba por 358 de 581 géneros al cierre de esta sesión,
  ritmo de varios días, confirmado como normal por él mismo) antes de
  la siguiente pasada sobre H15 -- sin fecha ni alcance definidos
  todavía, *\"ya te explicaré\"*.

- **2026-08-07 (arranque de S032)** — PCH explícito de Miguel Ángel al
  inicio de sesión, tras corregir un malentendido de S031: la petición
  de producto que quedó "sin triar, a decidir contigo" en
  `RESUMPTION_POINT.md` (botón de play en filas de Favoritos +
  ordenación transversal de listas) era el punto de arranque de S032,
  no algo secundario. **H17 (Karaoke & Lyrics) pasa a PAUSADO** -- sin
  incidencia nueva, diseño y construcción cerrados en S031, hoja de
  ruta intacta (solo verificación en dispositivo pendiente, ver
  `DOCS/ANNEX_H17.md`). **H18 (Play y Ordenación de Listas de Items)
  abierto EN PROGRESO** -- hito nuevo, alcance confirmado por Miguel
  Ángel: (1) botón de play en las filas de item de Favoritos
  (artistas, álbumes, sencillos, listas) y (2) ordenación
  (alfabética/orden de adición, ascendente y descendente) en todas las
  listas de items de la app. Sin diseño técnico cerrado todavía -- ver
  `DOCS/ANNEX_H18.md`, cinco puntos de diseño abiertos a cerrar con
  Miguel Ángel al empezar la siguiente sesión, antes de escribir código
  (mismo patrón ya usado en H08/H12/H15/H16). De paso, se corrige un
  hueco de documentación heredado de S030: H17 nunca se había añadido
  a la tabla de hitos de `DOCS/MASTER_DOCUMENT.md` (solo vivía en este
  enrutador) -- añadido junto con H18 en el mismo commit, sin tocar
  ninguna hoja de ruta.

- **2026-08-06 (S030, segundo PCH de la sesión)** — PCH explícito de
  Miguel Ángel: **H15 (miMooutCast) pasa a PAUSADO** -- construido
  entero (ancla manual, tres secciones Géneros/Décadas/Origen,
  subgéneros, loop de apertura, log de diagnóstico propio, y un bug
  real de pérdida de ancla a mitad de sesión corregido tras prueba en
  dispositivo real, ver `DOCS/ANNEX_H15.md` sección "COMPLETADAS EN
  S030") -- Miguel Ángel lo está probando y "parece que va bien".
  **H17 (Karaoke & Lyrics) abierto EN PROGRESO** -- hito nuevo, cita
  textual: *"vamos a pasar a crear un hito nuevo, Karaoke & Lyrics:
  consistirá en añadir una entrada en la sidebar para buscar y leer
  letras de canciones y una entrada en el menú de tres puntos del
  ExoPlayer que abrirá una ventana encima o debajo del mismo donde
  visualizar el karaoke del tema que se está ejecutando si se dispone
  de letras."* Sin diseño cerrado todavía -- ver
  `DOCS/ANNEX_H17.md`, puntos de diseño abiertos a cerrar con Miguel
  Ángel al empezar la siguiente sesión, antes de escribir código
  (mismo patrón ya usado en H08/H12/H15).

- **2026-08-06 (S030)** — PCH explícito de Miguel Ángel a mitad de
  sesión, tras una discusión de proceso sobre por qué el cierre de
  S029 no dejó constancia clara de que la siguiente sesión debía
  empezar por H15: **H16 pasa a PAUSADO** (los cinco puntos de código
  de su hoja de ruta quedan completos y en build verde -- CRUD, filtro
  en las tres cascadas de Radio, filtro en Popurrí, botón+diálogo del
  ExoPlayer, acción en el Explorador -- pendiente solo de verificación
  en dispositivo real, ver `DOCS/ANNEX_H16.md` sección "COMPLETADAS EN
  S030"), **H15 (miMooutCast) abierto EN PROGRESO** -- a petición
  explícita de Miguel Ángel, cita textual: *"vamos a preparar un hito
  nuevo para la siguiente sesión, nuestro propio ShoutCast:
  miMooutCast, en esta vista vamos a usar la radio que hemos montado
  eligiendo el ancla a la carta: con dos secciones, géneros y décadas
  -- ahora pondremos música eligiendo entre los géneros o entre las
  décadas que existen en MusicBrainz... Tenemos que cuidar la UX con
  las chapitas de cristal esmerilado tal como ya está funcionando en
  la app y que sea muy intuitivo. La siguiente sesión debe empezar con
  este nuevo hito."* Su hoja de ruta (`DOCS/ANNEX_H15.md`) ya quedó
  cerrada en tres de sus cuatro puntos de alcance en S029 y no se
  toca -- coincide exactamente con lo que Miguel Ángel acaba de
  describir.

- **2026-08-05 (S029)** — PCH explícito de Miguel Ángel a mitad de
  sesión (CASO D, hito nuevo): H15 pasa a PAUSADO (sesión de diseño
  sin código -- se cerraron tres de los cuatro puntos de alcance
  abiertos: origen/país sí se pide con la misma organización de
  4 grupos que la Radio, interacción de "una dimensión elegida, el
  resto libre", catálogo de géneros con lista fija; queda solo el
  rango de décadas por cerrar, ver `DOCS/ANNEX_H15.md` sección
  "COMPLETADAS EN S029"), **H16 abierto EN PROGRESO** -- hito nuevo
  (Lista Negra / "No me gusta" de artistas y temas), a petición
  explícita de Miguel Ángel surgida durante la propia sesión: botón
  en el ExoPlayer que pregunta artista o tema, exclusión GLOBAL de
  cualquier sesión de Radio y de cualquier popurrí de Favoritos
  (incluido lo ya descargado), también añadible desde el Explorador,
  con vista CRUD de gestión con entrada propia en el menú lateral. No
  encajaba en H15 (ancla a mano) ni en H08 en solitario (toca también
  ExoPlayer y Explorador) -- mismo criterio que abrió H14. Ver
  `DOCS/ANNEX_H16.md`.

- **2026-08-04 (cierre de S028)** — PCH explícito de Miguel Ángel al
  cierre de sesión: H08 pasa a PAUSADO (sesión larga -- 31 commits --
  que cubrió entero el punto 1 de su hoja de ruta, Favoritos, más una
  cascada de bugs reales de Radio/Favoritos encontrados en dispositivo,
  ver `DOCS/ANNEX_H08.md` sección "COMPLETADAS EN S028"; su hoja de
  ruta pendiente queda intacta, sin tocar), **H15 abierto EN
  PROGRESO** -- hito nuevo (miMooutCast: ancla de Radio elegida a mano
  por género/década de MusicBrainz en vez de derivada de una pista
  sonando, reutilizando el motor de H08), a petición explícita de
  Miguel Ángel: *"vamos a preparar un hito nuevo para la siguiente
  sesión, nuestro propio ShoutCast: miMooutCast... eligiendo el ancla
  a la carta: con dos secciones, géneros y décadas."* Alcance
  deliberadamente abierto en dos puntos (origen/país sí o no, y la
  interacción exacta entre las dos secciones) -- ver
  `DOCS/ANNEX_H15.md`.

- **2026-07-29** — PCH formal explícito de Miguel Ángel al arranque de
  S026, resolviendo la incidencia de proceso dejada abierta en
  `RESUMPTION_POINT.md` al cierre de S025 (sesión extenuada por
  tokens, cerrada sin PCH formal pese a que casi todo el trabajo real
  fue sobre H08): **H13 pasa a PAUSADO, H08 pasa a EN PROGRESO**. Sin
  incidencia nueva en H13 (su hoja de ruta queda intacta, sin tocar).
  Miguel Ángel señala además que el cierre de S025 no es fiable al
  cien por cien por el mismo motivo (extenuación de tokens) y pide
  verificar contra el código real, no contra las notas de cierre, el
  punto central que quedó documentado como resuelto en
  `DOCS/ANNEX_H08.md` (S025): que `suggestRelatedArtist()` consulte la
  base de datos local de anclaje antes que MusicBrainz en vivo. Según
  Miguel Ángel, en la práctica la Radio sigue consultando MusicBrainz
  para todo (ejemplo dado: un tema de Led Zeppelin deriva a rock
  sinfónico en vez de hard rock/rock arena) — la sesión arranca
  verificando esto sobre el código antes de dar nada por bueno.

- **2026-07-28** — PCH explícito de Miguel Ángel al cierre de S024:
  H08 pasa a PAUSADO, H13 pasa a EN PROGRESO. No hay incidencia: el
  objetivo que abrió S023 y S024 (que la Radio no se agote) queda
  cumplido y medido — mediana de 44 candidatos en el bloque español
  frente a un objetivo de ~15, y 5% de entradas con menos de 5. Miguel
  Ángel decide dedicar la siguiente sesión a UX del reproductor:
  *"comenzamos la sesión siguiente con UX, hay varias cosas que
  comprobar, como el funcionamiento de los botones y el aspecto de
  algunos ítems. En el ExoPlayer, descargar no funciona, por ejemplo.
  Hay que repasar todos los botones a ver cómo está el código."* La
  hoja de ruta de `ANNEX_H13.md` queda reescrita con ese encargo.

- **2026-07-15** — Enrutador creado (migración desde el marcador que
  antes vivía en la tabla de `MASTER_DOCUMENT.md`, instrucción de
  Miguel Ángel). H09 se mantiene EN PROGRESO sin interrupción; H10 se
  abre PAUSADO en la misma sesión (planteamiento inicial recibido,
  sin hoja de ruta ejecutable todavía).
- **2026-07-15 (misma sesión S011)** — H11 abierto PAUSADO: Canales
  (suscripciones + descarga automática tipo podcast), a petición
  explícita de Miguel Ángel al aclarar qué significaba "Canal" en los
  niveles 9-10 de H10. H09 se mantiene EN PROGRESO.
- **2026-07-18** — PCH explícito de Miguel Ángel al arranque de
  sesión: H09 pasa a PAUSADO (sin incidencia nueva, simplemente se
  cierra el foco de esta sesión), H08 pasa a EN PROGRESO (fallo real
  reportado en dispositivo sobre la Ampliación S011: filtro
  país+género+década no está evitando que temas en español deriven a
  sugerencias en inglés — ver `DOCS/ANNEX_H08.md`).
- **2026-07-18 (cierre de S014, misma fecha)** — PCH explícito de
  Miguel Ángel al cierre de sesión: H08 pasa a PAUSADO (el rediseño
  cerrado en S013 quedó construido y compilando en S014, pendiente
  solo de verificación en dispositivo real -- ver `DOCS/ANNEX_H08.md`
  sección "COMPLETADAS EN S014"), H07 pasa a EN PROGRESO --
  divergencia real de favoritos/ajustes entre dispositivos tras
  sincronizar (reportada por Miguel Ángel en S013, ver
  `DOCS/ANNEX_H07.md`).
- **2026-07-18 (cierre de S015, misma fecha)** — PCH explícito de
  Miguel Ángel al cierre de sesión: H07 pasa a PAUSADO (réplica total
  construida en S015 -- datos, tres puntos de conectividad/push
  inmediato, verificación en dispositivo pendiente, ver
  `DOCS/ANNEX_H07.md`), H08 pasa a EN PROGRESO -- Miguel Ángel pide
  explícitamente los porcentajes del cupo 80/10/10 configurables en
  Ajustes, punto ya anticipado y con hoja de ruta ejecutable en
  `DOCS/ANNEX_H08.md` ("Hoja de Ruta para la Siguiente Sesión que
  retome H08", punto 3).
- **2026-07-19 (cierre de S016, misma fecha)** — PCH explícito de
  Miguel Ángel al cierre de sesión: H08 pasa a PAUSADO (bloque de
  trabajo real de esta sesión -- fix de década, eliminación de
  "classical" en todo el flujo, cascada género+década también en
  disco, historial entre sesiones, ampliación del diccionario en tres
  pasadas -- construido y compilando en verde, pendiente de
  verificación en dispositivo real, ver `DOCS/ANNEX_H08.md` secciones
  "S016"), **H12 abierto EN PROGRESO** -- hito nuevo (Directorio de
  Música + Favoritos sin descarga), a petición explícita de Miguel
  Ángel al pedir un menú de tres puntos en el reproductor para ver
  álbum/artista del tema que suena, ampliado en la propia conversación
  a un directorio completo navegable vía MusicBrainz -- ver
  `DOCS/ANNEX_H12.md`. Miguel Ángel decidió explícitamente que la
  sesión que retome H12 sea de **diseño puro, sin tocar código**
  (mismo patrón que S013 para H08).
- **2026-07-19 (cierre de S018, misma fecha)** — PCH explícito de
  Miguel Ángel al cierre de sesión: H12 pasa a PAUSADO (hoja de ruta
  completa de S017 construida entera en S018 -- entidades+migración,
  normalizeArtistName(), ArtistScreen/AlbumScreen/SongScreen+NavGraph,
  desambiguación, búsqueda unificada, botones Reproducir/Descargar,
  menú del reproductor -- más el rediseño de Explorador y dos fixes
  reales confirmados en dispositivo por Miguel Ángel durante la
  sesión: normalización de puntuación en SearchNormalizer y cruce con
  lo descargado por posición de pista en vez de por youtubeId recién
  emparejado, ver `DOCS/ANNEX_H12.md`), **H13 abierto EN PROGRESO** --
  hito nuevo (UX del Reproductor / ExoPlayer, estado visual de
  controles ON/OFF), a petición explícita de Miguel Ángel: "chapitas,
  opciones de cíclicos y aleatorio deben verse cuando están activos,
  etc." -- ver `DOCS/ANNEX_H13.md`.
- **2026-07-25 (S020)** — PCH explícito de Miguel Ángel: H13 pasa a
  PAUSADO (el "etc." quedó cerrado y construido en esta misma sesión
  -- cristal esmerilado en todos los botones del reproductor y en el
  bloque de metadatos, chapita encendida para aleatorio/cíclico,
  compilando en verde, pendiente solo de verificación visual en
  dispositivo, ver `DOCS/ANNEX_H13.md` sección "COMPLETADAS EN
  S020"), **H08 pasa a EN PROGRESO** -- petición textual:
  *"la radio está funcionando realmente mal, mezclando décadas y
  géneros y orígenes resultando en un poutpourri de temas sin sentido
  alguno"*, con dos logs reales entregados como evidencia. Diagnóstico
  completo sobre código real y hoja de ruta cerrada y ejecutable en
  `DOCS/ANNEX_H08.md`, sección "S020".
- **2026-07-25 (cierre de S021, misma fecha)** — PCH explícito de
  Miguel Ángel al cierre de sesión: H08 pasa a PAUSADO (hoja de ruta
  de S020 cumplida entera -- auditoría del diccionario, cierre de las
  cuatro fugas de década que soltaba el código, ampliación de 286 a
  751 entradas y verificación en línea de cinco entradas falsas; no
  queda trabajo de implementación pendiente, solo verificación en
  dispositivo, ver `DOCS/ANNEX_H08.md` sección "COMPLETADAS EN S021"),
  **H14 abierto EN PROGRESO** -- hito nuevo (Almacenamiento de la
  Biblioteca), construido en esta misma sesión a petición explícita de
  Miguel Ángel: poder cambiar desde Ajustes la carpeta donde vive el
  audio, incluida una tarjeta externa, llevándose todas las canciones
  sin perder favoritos, listas ni canales. Recogía una petición que
  venía registrada sin hito desde S020. Instrucción textual de Miguel
  Ángel para este PCH: *"anota las implementaciones en los hitos
  correspondientes, si el movimiento no encaja en ninguno, creas a tal
  efecto"* -- no encajaba (H06 es respaldo en Drive, H07 es
  sincronización entre dispositivos; ninguno gobierna dónde vive el
  audio local), así que se creó `DOCS/ANNEX_H14.md`. Dejó a elección
  del modelo cuál de los dos quedaba EN PROGRESO: se elige H14 por ser
  lo más reciente y lo menos verificado, y porque H08 ya no tiene
  trabajo de implementación pendiente. Si la escucha de la Radio en
  dispositivo revela algo, H08 vuelve con un PCH trivial.

- **2026-07-26** — PCH al cierre de S022, petición explícita de Miguel
  Ángel ("Ok `PCH` y comenzamos con ese bloque en la siguiente
  sesión"): **H08 pasa a EN PROGRESO**, H14 pasa a PAUSADO.

  La sesión arrancó en H14 (verificación en dispositivo del traslado a
  tarjeta externa) y derivó a H08 al aparecer fallos graves de Radio
  con música española. Ambos hitos recibieron trabajo y ambos quedan
  anotados en su anexo.

  El bloque que abre la siguiente sesión está en `DOCS/ANNEX_H08.md`,
  sección "Hoja de Ruta para la Siguiente Sesión que retome H08":
  enriquecer el diccionario local para que cada entrada lleve su
  CONJUNTO de géneros en vez de uno solo, más las dos decisiones de
  criterio musical que quedaron sin resolver.

  H14 se pausa con su verificación en dispositivo hecha y con seis
  fallos reales corregidos, pero con la reconciliación posterior al
  traslado y el traslado en segundo plano todavía abiertos — ver
  `DOCS/ANNEX_H14.md`.

---

## 4. Protocolo de Enrutamiento (desde 2026-11-29)

1. La sesión arranca con la tarea que Miguel Ángel indica; no se
   pregunta por dónde empezar.
2. El modelo clasifica la tarea en su hito (tabla de la sección 2) y lo
   declara en la bitácora de la sesión y en el PAH.
3. Cada tarea relacionada que surja va a su propio hito, aunque no sea
   el de la tarea inicial. Se anota en la tabla de tareas de la
   bitácora.
4. Al cerrar, `COMPLETADAS EN S{N}` en el anexo de cada hito tocado
   (cada sesión escribe solo su entrada; hoja de ruta solo en lo
   trabajado).

---

## 5. Hito nuevo

Si una tarea no encaja en ningún hito, el modelo crea el hito nuevo sin
preguntar y sin PCH: hace `git pull` antes (por si otra sesión usó el
número), crea `DOCS/ANNEX_H{nn}.md`, añade la fila a la tabla de la
sección 2 y a la tabla de `DOCS/MASTER_DOCUMENT.md`, y lo anota en la
bitácora.

---

## 6. Nota sobre H12

H12 (Directorio de Música + Favoritos sin Descarga) fue el último hito
marcado EN PROGRESO en el modelo anterior (desde 2026-08-17). Se
mantiene como un hito más del índice, sin marcador especial; su hoja de
ruta sigue en `DOCS/ANNEX_H12.md`.
