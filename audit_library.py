import json
import re
import sqlite3
import subprocess
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path

DB_PATH = "/mnt/ssd_e/AimpAI/music.db"
REPORT_PATH = "/home/Punk/AimpAI/audit_report.txt"
DEEZER_HOST = "api." + "deezer.com"

def norm(s: str) -> str:
    return re.sub(r"[^a-zа-яё0-9]", "", (s or "").lower())

def probe_file(path: str):
    p = Path(path)
    if not p.exists() or p.stat().st_size < 150_000:
        return None, "", "", "Файл отсутствует или слишком маленький (<150 КБ)"
    try:
        out = subprocess.check_output(
            ["ffprobe", "-v", "quiet", "-print_format", "json", "-show_format", str(p)],
            timeout=8
        )
        fmt = json.loads(out).get("format", {})
        dur = float(fmt.get("duration", 0))
        tags = {k.lower(): v for k, v in (fmt.get("tags") or {}).items()}
        if dur < 55.0:
            return dur, tags.get("artist", ""), tags.get("title", ""), f"Слишком короткий ({int(dur)}с — возможно обрезок)"
        return dur, tags.get("artist", ""), tags.get("title", ""), None
    except Exception as e:
        return None, "", "", f"Битый аудиофайл ({e})"

def fetch_ref_duration(artist: str, title: str):
    try:
        q = urllib.parse.quote(f"{artist} {title}")
        url = f"https://{DEEZER_HOST}/search?q={q}&limit=3"
        req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
        with urllib.request.urlopen(req, timeout=6) as resp:
            data = json.loads(resp.read().decode("utf-8")).get("data", [])
        n_art, n_tit = norm(artist), norm(title)
        for item in data:
            r_art = norm(item.get("artist", {}).get("name", ""))
            r_tit = norm(item.get("title_short") or item.get("title", ""))
            if (n_art in r_art or r_art in n_art) and (n_tit in r_tit or r_tit in n_tit):
                return int(item.get("duration", 0)), item.get("artist", {}).get("name", ""), item.get("title", "")
    except Exception:
        pass
    return None, "", ""

def audit_row(row):
    tid, artist, title, fpath = row
    if not fpath:
        return (tid, artist, title, fpath, "Нет пути к файлу в БД")
    dur, tag_art, tag_tit, err = probe_file(fpath)
    if err:
        return (tid, artist, title, fpath, err)

    # 1. Сверка встроенных ID3-тегов, если они заполнены и не мусорные
    if tag_art and len(norm(tag_art)) >= 3 and "unknown" not in tag_art.lower():
        if norm(artist) not in norm(tag_art) and norm(tag_art) not in norm(artist):
            return (tid, artist, title, fpath, f"Несовпадение ID3-исполнителя: в тегах '{tag_art} - {tag_tit}'")

    # 2. Сверка длительности с эталонным каталогом
    ref_dur, ref_art, ref_tit = fetch_ref_duration(artist, title)
    if ref_dur and ref_dur > 40 and dur:
        diff = abs(int(dur) - ref_dur)
        if diff > 24:
            return (tid, artist, title, fpath, f"Расхождение длительности: файл {int(dur)}с vs эталон {ref_dur}с ('{ref_art} - {ref_tit}')")
    return None

def main():
    conn = sqlite3.connect(DB_PATH)
    rows = conn.execute("SELECT id, artist, title, file_path FROM main_library WHERE status = 'downloaded' OR file_path IS NOT NULL").fetchall()
    print(f"Всего треков для проверки: {len(rows)}...")
    suspects = []
    with ThreadPoolExecutor(max_workers=8) as ex:
        futures = {ex.submit(audit_row, r): r for r in rows}
        for idx, fut in enumerate(as_completed(futures), 1):
            res = fut.result()
            if res:
                suspects.append(res)
            if idx % 100 == 0 or idx == len(rows):
                print(f"Проверено: {idx}/{len(rows)} | Подозрительных: {len(suspects)}")

    with open(REPORT_PATH, "w", encoding="utf-8") as f:
        for tid, art, tit, fp, reason in suspects:
            f.write(f"[{tid}] {art} — {tit}\n    Причина: {reason}\n    Файл: {fp}\n\n")
    print(f"\nГотово! Найдено подозрительных треков: {len(suspects)}. Подробный отчёт: {REPORT_PATH}")

if __name__ == "__main__":
    main()
