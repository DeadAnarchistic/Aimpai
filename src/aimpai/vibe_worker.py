import json
import random
import shutil
from datetime import datetime
from pathlib import Path
import numpy as np
from sklearn.cluster import KMeans
from aimpai.db import APP_DIR, get_connection

DISCOVERY_DIR = APP_DIR / "discovery_cache"
DISCOVERY_DIR.mkdir(parents=True, exist_ok=True)
DISCOVERY_ID_OFFSET = 2_000_000


def harvest_temp_to_discovery(max_pool_size: int = 200):
    conn = get_connection()
    cur = conn.cursor()
    cnt = cur.execute("SELECT COUNT(*) FROM discovery_pool").fetchone()[0]
    if cnt >= max_pool_size:
        conn.close()
        return

    rows = cur.execute(
        "SELECT id, artist, title, file_path, similarity_score FROM temp_tracks WHERE similarity_score >= 0.62 ORDER BY id DESC LIMIT 40"
    ).fetchall()
    for _, art, tit, fpath, score in rows:
        if not art or not tit or not fpath:
            continue
        src = Path(fpath)
        if not src.exists():
            continue
        exists = cur.execute("SELECT 1 FROM main_library WHERE artist = ? AND title = ?", (art, tit)).fetchone()
        if exists:
            continue
        disliked = cur.execute("SELECT 1 FROM disliked_tracks WHERE artist = ? AND title = ?", (art, tit)).fetchone()
        if disliked:
            continue
        dst = DISCOVERY_DIR / src.name
        if not dst.exists():
            try:
                shutil.copy2(src, dst)
            except OSError:
                continue
        cur.execute(
            "INSERT OR IGNORE INTO discovery_pool (artist, title, file_path, similarity_score) VALUES (?, ?, ?, ?)",
            (art, tit, str(dst), float(score or 0.8))
        )
    conn.commit()
    conn.close()


def cluster_library_vibes(n_clusters: int = 3):
    conn = get_connection()
    cur = conn.cursor()
    rows = cur.execute("SELECT id, embedding FROM main_library WHERE embedding IS NOT NULL").fetchall()
    valid = []
    for tid, blob in rows:
        vec = np.frombuffer(blob, dtype=np.float32)
        if vec.shape == (512,):
            valid.append((tid, vec))
    if len(valid) < n_clusters * 3:
        conn.close()
        return

    X = np.vstack([v[1] for v in valid])
    km = KMeans(n_clusters=n_clusters, random_state=42, n_init=10)
    labels = km.fit_predict(X)
    for (tid, _), lbl in zip(valid, labels):
        cur.execute("UPDATE main_library SET vibe_cluster = ? WHERE id = ?", (int(lbl), tid))

    d_rows = cur.execute("SELECT id, embedding FROM discovery_pool WHERE embedding IS NOT NULL").fetchall()
    for did, blob in d_rows:
        vec = np.frombuffer(blob, dtype=np.float32)
        if vec.shape == (512,):
            lbl = int(km.predict(vec.reshape(1, -1))[0])
            cur.execute("UPDATE discovery_pool SET vibe_cluster = ? WHERE id = ?", (lbl, did))

    conn.commit()
    conn.close()


def _pack_lib_item(row) -> dict | None:
    tid, art, tit, fpath, weight, plays = row
    p = Path(fpath) if fpath else None
    if not p or not p.exists():
        return None
    return {
        "id": tid, "artist": art, "title": tit, "file_name": p.name,
        "file_size": p.stat().st_size, "taste_weight": float(weight or 1.0),
        "play_count": int(plays or 0), "source": "collection"
    }


def _pack_disc_item(row) -> dict | None:
    did, art, tit, fpath, score = row
    p = Path(fpath) if fpath else None
    if not p or not p.exists():
        return None
    return {
        "id": DISCOVERY_ID_OFFSET + did, "artist": art, "title": tit, "file_name": p.name,
        "file_size": p.stat().st_size, "taste_weight": float(score or 0.85),
        "play_count": 0, "source": "discovery"
    }


def rebuild_daily_playlists():
    harvest_temp_to_discovery(max_pool_size=250)
    cluster_library_vibes(3)
    conn = get_connection()
    cur = conn.cursor()

    def build_mix(lib_rows, disc_rows, limit=16):
        lib_items = [x for x in (_pack_lib_item(r) for r in lib_rows) if x]
        disc_items = [x for x in (_pack_disc_item(r) for r in disc_rows) if x]
        random.shuffle(lib_items)
        random.shuffle(disc_items)
        out, used_artists = [], set()
        li, di = 0, 0
        while len(out) < limit and (li < len(lib_items) or di < len(disc_items)):
            pick_disc = (len(out) % 2 == 1) and di < len(disc_items)
            cand = disc_items[di] if pick_disc else (lib_items[li] if li < len(lib_items) else disc_items[di])
            if pick_disc or li >= len(lib_items):
                di += 1
            else:
                li += 1
            if cand["artist"].lower() in used_artists and len(out) < limit - 2:
                continue
            used_artists.add(cand["artist"].lower())
            out.append(cand)
        return out

    daily_lib = cur.execute(
        "SELECT id, artist, title, file_path, taste_weight, play_count FROM main_library WHERE status = 'downloaded' ORDER BY taste_weight DESC, play_count DESC LIMIT 35"
    ).fetchall()
    daily_disc = cur.execute(
        "SELECT id, artist, title, file_path, similarity_score FROM discovery_pool ORDER BY used_count ASC, similarity_score DESC LIMIT 25"
    ).fetchall()

    v0_names = [('Ночной эфир', 'Поздний час, тишина и меланхолия'), ('После полуночи', 'Спокойные частоты для ночной дороги'), ('Низкие частоты', 'Спокойный, вязкий звук для усталой головы')]
    v1_names = [('Гараж и перегруз', 'Плотный звук, ритм и резкий темп'), ('Белый шум', 'Быстрый темп, грязь и гитарный напор'), ('Без тормозов', 'Резкая подача и высокий ритм')]
    v2_names = [('Вне эфира', 'Редкие треки и неочевидные связки'), ('Скрытая дорожка', 'То, что редко попадает в основной поток'), ('Другая сторона', 'Неожиданный срез твоей медиатеки и находок')]

    t0, s0 = random.choice(v0_names)
    t1, s1 = random.choice(v1_names)
    t2, s2 = random.choice(v2_names)
    specs = [
        ("daily", "Плейлист дня", "Собрано на основе твоих фаворитов и свежих находок", daily_lib, daily_disc),
        ("vibe_0", t0, s0,
         cur.execute("SELECT id, artist, title, file_path, taste_weight, play_count FROM main_library WHERE status = 'downloaded' AND vibe_cluster = 0 LIMIT 30").fetchall(),
         cur.execute("SELECT id, artist, title, file_path, similarity_score FROM discovery_pool WHERE vibe_cluster = 0 LIMIT 20").fetchall()),
        ("vibe_1", t1, s1,
         cur.execute("SELECT id, artist, title, file_path, taste_weight, play_count FROM main_library WHERE status = 'downloaded' AND vibe_cluster = 1 LIMIT 30").fetchall(),
         cur.execute("SELECT id, artist, title, file_path, similarity_score FROM discovery_pool WHERE vibe_cluster = 1 LIMIT 20").fetchall()),
        ("vibe_2", t2, s2,
         cur.execute("SELECT id, artist, title, file_path, taste_weight, play_count FROM main_library WHERE status = 'downloaded' AND vibe_cluster = 2 LIMIT 30").fetchall(),
         cur.execute("SELECT id, artist, title, file_path, similarity_score FROM discovery_pool WHERE vibe_cluster = 2 LIMIT 20").fetchall()),
    ]

    now_str = datetime.now().strftime("%Y-%m-%d %H:%M")
    for slug, title, sub, l_rows, d_rows in specs:
        items = build_mix(l_rows, d_rows, limit=16)
        cur.execute(
            "INSERT OR REPLACE INTO daily_playlists (slug, title, subtitle, track_items_json, updated_at) VALUES (?, ?, ?, ?, ?)",
            (slug, title, sub, json.dumps(items, ensure_ascii=False), now_str)
        )
    conn.commit()
    conn.close()
