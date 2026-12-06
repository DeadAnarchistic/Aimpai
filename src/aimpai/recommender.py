import os
import re
import time
import random
import subprocess
import numpy as np
import ollama
import librosa
import torch
from transformers import ClapModel, ClapProcessor
from aimpai.db import get_connection, TEMP_CACHE_DIR, cleanup_temp_cache
from aimpai.fetcher import fetch_track, get_ytm_radio_candidates, get_ytm_radio_candidates

os.environ["HF_HUB_DISABLE_IMPLICIT_TOKEN"] = "1"

OLLAMA_MODEL = "gemma4:e2b"
SEEN_CANDIDATES: set[tuple[str, str]] = set()


def _norm_key(artist: str, title: str) -> tuple[str, str]:
    a = re.sub(r"\s*[\(\[].*?[\)\]]", "", artist or "")
    a = re.sub(r"\s+(feat\.?|ft\.?)\s+.*$", "", a, flags=re.IGNORECASE)
    t = re.sub(r"\s*[\(\[].*?[\)\]]", "", title or "")
    t = re.sub(r"\s+(feat\.?|ft\.?)\s+.*$", "", t, flags=re.IGNORECASE)
    a = re.sub(r"[^\wа-яА-ЯёЁ]+", "", a.lower())
    t = re.sub(r"[^\wа-яА-ЯёЁ]+", "", t.lower())
    return a, t
CLAP_MODEL_ID = "laion/clap-htsat-unfused"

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

ERA_ANCHORS = [
    ("Современный (2020-е)", "modern 2020s digital production punchy bass modern alternative pop punk rap rock"),
    ("2000-е / 2010-е", "2000s 2010s alternative rock emo post-grunge radio rock production"),
    ("Классика / Ретро (80-90-е)", "vintage 1980s 1990s retro analog tape soviet russian rock classic production"),
]

MOOD_LABELS, MOOD_MATRIX = _build_anchor_matrix(MOOD_ANCHORS)
GENRE_LABELS, GENRE_MATRIX = _build_anchor_matrix(GENRE_ANCHORS)
ERA_LABELS, ERA_MATRIX = _build_anchor_matrix(ERA_ANCHORS)
print("[AI-Wave] Готов к работе (аудио + настроение + жанр)!", flush=True)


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


def sanitize_filename(name: str) -> str:
    return re.sub(r'[\\/*?:"<>|]', "", name).strip()


def get_audio_embedding(file_path: str) -> np.ndarray | None:
    try:
        y, sr = librosa.load(file_path, sr=48000, offset=20.0, duration=25.0, mono=True)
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

    vectors = []
    weights = []
    newly_analyzed = 0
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


def parse_gemma_tracks(raw_text: str) -> list[dict]:
    tracks = []
    for line in raw_text.strip().splitlines():
        clean = re.sub(r"^[\d\.\-\*\)\s]+", "", line).strip()
        if " - " in clean:
            artist, title = clean.split(" - ", 1)
            tracks.append({"artist": artist.strip(), "title": title.strip()})
        elif " — " in clean:
            artist, title = clean.split(" — ", 1)
            tracks.append({"artist": artist.strip(), "title": title.strip()})
    return tracks


def ask_gemma(prompt: str) -> list[dict]:
    try:
        resp = ollama.chat(
            model=OLLAMA_MODEL,
            keep_alive="30s",
            messages=[{"role": "user", "content": prompt}],
            think=False,
            options={"num_predict": 300, "temperature": 0.7}
        )
        msg = resp.get("message", {})
        text = msg.get("content") or msg.get("thinking") or ""
        return parse_gemma_tracks(text)
    except Exception as e:
        print(f"[AI-Wave] Ошибка Ollama: {e}", flush=True)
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
    vecs = []
    for (blob,) in cur.fetchall():
        v = np.frombuffer(blob, dtype=np.float32)
        if v.shape == (512,):
            vecs.append(v)
    return np.stack(vecs) if vecs else None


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
        cur.execute("SELECT 1 FROM main_library WHERE artist = ? AND title = ?", (artist, title))
        exists_main = cur.fetchone()
        cur.execute("SELECT 1 FROM temp_tracks WHERE artist = ? AND title = ?", (artist, title))
        exists_temp = cur.fetchone()
        cur.execute("SELECT 1 FROM disliked_tracks WHERE artist = ? AND title = ?", (artist, title))
        exists_disliked = cur.fetchone()
        dislike_mat = get_dislike_vectors(conn)
        conn.close()
        if exists_main or exists_temp or exists_disliked:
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
                    print(f"   -> Отсеян дубликат аудио [{raw_dot:.2f}]: {artist} - {title}", flush=True)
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
                if genre_score < 0.42:
                    score *= 0.65
                if target_era_label != cand_era_label and era_score < 0.45:
                    score *= 0.75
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
            added += 1
            print(f"   -> Добавлено [{int(score*100)}%]: {artist} - {title}", flush=True)
        else:
            os.remove(file_path)
        time.sleep(random.uniform(1.5, 2.5))
    return added


LOVE_KEYWORDS = (
    "любов", "люблю", "влюб", "сердц", "поцелу", "девочк", "малышк",
    "скучаю", "ревн", "разлук", "нежност", "свидан", "love", "heart", "kiss", "baby", "girl"
)


def _sanitize_prompt_text(val: str) -> str:
    clean = re.sub(r"[\r\n\x00-\x1f]+", " ", str(val or ""))
    clean = clean.replace("`", "").replace('"', "").replace("{", "").replace("}", "")
    return clean.strip()[:90]


def detect_track_theme(artist: str, title: str) -> str:
    try:
        q = f"""Определи главную тему песни '{artist} - {title}' (если песня тебе не знакома, оцени по смыслу названия).
Выбери ОДИН наиболее подходящий вариант из списка и напиши ТОЛЬКО его без лишних слов:
1. Мотивация, мечта, свобода, движение вперёд
2. Романтика, любовь, отношения
3. Угар, вечеринка, дерзость, юмор
4. Грусть, одиночество, душевная боль
5. Протест, улица, вызов, борьба
6. Дорога, ночной город, атмосфера"""
        resp = ollama.chat(
            model=OLLAMA_MODEL,
            keep_alive="30s",
            messages=[{"role": "user", "content": q}],
            think=False,
            options={"num_predict": 40, "temperature": 0.2}
        )
        raw = (resp.get("message", {}).get("content") or "").strip()
        clean = re.sub(r"^[\d\.\-\)\s]+", "", raw).splitlines()[0].strip()
        return clean if len(clean) > 4 else "Атмосфера и движение"
    except Exception:
        return "Атмосфера и движение"


def is_love_song_mismatch(seed_theme: str, cand_title: str) -> bool:
    if "любов" in seed_theme.lower() or "романтик" in seed_theme.lower():
        return False
    low = cand_title.lower()
    return any(kw in low for kw in LOVE_KEYWORDS)


def is_russian_text(text: str) -> bool:
    return bool(re.search(r"[а-яА-ЯёЁ]", text))


def main():
    last_general = 0
    while True:
        conn = get_connection()
        cur = conn.cursor()
        cur.execute("SELECT general_active, track_active, seed_artist, seed_title, seed_path FROM wave_state WHERE id = 1")
        gen_act, trk_act, s_artist, s_title, s_path = cur.fetchone()
        conn.close()

        if trk_act and s_artist and s_title:
            conn = get_connection()
            cnt = conn.execute("SELECT COUNT(*) FROM temp_tracks WHERE wave_type = 'track'").fetchone()[0]
            conn.close()

            if cnt < 4:
                seed_key = _norm_key(s_artist, s_title)
                SEEN_CANDIDATES.add(seed_key)
                target_vec = get_audio_embedding(s_path) if (s_path and os.path.exists(s_path)) else None
                audio_hint, strict_genre_rule = "", ""
                if target_vec is not None:
                    _, det_mood = get_mood_profile(target_vec)
                    _, det_genre = get_genre_profile(target_vec)
                    _, det_era = get_era_profile(target_vec)
                    audio_hint = f"Жанр: {det_genre}, Настроение: {det_mood}, Эпоха: {det_era}.\n"
                    strict_genre_rule = f"СТРОГО соблюдай жанр '{det_genre}' и эпоху '{det_era}'. "

                seed_theme = detect_track_theme(s_artist, s_title)
                is_ru = is_russian_text(f"{s_artist} {s_title}")
                lang_rule = "Подбирай ТОЛЬКО русскоязычных исполнителей! " if is_ru else ""
                prompt = (
                    f"Трек: {_sanitize_prompt_text(s_artist)} - {_sanitize_prompt_text(s_title)}. {audio_hint}{strict_genre_rule}{lang_rule}"
                    "Подбери 6 известных популярных треков в том же стиле и эпохе (без каверов и ноунеймов). "
                    f"Не предлагай '{s_artist} - {s_title}'. ТОЛЬКО строки формата:\nИсполнитель - Название трека"
                )

                def stop_track_wave():
                    c = get_connection()
                    res = c.execute("SELECT track_active, seed_artist, seed_title FROM wave_state WHERE id = 1").fetchone()
                    c.close()
                    return (not res[0]) or (res[1] != s_artist) or (res[2] != s_title)

                ytm_cands = [
                    c for c in get_ytm_radio_candidates(s_artist, s_title, limit=30)
                    if _norm_key(c["artist"], c["title"]) not in SEEN_CANDIDATES
                ]
                cands = [c for c in ytm_cands[:8] if not is_love_song_mismatch(seed_theme, c["title"])]
                added = download_and_score(cands, target_vec, f"По треку: {s_artist} - {s_title}", "track", stop_track_wave, min_score=0.45)

                if added == 0:
                    llm_cands = [
                        c for c in ask_gemma(prompt)
                        if _norm_key(c["artist"], c["title"]) not in SEEN_CANDIDATES
                        and not is_love_song_mismatch(seed_theme, c["title"])
                    ]
                    download_and_score(llm_cands, target_vec, f"По треку: {s_artist} - {s_title}", "track", stop_track_wave, min_score=0.38)
                    time.sleep(3)
            time.sleep(2)
            continue

        if gen_act and (time.time() - last_general >= 10):
            conn = get_connection()
            cnt = conn.execute("SELECT COUNT(*) FROM temp_tracks WHERE wave_type = 'general'").fetchone()[0]
            if cnt < 4:
                cur = conn.cursor()
                cur.execute(
                    "SELECT artist, title FROM main_library "
                    "ORDER BY (COALESCE(taste_weight, 1.0) * (0.5 + ABS(RANDOM()) / 9223372036854775808.0)) DESC LIMIT 12"
                )
                seeds = [f"{r[0]} - {r[1]}" for r in cur.fetchall()]
                conn.close()
                if seeds:
                    ru_count = sum(1 for s in seeds if is_russian_text(s))
                    gen_lang = "Минимум 5 из 6 треков должны быть от русских исполнителей на русском языке! " if ru_count >= 5 else ""
                    prompt = (
                        "Примеры из плейлиста:\n" + "\n".join(seeds) + f"\n{gen_lang}"
                        "Напиши 6 известных популярных треков других исполнителей в том же стиле и эпохе (без каверов). "
                        "ТОЛЬКО строки:\nИсполнитель - Название трека"
                    )
                    cands = [
                        c for c in ask_gemma(prompt)
                        if _norm_key(c["artist"], c["title"]) not in SEEN_CANDIDATES
                    ]
                    c2 = get_connection()
                    t_vec = get_general_taste_profile(c2)
                    c2.close()

                    def stop_gen_wave():
                        c = get_connection()
                        res = c.execute("SELECT general_active, track_active FROM wave_state WHERE id = 1").fetchone()
                        c.close()
                        return (not res[0]) or bool(res[1])

                    download_and_score(cands, t_vec, "Общая волна", "general", stop_gen_wave, min_score=0.40)
            else:
                conn.close()
            last_general = time.time()

        time.sleep(2)


if __name__ == "__main__":
    main()
