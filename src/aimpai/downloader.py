import re
import time
import random
import subprocess
from pathlib import Path
from aimpai.db import get_connection, can_download_more, HDD_MUSIC_DIR
from aimpai.fetcher import fetch_track

TXT_FILE = Path("playlist.txt")


def sanitize_filename(name: str) -> str:
    return re.sub(r'[\\/*?:"<>|]', "", name).strip()


def import_txt_to_db(conn):
    if not TXT_FILE.exists():
        print(f"Файл {TXT_FILE} не найден в корне проекта!")
        return

    cur = conn.cursor()
    added = 0
    with open(TXT_FILE, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            clean_line = re.sub(r"^\d+\.\s*", "", line)
            if " - " in clean_line:
                artist, title = clean_line.split(" - ", 1)
                cur.execute(
                    "INSERT OR IGNORE INTO main_library (artist, title) VALUES (?, ?)",
                    (artist.strip(), title.strip())
                )
                if cur.rowcount > 0:
                    added += 1
    conn.commit()
    print(f"Импорт завершен. Новых уникальных треков добавлено в БД: {added}")


def run_downloader():
    HDD_MUSIC_DIR.mkdir(parents=True, exist_ok=True)
    conn = get_connection()
    import_txt_to_db(conn)

    cur = conn.cursor()
    cur.execute("SELECT id, artist, title FROM main_library WHERE status = 'pending'")
    tracks = cur.fetchall()
    print(f"В очереди на скачивание: {len(tracks)} треков.")

    for track_id, artist, title in tracks:
        if not can_download_more():
            print("Достигнут лимит 1500 ГБ на HDD! Загрузка остановлена.")
            break

        print(f"[{track_id}] Ищу: {artist} - {title}")
        try:
            file_path = fetch_track(artist, title, HDD_MUSIC_DIR)
            if file_path:
                cur.execute(
                    "UPDATE main_library SET status = 'downloaded', file_path = ? WHERE id = ?",
                    (file_path, track_id)
                )
            else:
                cur.execute("UPDATE main_library SET status = 'failed' WHERE id = ?", (track_id,))
                print("   -> Не найдено в ру-источниках.")
        except Exception as e:
            print(f"   -> Ошибка: {e}")

        conn.commit()
        time.sleep(random.uniform(15, 30))

    conn.close()


if __name__ == "__main__":
    run_downloader()
