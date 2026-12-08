import base64
import os
import secrets
from pathlib import Path
from typing import Optional

import uvicorn
from fastapi import Depends, FastAPI, Header, HTTPException
from fastapi.responses import FileResponse
from pydantic import BaseModel

from aimpai.db import HDD_MUSIC_DIR, TEMP_CACHE_DIR, get_connection
from aimpai.ai_wave_bridge import TEMP_ID_OFFSET, DISCOVERY_ID_OFFSET, trigger_pc_wave, collect_fresh_temp_tracks, promote_temp_track_to_library, register_session_feedback, ensure_recommender_running, stop_recommender, is_recommender_running

app = FastAPI(title="AimpAI Sync Server", version="1.0.0")

# Токен безопасности (можно задать через переменную окружения AIMPAI_SYNC_TOKEN)
SYNC_TOKEN = os.environ.get("AIMPAI_SYNC_TOKEN", "aimpai_local_secret_2026")
RESOLVED_MUSIC_DIR = HDD_MUSIC_DIR.resolve()
RESOLVED_TEMP_DIR = TEMP_CACHE_DIR.resolve()


def verify_token(x_sync_token: Optional[str] = Header(None)):
    if not x_sync_token or not secrets.compare_digest(x_sync_token, SYNC_TOKEN):
        raise HTTPException(status_code=401, detail="Неверный токен синхронизации")


class TrackSyncItem(BaseModel):
    id: int
    artist: str
    title: str
    file_name: str
    file_size: int
    mtime: int = 0
    taste_weight: float
    play_count: int
    embedding_b64: Optional[str] = None
    cover_url: str = ""


class DislikedSyncItem(BaseModel):
    artist: str
    title: str
    embedding_b64: Optional[str] = None
    cover_url: str = ""


class SyncManifestResponse(BaseModel):
    total_tracks: int
    tracks: list[TrackSyncItem]
    disliked: list[DislikedSyncItem]


def _encode_blob(blob: Optional[bytes]) -> Optional[str]:
    if not blob:
        return None
    return base64.b64encode(blob).decode("ascii")


def _is_safe_audio_path(file_path: Path) -> bool:
    try:
        resolved = file_path.resolve()
        return resolved.is_file() and (resolved.is_relative_to(RESOLVED_MUSIC_DIR) or resolved.is_relative_to(RESOLVED_TEMP_DIR))
    except Exception:
        return False


@app.get("/api/ping")
def ping():
    return {"status": "ok", "service": "AimpAI Sync Server", "engine_running": is_recommender_running()}


@app.get("/api/sync/manifest", response_model=SyncManifestResponse, dependencies=[Depends(verify_token)])
def get_sync_manifest():
    """Отдает список всех скачанных треков с CLAP-векторами и список дизлайков."""
    conn = get_connection()
    cur = conn.cursor()

    cur.execute("""
        SELECT id, artist, title, file_path, taste_weight, play_count, embedding, COALESCE(cover_url, '')
        FROM main_library
        WHERE status = 'downloaded' AND file_path IS NOT NULL
        ORDER BY id ASC
    """)
    rows = cur.fetchall()

    tracks: list[TrackSyncItem] = []
    for tid, artist, title, fpath_str, weight, pcount, emb_blob, cov_url in rows:
        p = Path(fpath_str)
        if not _is_safe_audio_path(p):
            continue

        tracks.append(
            TrackSyncItem(
                id=tid,
                artist=artist,
                title=title,
                file_name=p.name,
                file_size=p.stat().st_size, mtime=int(p.stat().st_mtime),
                taste_weight=float(weight if weight is not None else 1.0),
                play_count=int(pcount or 0),
                embedding_b64=_encode_blob(emb_blob), cover_url=cov_url or "",
            )
        )


    cur.execute("SELECT id, artist, title, file_path, similarity_score FROM temp_tracks ORDER BY id DESC LIMIT 60")
    for tid, artist, title, fpath_str, score in cur.fetchall():
        p = Path(fpath_str) if fpath_str else None
        if p and _is_safe_audio_path(p):
            tracks.append(TrackSyncItem(
                id=TEMP_ID_OFFSET + tid, artist=artist or "AI Wave", title=title or p.stem,
                file_name=p.name, file_size=p.stat().st_size, mtime=int(p.stat().st_mtime), taste_weight=float(score or 0.9), play_count=0, embedding_b64=None
            ))

    cur.execute("SELECT artist, title, embedding FROM disliked_tracks")
    disliked_rows = cur.fetchall()
    disliked = [
        DislikedSyncItem(
            artist=d_artist or "",
            title=d_title or "",
            embedding_b64=_encode_blob(d_emb),
        )
        for d_artist, d_title, d_emb in disliked_rows
    ]

    conn.close()
    return SyncManifestResponse(
        total_tracks=len(tracks),
        tracks=tracks,
        disliked=disliked,
    )


@app.get("/api/sync/temp_manifest", dependencies=[Depends(verify_token)])
def get_temp_manifest():
    conn = get_connection()
    rows = conn.execute("SELECT id, artist, title, file_path, similarity_score FROM temp_tracks ORDER BY id DESC LIMIT 60").fetchall()
    d_rows = conn.execute("SELECT id, artist, title, file_path, similarity_score FROM discovery_pool ORDER BY id DESC LIMIT 60").fetchall()
    conn.close()
    out = []
    for tid, art, tit, fpath, score in rows:
        p = Path(fpath) if fpath else None
        if p and p.exists():
            out.append({
                "id": TEMP_ID_OFFSET + tid,
                "artist": art or "Unknown",
                "title": tit or "Track",
                "file_name": p.name,
                "taste_weight": float(score or 0.85),
                "play_count": 0,
            })
    for did, art, tit, fpath, score in d_rows:
        p = Path(fpath) if fpath else None
        if p and p.exists():
            out.append({
                "id": DISCOVERY_ID_OFFSET + did,
                "artist": art or "Unknown",
                "title": tit or "Track",
                "file_name": p.name,
                "taste_weight": float(score or 0.85),
                "play_count": 0,
            })
    return {"tracks": out}


@app.get("/api/sync/track/{track_id}", dependencies=[Depends(verify_token)])
def download_track(track_id: int):
    if track_id >= DISCOVERY_ID_OFFSET:
        conn = get_connection()
        row = conn.execute("SELECT file_path FROM discovery_pool WHERE id = ?", (track_id - DISCOVERY_ID_OFFSET,)).fetchone()
        conn.close()
        if not row or not row[0] or not Path(row[0]).exists():
            raise HTTPException(status_code=404, detail="Discovery track not found")
        return FileResponse(path=Path(row[0]), media_type="audio/mpeg", filename=Path(row[0]).name)
    if track_id >= TEMP_ID_OFFSET:
        conn = get_connection()
        row = conn.execute("SELECT file_path FROM temp_tracks WHERE id = ?", (track_id - TEMP_ID_OFFSET,)).fetchone()
        conn.close()
        if not row or not row[0] or not _is_safe_audio_path(Path(row[0])):
            raise HTTPException(status_code=404, detail="Temp track not found")
        return FileResponse(path=Path(row[0]), media_type="audio/mpeg", filename=Path(row[0]).name)
    """Отдает MP3-файл трека по его ID в main_library."""
    conn = get_connection()
    cur = conn.cursor()
    cur.execute(
        "SELECT file_path FROM main_library WHERE id = ? AND status = 'downloaded'",
        (track_id,),
    )
    row = cur.fetchone()
    conn.close()

    if not row or not row[0]:
        raise HTTPException(status_code=404, detail="Трек не найден в БД")

    file_path = Path(row[0])
    if not _is_safe_audio_path(file_path):
        raise HTTPException(status_code=404, detail="Файл отсутствует на диске")

    return FileResponse(
        path=file_path,
        media_type="audio/mpeg",
        filename=file_path.name,
    )



import random
import numpy as np

class WaveRequest(BaseModel):
    mode: str = "general"
    seed_track_id: Optional[int] = None
    liked_ids: list[int] = []
    disliked_ids: list[int] = []
    recent_ids: list[int] = []
    limit: int = 40

class WaveResponse(BaseModel):
    mode: str
    label: str
    track_ids: list[int]

class FeedbackRequest(BaseModel):
    track_id: int
    action: str

@app.post("/api/feedback", dependencies=[Depends(verify_token)])
def post_feedback(req: FeedbackRequest):
    conn = get_connection()
    cur = conn.cursor()
    if req.action == "like" and req.track_id >= DISCOVERY_ID_OFFSET:
        row = conn.execute("SELECT artist, title, file_path FROM discovery_pool WHERE id = ?", (req.track_id - DISCOVERY_ID_OFFSET,)).fetchone()
        if row and row[2] and Path(row[2]).exists():
            import shutil
            HDD_MUSIC_DIR.mkdir(parents=True, exist_ok=True)
            dst = HDD_MUSIC_DIR / Path(row[2]).name
            if not dst.exists():
                shutil.copy2(row[2], dst)
            cur.execute("INSERT OR IGNORE INTO main_library (artist, title, file_path, status, taste_weight) VALUES (?, ?, ?, 'downloaded', 1.35)", (row[0], row[1], str(dst)))
            conn.commit()
        conn.close()
        if row:
            register_session_feedback(row[0], row[1], is_positive=True)
        return {"status": "promoted_discovery"}
    if req.action == "like" and req.track_id >= TEMP_ID_OFFSET:
        row = conn.execute("SELECT artist, title, file_path FROM temp_tracks WHERE id = ?", (req.track_id - TEMP_ID_OFFSET,)).fetchone()
        conn.close()
        promote_temp_track_to_library(req.track_id, row[0] if row else "", row[1] if row else "", Path(row[2]).name if (row and row[2]) else "")
        return {"status": "promoted"}
    art_fb, tit_fb = "", ""
    if req.track_id >= TEMP_ID_OFFSET:
        r_tmp = cur.execute("SELECT artist, title FROM temp_tracks WHERE id = ?", (req.track_id - TEMP_ID_OFFSET,)).fetchone()
        if r_tmp:
            art_fb, tit_fb = r_tmp[0] or "", r_tmp[1] or ""
    else:
        r_main = cur.execute("SELECT artist, title FROM main_library WHERE id = ?", (req.track_id,)).fetchone()
        if r_main:
            art_fb, tit_fb = r_main[0] or "", r_main[1] or ""

    if req.action == "unlike":
        if req.track_id < TEMP_ID_OFFSET:
            cur.execute("DELETE FROM main_library WHERE id = ?", (req.track_id,))
        conn.commit()
        conn.close()
        return {"status": "unliked"}
    if req.action == "like":
        cur.execute("UPDATE main_library SET taste_weight = MIN(3.0, COALESCE(taste_weight, 1.0) + 0.35) WHERE id = ?", (req.track_id,))
    elif req.action == "dislike":
        if req.track_id < TEMP_ID_OFFSET:
            cur.execute("UPDATE main_library SET taste_weight = MAX(0.15, COALESCE(taste_weight, 1.0) - 0.35) WHERE id = ?", (req.track_id,))
    conn.commit()
    conn.close()
    if art_fb or tit_fb:
        if req.action in ("like", "complete"):
            register_session_feedback(art_fb, tit_fb, is_positive=True)
        elif req.action in ("dislike", "skip"):
            register_session_feedback(art_fb, tit_fb, is_positive=False)
    return {"status": "ok"}

@app.post("/api/wave/recommend", response_model=WaveResponse, dependencies=[Depends(verify_token)])
def build_ai_wave(req: WaveRequest):
    w_type = "track" if req.mode == "track" else "general"
    lbl, _ = trigger_pc_wave(w_type, req.seed_track_id, is_fresh_start=(len(req.recent_ids) == 0))
    excl = set(req.recent_ids) | set(req.disliked_ids)
    fresh = collect_fresh_temp_tracks(w_type, exclude_virtual_ids=excl, limit=req.limit, wait_sec=4.0 if len(req.recent_ids) <= 1 else 2.5)
    ids = [x["id"] for x in fresh]
    if not ids:
        conn = get_connection()
        rows = conn.execute(
            "SELECT id, embedding, COALESCE(taste_weight, 1.0) FROM main_library WHERE status = 'downloaded' AND embedding IS NOT NULL"
        ).fetchall()
        conn.close()
        by_id = {}
        for tid, blob, w in rows:
            arr = np.frombuffer(blob, dtype=np.float32)
            if arr.shape == (512,) and np.linalg.norm(arr) > 1e-8:
                by_id[tid] = (arr / np.linalg.norm(arr), float(w))
        target = by_id[req.seed_track_id][0] if (req.seed_track_id in by_id) else None
        if target is None and by_id:
            vecs = [v for v, _ in by_id.values()]
            wts = [w for _, w in by_id.values()]
            avg = np.average(vecs, axis=0, weights=wts)
            if np.linalg.norm(avg) > 1e-8:
                target = avg / np.linalg.norm(avg)
        if target is not None:
            scored = []
            for tid, (vec, _) in by_id.items():
                if tid in excl or tid == req.seed_track_id:
                    continue
                scored.append((float(np.dot(target, vec)), tid))
            scored.sort(reverse=True)
            ids = [tid for _, tid in scored[:2]]
    return WaveResponse(mode=req.mode, label=lbl, track_ids=ids)
    conn = get_connection()
    cur = conn.cursor()
    cur.execute("SELECT id, artist, title, taste_weight, embedding FROM main_library WHERE status = 'downloaded' AND file_path IS NOT NULL")
    items = []
    for tid, artist, title, weight, blob in cur.fetchall():
        vec = None
        if blob:
            arr = np.frombuffer(blob, dtype=np.float32)
            if arr.shape == (512,) and np.linalg.norm(arr) > 1e-8:
                vec = arr / np.linalg.norm(arr)
        items.append({"id": tid, "artist": artist or "", "title": title or "", "weight": float(weight or 1.0), "vec": vec})
    conn.close()

    by_id = {it["id"]: it for it in items}
    liked_set, disliked_set, recent_set = set(req.liked_ids), set(req.disliked_ids), set(req.recent_ids[-15:])
    target_vec, label = None, "Моя ИИ-волна"

    if req.mode == "track" and req.seed_track_id in by_id:
        seed = by_id[req.seed_track_id]
        label = f"ИИ-волна: {seed['artist']} — {seed['title']}"
        target_vec = seed["vec"]
    else:
        vecs = [it["vec"] for it in items if it["vec"] is not None]
        weights = [max(0.05, it["weight"] * (1.8 if it["id"] in liked_set else (0.2 if it["id"] in disliked_set else 1.0))) for it in items if it["vec"] is not None]
        if vecs:
            target_vec = np.average(vecs, axis=0, weights=weights)
            target_vec /= max(np.linalg.norm(target_vec), 1e-8)

    scored = []
    for it in items:
        if req.mode == "track" and it["id"] == req.seed_track_id:
            continue
        score = float(np.dot(target_vec, it["vec"])) if (target_vec is not None and it["vec"] is not None) else 0.5
        score *= (0.85 + 0.15 * min(2.5, it["weight"]))
        if it["id"] in liked_set: score *= 1.15
        if it["id"] in disliked_set: score *= 0.35
        if it["id"] in recent_set: score *= 0.45
        scored.append((score + random.uniform(-0.04, 0.04), it))

    scored.sort(key=lambda x: x[0], reverse=True)
    res = [req.seed_track_id] if (req.mode == "track" and req.seed_track_id in by_id) else []
    recent_art = []
    pool = [it for _, it in scored]
    while pool and len(res) < req.limit:
        idx = next((i for i, c in enumerate(pool[:15]) if c["artist"].lower() not in recent_art[-2:]), 0)
        ch = pool.pop(idx)
        res.append(ch["id"])
        recent_art.append(ch["artist"].lower())
    return WaveResponse(mode=req.mode, label=label, track_ids=res)


from aimpai.fetcher import fetch_track_direct, search_tracks_online, fetch_track

class AddTrackRequest(BaseModel):
    artist: str
    title: str
    save_to_main: bool = False

@app.get("/api/search", dependencies=[Depends(verify_token)])
def api_search_tracks(q: str = ""):
    return {"results": search_tracks_online(q, limit=12)}

@app.post("/api/search/add", dependencies=[Depends(verify_token)])
def api_add_track(req: AddTrackRequest):
    conn = get_connection()
    cur = conn.cursor()
    row = cur.execute("SELECT id, file_path FROM main_library WHERE LOWER(artist)=LOWER(?) AND LOWER(title)=LOWER(?)", (req.artist, req.title)).fetchone()
    if row and row[1] and Path(row[1]).exists():
        conn.close()
        return {"status": "exists", "track_id": row[0]}

    target_dir = HDD_MUSIC_DIR if req.save_to_main else TEMP_CACHE_DIR
    fpath = fetch_track_direct(req.artist, req.title, target_dir)
    if not fpath:
        conn.close()
        raise HTTPException(status_code=404, detail="Не удалось скачать трек")

    if req.save_to_main:
        cur.execute(
            "INSERT OR REPLACE INTO main_library (artist, title, file_path, status, taste_weight) VALUES (?, ?, ?, 'downloaded', 1.5)",
            (req.artist, req.title, fpath)
        )
        track_id = cur.lastrowid
    else:
        cur.execute(
            "INSERT INTO temp_tracks (artist, title, file_path, similarity_score, wave_type) VALUES (?, ?, ?, 1.0, 'served')",
            (req.artist, req.title, fpath)
        )
        track_id = TEMP_ID_OFFSET + cur.lastrowid
    conn.commit()
    conn.close()
    return {"status": "ok", "track_id": track_id}


from aimpai.fetcher import fetch_track_direct, fetch_cover_url

@app.get("/api/cover", dependencies=[Depends(verify_token)])
def api_get_cover(artist: str = "", title: str = ""):
    conn = get_connection()
    row = conn.execute("SELECT cover_url FROM main_library WHERE LOWER(artist)=LOWER(?) AND LOWER(title)=LOWER(?)", (artist, title)).fetchone()
    url = row[0] if (row and row[0]) else ""
    if not url:
        url = fetch_cover_url(artist, title)
        if url:
            conn.execute("UPDATE main_library SET cover_url = ? WHERE LOWER(artist)=LOWER(?) AND LOWER(title)=LOWER(?)", (url, artist, title))
            conn.commit()
    conn.close()
    return {"cover_url": url}


@app.post("/api/engine/start", dependencies=[Depends(verify_token)])
def api_engine_start():
    ensure_recommender_running()
    return {"status": "started", "engine_running": True}

@app.post("/api/engine/stop", dependencies=[Depends(verify_token)])
def api_engine_stop():
    stop_recommender()
    return {"status": "stopped", "engine_running": False}


from fastapi.responses import Response
import requests as _req
from aimpai.fetcher import fetch_cover_url

@app.get("/api/cover/image", dependencies=[Depends(verify_token)])
def api_get_cover_image(artist: str = "", title: str = ""):
    conn = get_connection()
    row = conn.execute("SELECT cover_url FROM main_library WHERE LOWER(artist)=LOWER(?) AND LOWER(title)=LOWER(?)", (artist, title)).fetchone()
    url = row[0] if (row and row[0]) else ""
    if not url:
        url = fetch_cover_url(artist, title)
        if url:
            conn.execute("UPDATE main_library SET cover_url = ? WHERE LOWER(artist)=LOWER(?) AND LOWER(title)=LOWER(?)", (url, artist, title))
            conn.commit()
    conn.close()
    if not url:
        raise HTTPException(status_code=404, detail="No cover")
    try:
        r = _req.get(url, headers={"User-Agent": "Mozilla/5.0"}, timeout=8)
        if r.status_code == 200 and r.content:
            return Response(content=r.content, media_type="image/jpeg")
    except Exception:
        pass
    raise HTTPException(status_code=404, detail="Cover download failed")

if __name__ == "__main__":
    # Слушаем 0.0.0.0, чтобы сервер был доступен по локальному Wi-Fi и через Tailscale
    uvicorn.run("aimpai.sync_server:app", host="0.0.0.0", port=8765, reload=False)


import json as _json
from aimpai.vibe_worker import rebuild_daily_playlists


@app.get("/api/playlists/daily", dependencies=[Depends(verify_token)])
def get_daily_playlists():
    conn = get_connection()
    rows = conn.execute("SELECT slug, title, subtitle, track_items_json, updated_at FROM daily_playlists").fetchall()
    conn.close()
    if not rows:
        rebuild_daily_playlists()
        conn = get_connection()
        rows = conn.execute("SELECT slug, title, subtitle, track_items_json, updated_at FROM daily_playlists").fetchall()
        conn.close()
    out = []
    for slug, title, sub, items_json, upd in rows:
        try:
            items = _json.loads(items_json or "[]")
        except Exception:
            items = []
        out.append({"slug": slug, "title": title, "subtitle": sub, "updated_at": upd, "tracks": items})
    return {"playlists": out}


class RebuildRequest(BaseModel):
    played_ids: list[int] = []


@app.post("/api/playlists/rebuild", dependencies=[Depends(verify_token)])
def force_rebuild_daily_playlists(req: RebuildRequest = RebuildRequest()):
    if req.played_ids:
        conn = get_connection()
        for tid in req.played_ids:
            if tid < TEMP_ID_OFFSET:
                conn.execute("UPDATE main_library SET play_count = COALESCE(play_count, 0) + 1 WHERE id = ?", (tid,))
        conn.commit()
        conn.close()
    rebuild_daily_playlists()
    return {"status": "ok"}
