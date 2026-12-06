"""Gemini veto for the «Conocido en España» + genre pairs.

H15, S039. Phone log of 2026-12-06 (Rock + Conocido): Jamiroquai,
Harry Styles or Eros Ramazzotti came in as Rock because "rock" is one
of their many MusicBrainz tags in the hits dictionary. With Conocido,
the genre is decided per artist tag, and Gemini never reviewed those
pairs (the S038 review only covered the genre seed). This script
reviews, for every selectable genre:

- the decade-seed videos whose artist carries that genre tag (same
  prompt as `ai_review_genre_seed.py`);
- the dictionary artists that carry that genre tag (is the genre one
  of the artist's main styles, not a loose tag?).

Verdicts go to `tools/ai_conocido_pairs_review.json` (incremental).
`--apply` merges the rejections into
`mimooutcast_gemini_rejected.json`, which the app already applies to
any anchor with a genre (`isRejectedForGenre`,
`isArtistRejectedForGenre`).
---
Veto de Gemini para los pares «Conocido en España» + género.

H15, S039. Log del móvil del 06/12 (Rock + Conocido): Jamiroquai,
Harry Styles o Eros Ramazzotti entraban como Rock porque «rock» es una
de sus muchas etiquetas de MusicBrainz en el diccionario de éxitos.
Con Conocido el género se decide por etiqueta del artista y Gemini
nunca revisó esos pares (la revisión de S038 solo cubría la semilla de
géneros). Este script revisa, para cada género elegible:

- los vídeos de la semilla de décadas cuyo artista lleva esa etiqueta
  (mismo prompt que `ai_review_genre_seed.py`);
- los artistas del diccionario que llevan esa etiqueta (¿es el género
  uno de sus estilos principales y no una etiqueta suelta?).

Los veredictos van a `tools/ai_conocido_pairs_review.json`
(incremental). `--apply` suma los rechazos a
`mimooutcast_gemini_rejected.json`, que la app ya aplica a cualquier
ancla con género (`isRejectedForGenre`, `isArtistRejectedForGenre`).
"""

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request
from collections import defaultdict
from datetime import datetime
from datetime import timedelta

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import ai_review_genre_seed as base  # noqa: E402
import simulate_mimooutcast as sim  # noqa: E402

REVIEW_PATH = os.path.join(sim.TOOLS, "ai_conocido_pairs_review.json")
LOG_PATH = os.path.join(sim.TOOLS, "ai_conocido_pairs_review.log")
REJECTED_ASSET = os.path.join(sim.ASSETS,
                              "mimooutcast_gemini_rejected.json")
BATCH_SIZE = 50

ARTIST_PROMPT = """Eres un experto en música. Una emisora solo pone
música del género «{genre}». Para cada artista tienes dos de sus temas
más conocidos.

Responde keep=true solo si «{genre}» es uno de los estilos principales
del artista: un oyente lo pondría en una emisora de «{genre}» sin que
desentone. Responde keep=false si el género es solo una etiqueta
suelta, una influencia lejana, un tema aislado de su carrera, o si el
artista es sobre todo de otro género.

Artistas:
{items}
"""

ARTIST_SCHEMA = {
    "type": "ARRAY",
    "items": {
        "type": "OBJECT",
        "properties": {
            "n": {"type": "INTEGER"},
            "keep": {"type": "BOOLEAN"},
        },
        "required": ["n", "keep"],
    },
}

_log_file = None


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


def build_pairs():
    """Video and artist pairs per selectable genre.
    ---
    Pares de vídeo y de artista por género elegible.
    """
    assets = sim.Assets()
    selectable = set(assets.selectable_genres())
    videos = defaultdict(dict)
    for artist, song, vid in assets.all_decade_seed():
        for genre in assets.genres_by_artist.get(artist.lower(), ()):
            if genre in selectable:
                videos[genre][vid] = {"artist": artist, "title": song,
                                      "youtube_id": vid}
    with open(os.path.join(sim.ASSETS, "known_hit_artists.json"),
              encoding="utf-8") as fh:
        hits = json.load(fh)
    artists = defaultdict(dict)
    for block in hits.values():
        for h in block.get("es", []) + block.get("intl", []):
            tags = h.get("genres") or [h.get("genre", "")]
            for tag in tags:
                genre = tag.lower().strip()
                if genre not in selectable:
                    continue
                entry = artists[genre].setdefault(
                    h["artist"].lower().strip(),
                    {"artist": h["artist"], "songs": []})
                if len(entry["songs"]) < 2 and h.get("song"):
                    entry["songs"].append(h["song"])
    return videos, artists


def ask_artists(api_key, model, genre, batch):
    """Ask Gemini about one batch of artists; {1-based index: keep}.
    ---
    Pregunta a Gemini por una tanda de artistas.
    """
    items = "\n".join(
        "%d. %s (temas: %s)" % (i, a["artist"], "; ".join(a["songs"]))
        for i, a in enumerate(batch, start=1))
    body = {
        "contents": [{"parts": [{"text": ARTIST_PROMPT.format(
            genre=genre, items=items)}]}],
        "generationConfig": {
            "responseMimeType": "application/json",
            "responseSchema": ARTIST_SCHEMA,
            "temperature": 0,
        },
    }
    data = json.dumps(body).encode("utf-8")
    wait = 10
    for attempt in range(1, base.MAX_RETRIES + 1):
        req = urllib.request.Request(
            base.API_URL.format(model=model), data=data,
            headers={"Content-Type": "application/json",
                     "x-goog-api-key": api_key})
        try:
            with urllib.request.urlopen(req, timeout=120) as resp:
                payload = json.loads(resp.read().decode("utf-8"))
            text = payload["candidates"][0]["content"]["parts"][0]["text"]
            return {int(v["n"]): bool(v["keep"]) for v in json.loads(text)}
        except urllib.error.HTTPError as e:
            detail = e.read().decode("utf-8", "ignore")[:300]
            _log("  intento %d/%d: HTTP %d %s" % (
                attempt, base.MAX_RETRIES, e.code, detail))
            if e.code not in (429, 500, 502, 503, 504):
                raise
        except (urllib.error.URLError, KeyError, IndexError,
                ValueError, TimeoutError) as e:
            _log("  intento %d/%d: %s: %s" % (
                attempt, base.MAX_RETRIES, type(e).__name__, e))
        time.sleep(wait)
        wait = min(wait * 2, 120)
    return None


def _save(review):
    with open(REVIEW_PATH, "w", encoding="utf-8") as fh:
        json.dump(review, fh, ensure_ascii=False, indent=0, sort_keys=True)


def review_pending(args, videos, artists, review):
    """Judge every pair without a verdict.
    ---
    Juzga todos los pares sin veredicto.
    """
    api_key = os.environ.get("GEMINI_API_KEY", "")
    if not api_key:
        _log("ERROR: falta GEMINI_API_KEY.")
        sys.exit(1)
    jobs = []
    for genre in sorted(videos):
        pending = [v for vid, v in sorted(videos[genre].items())
                   if "%s|%s" % (genre, vid) not in review["videos"]]
        for i in range(0, len(pending), BATCH_SIZE):
            jobs.append(("video", genre, pending[i:i + BATCH_SIZE]))
    for genre in sorted(artists):
        pending = [a for key, a in sorted(artists[genre].items())
                   if "%s|%s" % (genre, key) not in review["artists"]]
        for i in range(0, len(pending), BATCH_SIZE):
            jobs.append(("artist", genre, pending[i:i + BATCH_SIZE]))
    total = len(jobs)
    _log("Tandas pendientes: %d (%d pares)." % (
        total, sum(len(b) for _, _, b in jobs)))
    start = datetime.now()
    failed = 0
    for n, (kind, genre, batch) in enumerate(jobs, start=1):
        if (datetime.now() - start).total_seconds() / 60 > \
                args.max_minutes:
            _log("Tope de tiempo alcanzado; se guarda y se para.")
            break
        if kind == "video":
            verdicts = base.call_gemini(api_key, args.model, genre, batch)
            if verdicts is None:
                failed += 1
            else:
                for i, v in enumerate(batch, start=1):
                    if i in verdicts:
                        review["videos"]["%s|%s" % (
                            genre, v["youtube_id"])] = verdicts[i][0]
        else:
            verdicts = ask_artists(api_key, args.model, genre, batch)
            if verdicts is None:
                failed += 1
            else:
                for i, a in enumerate(batch, start=1):
                    if i in verdicts:
                        review["artists"]["%s|%s" % (
                            genre, a["artist"].lower().strip())] = \
                            verdicts[i]
        _save(review)
        elapsed = (datetime.now() - start).total_seconds()
        eta = elapsed / n * (total - n)
        end = datetime.now() + timedelta(seconds=eta)
        rejected = sum(1 for v in review["videos"].values() if not v) + \
            sum(1 for v in review["artists"].values() if not v)
        _log("Progreso: %d/%d (%d%%) -- ETA %dm%02ds (fin aprox. %s) -- "
             "[%s %s] rechazados=%d tandas fallidas=%d" % (
                 n, total, n * 100 // total, int(eta // 60),
                 int(eta % 60), end.strftime("%H:%M:%S"), kind, genre,
                 rejected, failed))
        time.sleep(args.pause)


def apply(review):
    """Merge the rejections into the vetoes asset.
    ---
    Suma los rechazos al asset de vetos.
    """
    with open(REJECTED_ASSET, encoding="utf-8") as fh:
        rejected = json.load(fh)
    added_v = added_a = 0
    for key, keep in review["videos"].items():
        if keep:
            continue
        genre, vid = key.split("|", 1)
        ids = rejected["videos"].setdefault(genre, [])
        if vid not in ids:
            ids.append(vid)
            added_v += 1
    for key, keep in review["artists"].items():
        if keep:
            continue
        genre, artist = key.split("|", 1)
        names = rejected["artists"].setdefault(genre, [])
        if artist not in names:
            names.append(artist)
            added_a += 1
    with open(REJECTED_ASSET, "w", encoding="utf-8") as fh:
        json.dump(rejected, fh, ensure_ascii=False)
    return added_v, added_a


def main():
    """Entry point.
    ---
    Punto de entrada.
    """
    global _log_file
    parser = argparse.ArgumentParser()
    parser.add_argument("--model", default="gemini-3.5-flash-lite")
    parser.add_argument("--apply", action="store_true")
    parser.add_argument("--pause", type=float, default=2.0)
    parser.add_argument("--max-minutes", type=float, default=330.0)
    args = parser.parse_args()
    _log_file = open(LOG_PATH, "a", encoding="utf-8")
    base._log_file = _log_file
    review = {"videos": {}, "artists": {}}
    if os.path.exists(REVIEW_PATH):
        with open(REVIEW_PATH, encoding="utf-8") as fh:
            review = json.load(fh)
    videos, artists = build_pairs()
    _log("Inicio. Pares de vídeo: %d; pares de artista: %d; ya "
         "juzgados: %d + %d." % (
             sum(len(v) for v in videos.values()),
             sum(len(a) for a in artists.values()),
             len(review["videos"]), len(review["artists"])))
    if not args.apply:
        review_pending(args, videos, artists, review)
    _log_plain("RESUMEN")
    _log_plain("  Vídeos juzgados: %d (rechazados %d)" % (
        len(review["videos"]),
        sum(1 for v in review["videos"].values() if not v)))
    _log_plain("  Artistas juzgados: %d (rechazados %d)" % (
        len(review["artists"]),
        sum(1 for v in review["artists"].values() if not v)))
    if args.apply:
        added_v, added_a = apply(review)
        _log_plain("  Vetos añadidos al asset: %d vídeos, %d artistas" %
                   (added_v, added_a))
    _log_file.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
