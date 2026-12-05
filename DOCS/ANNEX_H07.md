# MIMOO — ANEXO HITO 07
# Persistencia de Enlaces + Sincronización Automática + Actualizaciones In-App + Controles de Reproducción

*Vive en `DOCS/ANNEX_H07.md` — flujo NewFlow Android. Ver estado en
`DOCS/ANNEX_ROUTER.md`.*

---

## NOTA DE REDEFINICIÓN (S008, 2026-07-10)

Este anexo **sustituye por completo** el diseño abierto en S007. No es
un ajuste menor: el diagnóstico de un bug real (export/import vacíos)
destapó un problema de fondo que obliga a rehacer el planteamiento
entero del hito.

### Qué pasó

Miguel Ángel reportó que "Exportar a Drive" subía un JSON vacío
(`tracks: []`, `favoriteAlbums: []`, `playlists: []`), y por tanto
"Importar" no traía nada. Investigado con código real (no memoria):

1. `BackupRepository.buildCurrentBundle()` filtra explícitamente
   cualquier `SearchResultTrack` cuyo `youtubeId` empiece por
   `local:` (decisión de S006, ver histórico en `ANNEX_H06.md`) — son
   filas sintéticas que `LibraryReconciler` genera para archivos
   encontrados en disco sin fila en Room.
2. `LibraryReconciler.rescan()` genera esas filas sintéticas
   **solo** la primera vez que se elige la carpeta SAF (el
   comentario de cabecera de `LibraryReconciler.kt` decía "en CADA
   arranque" pero es un docstring obsoleto — el código real de
   `MainActivity.kt`, corregido el 2026-07-05, confirma que solo
   dispara en el primer picker, más el botón de refresco manual).
   Es exactamente lo que ocurre tras una reinstalación: Room vive en
   almacenamiento interno (se borra al desinstalar), la carpeta SAF
   externa no — al volver a elegirla, todo lo que había se reconstruye
   como sintético.
3. **Causa raíz real, más profunda que el filtro de S006:**
   `downloader.py`/`DownloadWorker.kt` nunca grabaron el `youtubeId`
   ni la URL de origen en ningún sitio del archivo `.opus` en sí —
   solo en la fila de Room. Confirmado leyendo `downloader.py`
   completo: no hay postprocesador de metadatos, ni `-metadata`, ni
   ningún tag con el id o la URL. El link **solo existía en Room**.
   Con varias reinstalaciones sucesivas durante H06 (migración de
   dispositivo, fix de `allowBackup`), Room se vació y el disco
   reconstruyó sintéticamente toda la biblioteca sin links reales —
   de ahí el JSON vacío al exportar.

No había backup antiguo en Drive con datos reales que rescatar
(confirmado con Miguel Ángel). La biblioteca actual del dispositivo
se da por perdida a efectos de link real; Miguel Ángel la borra él
mismo (Room + archivos) para partir de cero, fuera de esta sesión de
trabajo — no es una tarea de este modelo.

### Decisión de fondo

El link de YouTube tiene que persistir **en el propio archivo**, no
solo en Room, para que sobreviva a cualquier reinstalación. Sin eso,
ni el backup manual (H06) ni ninguna sincronización automática pueden
funcionar de verdad — es la base de todo lo demás, por eso pasa a ser
la PARTE 0 de este hito, antes que cualquier otra cosa.

Aprovechando que hay que rehacer esto, se amplía el alcance del hito
para cerrar de una vez varios pendientes que Miguel Ángel quiere
resueltos juntos, sin dilatarlo en sesiones sueltas.

---

## OBJETIVO DEL HITO (redefinido)

### PARTE 0 — Persistencia del link dentro del archivo (prerrequisito de todo lo demás)

Grabar el `youtubeId` (o la URL) como metadato embebido en cada
`.opus` en el momento de la descarga, para que el archivo lleve su
propio origen pegado encima, sobreviva o no Room a una desinstalación.
`LibraryReconciler.buildSyntheticTrack()` pasa a intentar leer ese
metadato al reconciliar un archivo huérfano; solo si no lo encuentra
(archivo de antes de este fix, o copiado a mano desde fuera de MiMoo)
recurre al hash `local:` como hasta ahora.

**Pendiente de verificar en línea (directriz §4.5 del
`MASTER_DOCUMENT.md`) antes de implementar:** qué tag de metadato
Opus/Vorbis Comment es el más robusto para guardar un campo propio
(p.ej. `MIMOO_YOUTUBE_ID` o reutilizar `COMMENT`), y qué API de
Android permite leerlo de vuelta de forma fiable
(`MediaMetadataRetriever` tiene soporte limitado a claves estándar —
puede hacer falta parsear el bloque de comentario Ogg/Vorbis a mano,
que es un formato simple, o evaluar una librería ligera). Este anexo
no fija la solución técnica exacta todavía — se decide al empezar a
codificar esta parte, con la información más actual disponible.

### PARTE 1 — Sincronización automática entre dispositivos (redefinición S008, tercera vuelta — regla de negocio completa de Miguel Ángel)

**Sustituye por completo el diseño de "espejo con diff granular"** de
la segunda vuelta de S008 (`MirrorDiff`/altas-bajas independientes),
tras un bug real reproducido con dos dispositivos: un dispositivo que
solo descargaba pistas (sin tocar favoritos/playlists, los únicos
puntos enganchados entonces) nunca avisaba a Drive de nada, así que
otro dispositivo veía esas pistas como "borradas en otro sitio" en vez
de "nunca subidas". La causa raíz era estructural, no un detalle
suelto: podía existir un estado "solo local, todavía sin subir".

**Regla de negocio (dictada por Miguel Ángel, verbatim resumido):**

1. **Ninguna mutación puede quedar sin reflejar en la nube.** Añadir o
   quitar una pista/favorito/playlist **requiere conexión de red en
   el momento**, sin excepción. Sin conexión, la acción **no se
   ejecuta en absoluto — ni siquiera en local**; se avisa y se pide
   esperar a recuperar la conexión. La app se puede seguir *usando*
   sin conexión con total normalidad (escuchar lo ya descargado,
   navegar la biblioteca) — la restricción es solo sobre *modificar*
   contenido. Con esto, un estado "solo local, sin subir" deja de
   poder existir por construcción.
2. **Cada dispositivo tiene una identidad estable** (UUID generado y
   persistido la primera vez, `DeviceIdentityManager`) y la copia de
   respaldo en Drive va envuelta con quién la subió y cuándo
   (`SyncEnvelope`, ver más abajo) — necesario para poder distinguir
   los casos 2 y 3 de abajo.
3. **Al arrancar la app**, exactamente uno de estos tres casos:
   - **No hay copia en Drive todavía** → este dispositivo la crea
     (con su identidad y la hora), sin preguntar nada.
   - **Hay copia, y la hizo ESTE MISMO dispositivo** → deberían
     coincidir. Si no coinciden, es que el disco local se
     desincronizó por su cuenta (archivos tocados a mano fuera de la
     app, etc.) — **la nube manda siempre en este caso, sin
     preguntar**: se restaura y se avisa. Nunca se pregunta cuando el
     desfase es contra la propia copia del dispositivo.
   - **Hay copia, y la hizo OTRO dispositivo** → aquí sí se pregunta
     explícitamente: *"¿se han añadido o eliminado pistas desde otro
     dispositivo?"*. Responder que sí sustituye lo local por la copia
     de Drive; responder que no sustituye la copia de Drive por lo
     local (y se sube). Tras resolver, el disco se deja exactamente
     igual que la copia ganadora.
4. **Todo-o-nada, nunca fusión parcial**: a diferencia del diseño
   anterior, aquí una de las dos copias completas sustituye siempre a
   la otra entera — reutiliza
   `BackupImportRepository.importDestructively()` (ya construido para
   H06) para el lado "la nube gana". Esto además resuelve gratis el
   problema que quedaba pendiente en la segunda vuelta (contenido de
   playlists coincidentes por nombre sin comparar): ya no hace falta
   comparar contenido, se sustituye entero.

**Distinto de Exportar/Importar (H06):** aquellos siguen siendo
manuales, a petición explícita desde Ajustes, generan un archivo nuevo
con timestamp cada vez (histórico de snapshots), y usan un
`BackupBundle` pelado. La copia de respaldo automática de H07 usa un
**archivo fijo** (`mimoo_sync_state.json`, carpeta "MiMoo Sync") que
se sobreescribe en su sitio, envuelto en un `SyncEnvelope`
(`deviceId`+`deviceLabel`+`timestamp`+`bundle`).

**Hallazgo técnico que desbloqueó el diseño (verificado en línea,
S008):** `Identity.getAuthorizationClient()` acepta un `Context`
normal, no exige una `Activity` real (confirmado contra un ejemplo
oficial de Google que lo invoca con `context` a secas) — esto permite
que `DownloadWorker`, un `CoroutineWorker` en segundo plano sin
`Activity` disponible, pueda pedir el token y empujar el cambio él
mismo. Antes se asumía que esto era imposible; no lo era.
`DriveAuthorizationHelper.requestAuthorization()` pasó de aceptar
`Activity` a aceptar `Context`.

### PARTE 2 — Actualizaciones in-app vía repositorio GitHub dedicado + PIN de acceso

**Redefinido dentro de la propia S008**, tras probar primero la vía de
EnterpriseBot (implementada, revertida en el mismo commit — ver
`ENTERPRISEBOT_ATTACHED_MILESTONE_V17.md`, NOTA DE DESVÍO pendiente al
cierre de esa sesión) y descartarla por decisión explícita de Miguel
Ángel: no quiere mezclar un proyecto personal dentro de la aplicación
cliente de EnterpriseBot.

**Diseño nuevo — dos piezas independientes:**

**A) Distribución del APK — repositorio GitHub nuevo, público, dedicado**

Un repositorio nuevo (nombre a decidir con Miguel Ángel, p.ej.
`MiMoo-Releases`), **público**, que **solo aloja los binarios
compilados vía GitHub Releases — nunca el código fuente de MiMoo**
(ese sigue exclusivamente en el repo privado actual). El propio
workflow de MiMoo (`build-and-deploy.yml`), tras compilar, publica una
Release nueva en ese repositorio con el `.apk` y un `manifest.json`
como assets. Las URLs de descarga de una Release son estables, sirven
el binario directo (sin páginas intermedias, a diferencia de Google
Drive — ver más abajo) y no necesitan servidor ni infraestructura
propia que mantener.

Se evaluó y descartó explícitamente:
- **EnterpriseBot** (diseño de la primera vuelta de S008): descartado
  por Miguel Ángel, no quiere mezclar proyectos.
- **Google Drive**: descartado tras verificación en línea (S008) —
  Drive muestra una página de aviso ("no se puede escanear en busca
  de virus") para archivos por encima de ~25 MB, un APK la supera con
  facilidad. Existen workarounds con un parámetro `confirm=` en la
  URL, pero es un comportamiento no oficial y frágil pensado para
  navegador, no para un `GET` programático limpio desde la propia app.

**Pendiente de Miguel Ángel antes de implementar esta parte:**
1. Crear el repositorio nuevo, público, vacío.
2. Crear un Personal Access Token fine-grained con acceso de escritura
   **solo** a ese repositorio nuevo (nunca al repo privado de MiMoo).
3. Añadir ese token como secret de GitHub Actions **en el repositorio
   privado de MiMoo** (el que ejecuta el workflow), con un nombre tipo
   `RELEASES_REPO_TOKEN` — el `GITHUB_TOKEN` automático de Actions
   solo tiene permisos sobre el repo donde corre, no sobre un
   repositorio distinto.

**B) PIN de acceso a la propia app**

Independiente de cómo se distribuya el APK: la app, en su primer
arranque tras instalarse (o tras cualquier reinstalación, ya que el
estado vive en `SharedPreferences`/`DataStore`, que se borra igual que
Room), muestra una pantalla de PIN de 4 dígitos que bloquea el acceso
a cualquier otra pantalla hasta introducirlo correctamente. PIN fijo
`0485`, embebido en la app (no configurable desde la UI). Texto del
campo: **"Introduce tu PIN, Silvia"**, literal, igual en ambos
dispositivos — decisión explícita de Miguel Ángel, no condicionado a
quién use el dispositivo.

**Precisión técnica importante, ya aclarada con Miguel Ángel:** esto
no bloquea la instalación del APK en sí — eso lo controla Android, no
hay forma de que código de la propia app intervenga antes de que el
sistema operativo termine de instalarla. Lo que sí hace es dejar la
app completamente inservible sin el PIN correcto desde el instante en
que se abre por primera vez, que es el efecto práctico que se busca.

### PARTE 3 — Controles de reproducción: aleatorio y cíclico

Confirmado en el código actual del reproductor (S008): no existe hoy
ningún control de `repeatMode` ni `shuffleMode`. Se añaden dos modos
independientes y combinables, sobre ExoPlayer/Media3 (soporte nativo,
no hay que reinventar nada):

- **Cíclico (repeat):** al llegar al final de la cola de reproducción
  actual, vuelve a empezar por la primera pista — `Player.REPEAT_MODE_ALL`.
- **Aleatorio (shuffle):** orden aleatorio dentro de la cola de
  reproducción actual, sin pararse nunca al terminar la cola —
  requiere `shuffleModeEnabled = true` combinado con
  `REPEAT_MODE_ALL` (shuffle solo, sin repeat, sí llega al final y se
  para; la combinación es la que da el comportamiento "no para
  nunca" que describe Miguel Ángel).
- Caso descrito explícitamente por Miguel Ángel: cíclico activado +
  cola construida progresivamente añadiendo pistas sueltas (p.ej. 200
  canciones vistas/añadidas durante la sesión) → al llegar a la
  pista 200, vuelve a la 1 y repite la cola completa en el mismo
  orden en que se añadieron.
- UI: dos controles (toggle) en la pantalla del reproductor, junto a
  play/pausa/siguiente/anterior — diseño visual a definir al
  implementar esta parte, sin bloquear el resto del hito.

---

## HOJA DE RUTA DETALLADA

### PARTE 0 — Persistencia del link

**PASO 0.1** — Actualizarse en línea (directriz §4.5) sobre la forma
más robusta de embeber y leer un campo de metadato custom en un
contenedor Ogg/Opus desde Android/Kotlin y desde yt-dlp/ffmpeg (via
Chaquopy). Cerrar la decisión técnica exacta antes de tocar código.

**PASO 0.2** — `downloader.py`/`DownloadWorker.kt`: grabar el
`youtubeId` (y, si es barato hacerlo a la vez, título/artista/álbum)
como metadato del archivo en el propio paso de conversión a Opus, sin
necesitar una segunda pasada de ffmpeg si es evitable.

**PASO 0.3** — `LibraryReconciler.buildSyntheticTrack()`: leer el
metadato embebido al reconciliar un archivo huérfano; usar el
`youtubeId` real si está presente, caer al hash `local:` solo si no
hay metadato (archivo legacy o ajeno a MiMoo).

**PASO 0.4** — Verificación funcional: descargar una pista nueva,
comprobar el metadato con una herramienta externa (p.ej. `ffprobe` si
está disponible, o inspección manual), borrar su fila de Room a mano
y forzar un refresco de Biblioteca — confirmar que recupera el
`youtubeId` real, no uno `local:`.

### PARTE 1 — Sincronización automática (tercera vuelta, regla de negocio completa)

**PASO 1.1 ✅ (S008, tercera vuelta)** — `DeviceIdentityManager`
(UUID estable por dispositivo, persistido en SharedPreferences) +
`SyncEnvelope` (`BackupDto.kt`: `deviceId`+`deviceLabel`+`timestamp`+
`bundle`) + `BackupRepository.toSyncJson()`/`fromSyncJson()`. Carpeta
fija "MiMoo Sync" + archivo fijo `mimoo_sync_state.json` en
`BackupDriveRepository` (`ensureSyncFolder()`/`findSyncFile()`/
`pushSyncState()`/`pullSyncState()`) — sin cambios respecto a la
segunda vuelta, solo que ahora el JSON que viaja es un `SyncEnvelope`,
no un `BackupBundle` pelado.

**PASO 1.2 ✅ (S008, tercera vuelta)** — `NetworkConnectivityChecker`
(`ConnectivityManager`, nuevo permiso `ACCESS_NETWORK_STATE`) +
`AutoSyncPusher.executeIfConnected(context, mutation)`, que sustituye
por completo a `pushIfAuthorized()` de la segunda vuelta: comprueba
conexión **antes** de ejecutar la mutación (si no hay, la mutación NO
se ejecuta, ni siquiera en local — `MutationOutcome.NoConnection`), y
si la hay, ejecuta la mutación y sube el estado completo como
`SyncEnvelope` con la identidad de este dispositivo.

**Hallazgo que desbloqueó el punto más difícil:** verificado en línea
que `Identity.getAuthorizationClient()` acepta `Context`, no exige
`Activity` — `DriveAuthorizationHelper.requestAuthorization()` pasó de
`Activity` a `Context`. Esto permitió enganchar también a
`DownloadWorker` (antes descartado como "imposible sin Activity").

**Enganchado, todos con el mismo patrón (`executeIfConnected` +
`MutationOutcome.NoConnection` mostrado como Snackbar/aviso):**
- `LibraryViewModel`: `toggleFavoriteAlbum()`, `deleteDownload()`,
  `deleteAlbum()`, `deleteArtist()`.
- `PlaylistsViewModel`: `createPlaylist()`, `deletePlaylist()`.
  `renamePlaylist()` sigue sin empujar a propósito — ya no importa el
  motivo original (el diff por nombre), ahora es irrelevante porque
  todo-o-nada sustituye la copia entera igualmente en el siguiente
  arranque si hay cualquier otro cambio; un renombrado solo, aislado,
  sin ningún otro cambio, seguiría sin reflejarse hasta la próxima
  mutación real -- aceptado como limitación menor, no bloqueante.
- `PlaylistDetailViewModel.removeTrack()` — **ya NO aplazado** (a
  diferencia de la segunda vuelta): con el diseño todo-o-nada ya no
  hace falta comparar contenido de playlists, así que dejó de ser un
  problema.
- `AddToPlaylistDialogViewModel.addToExistingPlaylist()`/
  `createPlaylistAndAdd()` — el diálogo ya no se cierra solo al
  pulsar; espera a que la operación aplique de verdad antes de
  cerrarse, y muestra el aviso de sin conexión dentro del propio
  diálogo si hace falta.
- `DownloadWorker` — **ya NO aplazado** (a diferencia de la segunda
  vuelta, donde se creía imposible sin `Activity`): los dos puntos
  donde se marca una pista `DONE` (descarga real completada, y el
  caso idempotente de archivo ya existente) pasan por
  `executeIfConnected(applicationContext)`; si no hay conexión justo
  en ese instante, no se compromete en Room y el `Worker` devuelve
  `Result.retry()` en vez de `Result.success()`.

**PASO 1.3 ✅ (S008, tercera vuelta)** — `AutoSyncViewModel.runSync()`
reescrito por completo con la máquina de 3 casos:
1. Sin copia en Drive → se crea (`pushAsNewEnvelope()`), sin preguntar.
2. Copia de este mismo dispositivo, no coincide → la nube gana
   siempre, sin preguntar (`importRepository.importDestructively()`,
   reutilizado tal cual de H06).
3. Copia de otro dispositivo → `AutoSyncUiState.ConflictOtherDevice`,
   espera respuesta explícita.

`BackupMirrorRepository` ya no calcula un diff granular
(`MirrorDiff` retirado por completo) — solo compara dos
`BackupBundle` completos por conjuntos de claves y devuelve un
`BundleComparison` (¿son iguales?, cuántas pistas/favoritos/playlists
tiene cada lado), usado solo para saber si hay diferencia y para el
texto del aviso.

**PASO 1.4 ✅ (S008, tercera vuelta)** — Tres `AlertDialog` en
`MainActivity.kt`, uno por caso: `ConflictOtherDevice` (pregunta
sí/no, no descartable sin responder — `onDismissRequest = {}`),
`RestoredFromCloud` (informativo, un botón "Vale"), `Done` con mensaje
opcional (solo se muestra si hay mensaje que dar; el caso 1
silencioso y el caso "idéntico, nada que hacer" no muestran nada).

**PASO 1.5** — Verificación funcional end-to-end con dos dispositivos
reales: descargar una pista suelta en uno (sin tocar favoritos ni
playlists) y confirmar que el otro la ve al siguiente arranque —
**el escenario exacto que falló en la segunda vuelta**, ahora debería
funcionar de punta a punta gracias al enganche de `DownloadWorker`.
**Pendiente por Miguel Ángel.**

**PASO 1.6 ✅ (S008, cuarta vuelta)** — Fallo real señalado por Miguel
Ángel tras probar en dos dispositivos: todo el pipeline comparaba base
de datos (local) contra base de datos (Drive), sin comprobar nunca que
el disco físico coincidiera con lo que Room decía —
`LibraryReconciler.verifyDiskState()` (nuevo, dirección que faltaba:
filas `DONE` sin archivo real → `PENDING` + reencolar) +
`rescan()` (ya existía, dirección contraria: archivo huérfano → fila
nueva) orquestados juntos en `AutoSyncViewModel.verifyDiskAndReconcile()`,
llamado en los cinco puntos de salida de una sincronización (caso 1,
copia ilegible, caso "idéntico", caso 2, y ambas resoluciones del
caso 3) — antes `rescan()` solo se disparaba al elegir la carpeta SAF
por primera vez o pulsar "Actualizar" en Biblioteca, nunca en cada
sincronización automática.

**PASO 1.7 ✅ (S008, sexta vuelta)** — Fallo real señalado por Miguel
Ángel: teniendo 29 de 43 pistas ya descargadas, confirmar "usar la
copia de Drive" (caso 3) borraba las 29 que ya tenía y las
redescargaba todas, porque reutilizaba `importDestructively()` (H06,
pensada para importación manual "sustituye todo"). Nueva
`BackupImportRepository.applyCloudWinsTargeted()`: compara por
`youtubeId`, solo borra pistas `DONE` que ya no están en la copia
ganadora y solo descarga las que faltan — las presentes en ambos
lados no se tocan ni se redescargan. Favoritos/playlists siguen con
reemplazo completo (sin archivos físicos de por medio, no tiene el
mismo problema). `importDestructively()` se mantiene intacta para su
uso original de H06 (Importar manual desde Ajustes).

### PARTE 2 — Actualizaciones in-app + PIN de acceso

**PASO 2.1** — Pendiente de Miguel Ángel: nombre y creación del
repositorio nuevo público, PAT de solo ese repo, y el secret
`RELEASES_REPO_TOKEN` en el repo privado de MiMoo (ver OBJETIVO DEL
HITO arriba, apartado A). Bloqueante para el resto de esta parte.

**PASO 2.2** — Generar el manifiesto de versión en el workflow de
MiMoo (`build-and-deploy.yml`), tras `assembleDebug`:
`{"versionCode": N, "versionName": "X.Y", "apkUrl": "..."}`, usando
`versionCode` desde `-PversionCode=${{ github.run_number }}` (ya
existe, ver `android-deploy`).

**PASO 2.3** — Publicar Release en el repositorio nuevo desde el
workflow de MiMoo (`softprops/action-gh-release` o equivalente
verificado en línea en su momento — §4.5), adjuntando `.apk` y
`manifest.json` como assets, usando `RELEASES_REPO_TOKEN` del
PASO 2.1.

**PASO 2.4** — `AppUpdateRepository` en MiMoo: `GET` al
`manifest.json` de la última Release (URL pública, sin token, sin
autenticación — el repo es público), comparar `versionCode` contra
`BuildConfig.VERSION_CODE`.

**PASO 2.5** — UI en Ajustes: "Buscar actualizaciones", muestra
versión actual vs. disponible, botón de descarga solo si Miguel Ángel
confirma. Instalación vía `FileProvider` + `Intent(ACTION_VIEW)`
(fuentes desconocidas, MiMoo no está en Google Play).

**PASO 2.6** — Verificación funcional: publicar una versión de prueba
con `versionCode` mayor, confirmar detección, descarga e instalación
correcta sobre la instalada.

**PASO 2.7 — PIN de acceso (independiente de 2.1-2.6, sin
bloqueantes, puede implementarse ya):**
- Pantalla de PIN de 4 dígitos, previa a cualquier otra pantalla de la
  app, mostrada mientras no exista un flag "desbloqueado" persistido
  (`DataStore`/`SharedPreferences`).
- PIN correcto fijo: `0485`, embebido en el código (no configurable
  desde la UI, no viaja en `DOCS/*.md` ni en ningún sitio en claro
  aparte del propio código fuente — mismo criterio que cualquier
  constante de la app).
- Texto exacto del campo: "Introduce tu PIN, Silvia" — literal, en
  los dos dispositivos.
- Comparación en tiempo constante (mismo criterio que
  `BackupRepository`/tokens del proyecto — evitar canales laterales
  de tiempo, aunque el riesgo real aquí es bajo).
- Sin límite de intentos ni bloqueo temporal salvo que Miguel Ángel lo
  pida explícitamente — no estaba en el encargo original.

### PARTE 3 — Controles de reproducción

**PASO 3.1 ✅ (S008)** — `PlayerManager.toggleRepeatMode()`/
`toggleShuffleMode()`, sobre `player.repeatMode`/
`player.shuffleModeEnabled` de ExoPlayer directamente (sin booleanos
propios mantenidos a mano) — `PlaybackState` expone
`repeatModeEnabled`/`shuffleModeEnabled`, sincronizados vía
`onRepeatModeChanged`/`onShuffleModeEnabledChanged` como única fuente
de verdad.

**PASO 3.2 ✅ (S008)** — Dos `IconButton` (Repeat/Shuffle) en
`PlayerBar.kt`, junto a anterior/reproducir-pausar/siguiente, con
tinte de color cuando están activos. De paso, "anterior"/"siguiente"
dejan de deshabilitarse en los extremos de la cola cuando el modo
cíclico está activo (antes se deshabilitaban siempre en la primera/
última pista, lo cual no tenía sentido con cíclico encendido).

**PASO 3.3** — Verificación funcional: cola larga (~200 pistas)
añadida progresivamente, cíclico activado, confirmar que al terminar
vuelve a la primera en el mismo orden; aleatorio activado (con y sin
cíclico), confirmar que no se detiene al agotar la cola cuando ambos
están activos. **Pendiente en dispositivo real por Miguel Ángel.**

---

## Ampliación S014 (2026-07-18): sincronización total (pistas, links, settings, favoritos)

Reabierto por PCH explícito de Miguel Ángel al cierre de S014 --
divergencia real reportada en S013: los favoritos (y en general
ajustes/estado) divergen entre su teléfono y su tablet tras
sincronizar vía Drive. Sin investigar todavía en S013 (se pospuso a
petición explícita); esta sección es la hoja de ruta ejecutable de la
sesión que lo retome.

**Punto de partida ya confirmado leyendo el código real esta misma
sesión (S014, antes del PCH) -- no partir de cero, no volver a
suponer:**

- `BackupBundle` (`data/backup/BackupDto.kt`) transporta exactamente
  `tracks` (con `isFavorite` por pista), `favoriteAlbums` y
  `playlists`. **No transporta absolutamente nada más** -- ni
  favoritos de emisora de radio (`FavoriteRadioStation`, entidad H09
  con su propio DAO/repositorio, `MIGRATION_9_10`), ni suscripciones a
  canal (H11, entidad nueva de esa sesión), ni ningún ajuste de la
  app.
- Ajustes/preferencias de la app viven en al menos dos sitios
  distintos, ninguno de los dos pasa por `BackupBundle`/Drive:
  `UiPreferencesManager` (`data/access/UiPreferencesManager.kt`,
  DataStore/SharedPreferences -- cristal esmerilado con/sin borde,
  etc.) y `AccessPinManager` (`data/access/AccessPinManager.kt` --
  PIN de acceso, este último probablemente NO debe sincronizarse
  entre dispositivos, decidir con Miguel Ángel).
- Conclusión de diagnóstico, sin necesidad de más lectura de código
  para arrancar: la divergencia de favoritos que reportó Miguel Ángel
  case con casi total probabilidad de **favoritos de radio**
  (`FavoriteRadioStation`, H09) o de **suscripciones de canal** (H11),
  no de favoritos de pista/álbum (esos sí viajan ya). Confirmarlo con
  Miguel Ángel al arrancar la sesión (qué tipo de favorito exactamente
  divergía) antes de asumir cuál de los dos es, aunque probablemente
  haya que arreglar ambos de todas formas.

### Hoja de ruta

## COMPLETADAS EN S015

(Detalle completo de lo construido -- réplica total de datos, tres
puntos de conectividad/push inmediato, y los dos hallazgos reales
corregidos sobre la marcha -- queda documentado paso a paso arriba, en
esta misma sección "Hoja de ruta", PASOS 1-6, todos marcados ✅.)

**PASO 1 ✅ (S015, confirmado por Miguel Ángel esta sesión):** "la
aplicación debe replicarse de un dispositivo a otro" -- alcance total,
no solo el favorito de radio o de canal aislado que motivó el reporte
original de S013. Se construye la réplica completa: pistas/favoritos/
playlists (ya existente), + favoritos de radio (H09) + suscripciones
de canal (H11) + ajustes de UI, salvo el PIN de acceso (ver PASO 4).

**PASO 2 ✅ (S015):** `BackupBundle`/`BackupDto.kt` ampliado con
`radioStations: List<FavoriteRadioStationBackupDto>`,
`channelSubscriptions: List<ChannelSubscriptionBackupDto>` y
`uiSettings: UiSettingsBackupDto` -- leídas las entidades/DAOs reales
antes de definir los DTOs (directriz §4.1). `CURRENT_VERSION` sube de
1 a 2; `BackupRepository.fromSyncJson()`/`fromJson()` ya rechazaban
versiones no reconocidas (comportamiento heredado, sin tocar) -- una
copia de Drive v1 se trata como remoto ilegible y se sobreescribe.

**PASO 3 ✅ (S015), con una decisión de diseño distinta a la prevista
en el PASO 3 original de este anexo:** en vez de diff selectivo por
clave estable (`stationuuid`/`channelId`), `applyCloudWinsTargeted()`
e `importDestructively()` reemplazan radio/canal enteros (borrar todo
+ reinsertar desde el bundle) -- mismo patrón que ya usa el propio
`applyCloudWinsTargeted()` para favoritos de álbum/playlists, cuyo
propio comentario ya justifica por qué: sin archivos físicos de por
medio, el reemplazo total es barato y no tiene el problema de
re-descarga que sí motivó el diff selectivo de pistas. Ajustes de UI:
`uiPreferencesManager.setGlassBorderEnabled()` aplicado fuera de la
transacción Room (SharedPreferences, no es una tabla).

**Hallazgo real no anticipado en el PASO 3 original, corregido en la
misma sesión:** `BackupMirrorRepository.compare()` --de la que depende
`identical` en `AutoSyncViewModel.runSync()`-- no comparaba
radio/canal/ajustes. Sin este fix, dos dispositivos que solo
divergieran ahí habrían quedado marcados `identical = true` y la
sincronización nunca habría disparado la restauración -- exactamente
el síntoma reportado en S013, reproducido de nuevo por el propio
cambio si no se corregía a la vez. `BundleComparison` gana
`local/remoteRadioCount` y `local/remoteChannelCount`.

**Segundo hallazgo real, corregido en la misma sesión:** `BackupBundle`
también lo reutiliza `ShareCodeRepository` (H10, compartir con
personas DISTINTAS). Sin corrección, cada código de compartición
("miMoo+hash") habría filtrado las emisoras favoritas, los canales
suscritos y los ajustes de interfaz de Miguel Ángel a cualquiera que
recibiera el código -- fuera del propósito de H10. Se añadió
`BackupBundle.strippedForSharing()` (privado, en
`ShareCodeRepository`) y se aplica en los 8 niveles de compartición
antes de escribir el archivo.

**PASO 4 ✅ (S015):** confirmado con Miguel Ángel que el ajuste de UI
(`glassBorderEnabled`, único que existe hoy en `UiPreferencesManager`)
sí debe replicarse; el PIN de acceso (`AccessPinManager`) se mantiene
explícitamente fuera -- credencial de dispositivo, no preferencia.

**PASO 5 -- Verificación en dispositivo real con dos dispositivos**
(teléfono + tablet de Miguel Ángel y Silvia, mismo patrón que S008):
**pendiente, sin hacer todavía -- primer punto de la hoja de ruta
cuando se retome este hito.** Marcar favorito de radio/canal y cambiar
el ajuste de cristal en uno, sincronizar, confirmar que aparece en el
otro sin duplicar ni perder lo que ya tenía.

**PASO 6 ✅ (S015, misma sesión -- Miguel Ángel exigió cerrarlo de
inmediato, "la sincronización debe ser total"):** alternar un favorito
de radio (`RadioBrowserViewModel.toggleFavorite()`) o una suscripción
de canal (`SearchViewModel.toggleChannelSubscription()`,
`ChannelsViewModel.unsubscribe()`) pasa ahora por
`AutoSyncPusher.executeIfConnected()`, mismo patrón exacto que
`LibraryViewModel.toggleFavoriteAlbum()`: sin conexión, la mutación no
se aplica en absoluto; con conexión, se aplica y se sube el estado
completo a Drive en la misma operación. Infraestructura de Snackbar/
Activity añadida en las tres pantallas que no la tenían
(`RadioBrowserScreen.kt`, `ChannelsScreen.kt`, `SearchScreen.kt`) --
`snackbarHostState` + `LaunchedEffect(uiState.syncBlockedMessage)`,
idéntico a `LibraryScreen.kt`. Sin verificación visual posible en este
entorno (sin dispositivo) -- cubierto por build verde de GitHub
Actions; verificación real queda dentro del PASO 5.

**Nota de sesión, sin relación con el código de este hito:** en el
transcurso de S015 se detectó y corrigió también una inconsistencia
visual real en H03/Biblioteca (`LibraryScreen.kt`): el toggle
lista/alfabeto de Álbumes no tenía la chapita de cristal esmerilado
que sí lleva su gemelo de Sencillos. Corregido (commit `661d7b5`,
verificado en build verde) -- no forma parte del alcance de H07, se
deja anotado aquí solo por trazabilidad de la sesión.

## COMPLETADAS EN S036 (durante la sesión de H12 EN PROGRESO -- mantenimiento transversal, sin PCH)

Sesión larga y transversal (H12 se mantuvo EN PROGRESO todo el rato --
nada de esta sesión tocó H12; se documenta aquí por indicación
explícita de Miguel Ángel al cierre: "todo lo que se ha hecho se fija
en su hito correspondiente"). Arrancó investigando una pérdida real de
~1300 pistas y evolucionó en un rediseño completo de la sincronización
automática y varios bugs reales de descarga/reproducción encontrados
por el camino. Numeración `S0XX` de los comentarios de código real
en cada commit -- referenciada aquí tal cual, sin renumerar.

**Investigación de la pérdida real de datos (S067):** confirmado con
capturas de pantalla del explorador de archivos que los archivos de
audio se habían borrado de verdad de la tarjeta SD, no solo la
referencia en Room. Causa real encontrada en
`LibraryReconciler.pruneEmptyFolders()`: comprobaba
`sub.exists() && sub.canRead()` antes de fiarse de
`sub.listFiles().isEmpty()`, pero son llamadas SAF independientes -- un
fallo puntual del proveedor podía dejar pasar las dos primeras y aun
así hacer que `listFiles()` devolviera vacío por error, no porque la
carpeta estuviera vacía de verdad. A diferencia de `verifyDiskState()`,
esta función no tenía ningún límite de "esto es sospechosamente
masivo, no toco nada". Corregido con doble comprobación real (dos
lecturas con una espera entre medias) y un tope duro de 5 carpetas
borradas por `rescan()`.

**Rediseño completo de `AutoSyncUiState`/`AutoSyncViewModel` (S068,
S079, S081):** el diseño de tres casos (S008/H07 PARTE 1 original,
donde "mismo dispositivo desincronizado" restauraba desde Drive SIN
PREGUNTAR) se sustituye por un único caso (`CountMismatch`) que
SIEMPRE pregunta, sea el mismo dispositivo o no -- el caso silencioso
era exactamente el que borró 69 temas sin avisar el 2026-09-07.
S079 restituye en el diálogo qué dispositivo hizo la última copia de
Drive (dato informativo que se había perdido al unificar). S081
corrige un bug real y grave: el guardián que evita preguntar durante
una descarga masiva en curso se saltaba la comparación con que
hubiera UNA sola pista `QUEUED`/`DOWNLOADING` (`isNotEmpty()`, no un
umbral) -- una sola fila atascada de sesiones anteriores bloqueaba la
sincronización POR COMPLETO, en ambos sentidos, para siempre. Corregido
con `ACTIVE_DOWNLOADS_SYNC_THRESHOLD = 5`.

**`AutoSyncPusher` -- nunca sobrescribir Drive sin permiso (S069,
S070, S075, S080, S082):** evolución en varios pasos hasta la regla
final, corrección de diseño explícita de Miguel Ángel: "nunca debemos
machacar la copia de Drive sin permiso, ni siquiera al añadir, eso es
un error mío de diseño". `pushCurrentState()` ahora pide confirmación
(`PushConfirmationState.PendingPushConfirm`, diálogo "¿Actualizar
Drive?") ante CUALQUIER diferencia de recuento, suba o baje -- nunca
se sobrescribe sola en ningún sentido. Se salta la comparación entera
mientras haya una descarga masiva de verdad en curso (mismo umbral que
S081). `DownloadQueueManager.cancelAllDownloads()` (S082, ampliado en
S083 para incluir también las que ya habían fallado con `ERROR`, no
solo `QUEUED`/`DOWNLOADING`) limpia las descargas en curso antes de
aplicar una copia de Drive elegida por el usuario.

**Diagnóstico manual de descargas sin archivo real (S071):** nueva
sección en Ajustes ("Diagnóstico de descargas") -- función de solo
lectura `LibraryReconciler.findTracksWithMissingFiles()` que lista con
NOMBRE (no solo un número) las pistas marcadas `DONE` sin archivo real,
con botón para volver a descargarlas todas sin tocar ninguna lista de
reproducción.

**Botón "Borrar todas" para descargas fallidas (S083):** junto a
"Reintentar todas" en la sección "Con error" de Descargas, con modal
de seguridad ("esto borrará definitivamente... no se podrá deshacer,
continuar/cancelar") antes del borrado real e irreversible.

**Bug real al (re)importar un enlace (S078):** `ImportLinkViewModel.
importSelected()` reconstruía cada `SearchResultTrack` desde cero al
importar, sin preservar `downloadStatus`/`filePath` -- si la pista ya
estaba `DONE`, el `INSERT OR REPLACE` de `cacheSearchResults()` la
dejaba en `PENDING` sin archivo (el archivo físico quedaba huérfano en
disco), y el bucle de encolado la volvía a descargar sin comprobar
nada. Corregido preservando el estado existente y saltando el
reencolado de lo que ya está `DONE` con archivo real -- reimportar el
enlace de una lista que perdió su `Playlist`/`PlaylistTrackCrossRef`
(por el borrado/reconstrucción de listas del propio S067) ya es seguro:
no vuelve a descargar nada que ya se tuviera.

**`resume()` no reanudaba tras un error de red real (S088):**
`PlayerManager.resume()` llamaba a `player.play()` a secas -- cuando
un error real de reproducción (streaming cortado por falta de
cobertura) mete al player en `Player.STATE_IDLE`, Media3 exige
`prepare()` antes de que `play()` haga nada. Corregido con
`prepare()` + `play()`, mismo patrón defensivo que ya llevaba el botón
"Siguiente" desde S010.

## Fuera de Alcance de Este Hito




- Resolución de conflictos más allá de "la copia de respaldo manda"
  en la sincronización automática — no hay fusión inteligente de
  cambios concurrentes en dos dispositivos sin conexión a la vez,
  más allá del aviso antes de borrar.
- Reetiquetado retroactivo de la biblioteca existente con metadatos —
  la biblioteca actual del dispositivo se pierde y se reconstruye
  desde cero (decisión de Miguel Ángel, S008); Parte 0 solo afecta a
  descargas hechas a partir de su implementación.
- Sincronización en segundo plano fuera de apertura de app/inicio de
  sesión (WorkManager periódico) — posible iteración futura, no parte
  de este hito.
- Actualización silenciosa/automática de la app sin confirmación
  explícita de Miguel Ángel.
- Publicación en Google Play — fuera de alcance del proyecto entero.

## COMPLETADAS EN S037 (2026-11-22/29, incidencias reales, sesión por tarea)

Todo con evidencia de logs reales subidos a Drive.

- **Drive sin cobertura** (`9445b4d`): sin conexión no se muestran diálogos de permiso ni de error (`AutoSyncViewModel.isOffline`).
- **Registros de diagnóstico** (`49fb216`, `9831471`): transiciones de cola, estado de llamadas, motivo de cada cambio de `playWhenReady` y órdenes de apps externas a la sesión.
- **Actualizaciones** (`6412462`, `6f32108`): si la última versión ya está descargada se va directo a instalar (confirmado por Miguel Ángel); «Actualizaciones» es ahora la primera sección de Ajustes.
- **Bluetooth** (`2c2c1d8`, `95f85ba`): pausar solo al quedarse sin NINGUNA salida externa, no al cambiar de dispositivo (pausa por desconexión confirmada en logs del 15/11).
- **Llamadas** (`d493ee5`): reanudar solo si MiMoo sonaba al empezar la llamada (con la música parada, 3 de 3 llamadas no la arrancaron).
- **Pausa ajena tras llamada** (`9f59482`, `9b739fb`): en 5 llamadas (24/11 18:19, 25/11 10:55, 28/11 12:00 y 16:07, 29/11 11:56) una pausa que no viene de nuestro código llega 1,2-2,5 s tras reanudar y la música queda parada (hasta 9 min). Origen NO identificado (hipótesis sin probar: auricular o coche al colgar). Mitigación: si llega una pausa en los 4 s posteriores se reanuda una vez más; y se registra el botón multimedia y el hilo de cada pausa.

## COMPLETADAS EN S038 (2026-11-29/12-02, logs reales, sesión por tarea)

- **Verificación de la pausa ajena tras colgar (build 798, logs del 30/11 al 02/12):** 20 llamadas con música sonando reanudaron bien; ninguna pausa ajena en los 4 s posteriores (cero líneas `pausa ajena`). Las dos pausas posteriores (30/11 14:19:47 y 17:46:58) son nuestras y correctas: se desconectó la última salida Bluetooth y se pausa para no sonar por el altavoz. Los botones multimedia que llegan son de `com.android.bluetooth` (126 play / 127 pausa) y coinciden con pulsaciones reales.
- **Música sonando en plena llamada** (`e617bb9`, build 799): log del 02/12 08:36. La llamada entró justo con la cola terminada (`playbackState=4`); `topUpRadioQueueIfNeeded()` añadió una pista y hacía `play()` aunque la llamada tuviera la música pausada (`estado=2 isPlaying=true` durante 14 s). Ahora, si la pausa es de la llamada, la pista nueva se deja preparada y la reanuda el colgar.
- **Dictado con M80 + TWS** (02/12, Miguel Ángel: al activar el micro la música se pasa al M80, se pausa y no vuelve): en el log de las 10:41:51 la pausa la manda `com.android.bluetooth` (keyCode 127) y no llega ninguna orden de reanudar. Registro añadido (`cba7bec`, build 803): en cada pausa y botón multimedia, modo de audio, grabaciones activas y salida de audio (`StreamingDebugLogger.audioSnapshot`). En los logs posteriores (02/12 al 05/12) no se ha vuelto a reproducir: las pausas son del botón de los TWS con salida TWS y sin micro de otra app.
- **Llamadas verificadas** (02/12 12:28, 04/12 10:13 y 17:47): pausa y reanudación correctas. 02/12 12:29: al reanudar el modo seguía en llamada (modo=2) con salida SCO; a los pocos minutos volvió a los TWS. 04/12 17:47 en el coche: llegó una pausa del Bluetooth a los 3,4 s de reanudar y la mitigación de la pausa ajena la deshizo; primera vez vista funcionando.

## Hoja de Ruta para la Siguiente Sesión que retome H07

Sustituye a las anteriores.

1. Cuando Miguel Ángel diga que se ha repetido el paso al M80 con el dictado, leer en `streaming_debug.txt` las líneas de pausa/botón de ese momento (modo, grabaciones, salida) y corregir con esa evidencia. Sin una repetición con log no se toca código.
2. Sigue pendiente la verificación con dos dispositivos reales de la sincronización (S015 PASO 5, S036): se hace cuando Miguel Ángel tenga los dos móviles a mano.
