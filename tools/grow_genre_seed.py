"""Grow the miMooutCast genre seed for genres that do not start from it.

H15, S039, roadmap point 3. For every genre whose seed serves fewer
than TARGET_SERVED tracks (same walk as `simulate_mimooutcast.py`):

1. Gemini proposes well-known, representative tracks of the genre
   (many different artists, at most two songs each).
2. MusicBrainz confirms that the recording exists for that artist
   (1.1 s between requests, retry after 2 s on 503).
3. YouTube flat search (yt-dlp, no video page) finds the video, with
   the same filters as the phone (duration, compilation/non-music
   hints, artist name in the title).
4. Gemini reviews the found videos with the same prompt as
   `ai_review_genre_seed.py` (music, right artist, right genre).

Accepted tracks are appended to `mimooutcast_seed.json`. Progress is
saved after every genre in `tools/grow_genre_seed_state.json`, so the
workflow can be relaunched and continues where it stopped.
---
Amplía la semilla de géneros de miMooutCast para los géneros que no
arrancan desde ella.

H15, S039, punto 3 de la hoja de ruta. Para cada género cuya semilla
sirve menos de TARGET_SERVED temas (el mismo recorrido que
`simulate_mimooutcast.py`):

1. Gemini propone temas conocidos y representativos del género (muchos
   artistas distintos, como mucho dos temas de cada uno).
2. MusicBrainz confirma que la grabación existe para ese artista
   (1,1 s entre peticiones, reintento a los 2 s si da 503).
3. Búsqueda plana en YouTube (yt-dlp, sin abrir la página del vídeo)
   encuentra el vídeo, con los mismos filtros que el móvil (duración,
   recopilatorios/no música, nombre del artista en el título).
4. Gemini revisa los vídeos encontrados con el mismo prompt que
   `ai_review_genre_seed.py` (música, artista correcto, género
   correcto).

Lo aceptado se añade a `mimooutcast_seed.json`. El progreso se guarda
tras cada género en `tools/grow_genre_seed_state.json`: el workflow se
puede relanzar y sigue donde lo dejó.
"""

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime
from datetime import timedelta

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import ai_review_genre_seed as review  # noqa: E402
import simulate_mimooutcast as sim  # noqa: E402
import validate_decade_hits as yt_filters  # noqa: E402

SEED_PATH = os.path.join(sim.ASSETS, "mimooutcast_seed.json")
STATE_PATH = os.path.join(sim.TOOLS, "grow_genre_seed_state.json")
LOG_PATH = os.path.join(sim.TOOLS, "grow_genre_seed.log")
REPORT_PATH = os.path.join(sim.TOOLS, "grow_genre_seed_report.md")

TARGET_SERVED = 20
PROPOSALS_PER_GENRE = 45
SEARCH_LIMIT = 6
MB_URL = "https://musicbrainz.org/ws/2/recording/"
MB_ARTIST_URL = "https://musicbrainz.org/ws/2/artist/"
MAX_PER_ARTIST = 2
MAX_ROUNDS = 3
MB_UA = "MiMoo/1.0 (https://github.com/MiguelaeTxio/MiMoo)"
MB_SPACING = 1.1

PROPOSE_PROMPT = """Eres un experto en música. Una emisora que solo pone
música del género «{genre}» necesita una lista de temas.

Propón {n} temas que cumplan todo esto:
1. Son del género «{genre}» de verdad: el artista es uno de sus
   representantes reconocidos y el tema es de ese estilo.
2. Son temas conocidos y representativos del género, de los que un
   aficionado reconocería; mejor los más conocidos.
3. Variedad: al menos {artists} artistas distintos y como mucho dos
   temas de cada artista.
4. Existen de verdad como grabación publicada. No inventes títulos.
{avoid}
Devuelve el nombre del artista tal como figura en sus discos y el
título exacto del tema."""

PROPOSE_SCHEMA = {
    "type": "ARRAY",
    "items": {
        "type": "OBJECT",
        "properties": {
            "artist": {"type": "STRING"},
            "title": {"type": "STRING"},
        },
        "required": ["artist", "title"],
    },
}

_log_file = None
_last_mb = [0.0]


def _log(line):
    """Print and persist one timestamped line.
    ---
    Imprime y guarda una línea con hora.
    """
    text = "[%s] %s" % (datetime.now().strftime("%H:%M:%S"), line)
    print(text, flush=True)
    _log_file.write(text + "\n")
    _log_file.flush()


def _log_plain(line):
    """Print and persist one line without timestamp (final summary).
    ---
    Imprime y guarda una línea sin hora (resumen final).
    """
    print(line, flush=True)
    _log_file.write(line + "\n")
    _log_file.flush()


def _gemini(api_key, model, prompt, schema, temperature):
    body = {
        "contents": [{"parts": [{"text": prompt}]}],
        "generationConfig": {
            "responseMimeType": "application/json",
            "responseSchema": schema,
            "temperature": temperature,
        },
    }
    data = json.dumps(body).encode("utf-8")
    wait = 10
    for attempt in range(1, review.MAX_RETRIES + 1):
        req = urllib.request.Request(
            review.API_URL.format(model=model), data=data,
            headers={"Content-Type": "application/json",
                     "x-goog-api-key": api_key})
        try:
            with urllib.request.urlopen(req, timeout=120) as resp:
                payload = json.loads(resp.read().decode("utf-8"))
            text = payload["candidates"][0]["content"]["parts"][0]["text"]
            return json.loads(text)
        except urllib.error.HTTPError as e:
            detail = e.read().decode("utf-8", "ignore")[:300]
            _log("  Gemini intento %d/%d: HTTP %d %s" % (
                attempt, review.MAX_RETRIES, e.code, detail))
            if e.code not in (429, 500, 502, 503, 504):
                raise
        except (urllib.error.URLError, KeyError, IndexError,
                ValueError, TimeoutError) as e:
            _log("  Gemini intento %d/%d: %s: %s" % (
                attempt, review.MAX_RETRIES, type(e).__name__, e))
        time.sleep(wait)
        wait = min(wait * 2, 120)
    return None


def propose(api_key, model, genre, existing_artists):
    """Ask Gemini for candidate tracks of one genre.
    ---
    Pide a Gemini temas candidatos de un género.
    """
    avoid = ""
    if existing_artists:
        names = ", ".join(sorted(existing_artists)[:60])
        avoid = ("5. Ya tenemos temas de estos artistas; propón otros "
                 "artistas distintos: %s.\n" % names)
    prompt = PROPOSE_PROMPT.format(
        genre=genre, n=PROPOSALS_PER_GENRE,
        artists=PROPOSALS_PER_GENRE * 2 // 3, avoid=avoid)
    out = _gemini(api_key, model, prompt, PROPOSE_SCHEMA, 0.4)
    return out or []


def _mb_get(params):
    url = MB_URL + "?" + urllib.parse.urlencode(params)
    for attempt in (1, 2):
        pause = MB_SPACING - (time.time() - _last_mb[0])
        if pause > 0:
            time.sleep(pause)
        _last_mb[0] = time.time()
        req = urllib.request.Request(url, headers={"User-Agent": MB_UA})
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                return json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            if e.code == 503 and attempt == 1:
                time.sleep(2)
                continue
            return None
        except (urllib.error.URLError, TimeoutError, ValueError):
            if attempt == 1:
                time.sleep(2)
                continue
            return None
    return None


def mb_confirms(artist, title):
    """True if MusicBrainz has that recording by that artist.

    Returns None when MusicBrainz does not answer.
    ---
    True si MusicBrainz tiene esa grabación de ese artista. None si
    MusicBrainz no responde.
    """
    query = 'recording:"%s" AND artist:"%s"' % (
        title.replace('"', ""), artist.replace('"', ""))
    data = _mb_get({"query": query, "fmt": "json", "limit": 5})
    if data is None:
        return None
    wanted = sim.tight(sim.normalize_artist_name(artist))
    for rec in data.get("recordings", []):
        if int(rec.get("score", 0)) < 85:
            continue
        for credit in rec.get("artist-credit", []):
            name = credit.get("name") or credit.get("artist", {}).get(
                "name", "")
            if sim.tight(sim.normalize_artist_name(name)) == wanted:
                return True
    return False


def mb_artist_exists(artist):
    """True if MusicBrainz knows an artist with that name.

    S039 -- MusicBrainz covers niche genres poorly (Changa Tuki: 45 of
    45 recordings not found). If the exact recording is missing, a real
    artist is enough: YouTube's artist match and Gemini's review guard
    the rest. Returns None when MusicBrainz does not answer.
    ---
    True si MusicBrainz conoce un artista con ese nombre. None si no
    responde.
    """
    data = _mb_artist_get(artist)
    if data is None:
        return None
    wanted = sim.tight(sim.normalize_artist_name(artist))
    for art in data.get("artists", []):
        if int(art.get("score", 0)) < 90:
            continue
        names = [art.get("name", "")] + [
            a.get("name", "") for a in art.get("aliases", []) or []]
        for name in names:
            if sim.tight(sim.normalize_artist_name(name)) == wanted:
                return True
    return False


def _mb_artist_get(artist):
    url = MB_ARTIST_URL + "?" + urllib.parse.urlencode({
        "query": 'artist:"%s"' % artist.replace('"', ""),
        "fmt": "json", "limit": 5})
    for attempt in (1, 2):
        pause = MB_SPACING - (time.time() - _last_mb[0])
        if pause > 0:
            time.sleep(pause)
        _last_mb[0] = time.time()
        req = urllib.request.Request(url, headers={"User-Agent": MB_UA})
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                return json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            if e.code == 503 and attempt == 1:
                time.sleep(2)
                continue
            return None
        except (urllib.error.URLError, TimeoutError, ValueError):
            if attempt == 1:
                time.sleep(2)
                continue
            return None
    return None


def youtube_find(ydl, artist, title):
    """Flat YouTube search with the phone's filters.

    Returns (video_id, video_title, error).
    ---
    Búsqueda plana en YouTube con los filtros del móvil.
    """
    query = "ytsearch%d:%s %s" % (SEARCH_LIMIT, artist, title)
    try:
        info = ydl.extract_info(query, download=False)
    except Exception as error:  # yt-dlp raises many types
        return None, None, "%s: %s" % (type(error).__name__,
                                       str(error)[:200])
    for entry in (info or {}).get("entries") or []:
        if not entry:
            continue
        vtitle = entry.get("title") or ""
        duration = entry.get("duration")
        vid = entry.get("id")
        if not vid or duration is None:
            continue
        if not 0 < duration <= yt_filters.MAX_TRACK_SECONDS:
            continue
        if yt_filters.looks_like_non_song(vtitle):
            continue
        if not yt_filters.matches_artist(artist, vtitle):
            continue
        return vid, vtitle, None
    return None, None, None


def target_genres(seed_tracks, only):
    """Genres whose seed serves fewer than TARGET_SERVED tracks.
    ---
    Géneros cuya semilla sirve menos de TARGET_SERVED temas.
    """
    assets = sim.Assets()
    by_genre = {}
    for t in seed_tracks:
        by_genre.setdefault(t["genre"].lower().strip(), []).append(
            (t["artist"], t["title"], t["youtube_id"]))
    out = []
    for genre in sorted(assets.selectable_genres()):
        if genre == "classical":
            continue
        if only and genre not in only:
            continue
        tracks = by_genre.get(genre, [])
        rejected = assets.rejected_videos.get(genre, set())
        served = sim.serve_from_linked(tracks, rejected)
        if served < TARGET_SERVED:
            out.append((genre, served))
    return out


def main():
    """Entry point.
    ---
    Punto de entrada.
    """
    global _log_file
    parser = argparse.ArgumentParser()
    parser.add_argument("--model", default="gemini-3.5-flash-lite")
    parser.add_argument("--limit", type=int, default=0,
                        help="máximo de géneros en esta ejecución")
    parser.add_argument("--genres", default="",
                        help="lista separada por comas (prueba)")
    parser.add_argument("--max-minutes", type=int, default=330)
    args = parser.parse_args()
    _log_file = open(LOG_PATH, "a", encoding="utf-8")
    review._log_file = _log_file
    api_key = os.environ.get("GEMINI_API_KEY", "")
    if not api_key:
        _log("ERROR: falta GEMINI_API_KEY.")
        return 1
    import yt_dlp
    with open(SEED_PATH, encoding="utf-8") as fh:
        seed = json.load(fh)
    try:
        with open(STATE_PATH, encoding="utf-8") as fh:
            state = json.load(fh)
    except FileNotFoundError:
        state = {"done": {}}
    only = {g.strip().lower() for g in args.genres.split(",") if g.strip()}
    # S039 -- un género ya ampliado que sigue sin llegar al objetivo
    # vuelve a entrar, hasta MAX_ROUNDS rondas.
    rounds = state.setdefault("rounds", {})
    for genre in state["done"]:
        rounds.setdefault(genre, 1)
    pending = [(g, s) for g, s in target_genres(seed["tracks"], only)
               if rounds.get(g, 0) < MAX_ROUNDS]
    if args.limit:
        pending = pending[:args.limit]
    total = len(pending)
    _log("Inicio: %d géneros por ampliar (objetivo %d temas servidos), "
         "modelo %s" % (total, TARGET_SERVED, args.model))
    ydl = yt_dlp.YoutubeDL({"quiet": True, "no_warnings": True,
                            "skip_download": True,
                            "extract_flat": "in_playlist"})
    start = datetime.now()
    deadline = start + timedelta(minutes=args.max_minutes)
    youtube_errors = 0
    for n, (genre, served_before) in enumerate(pending, start=1):
        if datetime.now() > deadline:
            _log("Tope de tiempo alcanzado: se para y se guarda.")
            break
        existing = [t for t in seed["tracks"]
                    if t["genre"].lower().strip() == genre]
        existing_ids = {t["youtube_id"] for t in existing}
        existing_artists = {t["artist"] for t in existing}
        per_artist = {}
        for t in existing:
            k = sim.tight(sim.normalize_artist_name(t["artist"]))
            per_artist[k] = per_artist.get(k, 0) + 1
        proposals = propose(api_key, args.model, genre, existing_artists)
        stats = {"propuestos": len(proposals), "mb_no": 0, "mb_caido": 0,
                 "yt_sin": 0, "yt_error": 0, "gemini_no": 0,
                 "aceptados": 0, "servidos_antes": served_before}
        found = []
        seen_keys = set()
        for p in proposals:
            artist = (p.get("artist") or "").strip()
            title = (p.get("title") or "").strip()
            if not artist or not title:
                continue
            key = sim.song_key(artist, title)
            if key in seen_keys:
                continue
            seen_keys.add(key)
            # S039 -- como mucho MAX_PER_ARTIST temas por artista y
            # género, contando lo que ya había: la ventana de 10
            # artistas tira el resto (Lento Violento: 30 de Gigi
            # D'Agostino servían 1).
            artist_key = sim.tight(sim.normalize_artist_name(artist))
            if per_artist.get(artist_key, 0) >= MAX_PER_ARTIST:
                stats["tope_artista"] = stats.get("tope_artista", 0) + 1
                continue
            confirmed = mb_confirms(artist, title)
            if confirmed is False:
                confirmed = mb_artist_exists(artist)
                if confirmed is True:
                    stats["mb_solo_artista"] = stats.get(
                        "mb_solo_artista", 0) + 1
            if confirmed is False:
                stats["mb_no"] += 1
                continue
            if confirmed is None:
                stats["mb_caido"] += 1
            vid, vtitle, error = youtube_find(ydl, artist, title)
            if error:
                stats["yt_error"] += 1
                youtube_errors += 1
                _log("  YouTube falló: %s" % error)
                continue
            if not vid or vid in existing_ids:
                stats["yt_sin"] += 1
                continue
            existing_ids.add(vid)
            per_artist[artist_key] = per_artist.get(artist_key, 0) + 1
            found.append({"genre": genre, "artist": artist,
                          "title": vtitle, "youtube_id": vid})
        verdicts = review.call_gemini(api_key, args.model, genre,
                                      found) if found else {}
        for i, track in enumerate(found, start=1):
            keep, reason = (verdicts or {}).get(i, (False, "sin veredicto"))
            if keep:
                seed["tracks"].append(track)
                stats["aceptados"] += 1
            else:
                stats["gemini_no"] += 1
        stats["ronda"] = rounds.get(genre, 0) + 1
        rounds[genre] = stats["ronda"]
        state["done"][genre] = stats
        with open(SEED_PATH, "w", encoding="utf-8") as fh:
            # Mismo formato compacto que ai_review_genre_seed.py.
            json.dump(seed, fh, ensure_ascii=False)
        with open(STATE_PATH, "w", encoding="utf-8") as fh:
            json.dump(state, fh, ensure_ascii=False, indent=1,
                      sort_keys=True)
            fh.write("\n")
        elapsed = (datetime.now() - start).total_seconds()
        eta = elapsed / n * (total - n)
        end = datetime.now() + timedelta(seconds=eta)
        _log("Progreso: %d/%d (%d%%) -- ETA %dm%02ds (fin aprox. %s) -- "
             "'%s': propuestos=%d mb_no=%d yt_sin=%d gemini_no=%d "
             "aceptados=%d" % (
                 n, total, n * 100 // total, int(eta // 60),
                 int(eta % 60), end.strftime("%H:%M:%S"), genre,
                 stats["propuestos"], stats["mb_no"], stats["yt_sin"],
                 stats["gemini_no"], stats["aceptados"]))
        if youtube_errors >= 20 and stats["aceptados"] == 0:
            _log("YouTube falla una y otra vez desde aquí: se para.")
            break
    done = state["done"]
    _log_plain("RESUMEN")
    _log_plain("  géneros ampliados en total: %d" % len(done))
    _log_plain("  temas aceptados en total: %d" % sum(
        s["aceptados"] for s in done.values()))
    _log_plain("  errores de YouTube en esta ejecución: %d" %
               youtube_errors)
    _log_file.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
