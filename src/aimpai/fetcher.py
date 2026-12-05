import re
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
    "User-Agent": "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36",
    "Accept": "*/*",
    "Accept-Language": "ru-RU,ru;q=0.9",
}

BAD_KEYWORDS = (
    "cover", "кавер", "remix", "ремикс", "минус", "караоке", "karaoke",
    "bassboosted", "slowed", "speed up", "nightcore", "mashup", "tribute", "версия"
)


def _is_valid_mp3_bytes(data: bytes) -> bool:
    if not (250_000 <= len(data) <= 40 * 1024 * 1024):
        return False
    # Проверяем ID3v2 заголовок или синхрослово MPEG Audio фрейма
    if data[:3] == b"ID3":
        return True
    if len(data) >= 2 and data[0] == 0xFF and (data[1] & 0xE0) == 0xE0:
        return True
    return False


def sanitize_filename(name: str) -> str:
    return re.sub(r'[\\/*?:"<>|]', "", name).strip()


def clean_query(text: str) -> str:
    text = re.sub(r"\s*[\(\[].*?[\)\]]", "", text)
    text = re.sub(r"\s+(feat\.?|ft\.?)\s+.*$", "", text, flags=re.IGNORECASE)
    return text.strip()


def _has_bad_tag(text: str, allow_text: str = "") -> bool:
    low = text.lower()
    allow_low = allow_text.lower()
    for kw in BAD_KEYWORDS:
        if kw in low and kw not in allow_low:
            return True
    return False


def _parse_duration_sec(dur_str: str) -> int | None:
    parts = [int(p) for p in re.findall(r"\d+", dur_str)]
    if len(parts) == 2:
        return parts[0] * 60 + parts[1]
    if len(parts) == 3:
        return parts[0] * 3600 + parts[1] * 60 + parts[2]
    return None


def get_ytm_radio_candidates(artist: str, title: str, limit: int = 25) -> list[dict]:
    """Берёт реальные рекомендации (радио по треку) напрямую из графа YouTube Music."""
    if _ytm is None:
        return []
    try:
        query = f"{clean_query(artist)} {clean_query(title)}".strip()
        search_res = _ytm.search(query, filter="songs", limit=1)
        if not search_res:
            return []
        video_id = search_res[0].get("videoId")
        if not video_id:
            return []

        watch = _ytm.get_watch_playlist(videoId=video_id, limit=45)
        tracks = watch.get("tracks", [])
        candidates = []
        seed_art_low = clean_query(artist).lower()

        for tr in tracks:
            tr_title = tr.get("title", "")
            tr_artists = [a.get("name", "") for a in tr.get("artists", []) if a.get("name")]
            if not tr_title or not tr_artists:
                continue
            if _has_bad_tag(tr_title, title):
                continue
            cand_art = tr_artists[0]
            if cand_art.lower() == seed_art_low and clean_query(tr_title).lower() == clean_query(title).lower():
                continue
            candidates.append({"artist": cand_art, "title": tr_title})
            if len(candidates) >= limit:
                break
        return candidates
    except Exception as e:
        print(f"   -> [YTMusic Radio] Ошибка: {e}", flush=True)
        return []


def verify_via_ytmusic(artist: str, title: str) -> tuple[str, str, int | None] | None:
    """Проверяет трек через каталог YouTube Music, отсеивая выдумки LLM и каверы."""
    if _ytm is None:
        return artist, title, None
    try:
        query = f"{clean_query(artist)} {clean_query(title)}".strip()
        results = _ytm.search(query, filter="songs", limit=3)
        if not results:
            return None

        target_art = clean_query(artist).lower()
        for item in results:
            yt_title = item.get("title", "")
            yt_artists = [a.get("name", "") for a in item.get("artists", []) if a.get("name")]
            if not yt_title or not yt_artists:
                continue
            if _has_bad_tag(yt_title, title):
                continue

            joined_art = " ".join(yt_artists).lower()
            # Проверяем, что хотя бы ключевое слово имени артиста совпадает
            art_tokens = [w for w in re.findall(r"\w+", target_art) if len(w) >= 3]
            if art_tokens and not any(tok in joined_art for tok in art_tokens):
                continue

            dur_sec = item.get("duration_seconds")
            return yt_artists[0], yt_title, int(dur_sec) if dur_sec else None
    except Exception as e:
        print(f"   -> [YTMusic] Ошибка проверки: {e}", flush=True)
    return None


def download_from_muzofond(artist: str, title: str, target_dir: Path, expected_dur: int | None = None) -> str | None:
    s = requests.Session()
    s.headers.update(HEADERS)

    clean_artist = clean_query(artist)
    clean_title = clean_query(title)
    q_text = f"{clean_artist} {clean_title}".strip()
    search_path = chr(47).join(["", "search", quote(q_text)])
    search_url = urlunparse(("https", "muzofond.fm", search_path, "", "", ""))

    art_tokens = [w for w in re.findall(r"\w+", clean_artist.lower()) if len(w) >= 3]
    tit_tokens = [w for w in re.findall(r"\w+", clean_title.lower()) if len(w) >= 3]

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
            if _has_bad_tag(row_text, q_text):
                continue

            row_low = row_text.lower()
            if art_tokens and not any(tok in row_low for tok in art_tokens):
                continue
            if tit_tokens and not any(tok in row_low for tok in tit_tokens):
                continue

            dur_el = li.select_one(".duration")
            row_dur = _parse_duration_sec(dur_el.get_text(strip=True)) if dur_el else None
            if expected_dur and row_dur and abs(expected_dur - row_dur) > 15:
                continue

            candidates.append(mp3_url)

        for mp3_url in candidates[:3]:
            if not mp3_url.startswith("https://"):
                continue
            audio_resp = s.get(mp3_url, headers={"Referer": search_url}, timeout=25)
            ctype = audio_resp.headers.get("Content-Type", "").lower()
            if (
                audio_resp.status_code == 200
                and ("audio" in ctype or "octet-stream" in ctype)
                and _is_valid_mp3_bytes(audio_resp.content)
            ):
                safe_name = sanitize_filename(f"{artist} - {title}")[:140]
                out_path = target_dir / f"{safe_name}.mp3"
                out_path.write_bytes(audio_resp.content)
                out_path.chmod(0o600)
                return str(out_path)
    except Exception as e:
        print(f"   -> [Muzofond] Ошибка: {e}", flush=True)
    return None


def fetch_track(artist: str, title: str, target_dir: Path) -> str | None:
    target_dir.mkdir(parents=True, exist_ok=True)
    verified = verify_via_ytmusic(artist, title)
    if not verified:
        print(f"   -> [YTMusic] Трек не подтверждён (выдумка или кавер): {artist} - {title}", flush=True)
        return None

    real_artist, real_title, expected_dur = verified
    path = download_from_muzofond(real_artist, real_title, target_dir, expected_dur=expected_dur)
    if path:
        print(f"   -> Скачано (YTM + Muzofond): {Path(path).name}", flush=True)
        return path
    return None
