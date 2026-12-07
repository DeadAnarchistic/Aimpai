import json
import shutil
import subprocess
import sys
import time
from pathlib import Path
import numpy as np
from aimpai.db import HDD_MUSIC_DIR, TEMP_CACHE_DIR, get_connection

TEMP_ID_OFFSET = 1_000_000
_rec_proc = None
_engine_enabled = False


def ensure_recommender_running():
    global _rec_proc, _engine_enabled
    _engine_enabled = True
    if _rec_proc is not None and _rec_proc.poll() is None:
        return
    try:
        out = subprocess.check_output(["pgrep", "-f", "aimpai.recommender"], text=True)
        if out.strip():
            return
    except Exception:
        pass
    conn = get_connection()
    conn.execute("UPDATE wave_state SET general_active = 1 WHERE id = 1")
    conn.commit()
    conn.close()
    _rec_proc = subprocess.Popen([sys.executable, "-m", "aimpai.recommender"])


def _resolve_seed_track(conn, seed_track_id: int) -> tuple[str, str, str] | None:
    cur = conn.cursor()
    if seed_track_id >= TEMP_ID_OFFSET:
        tid = seed_track_id - TEMP_ID_OFFSET
        row = cur.execute("SELECT artist, title, file_path FROM temp_tracks WHERE id = ?", (tid,)).fetchone()
        return (row[0], row[1], row[2] or "") if row else None
    row = cur.execute("SELECT artist, title, file_path FROM main_library WHERE id = ?", (seed_track_id,)).fetchone()
    return (row[0], row[1], row[2] or "") if row else None


def trigger_pc_wave(mode: str, seed_track_id: int | None, is_fresh_start: bool = False) -> tuple[str, bool]:
    ensure_recommender_running()
    conn = get_connection()
    cur = conn.cursor()
    label = "Моя ИИ-волна (новые треки)"
    seed_changed = False

    if mode == "track" and seed_track_id is not None:
        seed = _resolve_seed_track(conn, seed_track_id)
        if seed:
            art, tit, fpath = seed
            label = f"ИИ-волна: {art} — {tit}"
            prev = cur.execute("SELECT track_active, seed_artist, seed_title FROM wave_state WHERE id = 1").fetchone()
            if is_fresh_start or not prev or not prev[0] or prev[1] != art or prev[2] != tit:
                seed_changed = True
                cur.execute("DELETE FROM temp_tracks WHERE wave_type IN ('track', 'served')")
                cur.execute("UPDATE wave_state SET session_embedding = NULL, session_likes = '[]', session_skips = '[]' WHERE id = 1")
            cur.execute(
                "UPDATE wave_state SET track_active = 1, general_active = 0, seed_artist = ?, seed_title = ?, seed_path = ? WHERE id = 1",
                (art, tit, fpath)
            )
    else:
        prev = cur.execute("SELECT general_active FROM wave_state WHERE id = 1").fetchone()
        if is_fresh_start or not prev or not prev[0]:
            seed_changed = True
            cur.execute("DELETE FROM temp_tracks WHERE wave_type IN ('general', 'served')")
            cur.execute("UPDATE wave_state SET session_embedding = NULL, session_likes = '[]', session_skips = '[]' WHERE id = 1")
        cur.execute("UPDATE wave_state SET general_active = 1, track_active = 0 WHERE id = 1")

    conn.commit()
    conn.close()
    return label, seed_changed


def register_session_feedback(artist: str, title: str, is_positive: bool = True):
    if not artist and not title:
        return
    conn = get_connection()
    cur = conn.cursor()
    row = cur.execute("SELECT session_likes, session_skips, session_embedding FROM wave_state WHERE id = 1").fetchone()
    if not row:
        conn.close()
        return

    try:
        likes = json.loads(row[0] or "[]")
    except Exception:
        likes = []
    try:
        skips = json.loads(row[1] or "[]")
    except Exception:
        skips = []

    entry = {"artist": artist, "title": title}
    if is_positive:
        likes = [x for x in likes if x != entry][-3:] + [entry]
        skips = []
    else:
        skips = [x for x in skips if x != entry][-3:] + [entry]
        if len(skips) >= 2:
            cur.execute("DELETE FROM temp_tracks WHERE wave_type IN ('general', 'track')")

    m_row = cur.execute("SELECT embedding FROM main_library WHERE artist = ? AND title = ?", (artist, title)).fetchone()
    track_blob = m_row[0] if (m_row and m_row[0]) else None
    if not track_blob:
        d_row = cur.execute("SELECT embedding FROM disliked_tracks WHERE artist = ? AND title = ?", (artist, title)).fetchone()
        track_blob = d_row[0] if (d_row and d_row[0]) else None

    sess_blob = row[2]
    if track_blob:
        t_vec = np.frombuffer(track_blob, dtype=np.float32)
        if t_vec.shape == (512,):
            if sess_blob:
                s_vec = np.frombuffer(sess_blob, dtype=np.float32)
                if s_vec.shape == (512,):
                    alpha = 0.30 if is_positive else -0.25
                    new_vec = s_vec + alpha * t_vec
                    norm = np.linalg.norm(new_vec)
                    if norm > 1e-8:
                        sess_blob = (new_vec / norm).astype(np.float32).tobytes()
            elif is_positive:
                sess_blob = t_vec.astype(np.float32).tobytes()

    cur.execute(
        "UPDATE wave_state SET session_likes = ?, session_skips = ?, session_embedding = ? WHERE id = 1",
        (json.dumps(likes, ensure_ascii=False), json.dumps(skips, ensure_ascii=False), sess_blob)
    )
    conn.commit()
    conn.close()


DISCOVERY_ID_OFFSET = 2_000_000


def _get_target_vector(conn) -> np.ndarray | None:
    cur = conn.cursor()
    row = cur.execute("SELECT track_active, seed_artist, seed_title, session_embedding FROM wave_state WHERE id = 1").fetchone()
    if not row:
        return None
    track_active, s_art, s_tit, sess_blob = row
    seed_vec = None
    if track_active and s_art and s_tit:
        m = cur.execute("SELECT embedding FROM main_library WHERE artist = ? AND title = ?", (s_art, s_tit)).fetchone()
        if m and m[0]:
            v = np.frombuffer(m[0], dtype=np.float32)
            if v.shape == (512,) and np.linalg.norm(v) > 1e-8:
                seed_vec = v / np.linalg.norm(v)
    if seed_vec is None:
        rows = cur.execute("SELECT embedding, COALESCE(taste_weight, 1.0) FROM main_library WHERE embedding IS NOT NULL ORDER BY taste_weight DESC LIMIT 40").fetchall()
        vecs = [np.frombuffer(b, dtype=np.float32) * float(w) for b, w in rows if b and len(b) == 2048]
        if vecs:
            avg = np.mean(vecs, axis=0)
            if np.linalg.norm(avg) > 1e-8:
                seed_vec = avg / np.linalg.norm(avg)
    if sess_blob and len(sess_blob) == 2048:
        sv = np.frombuffer(sess_blob, dtype=np.float32)
        if np.linalg.norm(sv) > 1e-8:
            sv = sv / np.linalg.norm(sv)
            if seed_vec is not None:
                mix = 0.55 * seed_vec + 0.45 * sv
                return mix / (np.linalg.norm(mix) + 1e-8)
            return sv
    return seed_vec


def collect_fresh_temp_tracks(wave_type: str, exclude_virtual_ids: set[int], limit: int = 15, wait_sec: float = 2.0) -> list[dict]:
    conn = get_connection()
    cur = conn.cursor()
    target_vec = _get_target_vector(conn)

    # 1. Кандидаты из личной коллекции (~60%) с языковым фильтром по стартовому треку
    import re as _re
    s_row = cur.execute("SELECT track_active, seed_artist, seed_title FROM wave_state WHERE id = 1").fetchone()
    seed_cyr = bool(_re.search(r"[а-яА-ЯёЁ]", f"{s_row[1]} {s_row[2]}")) if (s_row and s_row[0] and (s_row[1] or s_row[2])) else None
    lib_rows = cur.execute("SELECT id, artist, title, file_path, embedding, COALESCE(taste_weight, 1.0) FROM main_library WHERE status = 'downloaded'").fetchall()
    if seed_cyr is not None:
        filtered_lib = [r for r in lib_rows if bool(_re.search(r"[а-яА-ЯёЁ]", f"{r[1]} {r[2]}")) == seed_cyr]
        if len(filtered_lib) >= 8:
            lib_rows = filtered_lib
    scored_lib = []
    for tid, art, tit, fpath, blob, w in lib_rows:
        if tid in exclude_virtual_ids:
            continue
        p = Path(fpath) if fpath else None
        if not p or not p.exists():
            continue
        sim = 0.5
        if target_vec is not None and blob and len(blob) == 2048:
            v = np.frombuffer(blob, dtype=np.float32)
            n = np.linalg.norm(v)
            if n > 1e-8:
                sim = float(np.dot(target_vec, v / n))
        scored_lib.append((sim + np.random.uniform(-0.04, 0.04), {
            "id": tid, "artist": art, "title": tit, "file_name": p.name,
            "file_size": p.stat().st_size, "taste_weight": float(w), "play_count": 0, "local_path": str(p)
        }))
    scored_lib.sort(key=lambda x: x[0], reverse=True)
    lib_pool = [x[1] for x in scored_lib[:25]]

    # 2. Кандидаты из находок (temp_tracks + discovery_pool, ~40%)
    disc_pool = []
    t_rows = cur.execute("SELECT id, artist, title, file_path, similarity_score FROM temp_tracks WHERE wave_type IN (?, 'served') ORDER BY id DESC LIMIT 40", (wave_type,)).fetchall()
    for tid, art, tit, fpath, score in t_rows:
        vid = TEMP_ID_OFFSET + tid
        if vid in exclude_virtual_ids:
            continue
        p = Path(fpath) if fpath else None
        if p and p.exists():
            disc_pool.append({
                "id": vid, "artist": art or "Unknown", "title": tit or "Track", "file_name": p.name,
                "file_size": p.stat().st_size, "taste_weight": float(score or 0.85), "play_count": 0, "local_path": str(p)
            })
            cur.execute("UPDATE temp_tracks SET wave_type = 'served' WHERE id = ?", (tid,))

    d_rows = cur.execute("SELECT id, artist, title, file_path, similarity_score FROM discovery_pool ORDER BY used_count ASC, similarity_score DESC LIMIT 40").fetchall()
    for did, art, tit, fpath, score in d_rows:
        vid = DISCOVERY_ID_OFFSET + did
        if vid in exclude_virtual_ids:
            continue
        p = Path(fpath) if fpath else None
        if p and p.exists():
            disc_pool.append({
                "id": vid, "artist": art, "title": tit, "file_name": p.name,
                "file_size": p.stat().st_size, "taste_weight": float(score or 0.85), "play_count": 0, "local_path": str(p)
            })

    conn.commit()
    conn.close()

    # 3. Гибридный микс: 2 трека коллекции -> 1 находка
    mixed, used_art = [], set()
    li, di = 0, 0
    while len(mixed) < limit and (li < len(lib_pool) or di < len(disc_pool)):
        want_disc = (len(mixed) % 3 == 2) and di < len(disc_pool)
        cand = disc_pool[di] if want_disc else (lib_pool[li] if li < len(lib_pool) else disc_pool[di])
        if want_disc or li >= len(lib_pool):
            di += 1
        else:
            li += 1
        if cand["artist"].lower() in used_art and len(mixed) < limit - 2:
            continue
        used_art.add(cand["artist"].lower())
        mixed.append(cand)
    return mixed


def promote_temp_track_to_library(virtual_id: int, artist: str = "", title: str = "", file_name: str = "") -> bool:
    if virtual_id < TEMP_ID_OFFSET:
        return False
    temp_id = virtual_id - TEMP_ID_OFFSET
    conn = get_connection()
    cur = conn.cursor()
    cur.execute("SELECT artist, title, file_path FROM temp_tracks WHERE id = ?", (temp_id,))
    row = cur.fetchone()
    if not row and file_name:
        cand = TEMP_CACHE_DIR / file_name
        if cand.exists():
            row = (artist or cand.stem.split(" - ")[0], title or cand.stem, str(cand))
    if row:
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
            conn.commit()
        conn.close()
        register_session_feedback(art, tit, is_positive=True)
        return True
    conn.close()
    return True


def is_recommender_running() -> bool:
    return _engine_enabled


def stop_recommender():
    global _rec_proc, _engine_enabled
    _engine_enabled = False
    conn = get_connection()
    conn.execute("UPDATE wave_state SET general_active = 0, track_active = 0 WHERE id = 1")
    conn.commit()
    conn.close()
    if _rec_proc is not None and _rec_proc.poll() is None:
        _rec_proc.terminate()
        _rec_proc = None
    try:
        subprocess.run(["pkill", "-f", "aimpai.recommender"], check=False)
    except Exception:
        pass
