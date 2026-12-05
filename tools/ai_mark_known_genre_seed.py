"""Mark which genre-seed tracks are well known (Gemini Flash-Lite).

H15, S039, roadmap point 4. The genre seed only answers "is this from
the genre?" (S038 review). This second pass asks whether each track is
representative and recognisable within the genre for a listener in
Spain. Verdicts are stored per `genre|youtube_id` in
`tools/ai_genre_known_review.json` (incremental: relaunching continues
and new seed entries get judged).

Modes:
  (default)  review the pending entries with Gemini.
  --report   write `tools/ai_genre_known_report.md`, figures per genre.
  --apply    write the asset `mimooutcast_genre_known.json`
             ({genre: [youtube_id, ...]} of the known ones).
---
Marca qué temas de la semilla de géneros son conocidos (Gemini
Flash-Lite).

H15, S039, punto 4 de la hoja de ruta. La semilla de géneros solo
responde «¿es del género?» (revisión de S038). Esta segunda pasada
pregunta si cada tema es representativo y reconocible del género para
un oyente en España. Los veredictos se guardan por `genero|youtube_id`
en `tools/ai_genre_known_review.json` (incremental: relanzar sigue
donde lo dejó y juzga las entradas nuevas de la semilla).

Modos:
  (por defecto)  revisa con Gemini lo pendiente.
  --report       escribe `tools/ai_genre_known_report.md`, cifras por
                 género.
  --apply        escribe el asset `mimooutcast_genre_known.json`
                 ({género: [youtube_id, ...]} de los conocidos).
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

TOOLS = os.path.dirname(os.path.abspath(__file__))
SEED_PATH = os.path.join(os.path.dirname(TOOLS), base.SEED_PATH)
KNOWN_ASSET = os.path.join(
    os.path.dirname(TOOLS),
    "app/src/main/assets/mimooutcast_genre_known.json")
REVIEW_PATH = os.path.join(TOOLS, "ai_genre_known_review.json")
REPORT_PATH = os.path.join(TOOLS, "ai_genre_known_report.md")
LOG_PATH = os.path.join(TOOLS, "ai_genre_known_review.log")
BATCH_SIZE = 50

PROMPT = """Eres un experto en música. Una emisora de España pone música
del género «{genre}». Para cada elemento tienes el artista y el título
real del vídeo de YouTube.

Responde known=true si el tema es conocido y representativo del
género: un clásico, un éxito o un tema emblemático del género, o un
tema destacado de uno de sus artistas principales, que un oyente en
España aficionado a ese género reconocería.

Responde known=false si es un tema poco conocido, de un artista
minoritario o marginal del género, una versión o actuación poco
difundida, o si no lo reconoces.

Elementos:
{items}
"""

SCHEMA = {
    "type": "ARRAY",
    "items": {
        "type": "OBJECT",
        "properties": {
            "n": {"type": "INTEGER"},
            "known": {"type": "BOOLEAN"},
        },
        "required": ["n", "known"],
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


def ask(api_key, model, genre, batch):
    """Ask Gemini about one batch; return {1-based index: known}.
    ---
    Pregunta a Gemini por una tanda; devuelve {índice 1-based: known}.
    """
    items = "\n".join(
        "%d. artista: %s | título: %s" % (i, t["artist"], t["title"])
        for i, t in enumerate(batch, start=1))
    body = {
        "contents": [{"parts": [{"text": PROMPT.format(
            genre=genre, items=items)}]}],
        "generationConfig": {
            "responseMimeType": "application/json",
            "responseSchema": SCHEMA,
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
            return {int(v["n"]): bool(v["known"]) for v in json.loads(text)}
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


def review_pending(args, tracks, review):
    """Judge every entry without a verdict.
    ---
    Juzga todas las entradas sin veredicto.
    """
    api_key = os.environ.get("GEMINI_API_KEY", "")
    if not api_key:
        _log("ERROR: falta GEMINI_API_KEY.")
        sys.exit(1)
    by_genre = defaultdict(list)
    for t in tracks:
        if base.key_of(t) not in review:
            by_genre[t["genre"]].append(t)
    batches = []
    for genre, items in sorted(by_genre.items()):
        for i in range(0, len(items), BATCH_SIZE):
            batches.append((genre, items[i:i + BATCH_SIZE]))
    total = len(batches)
    _log("Tandas pendientes: %d (%d enlaces)." % (
        total, sum(len(b) for _, b in batches)))
    start = datetime.now()
    failed = 0
    for n, (genre, batch) in enumerate(batches, start=1):
        if (datetime.now() - start).total_seconds() / 60 > \
                args.max_minutes:
            _log("Tope de tiempo alcanzado; se guarda y se para.")
            break
        verdicts = ask(api_key, args.model, genre, batch)
        if verdicts is None:
            failed += 1
        else:
            for i, t in enumerate(batch, start=1):
                if i in verdicts:
                    review[base.key_of(t)] = verdicts[i]
            with open(REVIEW_PATH, "w", encoding="utf-8") as fh:
                json.dump(review, fh, ensure_ascii=False, indent=0,
                          sort_keys=True)
        elapsed = (datetime.now() - start).total_seconds()
        eta = elapsed / n * (total - n)
        end = datetime.now() + timedelta(seconds=eta)
        known = sum(1 for v in review.values() if v)
        _log("Progreso: %d/%d (%d%%) -- ETA %dm%02ds (fin aprox. %s) -- "
             "[%s] juzgados=%d conocidos=%d tandas fallidas=%d" % (
                 n, total, n * 100 // total, int(eta // 60),
                 int(eta % 60), end.strftime("%H:%M:%S"), genre,
                 len(review), known, failed))
        time.sleep(args.pause)


def write_report(tracks, review):
    """Figures per genre before applying.
    ---
    Cifras por género antes de aplicar.
    """
    per = defaultdict(lambda: [0, 0, 0])
    for t in tracks:
        row = per[t["genre"]]
        row[0] += 1
        verdict = review.get(base.key_of(t))
        if verdict is True:
            row[1] += 1
        elif verdict is None:
            row[2] += 1
    total = sum(r[0] for r in per.values())
    known = sum(r[1] for r in per.values())
    lines = [
        "# Criterio «conocido» en la semilla de géneros (S039, punto 4)",
        "",
        "Generado: %s. Enlaces: %d; conocidos: %d (%d%%)." % (
            datetime.now().strftime("%Y-%m-%d %H:%M"), total, known,
            known * 100 // total if total else 0),
        "",
        "| Género | Enlaces | Conocidos | % | Sin juzgar |",
        "|---|---|---|---|---|",
    ]
    for genre in sorted(per):
        n, k, pending = per[genre]
        lines.append("| %s | %d | %d | %d | %d |" % (
            genre, n, k, k * 100 // n if n else 0, pending))
    with open(REPORT_PATH, "w", encoding="utf-8") as fh:
        fh.write("\n".join(lines) + "\n")
    return total, known


def apply(tracks, review):
    """Write the asset with the known ids per genre.
    ---
    Escribe el asset con los ids conocidos por género.
    """
    out = defaultdict(list)
    for t in tracks:
        if review.get(base.key_of(t)) is True:
            out[t["genre"].lower().strip()].append(t["youtube_id"])
    with open(KNOWN_ASSET, "w", encoding="utf-8") as fh:
        json.dump({g: sorted(set(ids)) for g, ids in sorted(out.items())},
                  fh, ensure_ascii=False)
    return sum(len(set(v)) for v in out.values())


def main():
    """Entry point.
    ---
    Punto de entrada.
    """
    global _log_file
    parser = argparse.ArgumentParser()
    parser.add_argument("--model", default="gemini-3.5-flash-lite")
    parser.add_argument("--report", action="store_true")
    parser.add_argument("--apply", action="store_true")
    parser.add_argument("--pause", type=float, default=2.0)
    parser.add_argument("--max-minutes", type=float, default=330.0)
    args = parser.parse_args()
    _log_file = open(LOG_PATH, "a", encoding="utf-8")
    base._log_file = _log_file
    with open(SEED_PATH, encoding="utf-8") as fh:
        tracks = json.load(fh)["tracks"]
    review = {}
    if os.path.exists(REVIEW_PATH):
        with open(REVIEW_PATH, encoding="utf-8") as fh:
            review = json.load(fh)
    _log("Inicio. Semilla: %d enlaces; ya juzgados: %d." % (
        len(tracks), len(review)))
    if not args.report and not args.apply:
        review_pending(args, tracks, review)
    total, known = write_report(tracks, review)
    _log_plain("RESUMEN")
    _log_plain("  Enlaces en la semilla: %d" % total)
    _log_plain("  Juzgados: %d" % sum(
        1 for t in tracks if base.key_of(t) in review))
    _log_plain("  Conocidos: %d" % known)
    if args.apply:
        _log_plain("  Asset escrito: %d enlaces conocidos" %
                   apply(tracks, review))
    _log_file.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
