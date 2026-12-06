import base64
import os
import secrets
from pathlib import Path
from typing import Optional

import uvicorn
from fastapi import Depends, FastAPI, Header, HTTPException
from fastapi.responses import FileResponse
from pydantic import BaseModel

from aimpai.db import HDD_MUSIC_DIR, get_connection

app = FastAPI(title="AimpAI Sync Server", version="1.0.0")

# Токен безопасности (можно задать через переменную окружения AIMPAI_SYNC_TOKEN)
SYNC_TOKEN = os.environ.get("AIMPAI_SYNC_TOKEN", "aimpai_local_secret_2026")
RESOLVED_MUSIC_DIR = HDD_MUSIC_DIR.resolve()


def verify_token(x_sync_token: Optional[str] = Header(None)):
    if not x_sync_token or not secrets.compare_digest(x_sync_token, SYNC_TOKEN):
        raise HTTPException(status_code=401, detail="Неверный токен синхронизации")


class TrackSyncItem(BaseModel):
    id: int
    artist: str
    title: str
    file_name: str
    file_size: int
    taste_weight: float
    play_count: int
    embedding_b64: Optional[str] = None


class DislikedSyncItem(BaseModel):
    artist: str
    title: str
    embedding_b64: Optional[str] = None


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
        return resolved.is_file() and resolved.is_relative_to(RESOLVED_MUSIC_DIR)
    except Exception:
        return False


@app.get("/api/ping")
def ping():
    return {"status": "ok", "service": "AimpAI Sync Server"}


@app.get("/api/sync/manifest", response_model=SyncManifestResponse, dependencies=[Depends(verify_token)])
def get_sync_manifest():
    """Отдает список всех скачанных треков с CLAP-векторами и список дизлайков."""
    conn = get_connection()
    cur = conn.cursor()

    cur.execute("""
        SELECT id, artist, title, file_path, taste_weight, play_count, embedding
        FROM main_library
        WHERE status = 'downloaded' AND file_path IS NOT NULL
        ORDER BY id ASC
    """)
    rows = cur.fetchall()

    tracks: list[TrackSyncItem] = []
    for tid, artist, title, fpath_str, weight, pcount, emb_blob in rows:
        p = Path(fpath_str)
        if not _is_safe_audio_path(p):
            continue

        tracks.append(
            TrackSyncItem(
                id=tid,
                artist=artist,
                title=title,
                file_name=p.name,
                file_size=p.stat().st_size,
                taste_weight=float(weight if weight is not None else 1.0),
                play_count=int(pcount or 0),
                embedding_b64=_encode_blob(emb_blob),
            )
        )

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


@app.get("/api/sync/track/{track_id}", dependencies=[Depends(verify_token)])
def download_track(track_id: int):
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


if __name__ == "__main__":
    # Слушаем 0.0.0.0, чтобы сервер был доступен по локальному Wi-Fi и через Tailscale
    uvicorn.run("aimpai.sync_server:app", host="0.0.0.0", port=8765, reload=False)
