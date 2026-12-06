import shutil
import subprocess
import sys
import time
from pathlib import Path
from aimpai.db import HDD_MUSIC_DIR, get_connection

TEMP_ID_OFFSET = 1_000_000
_rec_proc = None


def ensure_recommender_running():
    global _rec_proc
    if _rec_proc is not None and _rec_proc.poll() is None:
        return
    try:
        out = subprocess.check_output(["pgrep", "-f", "aimpai.recommender"], text=True)
        if out.strip():
            return
    except Exception:
        pass
    _rec_proc = subprocess.Popen([sys.executable, "-m", "aimpai.recommender"])


def trigger_pc_wave(mode: str, seed_track_id: int | None) -> str:
    ensure_recommender_running()
    conn = get_connection()
    cur = conn.cursor()
    label = "Моя ИИ-волна (новые треки)"
    if mode == "track" and seed_track_id is not None:
        cur.execute("SELECT artist, title, file_path FROM main_library WHERE id = ?", (seed_track_id,))
        row = cur.fetchone()
        if row:
            art, tit, fpath = row
            label = f"ИИ-волна: {art} — {tit}"
            cur.execute("DELETE FROM temp_tracks WHERE wave_type = 'track' AND seed_info NOT LIKE ?", (f"%{art} - {tit}%",))
            cur.execute(
                "UPDATE wave_state SET track_active = 1, general_active = 0, seed_artist = ?, seed_title = ?, seed_path = ? WHERE id = 1",
                (art, tit, fpath or "")
            )
    else:
        cur.execute("UPDATE wave_state SET general_active = 1, track_active = 0 WHERE id = 1")
    conn.commit()
    conn.close()
    return label


def collect_fresh_temp_tracks(wave_type: str, exclude_virtual_ids: set[int], limit: int = 15, wait_sec: float = 10.0) -> list[dict]:
    deadline = time.time() + wait_sec
    while True:
        conn = get_connection()
        cur = conn.cursor()
        cur.execute(
            "SELECT id, artist, title, file_path, similarity_score FROM temp_tracks WHERE wave_type = ? ORDER BY id DESC LIMIT 40",
            (wave_type,)
        )
        rows = cur.fetchall()
        conn.close()

        valid = []
        for tid, art, tit, fpath, score in rows:
            vid = TEMP_ID_OFFSET + tid
            if vid in exclude_virtual_ids:
                continue
            p = Path(fpath) if fpath else None
            if p and p.exists():
                valid.append({
                    "id": vid,
                    "artist": art or "Unknown",
                    "title": tit or "Track",
                    "file_name": p.name,
                    "file_size": p.stat().st_size,
                    "taste_weight": float(score or 0.85),
                    "play_count": 0,
                    "local_path": str(p),
                })
                if len(valid) >= limit:
                    break
        if len(valid) >= 1 or time.time() >= deadline:
            return valid
        time.sleep(1.0)


def promote_temp_track_to_library(virtual_id: int) -> bool:
    if virtual_id < TEMP_ID_OFFSET:
        return False
    temp_id = virtual_id - TEMP_ID_OFFSET
    conn = get_connection()
    cur = conn.cursor()
    cur.execute("SELECT artist, title, file_path FROM temp_tracks WHERE id = ?", (temp_id,))
    row = cur.fetchone()
    if not row:
        conn.close()
        return False
    art, tit, fpath = row
    src = Path(fpath) if fpath else None
    if src and src.exists():
        HDD_MUSIC_DIR.mkdir(parents=True, exist_ok=True)
        dst = HDD_MUSIC_DIR / src.name
        if not dst.exists():
            shutil.copy2(src, dst)
        cur.execute(
            "INSERT OR IGNORE INTO main_library (artist, title, file_path, status, taste_weight) VALUES (?, ?, ?, 'downloaded', 1.35)",
            (art, tit, str(dst))
        )
        cur.execute("DELETE FROM temp_tracks WHERE id = ?", (temp_id,))
        conn.commit()
    conn.close()
    return True
