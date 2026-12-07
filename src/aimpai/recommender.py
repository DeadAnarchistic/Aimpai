from concurrent.futures import ThreadPoolExecutor
import json
import os
import re
import time
import random
import numpy as np
import ollama
import librosa
import torch
from transformers import ClapModel, ClapProcessor
from aimpai.db import get_connection, TEMP_CACHE_DIR, cleanup_temp_cache
from aimpai.fetcher import fetch_track, get_ytm_radio_candidates, get_itunes_genre, get_artist_top_tracks, get_itunes_genre, get_artist_top_tracks

os.environ["HF_HUB_DISABLE_IMPLICIT_TOKEN"] = "1"
OLLAMA_MODEL = "gemma4:e2b"
CLAP_MODEL_ID = "laion/clap-htsat-unfused"
SEEN_CANDIDATES: set[tuple[str, str]] = set()


def _norm_key(artist: str, title: str) -> tuple[str, str]:
    a = re.sub(r"\s*[\(\[].*?[\)\]]", "", artist or "")
    a = re.sub(r"\s+(feat\.?|ft\.?)\s+.*$", "", a, flags=re.IGNORECASE)
    t = re.sub(r"\s*[\(\[].*?[\)\]]", "", title or "")
    t = re.sub(r"\s+(feat\.?|ft\.?)\s+.*$", "", t, flags=re.IGNORECASE)
    a = re.sub(r"[^\wа-яА-ЯёЁ]+", "", a.lower())
    t = re.sub(r"[^\wа-яА-ЯёЁ]+", "", t.lower())
    return a, t


print("[AI-Wave] Загружаю аудио-модель CLAP...", flush=True)
processor = ClapProcessor.from_pretrained(CLAP_MODEL_ID)
clap_model = ClapModel.from_pretrained(CLAP_MODEL_ID, use_safetensors=True)
clap_model.eval()

MOOD_ANCHORS = [
    ("Драйв", "energetic aggressive fast driving intense rock punk metal music"),
    ("Меланхолия", "sad melancholic slow emotional heartbreaking sorrowful ballad"),
    ("Чилл", "calm chill relaxing ambient soft peaceful lo-fi atmospheric music"),
    ("Танцевальный", "upbeat danceable party club electronic rhythmic groovy beat"),
    ("Мрачный", "dark heavy moody gloomy underground cold dramatic music"),
    ("Позитив", "happy uplifting bright cheerful warm sunny pop music"),
]

GENRE_ANCHORS = [
    ("Рок", "rock electric guitar drums live band alternative rock music"),
    ("Панк", "punk rock fast distorted guitars energetic raw vocals"),
    ("Современный поп-панк / Рэп-рок", "modern pop punk aggressive youthful rebellious rap rock distorted guitar 808 bass"),
    ("Метал", "heavy metal thrash death metal distorted riffs double kick drums"),
    ("Рэп / Хип-хоп", "hip hop rap beat trap bassline rhythmic vocal flow"),
    ("Поп", "pop music catchy vocal melody mainstream synthesizer production"),
    ("Электроника", "electronic synthwave house techno edm club beat"),
    ("Инди", "indie rock indie pop lo-fi atmospheric guitar vocals"),
    ("Фонк", "phonk drift phonk cowbell heavy 808 bass dark Memphis rap"),
    ("Джаз / Блюз", "jazz blues saxophone acoustic piano upright bass swing"),
    ("Шансон / Акустика", "acoustic guitar singer songwriter bard russian chanson ballad"),
]

ERA_ANCHORS = [
    ("Современный (2020-е)", "modern 2020s digital production punchy bass modern alternative pop punk rap rock"),
    ("2000-е / 2010-е", "2000s 2010s alternative rock emo post-grunge radio rock production"),
    ("Классика / Ретро (80-90-е)", "vintage 1980s 1990s retro analog tape soviet russian rock classic production"),
]


def _build_anchor_matrix(anchors: list[tuple[str, str]]) -> tuple[list[str], np.ndarray]:
    labels = [a[0] for a in anchors]
    prompts = [a[1] for a in anchors]
    inputs = processor(text=prompts, return_tensors="pt", padding=True)
    with torch.no_grad():
        outputs = clap_model.get_text_features(**inputs)
        embeds = outputs.pooler_output if hasattr(outputs, "pooler_output") else outputs
    mat = embeds.cpu().numpy()
    norms = np.linalg.norm(mat, axis=1, keepdims=True)
    return labels, mat / np.maximum(norms, 1e-8)


MOOD_LABELS, MOOD_MATRIX = _build_anchor_matrix(MOOD_ANCHORS)
GENRE_LABELS, GENRE_MATRIX = _build_anchor_matrix(GENRE_ANCHORS)
ERA_LABELS, ERA_MATRIX = _build_anchor_matrix(ERA_ANCHORS)
print("[AI-Wave] Готов к работе (аудио + сессионный дрейф + YTM/Gemma)!", flush=True)


def _get_anchor_profile(audio_vec: np.ndarray, labels: list[str], matrix: np.ndarray) -> tuple[np.ndarray, str]:
    sims = matrix @ audio_vec
    top_idx = int(np.argmax(sims))
    centered = sims - np.mean(sims)
    norm = np.linalg.norm(centered)
    profile = centered / norm if norm > 1e-8 else sims / np.maximum(np.linalg.norm(sims), 1e-8)
    return profile, labels[top_idx]


def get_mood_profile(audio_vec: np.ndarray) -> tuple[np.ndarray, str]:
    return _get_anchor_profile(audio_vec, MOOD_LABELS, MOOD_MATRIX)


def get_genre_profile(audio_vec: np.ndarray) -> tuple[np.ndarray, str]:
    return _get_anchor_profile(audio_vec, GENRE_LABELS, GENRE_MATRIX)


def get_era_profile(audio_vec: np.ndarray) -> tuple[np.ndarray, str]:
    return _get_anchor_profile(audio_vec, ERA_LABELS, ERA_MATRIX)


def get_audio_embedding(file_path: str) -> np.ndarray | None:
    try:
        y, _ = librosa.load(file_path, sr=48000, offset=25.0, duration=12.0, mono=True)
        if len(y) < 48000 * 5:
            return None
        inputs = processor(audio=y, sampling_rate=48000, return_tensors="pt")
        with torch.no_grad():
            outputs = clap_model.get_audio_features(**inputs)
            embed = outputs.pooler_output if hasattr(outputs, "pooler_output") else outputs
        vec = embed.squeeze().cpu().numpy()
        return vec / np.linalg.norm(vec)
    except Exception as e:
        print(f"[AI-Wave] Ошибка анализа {file_path}: {e}", flush=True)
        return None


def get_cached_track_embedding(conn, track_id: int, file_path: str, blob: bytes | None) -> np.ndarray | None:
    if blob:
        vec = np.frombuffer(blob, dtype=np.float32)
        if vec.shape == (512,):
            return vec
    if not file_path or not os.path.exists(file_path):
        return None
    vec = get_audio_embedding(file_path)
    if vec is not None:
        vec32 = vec.astype(np.float32)
        conn.execute("UPDATE main_library SET embedding = ? WHERE id = ?", (vec32.tobytes(), track_id))
        conn.commit()
        return vec32
    return None


def get_general_taste_profile(conn) -> np.ndarray | None:
    cur = conn.cursor()
    cur.execute(
        "SELECT id, file_path, embedding, COALESCE(taste_weight, 1.0) "
        "FROM main_library WHERE status = 'downloaded' AND file_path IS NOT NULL"
    )
    rows = cur.fetchall()
    if not rows:
        return None
    vectors, weights, newly_analyzed = [], [], 0
    for tid, path, blob, weight in rows:
        if blob is None and newly_analyzed >= 10:
            continue
        vec = get_cached_track_embedding(conn, tid, path, blob)
        if blob is None and vec is not None:
            newly_analyzed += 1
        if vec is not None:
            vectors.append(vec)
            weights.append(max(0.1, float(weight)))
    if not vectors:
        return None
    weighted_vec = np.average(vectors, axis=0, weights=weights)
    norm = np.linalg.norm(weighted_vec)
    return weighted_vec / norm if norm > 1e-8 else None


def get_session_context(conn) -> tuple[np.ndarray | None, list[dict], list[dict]]:
    row = conn.execute("SELECT session_embedding, session_likes, session_skips FROM wave_state WHERE id = 1").fetchone()
    if not row:
        return None, [], []
    s_vec = None
    if row[0]:
        arr = np.frombuffer(row[0], dtype=np.float32)
        if arr.shape == (512,) and np.linalg.norm(arr) > 1e-8:
            s_vec = arr / np.linalg.norm(arr)
    try:
        likes = json.loads(row[1] or "[]")
    except Exception:
        likes = []
    try:
        skips = json.loads(row[2] or "[]")
    except Exception:
        skips = []
    return s_vec, likes, skips


def blend_with_session(base_vec: np.ndarray | None, sess_vec: np.ndarray | None) -> np.ndarray | None:
    if base_vec is None:
        return sess_vec
    if sess_vec is None:
        return base_vec
    merged = 0.55 * base_vec + 0.45 * sess_vec
    norm = np.linalg.norm(merged)
    return merged / norm if norm > 1e-8 else base_vec


def parse_gemma_tracks(raw_text: str) -> list[dict]:
    tracks = []
    try:
        data = json.loads(raw_text)
        items = data.get("tracks", []) if isinstance(data, dict) else (data if isinstance(data, list) else [])
        for it in items:
            if isinstance(it, dict) and it.get("artist") and it.get("title"):
                tracks.append({"artist": str(it["artist"]).strip(), "title": str(it["title"]).strip()})
        if tracks:
            return tracks
    except Exception:
        pass
    for line in raw_text.strip().splitlines():
        clean = re.sub(r"^[\d\.\-\*\)\s]+", "", line).strip()
        for sep in (" - ", " — "):
            if sep in clean:
                artist, title = clean.split(sep, 1)
                tracks.append({"artist": artist.strip(), "title": title.strip()})
                break
    return tracks


CLASSIC_RU_ROCK = {
    "сплин", "король и шут", "земфира", "би2", "би-2", "ддт", "кино", "ария",
    "наутилус помпилиус", "nautilus pompilius", "наутилус", "мумий тролль", "агата кристи", "чайф", "алиса",
    "пикник", "ночные снайперы", "чиж", "смысловые галлюцинации", "танцы минус",
    "звери", "жуки", "ляпис трубецкой", "сектор газа", "гражданская оборона", "князь", "княzz", "кукрыниксы", "северный флот"
}


def _is_classic_ru_rock_artist(artist: str) -> bool:
    low = re.sub(r"[^a-zа-яё0-9]+", "", (artist or "").lower())
    return any(re.sub(r"[^a-zа-яё0-9]+", "", c) == low for c in CLASSIC_RU_ROCK)


def _matches_seed_language(seed_is_ru: bool, artist: str, title: str) -> bool:
    cand_is_ru = is_russian_text(f"{artist} {title}")
    return cand_is_ru if seed_is_ru else (not cand_is_ru)


def ask_gemma_similar_artists(seed_artist: str, seed_title: str, genre_hint: str, likes_txt: str, skips_txt: str, seed_is_ru: bool = True) -> list[dict]:
    lang_instr = (
        "СТРОГО ТОЛЬКО русскоязычные исполнители из России/СНГ, поющие на русском языке! Никаких западных/англоязычных групп!\n"
        if seed_is_ru else
        "STRICTLY ONLY English-speaking / international artists! No Russian artists!\n"
    )
    conn = get_connection()
    rec_arts = [r[0] for r in conn.execute("SELECT DISTINCT artist FROM temp_tracks ORDER BY id DESC LIMIT 25").fetchall() if r[0]]
    conn.close()
    excl_str = ", ".join(rec_arts[:18])
    prompt = (
        f"Исполнитель: {_sanitize_prompt_text(seed_artist)}, трек: {_sanitize_prompt_text(seed_title)} ({genre_hint}).\n"
        + lang_instr
        + "Назови 10 исполнителей/групп с похожей подачей и вайбом в строгом балансе популярности: 5 известных (50%), 3-4 средне-популярных инди/альтернативных (35%) и 1-2 малоизвестных гаражных/андеграунд проектов (15%). Не предлагай Алису, Князя, КиШ, Сплин, Би-2, Стрыкало.\n"
        + (f"Уже были в эфире (НЕ ПОВТОРЯТЬ): {_sanitize_prompt_text(excl_str)}.\n" if excl_str else "")
        + (f"В сессии понравились: {_sanitize_prompt_text(likes_txt)}.\n" if likes_txt else "")
        + (f"Не предлагать похожее на: {_sanitize_prompt_text(skips_txt)}.\n" if skips_txt else "")
        + 'Верни JSON строго формата: {"artists": ["Артист 1", "Артист 2", ...]}'
    )
    tracks = []
    try:
        resp = ollama.chat(
            model=OLLAMA_MODEL,
            keep_alive="30s",
            format="json",
            messages=[{"role": "user", "content": prompt}],
            think=False,
            options={"num_predict": 140, "temperature": 0.65}
        )
        data = json.loads(resp.get("message", {}).get("content") or "{}")
        artists = [str(a).strip() for a in data.get("artists", []) if str(a).strip()]
        random.shuffle(artists)
        valid_arts = [
            a for a in artists[:6]
            if not (_is_classic_ru_rock_artist(a) and not _is_classic_ru_rock_artist(seed_artist))
        ]
        def _fetch_one_art(art_name: str):
            rts = [t for t in get_artist_top_tracks(art_name, limit=4) if _matches_seed_language(seed_is_ru, t["artist"], t["title"])]
            return random.choice(rts) if rts else None

        with ThreadPoolExecutor(max_workers=6) as pool:
            for res in pool.map(_fetch_one_art, valid_arts):
                if res:
                    tracks.append(res)
    except Exception as e:
        print(f"[AI-Wave] Ошибка подбора артистов Gemma: {e}", flush=True)
    return tracks


def ask_gemma_json(prompt: str) -> list[dict]:
    try:
        resp = ollama.chat(
            model=OLLAMA_MODEL,
            keep_alive="30s",
            format="json",
            messages=[{"role": "user", "content": prompt}],
            think=False,
            options={"num_predict": 380, "temperature": 0.72}
        )
        msg = resp.get("message", {})
        text = msg.get("content") or msg.get("thinking") or ""
        return parse_gemma_tracks(text)
    except Exception as e:
        print(f"[AI-Wave] Ошибка Ollama JSON: {e}", flush=True)
        return []


def process_disliked_queue(conn):
    dislike_dir = TEMP_CACHE_DIR / ".disliked_queue"
    if not dislike_dir.exists():
        return
    cur = conn.cursor()
    for fpath in list(dislike_dir.iterdir()):
        if not fpath.is_file():
            continue
        vec = get_audio_embedding(str(fpath))
        if vec is not None:
            vec32 = vec.astype(np.float32).tobytes()
            stem = fpath.stem
            if " - " in stem:
                art, tit = stem.split(" - ", 1)
                cur.execute(
                    "UPDATE disliked_tracks SET embedding = ? WHERE artist = ? AND title = ?",
                    (vec32, art.strip(), tit.strip())
                )
            else:
                cur.execute(
                    "INSERT INTO disliked_tracks (artist, title, embedding) VALUES (?, ?, ?)",
                    ("unknown", stem, vec32)
                )
        try:
            fpath.unlink()
        except OSError:
            pass
    conn.commit()


def get_dislike_vectors(conn) -> np.ndarray | None:
    process_disliked_queue(conn)
    cur = conn.cursor()
    cur.execute("SELECT embedding FROM disliked_tracks WHERE embedding IS NOT NULL ORDER BY id DESC LIMIT 50")
    vecs = [np.frombuffer(b, dtype=np.float32) for (b,) in cur.fetchall()]
    vecs = [v for v in vecs if v.shape == (512,)]
    return np.stack(vecs) if vecs else None


def _count_recent_artist(conn, artist: str) -> int:
    norm_a = _norm_key(artist, "")[0]
    if not norm_a:
        return 0
    rows = conn.execute("SELECT artist FROM temp_tracks ORDER BY id DESC LIMIT 40").fetchall()
    return sum(1 for (a,) in rows if _norm_key(a or "", "")[0] == norm_a)


def download_and_score(candidates: list[dict], target_vec: np.ndarray | None, seed_info: str, wave_type: str, check_stop_fn, min_score: float = 0.45) -> int:
    added = 0
    target_mood_vec, target_mood_label = (None, None)
    target_genre_vec, target_genre_label = (None, None)
    target_era_vec, target_era_label = (None, None)
    if target_vec is not None:
        target_mood_vec, target_mood_label = get_mood_profile(target_vec)
        target_genre_vec, target_genre_label = get_genre_profile(target_vec)
        target_era_vec, target_era_label = get_era_profile(target_vec)
        print(f"[AI-Wave] Эталон: {target_genre_label} | {target_mood_label} | {target_era_label}", flush=True)

    for item in candidates:
        if check_stop_fn():
            return added
        artist, title = item["artist"], item["title"]
        key = _norm_key(artist, title)
        if key in SEEN_CANDIDATES:
            continue
        SEEN_CANDIDATES.add(key)

        conn = get_connection()
        cur = conn.cursor()
        exists_main = cur.execute("SELECT 1 FROM main_library WHERE artist = ? AND title = ?", (artist, title)).fetchone()
        exists_temp = cur.execute("SELECT 1 FROM temp_tracks WHERE artist = ? AND title = ?", (artist, title)).fetchone()
        exists_disliked = cur.execute("SELECT 1 FROM disliked_tracks WHERE artist = ? AND title = ?", (artist, title)).fetchone()
        recent_art_cnt = _count_recent_artist(conn, artist)
        dislike_mat = get_dislike_vectors(conn)
        conn.close()
        if exists_main or exists_temp or exists_disliked or recent_art_cnt >= 1:
            continue

        file_path = fetch_track(artist, title, TEMP_CACHE_DIR)
        if check_stop_fn() or not file_path:
            continue

        score = 0.75
        cand_mood_label, cand_genre_label = "", ""
        if target_vec is not None:
            cand_vec = get_audio_embedding(file_path)
            if cand_vec is not None:
                raw_dot = float(np.dot(target_vec, cand_vec))
                if wave_type == "track" and raw_dot > 0.96:
                    os.remove(file_path)
                    continue
                audio_score = max(0.0, min(1.0, (raw_dot + 0.2) / 1.1))
                cand_mood_vec, cand_mood_label = get_mood_profile(cand_vec)
                mood_score = max(0.0, min(1.0, (float(np.dot(target_mood_vec, cand_mood_vec)) + 1.0) / 2.0))
                cand_genre_vec, cand_genre_label = get_genre_profile(cand_vec)
                genre_score = max(0.0, min(1.0, (float(np.dot(target_genre_vec, cand_genre_vec)) + 1.0) / 2.0))
                cand_era_vec, cand_era_label = get_era_profile(cand_vec)
                era_score = max(0.0, min(1.0, (float(np.dot(target_era_vec, cand_era_vec)) + 1.0) / 2.0))

                score = 0.50 * audio_score + 0.20 * mood_score + 0.15 * genre_score + 0.15 * era_score
                if genre_score < 0.48:
                    score *= 0.55
                if target_mood_label != cand_mood_label and mood_score < 0.48:
                    score *= 0.60
                if target_era_label != cand_era_label and era_score < 0.52:
                    score *= 0.55
                if recent_art_cnt == 1:
                    score -= 0.15
                if dislike_mat is not None:
                    max_dis_sim = float(np.max(dislike_mat @ cand_vec))
                    if max_dis_sim > 0.65:
                        score = max(0.0, score - (max_dis_sim - 0.65) * 1.2)

        if score >= min_score:
            tags = [t for t in (cand_genre_label, cand_mood_label) if t]
            full_seed_info = f"{seed_info} • {' • '.join(tags)}" if tags else seed_info
            conn = get_connection()
            conn.execute(
                "INSERT INTO temp_tracks (artist, title, file_path, similarity_score, seed_info, wave_type) VALUES (?, ?, ?, ?, ?, ?)",
                (artist, title, file_path, round(score, 3), full_seed_info, wave_type)
            )
            conn.commit()
            conn.close()
            cleanup_temp_cache()
            try:
                from aimpai.vibe_worker import harvest_temp_to_discovery
                harvest_temp_to_discovery()
            except Exception:
                pass
            added += 1
            print(f"   -> Добавлено [{int(score*100)}%]: {artist} - {title}", flush=True)
        else:
            os.remove(file_path)
        time.sleep(0.15)
    return added


def _sanitize_prompt_text(val: str) -> str:
    clean = re.sub(r"[\r\n\x00-\x1f]+", " ", str(val or ""))
    return clean.replace("`", "").replace('"', "").replace("{", "").replace("}", "").strip()[:90]


def is_russian_text(text: str) -> bool:
    return bool(re.search(r"[а-яА-ЯёЁ]", text))


def _interleave(a: list[dict], b: list[dict]) -> list[dict]:
    out = []
    for i in range(max(len(a), len(b))):
        if i < len(a):
            out.append(a[i])
        if i < len(b):
            out.append(b[i])
    return out


def main():
    last_general = 0
    while True:
        conn = get_connection()
        gen_act, trk_act, s_artist, s_title, s_path = conn.execute(
            "SELECT general_active, track_active, seed_artist, seed_title, seed_path FROM wave_state WHERE id = 1"
        ).fetchone()
        sess_vec, sess_likes, sess_skips = get_session_context(conn)
        conn.close()

        if trk_act and s_artist and s_title:
            conn = get_connection()
            cnt = conn.execute("SELECT COUNT(*) FROM temp_tracks WHERE wave_type = 'track'").fetchone()[0]
            conn.close()

            if cnt < 12:
                SEEN_CANDIDATES.add(_norm_key(s_artist, s_title))
                base_vec = get_audio_embedding(s_path) if (s_path and os.path.exists(s_path)) else None
                target_vec = blend_with_session(base_vec, sess_vec)

                radio_art, radio_tit = (sess_likes[-1]["artist"], sess_likes[-1]["title"]) if sess_likes else (s_artist, s_title)
                ytm_cands = [
                    c for c in get_ytm_radio_candidates(radio_art, radio_tit, limit=25)
                    if _norm_key(c["artist"], c["title"]) not in SEEN_CANDIDATES
                ][:4]

                audio_hint = ""
                if target_vec is not None:
                    _, det_mood = get_mood_profile(target_vec)
                    _, det_genre = get_genre_profile(target_vec)
                    _, det_era = get_era_profile(target_vec)
                    audio_hint = f"Жанр: {det_genre}, Настроение: {det_mood}, Эпоха: {det_era}. "

                if not _is_classic_ru_rock_artist(s_artist):
                    ytm_cands = [c for c in ytm_cands if not _is_classic_ru_rock_artist(c["artist"])]
                it_genre = get_itunes_genre(s_artist, s_title)
                full_hint = f"{audio_hint} iTunes жанр: {it_genre}".strip()
                seed_is_ru = is_russian_text(f"{s_artist} {s_title}")
                ytm_cands = [c for c in ytm_cands if _matches_seed_language(seed_is_ru, c["artist"], c["title"])]
                if not _is_classic_ru_rock_artist(s_artist):
                    ytm_cands = [c for c in ytm_cands if not _is_classic_ru_rock_artist(c["artist"])]
                it_genre = get_itunes_genre(s_artist, s_title)
                full_hint = f"{audio_hint} iTunes жанр: {it_genre}".strip()
                likes_txt = ", ".join(f"{x['artist']} - {x['title']}" for x in sess_likes)
                skips_txt = ", ".join(f"{x['artist']} - {x['title']}" for x in sess_skips)
                llm_cands = [
                    c for c in ask_gemma_similar_artists(s_artist, s_title, full_hint, likes_txt, skips_txt, seed_is_ru=seed_is_ru)
                    if _norm_key(c["artist"], c["title"]) not in SEEN_CANDIDATES
                ]

                def stop_track_wave():
                    c = get_connection()
                    res = c.execute("SELECT track_active, seed_artist, seed_title FROM wave_state WHERE id = 1").fetchone()
                    c.close()
                    return (not res[0]) or (res[1] != s_artist) or (res[2] != s_title)

                merged = _interleave(llm_cands, ytm_cands)
                download_and_score(merged, target_vec, f"По треку: {s_artist} - {s_title}", "track", stop_track_wave, min_score=0.42)
            time.sleep(2)
            continue

        if gen_act and (time.time() - last_general >= 2):
            conn = get_connection()
            cnt = conn.execute("SELECT COUNT(*) FROM temp_tracks WHERE wave_type = 'general'").fetchone()[0]
            if cnt < 12:
                rows = conn.execute(
                    "SELECT artist, title FROM main_library "
                    "ORDER BY (COALESCE(taste_weight, 1.0) * (0.5 + ABS(RANDOM()) / 9223372036854775808.0)) DESC LIMIT 12"
                ).fetchall()
                base_vec = get_general_taste_profile(conn)
                conn.close()

                if rows:
                    target_vec = blend_with_session(base_vec, sess_vec)
                    anchor_art, anchor_tit = (sess_likes[-1]["artist"], sess_likes[-1]["title"]) if sess_likes else rows[0]
                    ytm_cands = [
                        c for c in get_ytm_radio_candidates(anchor_art, anchor_tit, limit=20)
                        if _norm_key(c["artist"], c["title"]) not in SEEN_CANDIDATES
                    ][:5]

                    seeds = [f"{r[0]} - {r[1]}" for r in rows]
                    ru_count = sum(1 for s in seeds if is_russian_text(s))
                    gen_lang = "Минимум 5 из 6 треков должны быть от русских исполнителей на русском языке. " if ru_count >= 5 else ""
                    likes_txt = ", ".join(f"{x['artist']} - {x['title']}" for x in sess_likes)
                    skips_txt = ", ".join(f"{x['artist']} - {x['title']}" for x in sess_skips)
                    prompt = (
                        "Примеры из любимого плейлиста: " + "; ".join(seeds[:8]) + ". " + gen_lang
                        + (f"Прямо сейчас в сессии зашли треки: {_sanitize_prompt_text(likes_txt)}. Развей этот вайб! " if likes_txt else "")
                        + (f"Избегай стиля пропущенных: {_sanitize_prompt_text(skips_txt)}. " if skips_txt else "")
                        + 'Верни JSON строго формата: {"vibe": "описание", "tracks": [{"artist": "...", "title": "..."}]} (6 треков других исполнителей, без каверов).'
                    )
                    llm_cands = [
                        c for c in ask_gemma_json(prompt)
                        if _norm_key(c["artist"], c["title"]) not in SEEN_CANDIDATES
                    ]

                    def stop_gen_wave():
                        c = get_connection()
                        res = c.execute("SELECT general_active, track_active FROM wave_state WHERE id = 1").fetchone()
                        c.close()
                        return (not res[0]) or bool(res[1])

                    merged = _interleave(ytm_cands, llm_cands)
                    download_and_score(merged, target_vec, "Общая волна", "general", stop_gen_wave, min_score=0.40)
            else:
                conn.close()
            last_general = time.time()

        time.sleep(2)


if __name__ == "__main__":
    main()
