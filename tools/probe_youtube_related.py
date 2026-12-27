"""
S039 (H15) -- probe of the ways to get YouTube "related"/Mix videos
for a video, run in CI because the phone returned 0 (27/12) and the
model's sandbox cannot reach YouTube. Writes tools/youtube_related_probe.md.
---
S039 (H15) -- prueba en CI de las formas de sacar los relacionados /
el Mix de YouTube de un video: en el movil salio 0 (27/12) y desde el
entorno del modelo no se llega a YouTube. Escribe
tools/youtube_related_probe.md.
"""
import json
import sys
import time
import urllib.request
from datetime import datetime

import yt_dlp
from yt_dlp.extractor.youtube._base import INNERTUBE_CLIENTS

VIDEOS = [
    ("USfsha8XC9c", "L'Univers Et Ses Mystères - S01E04 - Jupiter"),
    ("x3JQ1aXqhdk", "Desmontando El Cosmos 2x04"),
    ("dQw4w9WgXcQ", "Rick Astley - Never Gonna Give You Up"),
]
LOG = open("tools/youtube_related_probe.log", "a")


def log(msg):
    line = "[%s] %s" % (datetime.now().strftime("%H:%M:%S"), msg)
    print(line, flush=True)
    LOG.write(line + "\n")
    LOG.flush()


def ytdlp_flat(url):
    opts = {"extract_flat": "in_playlist", "noplaylist": False, "playlistend": 50,
            "quiet": True, "no_warnings": True}
    with yt_dlp.YoutubeDL(opts) as ydl:
        info = ydl.extract_info(url, download=False)
    entries = [e for e in (info or {}).get("entries") or [] if isinstance(e, dict) and e.get("id")]
    return "tipo=%s extractor=%s" % (info.get("_type"), info.get("extractor_key")), entries


def innertube_next(client_key, host, body_extra):
    ctx = INNERTUBE_CLIENTS[client_key]["INNERTUBE_CONTEXT"]
    body = {"context": ctx}
    body.update(body_extra)
    req = urllib.request.Request(
        "https://%s/youtubei/v1/next?prettyPrint=false" % host,
        data=json.dumps(body).encode(),
        headers={"Content-Type": "application/json",
                 "User-Agent": "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 Chrome/124 Safari/537.36"},
    )
    with urllib.request.urlopen(req, timeout=30) as r:
        return json.loads(r.read().decode())


def collect_videos(node, out, keys_seen):
    """Recursive: any renderer dict with a videoId (or contentId) and a title."""
    if isinstance(node, dict):
        for k in node:
            if k.endswith("Renderer") or k.endswith("ViewModel"):
                keys_seen[k] = keys_seen.get(k, 0) + 1
        vid = node.get("videoId") or (node.get("contentId") if node.get("contentType") == "LOCKUP_CONTENT_TYPE_VIDEO" else None)
        title = node.get("title")
        if isinstance(title, dict):
            title = title.get("simpleText") or "".join(r.get("text", "") for r in title.get("runs", []))
        if not title:
            title = (((node.get("metadata") or {}).get("lockupMetadataViewModel") or {}).get("title") or {}).get("content")
        if isinstance(vid, str) and len(vid) == 11 and title:
            out.setdefault(vid, title)
        for v in node.values():
            collect_videos(v, out, keys_seen)
    elif isinstance(node, list):
        for v in node:
            collect_videos(v, out, keys_seen)


def main():
    lines = ["# Prueba de relacionados / Mix de YouTube", "",
             "yt-dlp %s, %s" % (yt_dlp.version.__version__, datetime.utcnow().isoformat()), ""]
    for vid, label in VIDEOS:
        lines.append("## %s (%s)" % (vid, label))
        attempts = [
            ("yt-dlp watch&list=RD", lambda: ytdlp_flat("https://www.youtube.com/watch?v=%s&list=RD%s" % (vid, vid))),
            ("yt-dlp watch&list=RD&start_radio", lambda: ytdlp_flat("https://www.youtube.com/watch?v=%s&list=RD%s&start_radio=1" % (vid, vid))),
            ("yt-dlp music RDAMVM", lambda: ytdlp_flat("https://music.youtube.com/watch?v=%s&list=RDAMVM%s" % (vid, vid))),
        ]
        for name, fn in attempts:
            try:
                d, entries = fn()
                lines.append("- %s: %s, %d entradas%s" % (name, d, len(entries),
                             (" -- " + "; ".join((e.get("title") or e["id"])[:50] for e in entries[:5])) if entries else ""))
            except Exception as e:
                lines.append("- %s: ERROR %s: %s" % (name, type(e).__name__, str(e)[:200]))
            log(lines[-1])
            time.sleep(2)
        for name, client, host, extra in [
            ("innertube WEB next con playlistId=RD", "web", "www.youtube.com", {"videoId": vid, "playlistId": "RD" + vid}),
            ("innertube WEB next sin lista (relacionados)", "web", "www.youtube.com", {"videoId": vid}),
            ("innertube WEB_REMIX next RDAMVM", "web_music", "music.youtube.com", {"videoId": vid, "playlistId": "RDAMVM" + vid, "isAudioOnly": True}),
        ]:
            try:
                resp = innertube_next(client, host, extra)
                found, keys = {}, {}
                collect_videos(resp.get("contents"), found, keys)
                found.pop(vid, None)
                top = sorted(keys.items(), key=lambda kv: -kv[1])[:8]
                lines.append("- %s: %d vídeos -- %s -- renderers: %s" % (
                    name, len(found), "; ".join(t[:50] for t in list(found.values())[:5]),
                    ", ".join("%s=%d" % kv for kv in top)))
            except Exception as e:
                lines.append("- %s: ERROR %s: %s" % (name, type(e).__name__, str(e)[:200]))
            log(lines[-1])
            time.sleep(2)
        lines.append("")
    open("tools/youtube_related_probe.md", "w").write("\n".join(lines) + "\n")
    log("hecho")


if __name__ == "__main__":
    sys.exit(main())
