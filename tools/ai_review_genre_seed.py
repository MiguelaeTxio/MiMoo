#!/usr/bin/env python3
"""
Review miMooutCast's genre seed with Gemini, in batches.
---
Revisa la semilla de géneros de miMooutCast con Gemini, por tandas.

Motivación (H15, S038). La semilla (app/src/main/assets/
mimooutcast_seed.json, 22.220 enlaces de 536 géneros) se construyó
emparejando el NOMBRE de un artista etiquetado en MusicBrainz con el
vídeo de YouTube que lo nombraba. Log real del 04/12 (Big Beat): entre
temas correctos aparecían una receta («How to make Harissa»), una
partida de OutRun de Sega Saturn, un vídeo de recomendaciones, homónimos
(WALK THE MOON «Shut Up and Dance») y grupos de otros géneros. Decisión
de Miguel Ángel: revisar la semilla con Gemini.

Qué hace: para cada género, manda a Gemini tandas de enlaces (artista y
título del vídeo) y le pregunta si cada uno es una grabación musical de
un artista de ese género. Guarda cada veredicto en
tools/ai_genre_seed_review.json según avanza (se puede relanzar y
continúa donde lo dejó). Con --apply, reescribe la semilla quitando los
enlaces rechazados; sin --apply, no la toca.

Pantalla y archivo propio a la vez (tools/ai_genre_seed_review.log),
con progreso, ETA y hora de fin estimada en cada línea de progreso.
"""

import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request
from collections import defaultdict
from datetime import datetime, timedelta

SEED_PATH = "app/src/main/assets/mimooutcast_seed.json"
REVIEW_PATH = "tools/ai_genre_seed_review.json"
LOG_PATH = "tools/ai_genre_seed_review.log"
API_URL = (
    "https://generativelanguage.googleapis.com/v1beta/models/"
    "{model}:generateContent"
)
BATCH_SIZE = 50
MAX_RETRIES = 6

PROMPT = """Eres un experto en música. Revisa enlaces de YouTube de una
emisora que solo pone música del género «{genre}».

Para cada elemento tienes el artista que se buscó y el título real del
vídeo. Responde keep=true solo si se cumplen las tres cosas:
1. El vídeo es una grabación musical (una canción, un tema, un
   videoclip o audio oficial, una actuación). No lo es una receta, una
   partida de videojuego, una reseña, una entrevista, un tutorial o una
   recopilación de «discos para conocer».
2. El vídeo es de ese artista, no de otro que se llama igual o de una
   canción que se titula como el artista.
3. El artista pertenece de verdad al género «{genre}» (es uno de sus
   estilos principales), no un artista de otro género.

Ante la duda razonable sobre un artista poco conocido cuyo vídeo sí es
música y cuyo nombre aparece en el título, keep=true. Da un motivo
breve en castellano solo cuando keep=false.

Elementos:
{items}
"""

SCHEMA = {
    "type": "ARRAY",
    "items": {
        "type": "OBJECT",
        "properties": {
            "n": {"type": "INTEGER"},
            "keep": {"type": "BOOLEAN"},
            "reason": {"type": "STRING"},
        },
        "required": ["n", "keep"],
    },
}

_log_file = None


def _log(msg):
    """Print and append a timestamped line.
    ---
    Escribe en pantalla y en el log propio, con hora."""
    line = "[%s] %s" % (datetime.now().strftime("%H:%M:%S"), msg)
    print(line, flush=True)
    _log_file.write(line + "\n")
    _log_file.flush()


def _log_plain(msg):
    """Print and append without timestamp (final summary).
    ---
    Igual que _log() pero sin hora, para el resumen final."""
    print(msg, flush=True)
    _log_file.write(msg + "\n")
    _log_file.flush()


def key_of(track):
    """Unique key of a seed entry.
    ---
    Clave única de una entrada de la semilla."""
    return "%s|%s" % (track["genre"], track["youtube_id"])


def call_gemini(api_key, model, genre, batch):
    """Ask Gemini about one batch; return {index: (keep, reason)}.
    ---
    Pregunta a Gemini por una tanda; devuelve {índice: (keep, motivo)}.
    Los índices son 1-based, como los ve el prompt."""
    items = "\n".join(
        "%d. artista: %s | título: %s" % (i + 1, t["artist"], t["title"])
        for i, t in enumerate(batch)
    )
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
    for attempt in range(1, MAX_RETRIES + 1):
        req = urllib.request.Request(
            API_URL.format(model=model),
            data=data,
            headers={
                "Content-Type": "application/json",
                "x-goog-api-key": api_key,
            },
        )
        try:
            with urllib.request.urlopen(req, timeout=120) as resp:
                payload = json.loads(resp.read().decode("utf-8"))
            text = payload["candidates"][0]["content"]["parts"][0]["text"]
            verdicts = json.loads(text)
            out = {}
            for v in verdicts:
                out[int(v["n"])] = (bool(v["keep"]), v.get("reason", ""))
            return out
        except urllib.error.HTTPError as e:
            detail = e.read().decode("utf-8", "ignore")[:300]
            _log("  intento %d/%d: HTTP %d %s" % (
                attempt, MAX_RETRIES, e.code, detail))
            if e.code not in (429, 500, 502, 503, 504):
                raise
        except (urllib.error.URLError, KeyError, IndexError,
                ValueError, TimeoutError) as e:
            _log("  intento %d/%d: %s: %s" % (
                attempt, MAX_RETRIES, type(e).__name__, e))
        time.sleep(wait)
        wait = min(wait * 2, 120)
    return None


def main():
    """Entry point.
    ---
    Punto de entrada."""
    global _log_file
    parser = argparse.ArgumentParser()
    parser.add_argument("--model", default="gemini-3.5-flash-lite")
    parser.add_argument(
        "--compare", type=int, default=0,
        help="N tandas de enlaces YA revisados: compara con el veredicto "
             "guardado sin tocarlo (prueba de un modelo nuevo)")
    parser.add_argument("--apply", action="store_true")
    parser.add_argument("--pause", type=float, default=4.0,
                        help="segundos entre llamadas")
    parser.add_argument("--max-minutes", type=float, default=330.0)
    args = parser.parse_args()

    _log_file = open(LOG_PATH, "a", encoding="utf-8")
    _log("Inicio. Modelo=%s apply=%s" % (args.model, args.apply))

    seed = json.load(open(SEED_PATH, encoding="utf-8"))
    tracks = seed["tracks"]
    review = {}
    if os.path.exists(REVIEW_PATH):
        review = json.load(open(REVIEW_PATH, encoding="utf-8"))
    _log("Semilla: %d enlaces. Ya revisados: %d." % (
        len(tracks), len(review)))

    if args.compare:
        # S038 -- prueba de Flash-Lite (decisión de Miguel Ángel): se
        # repasan N tandas ya revisadas por gemini-3.6-flash y se cuenta
        # en cuántos enlaces coinciden. No se guarda ningún veredicto.
        # ---
        # S038 -- compare a new model against stored verdicts.
        api_key = os.environ.get("GEMINI_API_KEY", "")
        if not api_key:
            _log("ERROR: falta GEMINI_API_KEY.")
            sys.exit(1)
        by_genre = defaultdict(list)
        for t in tracks:
            if key_of(t) in review:
                by_genre[t["genre"]].append(t)
        genres = sorted(by_genre)[:args.compare]
        same = differ = 0
        for idx, genre in enumerate(genres):
            batch = by_genre[genre][:BATCH_SIZE]
            verdicts = call_gemini(api_key, args.model, genre, batch)
            if verdicts is None:
                _log("Tanda %d/%d (%s): sin respuesta." % (
                    idx + 1, len(genres), genre))
                continue
            for i, t in enumerate(batch):
                new_keep = verdicts.get(i + 1, (None, ""))[0]
                old = review[key_of(t)]
                if new_keep is None:
                    continue
                if new_keep == old["keep"]:
                    same += 1
                else:
                    differ += 1
                    _log("  DISTINTO [%s] %s -- %s -- antes=%s ahora=%s %s"
                         % (genre, t["artist"], t["title"], old["keep"],
                            new_keep, verdicts[i + 1][1]))
            _log("Comparación %d/%d (%s): coinciden=%d distintos=%d" % (
                idx + 1, len(genres), genre, same, differ))
            time.sleep(args.pause)
        total = same + differ
        _log_plain("COMPARACIÓN %s contra el veredicto guardado" %
                   args.model)
        _log_plain("  Enlaces comparados: %d" % total)
        _log_plain("  Coinciden: %d (%d%%)" % (
            same, 100 * same // total if total else 0))
        _log_plain("  Distintos: %d" % differ)
        _log_file.close()
        return

    if not args.apply:
        api_key = os.environ.get("GEMINI_API_KEY", "")
        if not api_key:
            _log("ERROR: falta GEMINI_API_KEY.")
            sys.exit(1)
        by_genre = defaultdict(list)
        for t in tracks:
            if key_of(t) not in review:
                by_genre[t["genre"]].append(t)
        batches = []
        for genre, items in by_genre.items():
            for i in range(0, len(items), BATCH_SIZE):
                batches.append((genre, items[i:i + BATCH_SIZE]))
        total = len(batches)
        _log("Tandas pendientes: %d (de %d enlaces)." % (
            total, sum(len(b) for _, b in batches)))

        start = datetime.now()
        done = 0
        failed = 0
        for idx, (genre, batch) in enumerate(batches):
            elapsed_min = (datetime.now() - start).total_seconds() / 60
            if elapsed_min > args.max_minutes:
                _log("Tope de tiempo alcanzado; se guarda y se para.")
                break
            verdicts = call_gemini(api_key, args.model, genre, batch)
            if verdicts is None:
                failed += 1
                _log("Tanda %d/%d (%s): sin respuesta, se deja para "
                     "la próxima ejecución." % (idx + 1, total, genre))
            else:
                rejected = 0
                for i, t in enumerate(batch):
                    keep, reason = verdicts.get(i + 1, (None, ""))
                    if keep is None:
                        continue
                    review[key_of(t)] = {
                        "keep": keep,
                        "reason": reason,
                        "artist": t["artist"],
                        "title": t["title"],
                    }
                    if not keep:
                        rejected += 1
                        _log("  fuera [%s] %s -- %s -- %s" % (
                            genre, t["artist"], t["title"], reason))
                with open(REVIEW_PATH, "w", encoding="utf-8") as f:
                    json.dump(review, f, ensure_ascii=False, indent=1)
            done += 1
            elapsed = (datetime.now() - start).total_seconds()
            eta = elapsed / done * (total - done) if done else 0
            fin = (datetime.now() + timedelta(seconds=eta))
            kept = sum(1 for v in review.values() if v["keep"])
            _log("Progreso: %d/%d (%d%%) -- ETA %dm%02ds (fin aprox. "
                 "%s) -- [%s] revisados=%d conservados=%d fallidas=%d" % (
                     done, total, 100 * done // total if total else 100,
                     int(eta // 60), int(eta % 60),
                     fin.strftime("%H:%M:%S"), genre, len(review), kept,
                     failed))
            time.sleep(args.pause)
    else:
        missing = [t for t in tracks if key_of(t) not in review]
        if missing:
            _log("ERROR: %d enlaces sin revisar; no se aplica." %
                 len(missing))
            sys.exit(1)
        kept_tracks = [t for t in tracks if review[key_of(t)]["keep"]]
        seed["tracks"] = kept_tracks
        with open(SEED_PATH, "w", encoding="utf-8") as f:
            json.dump(seed, f, ensure_ascii=False)
        _log("Aplicado: %d de %d enlaces conservados." % (
            len(kept_tracks), len(tracks)))

    kept = sum(1 for v in review.values() if v["keep"])
    _log_plain("RESUMEN")
    _log_plain("  Enlaces en la semilla: %d" % len(tracks))
    _log_plain("  Revisados: %d" % len(review))
    _log_plain("  Conservados: %d" % kept)
    _log_plain("  Rechazados: %d" % (len(review) - kept))
    _log_file.close()


if __name__ == "__main__":
    main()
