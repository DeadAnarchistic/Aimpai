import json
import os
import re
import shutil
import sqlite3
import subprocess
import sys
import time
import random
from pathlib import Path

sys.path.insert(0, "/home/Punk/AimpAI/src")
from aimpai.db import DB_PATH, HDD_MUSIC_DIR
from aimpai.fetcher import fetch_track

REPORT_PATH = Path("/home/Punk/AimpAI/audit_report.txt")

def norm(s: str) -> str:
    return re.sub(r"[^a-zа-яё0-9]", "", (s or "").lower())

def get_duration(path: str) -> float:
    try:
        out = subprocess.check_output(
            ["ffprobe", "-v", "quiet", "-print_format", "json", "-show_format", path],
            timeout=8
        )
        return float(json.loads(out).get("format", {}).get("duration", 0))
    except Exception:
        return 0.0

def parse_real_broken():
    text = REPORT_PATH.read_text(encoding="utf-8")
    blocks = [b.strip() for b in text.split("\n\n") if b.strip()]
    to_fix = []
    for b in blocks:
        lines = [l.strip() for l in b.splitlines()]
        m = re.match(r"^\[(\d+)\]\s+(.+?)\s+—\s+(.+)$", lines[0])
        if not m:
            continue
        tid, art, tit = int(m.group(1)), m.group(2), m.group(3)
        reason = lines[1].replace("Причина:", "").strip()
        fpath = lines[2].replace("Файл:", "").strip()

        # 1. Все обрезки (<55с) и битые файлы
        if "Слишком короткий" in reason or "Битый" in reason or "отсутствует" in reason:
            to_fix.append((tid, art, tit, fpath, reason))
            continue

        # 2. Явные подмены трека/минусовки
        if "minusovki" in reason.lower() or "минус" in reason.lower():
            to_fix.append((tid, art, tit, fpath, reason))
            continue

        # 3. Если в тегах записано совсем другое название песни
        tm = re.search(r"в тегах '(.+?)'", reason)
        if tm and " - " in tm.group(1):
            t_art, t_tit = tm.group(1).split(" - ", 1)
            n_tit, n_ttit = norm(tit), norm(t_tit)
            if len(n_tit) >= 4 and len(n_ttit) >= 4 and n_tit not in n_ttit and n_ttit not in n_tit:
                to_fix.append((tid, art, tit, fpath, reason))
                continue

        # 4. Огромное расхождение длительности (>75с — явный бутлег/другой трек)
        dm = re.search(r"файл (\d+)с vs эталон (\d+)с", reason)
        if dm and abs(int(dm.group(1)) - int(dm.group(2))) > 75:
            to_fix.append((tid, art, tit, fpath, reason))
            continue

        # 5. Имя файла на диске содержит совсем другое название песни
        stem = Path(fpath).stem
        if " - " in stem:
            f_tit = stem.split(" - ", 1)[1]
            n_tit, n_ftit = norm(tit), norm(f_tit)
            if len(n_tit) >= 5 and len(n_ftit) >= 5 and n_tit[:6] not in n_ftit and n_ftit[:6] not in n_tit:
                to_fix.append((tid, art, tit, fpath, reason))
                continue

    return to_fix

def main():
    broken = parse_real_broken()
    print(f"Отобрано реальных подмен и обрезков для перекачки: {len(broken)} шт.\n")
    for tid, art, tit, fp, r in broken:
        print(f"  [{tid}] {art} — {tit} -> {r}")

    ans = input("\nЗапустить автоматическую перекачку этих треков? [y/N]: ").strip().lower()
    if ans != "y":
        print("Отменено.")
        return

    conn = sqlite3.connect(DB_PATH)
    cur = conn.cursor()
    fixed = 0
    for idx, (tid, art, tit, old_path, reason) in enumerate(broken, 1):
        print(f"\n[{idx}/{len(broken)}] Перекачиваю: {art} — {tit}")
        old_p = Path(old_path)
        bak_p = old_p.with_suffix(old_p.suffix + ".bak") if old_p.exists() else None
        if bak_p:
            shutil.move(str(old_p), str(bak_p))
        try:
            new_path = fetch_track(art, tit, HDD_MUSIC_DIR)
            dur = get_duration(new_path) if new_path else 0.0
            if new_path and dur >= 55.0:
                cur.execute("UPDATE main_library SET status = 'downloaded', file_path = ? WHERE id = ?", (new_path, tid))
                conn.commit()
                if bak_p and bak_p.exists():
                    bak_p.unlink()
                fixed += 1
                print(f"   -> Успешно! Новая длительность: {int(dur)}с ({Path(new_path).name})")
            else:
                if new_path and Path(new_path).exists():
                    Path(new_path).unlink()
                if bak_p and bak_p.exists():
                    shutil.move(str(bak_p), str(old_p))
                print("   -> Не удалось найти лучшую версию, оставлен исходный файл.")
        except Exception as e:
            if bak_p and bak_p.exists():
                shutil.move(str(bak_p), str(old_p))
            print(f"   -> Ошибка: {e}")
        time.sleep(random.uniform(4, 9))

    conn.close()
    print(f"\nГотово! Успешно исправлено треков: {fixed}/{len(broken)}")

if __name__ == "__main__":
    main()
