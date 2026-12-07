"""Simulate the miMooutCast cascade for every anchor, off the phone.

Ports, from `PlayerManager.startRadioFromManualAnchor()` and
`fetchSimpleManualCandidate()` (S039), the order in which candidates are
taken for each anchor (every selectable genre, every decade, every
origin; with and without "Conocido en España"), using only the assets
bundled in the APK. No network: it counts how many tracks each anchor
can serve from sources that already carry a validated YouTube link
(they start under the 10 s cap) before the cascade falls into sources
that need a live search (MusicBrainz and/or YouTube search), or into a
dead end.

Rules applied exactly as on the phone: never repeat a song in the
session (`songKey`), never repeat an artist within the last 10 tracks
(a skipped seed entry is consumed, as on the phone), Gemini vetoes per
genre, genre seed capped at 100 shuffled entries.

Outputs `tools/mimooutcast_sim_report.json` and
`tools/mimooutcast_sim_report.md`.
---
Simula la cascada de miMooutCast para todas las anclas, fuera del móvil.

Porta, desde `PlayerManager.startRadioFromManualAnchor()` y
`fetchSimpleManualCandidate()` (S039), el orden en que se toman los
candidatos de cada ancla (cada género elegible, cada década, cada
origen; con y sin «Conocido en España»), usando solo los assets que van
en el APK. Sin red: cuenta cuántos temas puede servir cada ancla desde
fuentes que ya traen enlace de YouTube validado (arrancan bajo el tope
de 10 s) antes de que la cascada caiga en fuentes que necesitan
búsqueda en vivo (MusicBrainz y/o búsqueda en YouTube), o en un
callejón sin salida.

Reglas aplicadas igual que en el móvil: nunca repetir tema en la sesión
(`songKey`), nunca repetir artista en los últimos 10 temas (una entrada
de semilla descartada se consume, como en el móvil), vetos de Gemini
por género, semilla de género limitada a 100 entradas barajadas.

Escribe `tools/mimooutcast_sim_report.json` y
`tools/mimooutcast_sim_report.md`.
"""

import argparse
import json
import os
import random
import re
import statistics
import sys
import unicodedata
from datetime import datetime
from datetime import timedelta

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ASSETS = os.path.join(ROOT, "app", "src", "main", "assets")
TOOLS = os.path.join(ROOT, "tools")
LOG_PATH = os.path.join(TOOLS, "simulate_mimooutcast.log")

# Same catalogue as MimooutcastCatalog.kt.
ROOT_GENRES = [
    ("Rock", "rock"), ("Pop", "pop"), ("Hip Hop", "hip hop"),
    ("Electrónica", "electronic"), ("Jazz", "jazz"), ("Blues", "blues"),
    ("Clásica", "classical"), ("Folk", "folk"), ("Metal", "metal"),
    ("Punk", "punk"), ("Reggae", "reggae"), ("Soul", "soul"),
    ("Funk", "funk"), ("Country", "country"), ("Flamenco", "flamenco"),
    ("Latina", "latin"), ("R&B", "r&b"), ("Disco", "disco"),
    ("Rock indie", "indie rock"), ("Post-punk", "post-punk"),
    ("Reggaetón", "reggaeton"), ("Salsa", "salsa"), ("House", "house"),
    ("Techno", "techno"), ("EDM", "edm"),
]
DECADES = [1950, 1960, 1970, 1980, 1990, 2000, 2010, 2020]
ORIGINS = ["HISPANOAMERICA", "ANGLOSAJONA", "EUROPEA", "MUNDIAL"]
ORIGIN_LABEL = {
    "HISPANOAMERICA": "Hispanoamérica", "ANGLOSAJONA": "Anglosajona",
    "EUROPEA": "Europea", "MUNDIAL": "Mundial",
}

# Same as GenreTree.BARREN_GENRES.
BARREN = {
    "arabesk rap", "bagad", "baguala", "balani show", "budots",
    "bérite club", "doble paso", "falak", "fijiri", "genge",
    "graphical sound", "hipco", "indo jazz", "isa", "jersey sound",
    "kréyol djaz", "ländlermusik", "miejski folk", "mulatós",
    "neo-bop", "nepali lok geet", "ori deck", "paramaribop",
    "pop kreatif", "pop minang", "rabbit song", "rock urbano mexicano",
    "rom kbach", "samba rap", "scrumpy and western", "seguidilla",
    "stornello", "sufi rock", "sutartinės", "sweet jazz", "tajaraste",
    "tonada asturiana", "trikitixa", "waulking song", "wong shadow",
    "xuc",
}

HISPANO = {
    "ES", "MX", "AR", "CO", "PR", "DO", "PE", "CL", "VE", "EC", "UY",
    "PY", "BO", "CR", "PA", "GT", "HN", "SV", "NI", "CU",
}
ANGLO = {"GB", "US", "AU", "IE", "NZ", "CA"}
EURO = {
    "PT", "BR", "FR", "DE", "IT", "NL", "BE", "SE", "NO", "DK", "FI",
    "CH", "AT", "PL", "GR", "RU", "IS", "HU", "CZ", "SK", "RO", "BG",
    "HR", "SI", "EE", "LV", "LT", "UA", "RS", "AL", "MK", "MT", "CY",
    "LU", "MC", "AD", "SM", "VA", "BA", "ME", "XK",
}

ARTIST_WINDOW = 10
GENRE_SEED_CAP = 100
TRACKS_PER_HOUR = 15
WEAK_THRESHOLD = 20

STRONG_DECORATION = {
    "hq", "hd", "uhd", "4k", "8k", "1080p", "720p", "hifi", "full",
    "video", "videoclip", "clip", "audio", "oficial", "official",
    "officiel", "remastered", "remasterizado", "remasterizada",
    "remaster", "karaoke", "instrumental", "cover", "live", "directo",
    "vivo", "lyrics", "lyric", "subtitulado", "subtitulos",
}
FILLER_WORDS = {
    "alta", "calidad", "sonido", "musica", "music", "version",
    "original", "originale", "letra", "letras", "concierto", "con",
    "en", "el", "la", "los", "las", "y", "de", "del", "al",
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


# --- SearchNormalizer port -------------------------------------------


def normalize(raw):
    """Port of SearchNormalizer.normalize().
    ---
    Port de SearchNormalizer.normalize().
    """
    text = unicodedata.normalize("NFD", raw.strip().lower())
    text = "".join(c for c in text if not unicodedata.category(c)
                   .startswith("M"))
    text = "".join(
        c for c in text
        if unicodedata.category(c).startswith("L")
        or unicodedata.category(c) == "Nd" or c.isspace()
    )
    return re.sub(r"\s+", " ", text).strip()


def reorder_comma_name(name):
    """Port of SearchNormalizer.reorderCommaName().
    ---
    Port de SearchNormalizer.reorderCommaName().
    """
    parts = name.split(",")
    if len(parts) != 2:
        return name
    surname, forename = parts[0].strip(), parts[1].strip()
    if not surname or not forename:
        return name
    lower = forename.lower()
    if lower.startswith("the "):
        return name
    if "&" in forename or " and " in lower:
        return name
    if len([w for w in forename.split(" ") if w.strip()]) > 3:
        return name
    return "%s %s" % (forename, surname)


def normalize_artist_name(artist):
    """Port of SearchNormalizer.normalizeArtistName().
    ---
    Port de SearchNormalizer.normalizeArtistName().
    """
    trimmed = reorder_comma_name(artist.strip()).strip()
    if trimmed.lower().startswith("the "):
        trimmed = trimmed[4:]
    return normalize(trimmed)


def tight(value):
    """Port of SearchNormalizer.tight().
    ---
    Port de SearchNormalizer.tight().
    """
    return value.replace(" ", "")


def _only_decoration(segment):
    words = [w for w in normalize(segment).split(" ") if w]
    return bool(words) and all(
        w in STRONG_DECORATION or w in FILLER_WORDS for w in words)


def song_title_key(title, artist=None):
    """Port of SearchNormalizer.songTitleKey().
    ---
    Port de SearchNormalizer.songTitleKey().
    """
    no_brackets = re.sub(r"\([^()]*\)", " ", title)
    no_brackets = re.sub(r"\[[^\[\]]*\]", " ", no_brackets)
    parts = [p.strip() for p in re.split(" - | – | — ", no_brackets)]
    parts = [p for p in parts if p]
    artist_key = tight(normalize_artist_name(artist)) if artist else ""
    if artist_key:
        if len(parts) > 1 and \
                tight(normalize_artist_name(parts[0])) == artist_key:
            parts.pop(0)
        if len(parts) > 1 and \
                tight(normalize_artist_name(parts[-1])) == artist_key:
            parts.pop()
    while len(parts) > 1 and _only_decoration(parts[-1]):
        parts.pop()
    skeleton = re.sub(r"\b(19|20)\d{2}\b", " ", " ".join(parts))
    words = [w for w in normalize(skeleton).split(" ") if w]
    while len(words) > 1 and words[-1] in STRONG_DECORATION:
        words.pop()
    key = "".join(words)
    return key or tight(normalize(title))


def song_key(artist, song):
    """Port of KnownHitsRepository.songKey().
    ---
    Port de KnownHitsRepository.songKey().
    """
    return "%s|%s" % (tight(normalize_artist_name(artist or "")),
                      song_title_key(song or "", artist))


def origin_of(country):
    """Port of OriginGroup.of().
    ---
    Port de OriginGroup.of().
    """
    c = (country or "").strip().upper()
    if not c:
        return None
    if c in HISPANO:
        return "HISPANOAMERICA"
    if c in ANGLO:
        return "ANGLOSAJONA"
    if c in EURO:
        return "EUROPEA"
    return "MUNDIAL"


# --- Assets ----------------------------------------------------------


def _load(name):
    with open(os.path.join(ASSETS, name), encoding="utf-8") as fh:
        return json.load(fh)


class Assets:
    """The bundled data the cascade reads.
    ---
    Los datos empaquetados que lee la cascada.
    """

    def __init__(self):
        seed = _load("mimooutcast_seed.json")
        self.genre_seed = {}
        for t in seed.get("tracks", []):
            g = t["genre"].lower().strip()
            self.genre_seed.setdefault(g, []).append(
                (t["artist"], t["title"], t["youtube_id"]))
        decade = _load("mimooutcast_decade_seed.json")
        self.decade_seed = {}
        for key, tracks in decade.items():
            if key.isdigit():
                self.decade_seed[int(key)] = [
                    (t["artist"], t["song"], t["youtube_id"])
                    for t in tracks.values()]
        self.classical = [
            (w["artist"], w["title"], w["youtube_id"])
            for w in _load("classical_validated_links.json")]
        rejected = _load("mimooutcast_gemini_rejected.json")
        self.rejected_videos = {
            g: set(ids) for g, ids in rejected.get("videos", {}).items()}
        hits = _load("known_hit_artists.json")
        self.hits = {}
        self.genres_by_artist = {}
        self.country_by_artist = {}
        for key, block in hits.items():
            decade_hits = block.get("es", []) + block.get("intl", [])
            self.hits[int(key)] = decade_hits
            for h in decade_hits:
                a = h.get("artist", "").lower()
                gs = h.get("genres") or [h.get("genre", "")]
                self.genres_by_artist.setdefault(a, set()).update(
                    g.lower().strip() for g in gs if g.strip())
                if a not in self.country_by_artist:
                    self.country_by_artist[a] = h.get("country")
        try:
            known = _load("mimooutcast_genre_known.json")
        except FileNotFoundError:
            known = {}
        self.known_ids = {g.lower().strip(): set(ids)
                          for g, ids in known.items()}
        tree = _load("genre_tree.json").get("genres", {})
        self.tree = {k.lower().strip(): v for k, v in tree.items()}

    def all_decade_seed(self):
        """Every decade-seed track, decades in file order.
        ---
        Todas las pistas de la semilla de décadas.
        """
        out = []
        for tracks in self.decade_seed.values():
            out.extend(tracks)
        return out

    def children(self, genre):
        """Port of GenreTree.directChildren().
        ---
        Port de GenreTree.directChildren().
        """
        kids = self.tree.get(genre.lower().strip(), {}).get("children", [])
        return sorted({k.lower().strip() for k in kids})

    def subgenres(self, genre):
        """Port of MimooutcastCatalog.subgenresOf().
        ---
        Port de MimooutcastCatalog.subgenresOf().
        """
        direct = self.children(genre)
        if genre == "edm" and "big beat" not in direct:
            direct.append("big beat")
        return [g for g in direct if g not in BARREN]

    def selectable_genres(self):
        """Every genre reachable in the miMooutCast screen.

        The roots and the direct subgenres of each root
        (MimooutcastScreen: a subgenre starts the session directly);
        classical is never expanded.
        ---
        Todos los géneros a los que se llega en la pantalla: las raíces
        y sus subgéneros directos (un subgénero arranca directamente);
        clásica no se despliega.
        """
        found = {}
        for label, mb in ROOT_GENRES:
            found[mb] = label
        for _, mb in ROOT_GENRES:
            if mb == "classical":
                continue
            for sub in self.subgenres(mb):
                if sub not in found:
                    found[sub] = " ".join(
                        w[:1].upper() + w[1:] for w in sub.split(" "))
        return found


# --- Cascade ---------------------------------------------------------


def linked_sources(assets, kind, value, known, rng):
    """Ordered sources of the cascade for one anchor.

    Returns (linked_list, rejected_ids, tail) where linked_list is the
    ordered list of (artist, title, youtube_id) candidates with a
    validated link, and tail describes what the cascade does once they
    run out.
    ---
    Fuentes ordenadas de la cascada para un ancla.
    """
    genre = value if kind == "genre" else ""
    rejected = assets.rejected_videos.get(genre, set()) if genre else set()
    linked = []
    if kind == "genre" and value == "classical":
        order = assets.classical[:]
        rng.shuffle(order)
        linked.extend(order)
        if known:
            linked.extend(_decade_seed_by_genre(assets, "classical", rng))
            tail = "diccionario de clásica conocida (sin enlace)"
        else:
            tail = "búsqueda en vivo (MusicBrainz + YouTube)"
        return linked, rejected, tail
    if kind == "genre":
        known_ids = assets.known_ids.get(value, set())
        if known:
            pool = _decade_seed_by_genre(assets, value, rng)
            seen = {t[2] for t in pool}
            for t in assets.genre_seed.get(value, []):
                if t[2] in known_ids and t[2] not in seen:
                    seen.add(t[2])
                    pool.append(t)
            rng.shuffle(pool)
            linked.extend(pool)
            # S039 (07/12, opción 1) -- agotado lo conocido, sigue con el
            # resto de la semilla del género y la búsqueda en vivo.
            seed = assets.genre_seed.get(value, [])
            first = [t for t in seed if t[2] in known_ids]
            rest = [t for t in seed if t[2] not in known_ids]
            rng.shuffle(first)
            rng.shuffle(rest)
            linked.extend(t for t in (first + rest)[:GENRE_SEED_CAP]
                          if t[2] not in seen)
            tail = ("diccionario de éxitos sin enlace (búsqueda en YouTube), "
                    "luego resto del género y búsqueda en vivo")
        else:
            seed = assets.genre_seed.get(value, [])
            first = [t for t in seed if t[2] in known_ids]
            rest = [t for t in seed if t[2] not in known_ids]
            rng.shuffle(first)
            rng.shuffle(rest)
            linked.extend((first + rest)[:GENRE_SEED_CAP])
            tail = "búsqueda en vivo (MusicBrainz + YouTube)"
        return linked, rejected, tail
    if kind == "decade":
        seed = assets.decade_seed.get(value, [])[:]
        rng.shuffle(seed)
        linked.extend(seed)
        if known:
            tail = "diccionario de éxitos sin enlace (búsqueda en YouTube)"
        else:
            tail = ("diccionario de éxitos sin enlace (búsqueda en "
                    "YouTube), luego MusicBrainz en vivo")
        return linked, rejected, tail
    seen = set()
    order = []
    for t in assets.all_decade_seed():
        artist = t[0].strip().lower()
        if artist not in assets.country_by_artist:
            continue
        if origin_of(assets.country_by_artist[artist]) != value:
            continue
        if t[2] in seen:
            continue
        seen.add(t[2])
        order.append(t)
    rng.shuffle(order)
    linked.extend(order)
    if known:
        tail = ("diccionario de éxitos sin enlace (búsqueda en YouTube), "
                    "luego se agota")
    else:
        tail = "búsqueda en vivo (MusicBrainz + YouTube)"
    return linked, rejected, tail


def _decade_seed_by_genre(assets, genre, rng):
    key = genre.lower().strip()
    seen = set()
    out = []
    for t in assets.all_decade_seed():
        if key not in assets.genres_by_artist.get(t[0].lower(), set()):
            continue
        if t[2] in seen:
            continue
        seen.add(t[2])
        out.append(t)
    rng.shuffle(out)
    return out


def serve_from_linked(linked, rejected):
    """Walk the linked list as fetchSimpleManualCandidate() would.

    Returns the number of tracks served before the linked sources are
    exhausted.
    ---
    Recorre la lista con enlace como fetchSimpleManualCandidate().
    """
    recent = []
    used_songs = set()
    served = 0
    index = 0
    while index < len(linked):
        tried = set()
        window = {a.lower() for a in recent}
        got = False
        while index < len(linked):
            artist, title, yid = linked[index]
            index += 1
            lower = artist.lower()
            if lower in window or lower in tried:
                tried.add(lower)
                continue
            tried.add(lower)
            if yid in rejected:
                continue
            key = song_key(artist, title)
            if key in used_songs:
                continue
            used_songs.add(key)
            recent.append(artist)
            if len(recent) > ARTIST_WINDOW:
                recent.pop(0)
            served += 1
            got = True
            break
        if not got:
            break
    return served


def simulate(assets, kind, value, known, trials):
    """Run `trials` shuffles of one anchor.
    ---
    Ejecuta `trials` barajados de un ancla.
    """
    results = []
    available = 0
    tail = ""
    for trial in range(trials):
        rng = random.Random(1000 + trial)
        linked, rejected, tail = linked_sources(
            assets, kind, value, known, rng)
        available = len(linked)
        results.append(serve_from_linked(linked, rejected))
    worst = min(results)
    if worst == 0:
        status = "NO ARRANCA DESDE SEMILLA"
    elif worst < TRACKS_PER_HOUR:
        status = "ARRANCA, menos de 1 h desde semilla"
    elif worst < WEAK_THRESHOLD:
        status = "DÉBIL (menos de %d temas)" % WEAK_THRESHOLD
    else:
        status = "OK"
    return {
        "kind": kind, "value": value, "known": known,
        "linked_available": available,
        "served_min": worst,
        "served_median": int(statistics.median(results)),
        "hours_min": round(worst / TRACKS_PER_HOUR, 1),
        "then": tail, "status": status,
    }


def write_reports(rows, genre_labels):
    """Write JSON and Markdown reports.
    ---
    Escribe los informes JSON y Markdown.
    """
    with open(os.path.join(TOOLS, "mimooutcast_sim_report.json"), "w",
              encoding="utf-8") as fh:
        json.dump(rows, fh, ensure_ascii=False, indent=1)

    def label(r):
        if r["kind"] == "genre":
            return genre_labels.get(r["value"], r["value"])
        if r["kind"] == "decade":
            return "Años %s" % (str(r["value"])[2:] if r["value"] < 2000
                                else r["value"])
        return ORIGIN_LABEL[r["value"]]

    def section(title, subset):
        out = ["", "## " + title, "",
               "| Ancla | Conocido | Con enlace | Temas desde semilla "
               "(peor) | Horas | Después | Estado |",
               "|---|---|---|---|---|---|---|"]
        for r in subset:
            out.append("| %s | %s | %d | %d | %.1f | %s | %s |" % (
                label(r), "sí" if r["known"] else "no",
                r["linked_available"], r["served_min"], r["hours_min"],
                r["then"], r["status"]))
        return out

    counts = {}
    for r in rows:
        counts[r["status"]] = counts.get(r["status"], 0) + 1
    md = ["# Simulación de la cascada de miMooutCast (S039)", "",
          "Generado: %s. Combinaciones: %d." % (
              datetime.now().strftime("%Y-%m-%d %H:%M"), len(rows)),
          "", "Temas desde semilla = temas que se sirven con enlace ya "
          "validado (arrancan bajo el tope de 10 s) antes de caer en "
          "búsqueda en vivo; peor de varios barajados. 1 h = %d temas." %
          TRACKS_PER_HOUR, "", "| Estado | Combinaciones |", "|---|---|"]
    for status, n in sorted(counts.items()):
        md.append("| %s | %d |" % (status, n))
    order = ["NO ARRANCA DESDE SEMILLA",
             "ARRANCA, menos de 1 h desde semilla"]
    bad = [r for r in rows if r["status"] in order]
    md += section("Décadas", [r for r in rows if r["kind"] == "decade"])
    md += section("Orígenes", [r for r in rows if r["kind"] == "origin"])
    md += section("Géneros raíz", [
        r for r in rows if r["kind"] == "genre"
        and r["value"] in {g for _, g in ROOT_GENRES}])
    md += section("Subgéneros que no llegan a 1 h desde semilla", [
        r for r in bad if r["kind"] == "genre"
        and r["value"] not in {g for _, g in ROOT_GENRES}])
    with open(os.path.join(TOOLS, "mimooutcast_sim_report.md"), "w",
              encoding="utf-8") as fh:
        fh.write("\n".join(md) + "\n")
    return counts


def main():
    """Entry point.
    ---
    Punto de entrada.
    """
    global _log_file
    parser = argparse.ArgumentParser()
    parser.add_argument("--trials", type=int, default=5)
    args = parser.parse_args()
    _log_file = open(LOG_PATH, "a", encoding="utf-8")
    _log("Inicio de la simulación de miMooutCast (%d barajados por "
         "ancla)" % args.trials)
    assets = Assets()
    genres = assets.selectable_genres()
    _log("Géneros elegibles en pantalla: %d; décadas: %d; orígenes: %d" %
         (len(genres), len(DECADES), len(ORIGINS)))
    anchors = [("decade", d) for d in DECADES]
    anchors += [("origin", o) for o in ORIGINS]
    anchors += [("genre", g) for g in sorted(genres)]
    jobs = [(k, v, known) for k, v in anchors for known in (False, True)]
    total = len(jobs)
    start = datetime.now()
    rows = []
    step = max(1, min(25, total // 20))
    for n, (kind, value, known) in enumerate(jobs, start=1):
        rows.append(simulate(assets, kind, value, known, args.trials))
        if n % step == 0 or n == total:
            elapsed = (datetime.now() - start).total_seconds()
            eta = elapsed / n * (total - n)
            end = (datetime.now() + timedelta(seconds=eta))
            bad = sum(1 for r in rows if r["status"] != "OK")
            _log("Progreso: %d/%d (%d%%) -- ETA %dm%02ds (fin aprox. %s) "
                 "-- no OK=%d" % (n, total, n * 100 // total,
                                  int(eta // 60), int(eta % 60),
                                  end.strftime("%H:%M:%S"), bad))
    counts = write_reports(rows, genres)
    _log_plain("RESUMEN")
    for status, n in sorted(counts.items()):
        _log_plain("  %s: %d" % (status, n))
    _log_plain("Informes: tools/mimooutcast_sim_report.md y .json")
    _log_file.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
