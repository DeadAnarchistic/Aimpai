import os
import sqlite3
from pathlib import Path

APP_DIR = Path("/mnt/ssd_e/AimpAI")
APP_DIR.mkdir(parents=True, exist_ok=True)
DB_PATH = APP_DIR / "music.db"
TEMP_CACHE_DIR = APP_DIR / "temp_cache"
TEMP_CACHE_DIR.mkdir(parents=True, exist_ok=True)

HDD_MUSIC_DIR = Path("/mnt/hdd/MusicLibrary")
MAX_LIBRARY_BYTES = 1500 * (1024 ** 3)
MAX_CACHE_BYTES = 3 * (1024 ** 3)  # Лимит кэша волн: 3 ГБ


def get_connection() -> sqlite3.Connection:
    conn = sqlite3.connect(DB_PATH, timeout=30.0)
    cur = conn.cursor()
    cur.execute("""
        CREATE TABLE IF NOT EXISTS main_library (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            artist TEXT NOT NULL,
            title TEXT NOT NULL,
            file_path TEXT,
            status TEXT DEFAULT 'pending',
            play_count INTEGER DEFAULT 0,
            UNIQUE(artist, title)
        )
    """)
    cur.execute("""
        CREATE TABLE IF NOT EXISTS temp_tracks (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            artist TEXT,
            title TEXT,
            file_path TEXT,
            similarity_score REAL,
            seed_info TEXT DEFAULT 'Общая волна',
            wave_type TEXT DEFAULT 'general',
            added_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
        )
    """)
    cur.execute("""
        CREATE TABLE IF NOT EXISTS wave_state (
            id INTEGER PRIMARY KEY CHECK (id = 1),
            general_active INTEGER DEFAULT 0,
            track_active INTEGER DEFAULT 0,
            seed_artist TEXT DEFAULT '',
            seed_title TEXT DEFAULT '',
            seed_path TEXT DEFAULT ''
        )
    """)
    cur.execute("""
        CREATE TABLE IF NOT EXISTS disliked_tracks (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            artist TEXT,
            title TEXT,
            embedding BLOB,
            added_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
            UNIQUE(artist, title)
        )
    """)
    cur.execute("INSERT OR IGNORE INTO wave_state (id) VALUES (1)")

    cur.execute("PRAGMA table_info(main_library)")
    m_cols = [row[1] for row in cur.fetchall()]
    if "embedding" not in m_cols:
        cur.execute("ALTER TABLE main_library ADD COLUMN embedding BLOB")
    if "taste_weight" not in m_cols:
        cur.execute("ALTER TABLE main_library ADD COLUMN taste_weight REAL DEFAULT 1.0")
    if "cover_url" not in m_cols:
        cur.execute("ALTER TABLE main_library ADD COLUMN cover_url TEXT DEFAULT ''")

    cur.execute("PRAGMA table_info(temp_tracks)")
    cols = [row[1] for row in cur.fetchall()]
    if "seed_info" not in cols:
        cur.execute("ALTER TABLE temp_tracks ADD COLUMN seed_info TEXT DEFAULT 'Общая волна'")
    if "wave_type" not in cols:
        cur.execute("ALTER TABLE temp_tracks ADD COLUMN wave_type TEXT DEFAULT 'general'")

    cur.execute("PRAGMA table_info(wave_state)")
    w_cols = [row[1] for row in cur.fetchall()]
    if "volume" not in w_cols:
        cur.execute("ALTER TABLE wave_state ADD COLUMN volume INTEGER DEFAULT 80")
    if "last_track_path" not in w_cols:
        cur.execute("ALTER TABLE wave_state ADD COLUMN last_track_path TEXT DEFAULT ''")
    if "last_position_ms" not in w_cols:
        cur.execute("ALTER TABLE wave_state ADD COLUMN last_position_ms INTEGER DEFAULT 0")
    if "session_embedding" not in w_cols:
        cur.execute("ALTER TABLE wave_state ADD COLUMN session_embedding BLOB")
    if "session_likes" not in w_cols:
        cur.execute("ALTER TABLE wave_state ADD COLUMN session_likes TEXT DEFAULT '[]'")
    if "session_skips" not in w_cols:
        cur.execute("ALTER TABLE wave_state ADD COLUMN session_skips TEXT DEFAULT '[]'")

    if "genre" not in m_cols:
        cur.execute("ALTER TABLE main_library ADD COLUMN genre TEXT DEFAULT ''")
    if "release_year" not in m_cols:
        cur.execute("ALTER TABLE main_library ADD COLUMN release_year INTEGER DEFAULT 0")
    if "vibe_cluster" not in m_cols:
        cur.execute("ALTER TABLE main_library ADD COLUMN vibe_cluster INTEGER DEFAULT 0")

    cur.execute("""
        CREATE TABLE IF NOT EXISTS discovery_pool (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            artist TEXT NOT NULL,
            title TEXT NOT NULL,
            file_path TEXT,
            embedding BLOB,
            genre TEXT DEFAULT '',
            release_year INTEGER DEFAULT 0,
            vibe_cluster INTEGER DEFAULT 0,
            similarity_score REAL DEFAULT 0.85,
            used_count INTEGER DEFAULT 0,
            added_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
            UNIQUE(artist, title)
        )
    """)
    cur.execute("""
        CREATE TABLE IF NOT EXISTS daily_playlists (
            slug TEXT PRIMARY KEY,
            title TEXT NOT NULL,
            subtitle TEXT DEFAULT '',
            track_items_json TEXT DEFAULT '[]',
            updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
        )
    """)

    conn.commit()
    return conn


def can_download_more() -> bool:
    if not HDD_MUSIC_DIR.exists():
        return True
    total_size = sum(
        os.path.getsize(os.path.join(dirpath, f))
        for dirpath, _, filenames in os.walk(HDD_MUSIC_DIR)
        for f in filenames
    )
    return total_size < MAX_LIBRARY_BYTES


def cleanup_temp_cache():
    """Удаляет самые старые непролайканные треки, если кэш превышает 3 ГБ."""
    if not TEMP_CACHE_DIR.exists():
        return

    files = [f for f in TEMP_CACHE_DIR.iterdir() if f.is_file()]
    total_size = sum(f.stat().st_size for f in files)
    if total_size <= MAX_CACHE_BYTES:
        return

    conn = get_connection()
    cur = conn.cursor()
    cur.execute("SELECT id, file_path FROM temp_tracks ORDER BY id ASC")
    rows = cur.fetchall()

    for track_id, fpath in rows:
        if total_size <= MAX_CACHE_BYTES:
            break
        p = Path(fpath) if fpath else None
        if p and p.exists():
            try:
                fsize = p.stat().st_size
                p.unlink()
                total_size -= fsize
            except OSError:
                pass
        cur.execute("DELETE FROM temp_tracks WHERE id = ?", (track_id,))

    conn.commit()
    conn.close()
    print(f"[Cache] Автоочистка выполнена, текущий размер кэша: {total_size / (1024**2):.1f} МБ", flush=True)
