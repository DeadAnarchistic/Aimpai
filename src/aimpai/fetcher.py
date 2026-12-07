import re
import subprocess
from pathlib import Path
from urllib.parse import quote, urlunparse
import requests
from bs4 import BeautifulSoup

try:
    from ytmusicapi import YTMusic
    _ytm = YTMusic()
except Exception:
    _ytm = None

HEADERS = {
    "User-Agent": "AimpAI/1.0 (Linux; Arch) Mozilla/5.0",
    "Accept": "*/*",
    "Accept-Language": "ru-RU,ru;q=0.9",
}

BAD_KEYWORDS = (
    "cover", "кавер", "remix", "ремикс", "минус", "караоке", "karaoke",
    "bassboosted", "slowed", "speed up", "nightcore", "mashup", "tribute", "версия", "live"
)


def _is_valid_mp3_bytes(data: bytes) -> bool:
    if not (250_000 <= len(data) <= 40 * 1024 * 1024):
        return False
    if data[:3] == b"ID3":
        return True
    return len(data) >= 2 and data[0] == 0xFF and (data[1] & 0xE0) == 0xE0


def sanitize_filename(name: str) -> str:
    return re.sub(r'[\\/*?:"<>|]', "", name).strip()


def clean_query(text: str) -> str:
    text = re.sub(r"\s*[\(\[].*?[\)\]]", "", text)
    text = re.sub(r"\s+(feat\.?|ft\.?)\s+.*$", "", text, flags=re.IGNORECASE)
    return text.strip()


def _has_bad_tag(text: str, allow_text: str = "") -> bool:
    low = text.lower()
    allow_low = allow_text.lower()
    return any(kw in low and kw not in allow_low for kw in BAD_KEYWORDS)


def _tokens(text: str) -> list[str]:
    toks = [w for w in re.findall(r"[a-zа-яё0-9]+", clean_query(text).lower()) if len(w) >= 3]
    if toks:
        return toks
    return [w for w in re.findall(r"[a-zа-яё0-9]+", clean_query(text).lower()) if len(w) >= 2]


def _strict_match(row_text: str, artist: str, title: str) -> bool:
    row_low = row_text.lower()
    art_toks = _tokens(artist)
    tit_toks = _tokens(title)
    if not art_toks or not tit_toks:
        return False
    art_hits = sum(1 for t in art_toks if t in row_low)
    tit_hits = sum(1 for t in tit_toks if t in row_low)
    need_tit = max(1, (len(tit_toks) + 1) // 2)
    return art_hits >= 1 and tit_hits >= need_tit


def _parse_duration_sec(dur_str: str) -> int | None:
    parts = [int(p) for p in re.findall(r"\d+", dur_str)]
    if len(parts) == 2:
        return parts[0] * 60 + parts[1]
    if len(parts) == 3:
        return parts[0] * 3600 + parts[1] * 60 + parts[2]
    return None


def get_itunes_genre(artist: str, title: str) -> str:
    q = f"{clean_query(artist)} {clean_query(title)}".strip()
    try:
        r = requests.get("https://apple.com", params={"term": q, "media": "music", "entity": "song", "limit": 1}, timeout=4)
        if r.status_code == 200:
            items = r.json().get("results", [])
            if items:
                return items[0].get("primaryGenreName", "")
    except Exception:
        pass
    return ""


def get_artist_top_tracks(artist: str, limit: int = 4) -> list[dict]:
    """Берёт реальные популярные треки артиста из iTunes / YouTube Music."""
    clean_art = clean_query(artist)
    if not clean_art:
        return []
    out = []
    try:
        r = requests.get("https://apple.com", params={"term": clean_art, "media": "music", "entity": "song", "limit": 12}, timeout=4)
        if r.status_code == 200:
            for it in r.json().get("results", []):
                it_art = it.get("artistName", "")
                it_tit = it.get("trackName", "")
                if clean_art.lower() in it_art.lower() and not _has_bad_tag(it_tit):
                    out.append({"artist": it_art, "title": it_tit})
                    if len(out) >= limit:
                        return out
    except Exception:
        pass
    if _ytm is not None and not out:
        try:
            for item in _ytm.search(clean_art, filter="songs", limit=6):
                yt_tit = item.get("title", "")
                yt_arts = [a.get("name", "") for a in item.get("artists", []) if a.get("name")]
                if yt_tit and yt_arts and clean_art.lower() in " ".join(yt_arts).lower() and not _has_bad_tag(yt_tit):
                    out.append({"artist": yt_arts[0], "title": yt_tit})
                    if len(out) >= limit:
                        break
        except Exception:
            pass
    return out


def get_ytm_radio_candidates(artist: str, title: str, limit: int = 25) -> list[dict]:
    """Берёт рекомендации из графа YouTube Music Radio и перемешивает для разнообразия."""
    import random
    ytm_cands = []
    if _ytm is not None:
        try:
            query = f"{clean_query(artist)} {clean_query(title)}".strip()
            search_res = _ytm.search(query, filter="songs", limit=1)
            if search_res and search_res[0].get("videoId"):
                watch = _ytm.get_watch_playlist(videoId=search_res[0]["videoId"], limit=45)
                seed_art_low = clean_query(artist).lower()
                for tr in watch.get("tracks", []):
                    tr_title = tr.get("title", "")
                    tr_artists = [a.get("name", "") for a in tr.get("artists", []) if a.get("name")]
                    if not tr_title or not tr_artists or _has_bad_tag(tr_title, title):
                        continue
                    cand_art = tr_artists[0]
                    if cand_art.lower() == seed_art_low and clean_query(tr_title).lower() == clean_query(title).lower():
                        continue
                    ytm_cands.append({"artist": cand_art, "title": tr_title})
        except Exception as e:
            print(f"   -> [YTMusic Radio] Ошибка: {e}", flush=True)
    if len(ytm_cands) > 4:
        head, tail = ytm_cands[:4], ytm_cands[4:]
        random.shuffle(head)
        random.shuffle(tail)
        ytm_cands = head + tail
    return ytm_cands[:limit]


def verify_track_exists(artist: str, title: str) -> tuple[str, str, int | None] | None:
    """Проверяет реальное существование трека через YouTube Music и iTunes."""
    q = f"{clean_query(artist)} {clean_query(title)}".strip()
    if _ytm is not None:
        try:
            for item in _ytm.search(q, filter="songs", limit=3):
                yt_title = item.get("title", "")
                yt_artists = [a.get("name", "") for a in item.get("artists", []) if a.get("name")]
                if not yt_title or not yt_artists or _has_bad_tag(yt_title, title):
                    continue
                if _strict_match(f"{' '.join(yt_artists)} {yt_title}", artist, title):
                    dur_sec = item.get("duration_seconds")
                    return yt_artists[0], yt_title, int(dur_sec) if dur_sec else None
        except Exception:
            pass
    try:
        r = requests.get("https://apple.com", params={"term": q, "media": "music", "entity": "song", "limit": 3}, timeout=5)
        if r.status_code == 200:
            for it in r.json().get("results", []):
                it_art = it.get("artistName", "")
                it_tit = it.get("trackName", "")
                if _strict_match(f"{it_art} {it_tit}", artist, title) and not _has_bad_tag(it_tit, title):
                    dur_ms = it.get("trackTimeMillis")
                    return it_art, it_tit, int(dur_ms // 1000) if dur_ms else None
    except Exception:
        pass
    return None


def download_from_muzofond(artist: str, title: str, target_dir: Path, expected_dur: int | None = None) -> str | None:
    s = requests.Session()
    s.headers.update(HEADERS)
    q_text = f"{clean_query(artist)} {clean_query(title)}".strip()
    search_url = urlunparse(("https", "muzofond.fm", chr(47).join(["", "search", quote(q_text)]), "", "", ""))
    try:
        resp = s.get(search_url, timeout=12)
        if resp.status_code != 200:
            return None
        soup = BeautifulSoup(resp.text, "html.parser")
        candidates = []
        for li in soup.select("li.item, li[data-id], .track-item"):
            play_btn = li.select_one("[data-url]")
            if not play_btn:
                continue
            mp3_url = play_btn.get("data-url", "")
            if "dl" not in mp3_url or "muzofond" not in mp3_url:
                continue
            row_text = li.get_text(" ", strip=True)
            if _has_bad_tag(row_text, q_text) or not _strict_match(row_text, artist, title):
                continue
            dur_el = li.select_one(".duration")
            row_dur = _parse_duration_sec(dur_el.get_text(strip=True)) if dur_el else None
            if expected_dur and row_dur and abs(expected_dur - row_dur) > 12:
                continue
            candidates.append(mp3_url)

        for mp3_url in candidates[:3]:
            if not mp3_url.startswith("https://"):
                continue
            audio_resp = s.get(mp3_url, headers={"Referer": search_url}, timeout=25)
            ctype = audio_resp.headers.get("Content-Type", "").lower()
            if audio_resp.status_code == 200 and ("audio" in ctype or "octet-stream" in ctype) and _is_valid_mp3_bytes(audio_resp.content):
                safe_name = sanitize_filename(f"{artist} - {title}")[:140]
                out_path = target_dir / f"{safe_name}.mp3"
                out_path.write_bytes(audio_resp.content)
                out_path.chmod(0o600)
                return str(out_path)
    except Exception as e:
        print(f"   -> [Muzofond] Ошибка: {e}", flush=True)
    return None


def download_from_hitmotop(artist: str, title: str, target_dir: Path, expected_dur: int | None = None) -> str | None:
    try:
        s = requests.Session()
        s.headers.update(HEADERS)
        q_text = f"{clean_query(artist)} {clean_query(title)}".strip()
        url = urlunparse(("https", "rus." + "hitmotop.com", chr(47) + "search", "", "q=" + quote(q_text), ""))
        resp = s.get(url, timeout=10)
        if resp.status_code != 200:
            return None
        soup = BeautifulSoup(resp.text, "html.parser")
        for item in soup.select(".tracks__item"):
            link = item.select_one("a.track__download-btn[href]")
            if not link:
                continue
            row_text = item.get_text(" ", strip=True)
            if _has_bad_tag(row_text, q_text) or not _strict_match(row_text, artist, title):
                continue
            dl_url = link["href"]
            if dl_url.startswith("/"):
                dl_url = "https://rus." + "hitmotop.com" + dl_url
            audio = s.get(dl_url, timeout=20)
            if audio.status_code == 200 and _is_valid_mp3_bytes(audio.content):
                safe_name = sanitize_filename(f"{artist} - {title}")[:140]
                out_path = target_dir / f"{safe_name}.mp3"
                out_path.write_bytes(audio.content)
                out_path.chmod(0o600)
                return str(out_path)
    except Exception as e:
        print(f"   -> [Hitmotop] Ошибка: {e}", flush=True)
    return None


def download_via_ytdlp(artist: str, title: str, target_dir: Path) -> str | None:
    try:
        target_dir.mkdir(parents=True, exist_ok=True)
        safe_name = sanitize_filename(f"{artist} - {title}")[:140]
        out_tpl = str(target_dir / f"{safe_name}.%(ext)s")
        final_mp3 = target_dir / f"{safe_name}.mp3"
        query = f"ytsearch1:{clean_query(artist)} {clean_query(title)}"
        cmd = ["yt-dlp", "-x", "--audio-format", "mp3", "--audio-quality", "192K", "--no-playlist", "--quiet", "--no-warnings", "-o", out_tpl, query]
        subprocess.run(cmd, timeout=12, check=False)
        if final_mp3.exists() and final_mp3.stat().st_size > 200_000:
            return str(final_mp3)
    except Exception:
        pass
    return None


def fetch_track(artist: str, title: str, target_dir: Path) -> str | None:
    target_dir.mkdir(parents=True, exist_ok=True)
    verified = verify_track_exists(artist, title)
    if not verified:
        print(f"   -> [Verify] Трек не подтверждён в каталогах: {artist} - {title}", flush=True)
        return None
    real_artist, real_title, expected_dur = verified
    path = (
        download_from_muzofond(real_artist, real_title, target_dir, expected_dur=expected_dur)
        or download_from_hitmotop(real_artist, real_title, target_dir, expected_dur=expected_dur)
    )
    if path:
        print(f"   -> Скачано: {Path(path).name}", flush=True)
        return path
    return None


def fetch_track_direct(artist: str, title: str, target_dir: Path) -> str | None:
    target_dir.mkdir(parents=True, exist_ok=True)
    return download_from_muzofond(artist, title, target_dir) or download_from_hitmotop(artist, title, target_dir) or download_via_ytdlp(artist, title, target_dir)


def search_tracks_online(query: str, limit: int = 10) -> list[dict]:
    if _ytm is None or not query.strip():
        return []
    try:
        res = _ytm.search(query.strip(), filter="songs", limit=limit)
        out, seen = [], set()
        for item in res:
            title = item.get("title", "").strip()
            artists = [a.get("name", "").strip() for a in item.get("artists", []) if a.get("name")]
            if not title or not artists:
                continue
            art = artists[0]
            key = (art.lower(), title.lower())
            if key not in seen:
                seen.add(key)
                out.append({"artist": art, "title": title, "duration": item.get("duration", "")})
        return out
    except Exception:
        return []


def fetch_cover_url(artist: str, title: str) -> str:
    q = f"{clean_query(artist)} {clean_query(title)}".strip()
    if not q:
        return ""
    if _ytm is not None:
        try:
            res = _ytm.search(q, filter="songs", limit=1)
            if res and res[0].get("thumbnails"):
                thumb = res[0]["thumbnails"][-1].get("url", "")
                if thumb:
                    return re.sub(r"=w\d+-h\d+", "=w300-h300", thumb)
        except Exception:
            pass
    try:
        r = requests.get("https://apple.com", params={"term": q, "media": "music", "limit": 1}, timeout=5)
        if r.status_code == 200:
            items = r.json().get("results", [])
            if items and items[0].get("artworkUrl100"):
                return items[0]["artworkUrl100"].replace("100x100bb", "300x300bb")
    except Exception:
        pass
    return ""
