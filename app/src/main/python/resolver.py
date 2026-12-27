# resolver.py
# Modulo Python embebido via Chaquopy, invocado desde Kotlin para
# resolver la URL de streaming de audio de un video de YouTube sin
# descargarlo a disco.
# ---
# Python module embedded via Chaquopy, called from Kotlin to resolve
# the audio streaming URL of a YouTube video without downloading it.

import os

import yt_dlp


def resolve_audio_stream_url(youtube_url: str, cookies_path: str = None) -> str:
    """
    S039 (H15) -- returns "url<TAB>format summary" (see
    _format_summary); the Kotlin caller splits it.

    Returns the direct HTTP URL of the best audio-only stream for a
    given YouTube video, without downloading any file to disk.
    Equivalent to: yt-dlp -f bestaudio -g {youtube_url}

    S027 -- antes esta funcion no llevaba ni cabecera User-Agent ni
    cookies, a diferencia de downloader.py (las descargas), que las
    tiene desde el 2026-07-24 por exactamente este motivo. Reportado
    por Miguel Angel con captura real: "Sign in to confirm you're not
    a bot" al darle a Reproducir (streaming), no al descargar -- el
    mismo tipo de bloqueo de YouTube que ya se resolvio para
    descargas, sin aplicar aqui. `cookies_path` lo gestiona
    CookiesManager.kt -- nunca se genera en este modulo.
    ---
    Devuelve la URL HTTP directa del mejor stream de solo-audio para
    un video de YouTube dado, sin descargar ningun archivo a disco.
    Equivalente a: yt-dlp -f bestaudio -g {youtube_url}
    """
    options = {
        "format": "bestaudio",
        "quiet": True,
        "no_warnings": True,
        "noplaylist": True,
        # Mismo motivo que en downloader.py: YouTube rechaza
        # peticiones sin un User-Agent de navegador real.
        "http_headers": {
            "User-Agent": (
                "Mozilla/5.0 (Linux; Android 10; K) "
                "AppleWebKit/537.36 (KHTML, like Gecko) "
                "Chrome/124.0.0.0 Mobile Safari/537.36"
            ),
        },
    }
    if cookies_path and os.path.isfile(cookies_path):
        options["cookiefile"] = cookies_path
    with yt_dlp.YoutubeDL(options) as ydl:
        info = ydl.extract_info(youtube_url, download=False)
        url = info.get("url")
        if not url:
            raise RuntimeError(
                "yt-dlp no devolvio una URL de stream para: " + youtube_url
            )
        return url + "\t" + _format_summary(info) + _category_suffix(info)


def _category_suffix(info: dict) -> str:
    """
    S039 -- YouTube's own category of the video ("Music", "Education",
    "Science & Technology"...), always last in the summary so the app
    can tell music from documentaries for the Radio.
    """
    cats = (info or {}).get("categories") or []
    return " categoría=" + str(cats[0]) if cats else ""


def _format_summary(info: dict) -> str:
    """
    S039 (H15) -- one-line summary of the chosen audio format, so the
    app can log the quality actually played.
    ---
    S039 (H15) -- resumen en una linea del formato de audio elegido,
    para que la app registre la calidad que suena de verdad. Pedido por
    Miguel Angel el 09/12 (calidad del audio).
    """
    abr = info.get("abr")
    asr = info.get("asr")
    parts = [
        "formato=" + str(info.get("format_id") or "?"),
        "contenedor=" + str(info.get("ext") or "?"),
        "códec=" + str(info.get("acodec") or "?"),
        "bitrate=" + (str(round(abr)) + " kbps" if abr else "?"),
        "muestreo=" + (str(asr) + " Hz" if asr else "?"),
        "canales=" + str(info.get("audio_channels") or "?"),
    ]
    note = info.get("format_note")
    if note:
        parts.append("nota=" + str(note))
    return " ".join(parts)


VIDEO_MAX_HEIGHT = 720


def resolve_av_stream_urls(youtube_url: str, cookies_path: str = None, max_height: int = VIDEO_MAX_HEIGHT) -> str:
    """
    S039 (H15) -- video mode. Returns "video_url<TAB>audio_url<TAB>
    summary" from ONE yt-dlp extraction: best video-only stream up to
    720p (H.264 preferred for hardware decoding) plus the best audio.
    If the video has no separate video stream, video_url is empty.
    ---
    S039 (H15) -- modo vídeo (Miguel Angel, 26/12). Devuelve "url de
    video<TAB>url de audio<TAB>resumen" con UNA sola extraccion de
    yt-dlp: el mejor video sin audio hasta 720p (preferente H.264, que
    el movil decodifica por hardware) y el mejor audio. Si no hay video
    separado, la url de video va vacia.
    """
    fmt = (
        "bestvideo[height<=%d][vcodec^=avc1]+bestaudio/"
        "bestvideo[height<=%d]+bestaudio/bestaudio"
    ) % (max_height, max_height)
    options = {
        "format": fmt,
        "quiet": True,
        "no_warnings": True,
        "noplaylist": True,
        "http_headers": {
            "User-Agent": (
                "Mozilla/5.0 (Linux; Android 10; K) "
                "AppleWebKit/537.36 (KHTML, like Gecko) "
                "Chrome/124.0.0.0 Mobile Safari/537.36"
            ),
        },
    }
    if cookies_path and os.path.isfile(cookies_path):
        options["cookiefile"] = cookies_path
    with yt_dlp.YoutubeDL(options) as ydl:
        info = ydl.extract_info(youtube_url, download=False)
        requested = info.get("requested_formats") or []
        video = next((f for f in requested if f.get("vcodec") not in (None, "none")), None)
        audio = next((f for f in requested if f.get("acodec") not in (None, "none")), None)
        if audio is None:
            audio = info
        audio_url = audio.get("url")
        if not audio_url:
            raise RuntimeError(
                "yt-dlp no devolvio una URL de audio para: " + youtube_url
            )
        video_url = (video or {}).get("url") or ""
        summary = _format_summary(audio)
        if video is not None:
            summary += " video=%s %sp %s" % (
                video.get("format_id") or "?",
                video.get("height") or "?",
                video.get("vcodec") or "?",
            )
        else:
            summary += " video=ninguno"
        return video_url + "\t" + audio_url + "\t" + summary + _category_suffix(info)


_DURATION_RE = None


def _duration_in(node):
    """
    S039 -- first "m:ss" / "h:mm:ss" text inside node (the length badge
    of a related video), in seconds; 0 if none.
    """
    global _DURATION_RE
    if _DURATION_RE is None:
        import re
        _DURATION_RE = re.compile(r"^\d{1,2}(:\d{2}){1,2}$")
    stack = [node]
    while stack:
        cur = stack.pop()
        if isinstance(cur, dict):
            stack.extend(cur.values())
        elif isinstance(cur, list):
            stack.extend(cur)
        elif isinstance(cur, str) and _DURATION_RE.match(cur.strip()):
            seconds = 0
            for part in cur.strip().split(":"):
                seconds = seconds * 60 + int(part)
            return seconds
    return 0


def _related_from_next(node, out):
    """
    Walks a /next response collecting videos the way YouTube lists them
    in "related": old compactVideoRenderer and new lockupViewModel
    (only LOCKUP_CONTENT_TYPE_VIDEO; mixes and playlists are skipped).
    """
    if isinstance(node, dict):
        cvr = node.get("compactVideoRenderer")
        if isinstance(cvr, dict) and cvr.get("videoId"):
            title = cvr.get("title") or {}
            title = title.get("simpleText") or "".join(r.get("text", "") for r in title.get("runs", []))
            byline = cvr.get("longBylineText") or cvr.get("shortBylineText") or {}
            channel = "".join(r.get("text", "") for r in byline.get("runs", []))
            out.append({"id": cvr["videoId"], "title": title, "channel": channel,
                        "duration": _duration_in(cvr.get("lengthText") or cvr.get("thumbnailOverlays") or {})})
        lvm = node.get("lockupViewModel")
        if isinstance(lvm, dict) and lvm.get("contentType") == "LOCKUP_CONTENT_TYPE_VIDEO" and lvm.get("contentId"):
            meta = (lvm.get("metadata") or {}).get("lockupMetadataViewModel") or {}
            title = (meta.get("title") or {}).get("content") or ""
            channel = ""
            rows = ((meta.get("metadata") or {}).get("contentMetadataViewModel") or {}).get("metadataRows") or []
            if rows:
                parts = rows[0].get("metadataParts") or []
                if parts:
                    channel = ((parts[0].get("text") or {}).get("content")) or ""
            out.append({"id": lvm["contentId"], "title": title, "channel": channel,
                        "duration": _duration_in(lvm.get("contentImage") or {})})
        for v in node.values():
            _related_from_next(v, out)
    elif isinstance(node, list):
        for v in node:
            _related_from_next(v, out)


def youtube_mix(video_id: str, cookies_path: str = None, title: str = "") -> str:
    """
    S039 (H15) -- videos to follow a video in video mode, as JSON
    {"entries": [{id, title, channel, duration}], "diag": "..."}.
    27/12: the Mix (list=RD{id}) gave 0 for documentaries -- YouTube
    only builds Mixes for music. Order now: 1) the "related" column
    exactly as YouTube shows it (InnerTube /next through yt-dlp's own
    client, cookies included); 2) the Mix; 3) a YouTube search with the
    title. The official Data API has no related videos since 2023.
    ---
    S039 (H15) -- videos para seguir a uno en modo video. El 27/12 el
    Mix dio 0 con documentales (YouTube solo hace Mix de musica). Orden:
    1) la columna de relacionados tal como la muestra YouTube (/next de
    InnerTube con el cliente de yt-dlp y las cookies); 2) el Mix; 3) una
    busqueda con el titulo. La API oficial no da relacionados desde 2023.
    """
    import json
    import re
    diag = []
    base_opts = {"quiet": True, "no_warnings": True}
    if cookies_path and os.path.isfile(cookies_path):
        base_opts["cookiefile"] = cookies_path

    def finish(entries):
        seen = set()
        clean = []
        for e in entries:
            vid = e.get("id")
            if not vid or len(vid) != 11 or vid == video_id or vid in seen:
                continue
            seen.add(vid)
            clean.append(e)
        return clean[:50]

    # 1) Relacionados de YouTube.
    try:
        with yt_dlp.YoutubeDL(base_opts) as ydl:
            ie = ydl.get_info_extractor("Youtube")
            resp = ie._call_api("next", {"videoId": video_id}, video_id, fatal=True)
        found = []
        _related_from_next(
            ((resp or {}).get("contents") or {}).get("twoColumnWatchNextResults", {}).get("secondaryResults")
            or (resp or {}).get("contents"),
            found,
        )
        found = finish(found)
        diag.append("relacionados -> %d" % len(found))
        if found:
            return json.dumps({"entries": found, "diag": " | ".join(diag), "source": "relacionados"}, ensure_ascii=False)
    except Exception as e:
        diag.append("relacionados -> error %s: %s" % (type(e).__name__, str(e)[:150]))

    # 2) Mix de YouTube (musica).
    clean_title = re.sub(r"[\[\(].*?[\]\)]", " ", title or "")
    clean_title = re.sub(r"\bS\d+E\d+\b|\b\d{3,4}p\b|\bHD\b", " ", clean_title, flags=re.I)
    clean_title = re.sub(r"\s+", " ", clean_title).strip(" -|")
    attempts = [("mix", "https://www.youtube.com/watch?v=%s&list=RD%s" % (video_id, video_id))]
    if clean_title:
        attempts.append(("busqueda", "ytsearch25:" + clean_title))
    for name, url in attempts:
        options = dict(base_opts, extract_flat="in_playlist", noplaylist=False, playlistend=50)
        try:
            with yt_dlp.YoutubeDL(options) as ydl:
                info = ydl.extract_info(url, download=False)
        except Exception as e:
            diag.append("%s -> error %s: %s" % (name, type(e).__name__, str(e)[:150]))
            continue
        found = finish([
            {"id": e.get("id"), "title": e.get("title") or "",
             "channel": e.get("channel") or e.get("uploader") or "", "duration": e.get("duration") or 0}
            for e in (info or {}).get("entries") or [] if isinstance(e, dict)
        ])
        diag.append("%s -> %d" % (name, len(found)))
        if found:
            return json.dumps({"entries": found, "diag": " | ".join(diag), "source": name}, ensure_ascii=False)
    return json.dumps({"entries": [], "diag": " | ".join(diag), "source": ""}, ensure_ascii=False)
