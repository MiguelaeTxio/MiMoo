#!/usr/bin/env python3
"""
Build miMooutCast's asset of videos and artists Gemini rejected.
---
Genera el asset de vídeos y artistas que Gemini rechazó para cada
género (app/src/main/assets/mimooutcast_gemini_rejected.json) a partir
de tools/ai_genre_seed_review.json.

- videos: por género, los youtube_id con keep=false.
- artists: por género, los artistas buscados cuyos enlaces fueron TODOS
  rechazados y que no aparecen en el título de ningún enlace aceptado
  del género (así no se veta a Propellerheads, que entró como
  «Propellerheads feat: Miss Shirley Bassey»).
"""

import json
from collections import defaultdict
from datetime import datetime

REVIEW_PATH = "tools/ai_genre_seed_review.json"
ASSET_PATH = "app/src/main/assets/mimooutcast_gemini_rejected.json"


def _log(msg):
    """Print a timestamped line.
    ---
    Escribe una línea con hora."""
    print("[%s] %s" % (datetime.now().strftime("%H:%M:%S"), msg),
          flush=True)


def main():
    """Entry point.
    ---
    Punto de entrada."""
    review = json.load(open(REVIEW_PATH, encoding="utf-8"))
    _log("Veredictos leídos: %d" % len(review))
    accepted = defaultdict(set)
    accepted_titles = defaultdict(list)
    rejected = defaultdict(set)
    videos = defaultdict(set)
    for key, v in review.items():
        genre, youtube_id = key.rsplit("|", 1)
        genre = genre.lower().strip()
        artist = v["artist"].lower().strip()
        if v["keep"]:
            accepted[genre].add(artist)
            accepted_titles[genre].append(v["title"].lower())
        else:
            rejected[genre].add(artist)
            videos[genre].add(youtube_id)
    artists = {}
    for genre, names in rejected.items():
        banned = sorted(
            a for a in names - accepted[genre]
            if not any(a in t for t in accepted_titles[genre])
        )
        if banned:
            artists[genre] = banned
    out = {
        "videos": {g: sorted(v) for g, v in sorted(videos.items())},
        "artists": artists,
    }
    with open(ASSET_PATH, "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, separators=(",", ":"))
    _log("Vídeos vetados: %d en %d géneros" % (
        sum(len(v) for v in videos.values()), len(videos)))
    _log("Artistas vetados: %d en %d géneros" % (
        sum(len(v) for v in artists.values()), len(artists)))


if __name__ == "__main__":
    main()
