import random
import os
import sys
import shutil
from pathlib import Path
import threading
from PySide6.QtCore import Qt, QTimer, QUrl, QProcess, Slot, Signal
from PySide6.QtMultimedia import QMediaPlayer, QAudioOutput
from PySide6.QtGui import QPixmap
from PySide6.QtWidgets import (
    QApplication, QWidget, QVBoxLayout, QHBoxLayout, QPushButton,
    QLabel, QSlider, QListWidget, QListWidgetItem, QTabWidget, QSplitter,
    QMessageBox, QLineEdit
)
from aimpai.db import get_connection, HDD_MUSIC_DIR, TEMP_CACHE_DIR
import requests
from aimpai.fetcher import fetch_track_direct, search_tracks_online, fetch_track, fetch_cover_url
from aimpai.mpris import MprisServer

RETRO_QSS = """
QWidget { background-color: #16181d; color: #e6e8ec; font-family: "Noto Sans", "Inter", sans-serif; font-size: 12px; }
QPushButton { background-color: #242730; color: #e6e8ec; border: 1px solid #343844; border-radius: 6px; padding: 6px 10px; font-weight: bold; }
QPushButton:hover { background-color: #2f333f; border-color: #f5c518; }
QPushButton:pressed { background-color: #1c1e26; }
QPushButton:disabled { background-color: #1b1d23; color: #555a66; border-color: #252830; }
QPushButton#likeBtn { padding: 6px 10px; font-size: 14px; min-width: 34px; }
QPushButton#likeBtnActive, QPushButton#likeBtnActive:disabled { background-color: #1f4e32; border-color: #2d7a4d; color: #ffffff; padding: 6px 10px; font-size: 14px; min-width: 34px; }
QPushButton#likeBtnActive:hover { background-color: #276340; }
QPushButton#delBtn { background-color: #5c1e24; border-color: #8f2d36; color: #ffffff; }
QPushButton#delBtn:hover { background-color: #78262e; }
QPushButton#waveBtn { background-color: #262a36; border-color: #f5c518; color: #f5c518; }
QPushButton#aiToggleOn { background-color: #f5c518; border-color: #f5c518; color: #121316; }
QPushButton#playMainBtn { background-color: #f5c518; border-color: #f5c518; color: #121316; font-size: 14px; padding: 6px 18px; }
QPushButton#playMainBtn:hover { background-color: #ffd43b; }
QPushButton#iconBtn { padding: 6px 10px; font-size: 14px; min-width: 34px; }
QLabel#display { background-color: #0f1115; color: #f5c518; border: 1px solid #2d313d; border-radius: 8px; padding: 10px; font-family: "JetBrains Mono", monospace; font-size: 13px; font-weight: bold; }
QLabel#statusBar { background-color: #1c1f26; color: #9aa0ad; border: 1px solid #282c36; border-radius: 5px; padding: 4px 8px; font-size: 11px; }
QLineEdit { background-color: #0f1115; color: #e6e8ec; border: 1px solid #323642; border-radius: 6px; padding: 6px 10px; }
QLineEdit:focus { border-color: #f5c518; }
QListWidget { background-color: #111318; color: #dcdfe6; border: 1px solid #282c36; border-radius: 8px; outline: none; padding: 2px; }
QPushButton#rowDelBtn { background-color: transparent; color: #7a808d; border: 1px solid transparent; border-radius: 4px; padding: 1px 6px; font-size: 11px; }
QPushButton#rowDelBtn:hover { background-color: #5c1e24; color: #ffffff; border-color: #8f2d36; }
QListWidget::item { padding: 5px 8px; border-radius: 4px; }
QListWidget::item:hover { background-color: #1f222b; }
QListWidget::item:selected { background-color: #f5c518; color: #121316; font-weight: bold; }
QSlider::groove:horizontal { height: 6px; background: #262932; border-radius: 3px; }
QSlider::sub-page:horizontal { background: #f5c518; border-radius: 3px; }
QSlider::handle:horizontal { background: #ffffff; border: 2px solid #f5c518; width: 12px; height: 12px; margin: -4px 0; border-radius: 7px; }
QTabWidget::pane { border: 1px solid #282c36; border-radius: 8px; background-color: #111318; top: -1px; }
QTabBar::tab { background: #1c1f26; color: #9aa0ad; border: 1px solid #282c36; border-bottom: none; border-top-left-radius: 6px; border-top-right-radius: 6px; padding: 6px 14px; margin-right: 4px; font-weight: bold; }
QTabBar::tab:hover { color: #e6e8ec; background: #242730; }
QTabBar::tab:selected { background: #f5c518; color: #121316; border-color: #f5c518; }
QSplitter::handle { background: #282c36; width: 2px; }
"""


class ClickSlider(QSlider):
    def mousePressEvent(self, event):
        if event.button() == Qt.LeftButton and self.width() > 0:
            ratio = max(0.0, min(1.0, event.position().x() / self.width()))
            val = int(self.minimum() + ratio * (self.maximum() - self.minimum()))
            self.setValue(val)
            self.sliderReleased.emit()
        super().mousePressEvent(event)


class AimpAiPlayer(QWidget):
    net_search_done = Signal(list)
    net_download_done = Signal(dict)
    cover_loaded = Signal(bytes)
    def __init__(self):
        super().__init__()
        self.setWindowTitle("AIMP-AI // Punk Edition")
        self.resize(540, 640)
        self.setStyleSheet(RETRO_QSS)

        self.audio_output = QAudioOutput()
        self.audio_output.setVolume(0.8)
        self.player = QMediaPlayer()
        self.player.setAudioOutput(self.audio_output)
        self.player.mediaStatusChanged.connect(self.on_media_status)

        self.ai_process = QProcess(self)
        self.ai_process.readyReadStandardOutput.connect(self.on_ai_log)
        self.ai_process.readyReadStandardError.connect(self.on_ai_err)
        self.ai_process.finished.connect(self.on_ai_stopped)

        self.current_track = None
        self.is_seeking = False
        self.track_wave_running = False
        self.stream_mode = None
        self.waiting_for_stream = False
        self.pending_seek_ms = 0

        self.net_search_done.connect(self._on_net_search_results)
        self.net_download_done.connect(self._on_net_track_downloaded)
        self.cover_loaded.connect(self._on_cover_bytes)
        self.init_ui()
        c_rst = get_connection()
        c_rst.execute("UPDATE wave_state SET general_active = 0, track_active = 0 WHERE id = 1")
        c_rst.commit()
        c_rst.close()
        self.sync_wave_state_ui()
        self.load_playlists()
        self.restore_last_track()
        self.mpris = MprisServer(self)

        self.timer = QTimer(self)
        self.timer.timeout.connect(self.update_progress)
        self.timer.start(400)

        self.sync_timer = QTimer(self)
        self.sync_timer.timeout.connect(self.poll_stream_buffer)
        self.sync_timer.start(2500)

    def init_ui(self):
        layout = QVBoxLayout(self)
        layout.setSpacing(6)

        top_disp = QHBoxLayout()
        self.cover_label = QLabel("🎵")
        self.cover_label.setFixedSize(64, 64)
        self.cover_label.setAlignment(Qt.AlignCenter)
        self.cover_label.setStyleSheet("background-color: #0f1115; border: 1px solid #2d313d; border-radius: 8px; font-size: 24px;")
        self.display_label = QLabel("00:00 / 00:00  |  Готов к работе")
        self.display_label.setObjectName("display")
        top_disp.addWidget(self.cover_label)
        top_disp.addWidget(self.display_label, 1)
        layout.addLayout(top_disp)
        self._last_cover_key = ""

        self.seek_slider = ClickSlider(Qt.Horizontal)
        self.seek_slider.setRange(0, 1000)
        self.seek_slider.sliderPressed.connect(lambda: setattr(self, "is_seeking", True))
        self.seek_slider.sliderReleased.connect(self.seek_track)
        layout.addWidget(self.seek_slider)

        self.shuffle_mode = False
        self.repeat_one = False

        controls = QHBoxLayout()
        controls.setSpacing(6)

        self.btn_shuffle = QPushButton("⇄")
        self.btn_shuffle.setObjectName("iconBtn")
        self.btn_shuffle.setToolTip("Вперемешку")

        self.btn_repeat = QPushButton("↻")
        self.btn_repeat.setObjectName("iconBtn")
        self.btn_repeat.setToolTip("Повтор одного трека")

        self.btn_prev = QPushButton("⏮")
        self.btn_prev.setObjectName("iconBtn")
        self.btn_prev.setToolTip("Предыдущий трек")

        self.btn_play = QPushButton("▶ / ⏸")
        self.btn_play.setObjectName("playMainBtn")
        self.btn_play.setToolTip("Воспроизвести / Пауза")

        self.btn_next = QPushButton("⏭")
        self.btn_next.setObjectName("iconBtn")
        self.btn_next.setToolTip("Следующий трек")

        self.btn_save = QPushButton("🔥")
        self.btn_save.setObjectName("likeBtn")
        self.btn_save.setToolTip("Добавить в коллекцию")
        self.btn_save.setEnabled(False)

        self.btn_del = QPushButton("👎")
        self.btn_del.setObjectName("delBtn")
        self.btn_del.setToolTip("Не нравится (убрать из волны)")
        self.btn_del.setEnabled(False)

        self.btn_prev.clicked.connect(self.play_prev)
        self.btn_play.clicked.connect(self.toggle_pause)
        self.btn_next.clicked.connect(self.play_next)
        self.btn_shuffle.clicked.connect(self.toggle_shuffle)
        self.btn_repeat.clicked.connect(self.toggle_repeat)
        self.btn_save.clicked.connect(self.promote_temp_to_main)
        self.btn_del.clicked.connect(self.delete_temp_track)

        controls.addWidget(self.btn_shuffle)
        controls.addWidget(self.btn_repeat)
        controls.addStretch(1)
        controls.addWidget(self.btn_prev)
        controls.addWidget(self.btn_play)
        controls.addWidget(self.btn_next)
        controls.addStretch(1)
        controls.addWidget(self.btn_save)
        controls.addWidget(self.btn_del)
        layout.addLayout(controls)

        ai_controls = QHBoxLayout()
        self.btn_ai_engine = QPushButton("▶ Включить Общую Волну")
        self.btn_ai_engine.clicked.connect(self.toggle_general_wave)

        self.btn_track_wave = QPushButton("🌊 Волна по треку")
        self.btn_track_wave.setObjectName("waveBtn")
        self.btn_track_wave.setEnabled(False)
        self.btn_track_wave.clicked.connect(self.toggle_track_wave)

        ai_controls.addWidget(self.btn_ai_engine)
        ai_controls.addWidget(self.btn_track_wave)
        layout.addLayout(ai_controls)



        vol_layout = QHBoxLayout()
        vol_layout.addWidget(QLabel("Громкость:"))
        c_vol = get_connection()
        saved_vol = c_vol.execute("SELECT volume FROM wave_state WHERE id = 1").fetchone()[0]
        c_vol.close()
        saved_vol = 80 if saved_vol is None else int(saved_vol)

        self.vol_slider = ClickSlider(Qt.Horizontal)
        self.vol_slider.setRange(0, 100)
        self.vol_slider.setValue(saved_vol)
        self.audio_output.setVolume(saved_vol / 100.0)
        self.vol_slider.valueChanged.connect(self.on_volume_changed)
        vol_layout.addWidget(self.vol_slider)

        btn_refresh = QPushButton("Обновить")
        btn_refresh.clicked.connect(self.load_playlists)
        vol_layout.addWidget(btn_refresh)
        layout.addLayout(vol_layout)

        self.search_input = QLineEdit()
        self.search_input.setPlaceholderText("Поиск по исполнителю или названию...")
        self.search_input.textChanged.connect(self.filter_lists)
        layout.addWidget(self.search_input)

        self.tabs = QTabWidget()

        self.main_list = QListWidget()
        self.main_list.itemDoubleClicked.connect(self.play_collection_item)
        self.main_list.currentItemChanged.connect(lambda _c, _p: (self.btn_del.setEnabled(True), self._refresh_row_colors(self.main_list)))
        self.tabs.addTab(self.main_list, "🎵 Моя коллекция (0)")

        self.artist_splitter = QSplitter(Qt.Horizontal)
        self.artist_list = QListWidget()
        self.artist_tracks_list = QListWidget()
        self.artist_list.currentItemChanged.connect(self.on_artist_selected)
        self.artist_tracks_list.itemDoubleClicked.connect(self.play_collection_item)
        self.artist_tracks_list.currentItemChanged.connect(lambda _c, _p: (self.btn_del.setEnabled(True), self._refresh_row_colors(self.artist_tracks_list)))
        self.artist_splitter.addWidget(self.artist_list)
        self.artist_splitter.addWidget(self.artist_tracks_list)
        self.artist_splitter.setStretchFactor(0, 2)
        self.artist_splitter.setStretchFactor(1, 3)
        self.tabs.addTab(self.artist_splitter, "🎤 По исполнителям")


        net_tab = QWidget()
        net_lay = QVBoxLayout(net_tab)
        net_top = QHBoxLayout()
        self.net_query_input = QLineEdit()
        self.net_query_input.setPlaceholderText("Исполнитель или название песни в сети...")
        self.net_query_input.returnPressed.connect(self.start_net_search)
        self.btn_net_search = QPushButton("🔍 Найти")
        self.btn_net_search.clicked.connect(self.start_net_search)
        net_top.addWidget(self.net_query_input)
        net_top.addWidget(self.btn_net_search)
        net_lay.addLayout(net_top)

        self.net_search_list = QListWidget()
        self.net_search_list.itemDoubleClicked.connect(self.download_net_item)
        net_lay.addWidget(self.net_search_list)

        net_btns = QHBoxLayout()
        self.btn_net_preview = QPushButton("▶ Послушать (превью)")
        self.btn_net_preview.clicked.connect(lambda: self.download_net_item(self.net_search_list.currentItem(), save_to_main=False))
        self.btn_net_add = QPushButton("⬇ В коллекцию")
        self.btn_net_add.setObjectName("waveBtn")
        self.btn_net_add.clicked.connect(lambda: self.download_net_item(self.net_search_list.currentItem(), save_to_main=True))
        net_btns.addWidget(self.btn_net_preview)
        net_btns.addWidget(self.btn_net_add)
        net_lay.addLayout(net_btns)
        self.tabs.addTab(net_tab, "🌐 Поиск в сети")

        layout.addWidget(self.tabs)

        self.ai_status_label = QLabel("ИИ-движок: остановлен")
        self.ai_status_label.setObjectName("statusBar")
        layout.addWidget(self.ai_status_label)

    def record_track_feedback(self, track: dict, event_type: str):
        if not track:
            return
        try:
            conn = get_connection()
            cur = conn.cursor()
            if event_type == "complete" and track.get("source") == "main":
                cur.execute(
                    "UPDATE main_library SET play_count = COALESCE(play_count, 0) + 1, "
                    "taste_weight = MIN(10.0, COALESCE(taste_weight, 1.0) + 0.5) WHERE id = ?",
                    (track["id"],)
                )
            elif event_type == "skip":
                if track.get("source") == "main":
                    cur.execute(
                        "UPDATE main_library SET taste_weight = MAX(0.1, COALESCE(taste_weight, 1.0) - 0.3) WHERE id = ?",
                        (track["id"],)
                    )
                elif track.get("source") == "temp":
                    cur.execute(
                        "INSERT OR IGNORE INTO disliked_tracks (artist, title) VALUES (?, ?)",
                        (track["artist"], track["title"])
                    )
            conn.commit()
            conn.close()
        except Exception:
            pass

    def dispose_consumed_temp_track(self, track: dict, was_skipped_early: bool = False):
        if not track or track.get("source") != "temp":
            return
        src_path = Path(track["path"]) if track.get("path") else None
        try:
            conn = get_connection()
            if was_skipped_early:
                conn.execute(
                    "INSERT OR IGNORE INTO disliked_tracks (artist, title) VALUES (?, ?)",
                    (track["artist"], track["title"])
                )
                if src_path and src_path.exists():
                    dislike_dir = src_path.parent / ".disliked_queue"
                    dislike_dir.mkdir(parents=True, exist_ok=True)
                    shutil.move(str(src_path), str(dislike_dir / src_path.name))
            else:
                if src_path and src_path.exists():
                    os.remove(src_path)
            conn.execute("DELETE FROM temp_tracks WHERE id = ?", (track["id"],))
            conn.commit()
            conn.close()
        except Exception:
            pass

    def fetch_next_stream_track(self, wave_type: str) -> dict | None:
        conn = get_connection()
        cur = conn.cursor()
        cur.execute(
            "SELECT id, artist, title, file_path, similarity_score, seed_info "
            "FROM temp_tracks WHERE wave_type = ? ORDER BY id ASC LIMIT 1",
            (wave_type,)
        )
        row = cur.fetchone()
        conn.close()
        if not row:
            return None
        tid, artist, title, path, score, seed_info = row
        return {
            "id": tid, "artist": artist, "title": title, "path": path,
            "score": score, "seed_info": seed_info, "source": "temp", "wave_type": wave_type
        }

    def start_next_stream_track(self) -> bool:
        if not self.stream_mode:
            return False
        nxt = self.fetch_next_stream_track(self.stream_mode)
        if nxt and nxt.get("path") and os.path.exists(nxt["path"]):
            self.waiting_for_stream = False
            self.play_track_data(nxt)
            return True
        self.waiting_for_stream = True
        self.display_label.setText("00:00 / 00:00  |  Подбираю трек в поток...")
        return False

    def stop_all_waves(self):
        conn = get_connection()
        conn.execute("UPDATE wave_state SET general_active = 0, track_active = 0 WHERE id = 1")
        conn.commit()
        conn.close()
        self.stream_mode = None
        self.waiting_for_stream = False
        self.stop_ai_process_if_unused()
        self.sync_wave_state_ui()
        self.update_next_button_state()
        self.ai_status_label.setText("ИИ-поток: отключён")

    def is_track_in_collection(self, artist: str, title: str) -> bool:
        try:
            conn = get_connection()
            res = conn.execute(
                "SELECT 1 FROM main_library WHERE LOWER(artist) = LOWER(?) AND LOWER(title) = LOWER(?) AND status = 'downloaded'",
                (artist.strip(), title.strip())
            ).fetchone()
            conn.close()
            return bool(res)
        except Exception:
            return False

    def set_like_button_visual(self, is_liked: bool):
        self.btn_save.setObjectName("likeBtnActive" if is_liked else "likeBtn")
        self.btn_save.setStyleSheet(RETRO_QSS)

    def update_next_button_state(self):
        if not self.stream_mode:
            self.btn_next.setEnabled(True)
            self.btn_next.setToolTip("Следующий трек")
            return
        try:
            conn = get_connection()
            cnt = conn.execute(
                "SELECT COUNT(*) FROM temp_tracks WHERE wave_type = ?",
                (self.stream_mode,)
            ).fetchone()[0]
            conn.close()
            has_next = cnt > 0
            self.btn_next.setEnabled(has_next)
            self.btn_next.setToolTip("Следующий трек волны" if has_next else "ИИ подбирает следующий трек...")
            if self.current_track and self.current_track.get("source") == "temp":
                self.btn_del.setEnabled(has_next)
                self.btn_del.setToolTip("Не нравится (следующий трек)" if has_next else "ИИ подбирает следующий трек...")
        except Exception:
            self.btn_next.setEnabled(True)

    def poll_stream_buffer(self):
        self.update_next_button_state()
        if self.waiting_for_stream and self.stream_mode:
            self.start_next_stream_track()

    @Slot()
    def mpris_play(self):
        if self.current_track:
            self.player.play()

    @Slot()
    def mpris_pause(self):
        self.player.pause()
        self.save_playback_state()

    @Slot()
    def mpris_play_pause(self):
        self.toggle_pause()

    @Slot()
    def mpris_stop(self):
        self.player.stop()

    @Slot()
    def mpris_next(self):
        self.play_next()

    @Slot()
    def mpris_prev(self):
        self.play_prev()

    @Slot(int)
    def mpris_set_pos(self, pos_ms: int):
        self.player.setPosition(max(0, int(pos_ms)))
        self.save_playback_state()

    @Slot(int)
    def mpris_set_vol(self, vol_pct: int):
        self.vol_slider.setValue(max(0, min(100, int(vol_pct))))

    def save_playback_state(self):
        try:
            conn = get_connection()
            if self.current_track and self.current_track.get("path"):
                pos_ms = max(0, int(self.player.position()))
                conn.execute(
                    "UPDATE wave_state SET last_track_path = ?, last_position_ms = ? WHERE id = 1",
                    (self.current_track["path"], pos_ms)
                )
            else:
                conn.execute("UPDATE wave_state SET last_track_path = '', last_position_ms = 0 WHERE id = 1")
            conn.commit()
            conn.close()
        except Exception:
            pass

    def restore_last_track(self):
        try:
            conn = get_connection()
            row = conn.execute("SELECT last_track_path, last_position_ms FROM wave_state WHERE id = 1").fetchone()
            conn.close()
            if not row or not row[0]:
                return
            last_path, last_pos = row[0], int(row[1] or 0)
            if not os.path.exists(last_path):
                return
            for i in range(self.main_list.count()):
                item = self.main_list.item(i)
                data = item.data(Qt.UserRole)
                if data and data.get("path") == last_path:
                    self.main_list.setCurrentRow(i)
                    self.current_track = data
                    self.pending_seek_ms = last_pos
                    self.player.setSource(QUrl.fromLocalFile(last_path))
                    self.player.pause()
                    self.btn_track_wave.setEnabled(True)
                    self.set_like_button_visual(True)
                    self.btn_del.setEnabled(True)
                    return
        except Exception:
            pass

    def ensure_ai_process_running(self):
        if self.ai_process.state() == QProcess.NotRunning:
            self.ai_status_label.setText("ИИ-движок: запускаю модель CLAP...")
            self.ai_process.setWorkingDirectory("/home/Punk/AimpAI")
            self.ai_process.start("/home/Punk/AimpAI/.venv/bin/python", ["-u", "-m", "aimpai.recommender"])

    def stop_ai_process_if_unused(self):
        conn = get_connection()
        gen_act, trk_act = conn.execute("SELECT general_active, track_active FROM wave_state WHERE id = 1").fetchone()
        conn.close()
        if not gen_act and not trk_act and self.ai_process.state() != QProcess.NotRunning:
            self.ai_process.terminate()
            self.ai_status_label.setText("ИИ-движок: остановлен")

    def on_ai_err(self):
        data = self.ai_process.readAllStandardError().data().decode("utf-8", errors="ignore").strip()
        if data:
            last_line = [ln for ln in data.splitlines() if ln.strip()][-1]
            self.ai_status_label.setText(f"ИИ лог: {last_line[:70]}")

    def on_ai_log(self):
        data = self.ai_process.readAllStandardOutput().data().decode("utf-8", errors="ignore").strip()
        if data:
            self.ai_status_label.setText(data.splitlines()[-1][:75])

    def on_ai_stopped(self):
        self.ai_status_label.setText("ИИ-движок: остановлен")

    def sync_wave_state_ui(self):
        conn = get_connection()
        gen_act, trk_act, s_art, s_tit = conn.execute("SELECT general_active, track_active, seed_artist, seed_title FROM wave_state WHERE id = 1").fetchone()
        conn.close()

        is_running = self.ai_process.state() != QProcess.NotRunning
        if gen_act and is_running:
            self.btn_ai_engine.setText("⏹ Выключить Общую Волну")
            self.btn_ai_engine.setObjectName("aiToggleOn")
        else:
            self.btn_ai_engine.setText("▶ Включить Общую Волну")
            self.btn_ai_engine.setObjectName("")
        self.btn_ai_engine.setStyleSheet(RETRO_QSS)

        self.track_wave_running = bool(trk_act) and is_running
        if self.track_wave_running:
            self.btn_track_wave.setText(f"⏹ Стоп ({s_art[:12]}...)")
            self.btn_track_wave.setObjectName("delBtn")
        else:
            self.btn_track_wave.setText("🌊 Волна по треку")
            self.btn_track_wave.setObjectName("waveBtn")
        self.btn_track_wave.setStyleSheet(RETRO_QSS)
        self.update_next_button_state()

    def toggle_general_wave(self):
        conn = get_connection()
        gen_act = conn.execute("SELECT general_active FROM wave_state WHERE id = 1").fetchone()[0]
        is_running = self.ai_process.state() != QProcess.NotRunning
        if gen_act and is_running:
            conn.execute("UPDATE wave_state SET general_active = 0 WHERE id = 1")
            conn.commit()
            conn.close()
            self.stream_mode = None
            self.waiting_for_stream = False
            self.stop_ai_process_if_unused()
        else:
            conn.execute("UPDATE wave_state SET general_active = 1, track_active = 0 WHERE id = 1")
            conn.commit()
            conn.close()
            self.stream_mode = "general"
            self.ensure_ai_process_running()
            if self.player.playbackState() != QMediaPlayer.PlayingState:
                self.start_next_stream_track()
            else:
                self.ai_status_label.setText("ИИ-поток: следующая песня будет из Общей Волны")
        self.sync_wave_state_ui()

    def toggle_track_wave(self):
        conn = get_connection()
        trk_act = conn.execute("SELECT track_active FROM wave_state WHERE id = 1").fetchone()[0]
        is_running = self.ai_process.state() != QProcess.NotRunning

        if (trk_act and is_running) or self.stream_mode == "track":
            conn.execute("UPDATE wave_state SET track_active = 0 WHERE id = 1")
            conn.commit()
            conn.close()
            self.stream_mode = None
            self.waiting_for_stream = False
            self.stop_ai_process_if_unused()
        else:
            if not self.current_track:
                conn.close()
                return
            seed_art = self.current_track["artist"]
            seed_tit = self.current_track["title"]
            cur = conn.cursor()
            cur.execute("SELECT id, file_path FROM temp_tracks WHERE wave_type = 'track'")
            for tid, fpath in cur.fetchall():
                if fpath and os.path.exists(fpath):
                    try:
                        os.remove(fpath)
                    except OSError:
                        pass
                cur.execute("DELETE FROM temp_tracks WHERE id = ?", (tid,))
            conn.execute(
                "UPDATE wave_state SET track_active = 1, general_active = 0, seed_artist = ?, seed_title = ?, seed_path = ? WHERE id = 1",
                (seed_art, seed_tit, self.current_track["path"])
            )
            conn.commit()
            conn.close()
            self.stream_mode = "track"
            self.ensure_ai_process_running()
            if self.player.playbackState() != QMediaPlayer.PlayingState:
                self.start_next_stream_track()
            else:
                self.ai_status_label.setText(f"ИИ-поток: волна по «{seed_tit}» запустится после этого трека")
        self.sync_wave_state_ui()

    def _refresh_row_colors(self, list_widget: QListWidget):
        curr = list_widget.currentItem()
        for i in range(list_widget.count()):
            it = list_widget.item(i)
            w = list_widget.itemWidget(it)
            if not w:
                continue
            lbl = w.findChild(QLabel, "rowText")
            if lbl:
                if it is curr:
                    lbl.setStyleSheet("background: transparent; color: #121316; font-weight: bold;")
                else:
                    lbl.setStyleSheet("background: transparent; color: #dcdfe6;")

    def _attach_row_widget(self, list_widget: QListWidget, item: QListWidgetItem, display_text: str, data: dict):
        row_w = QWidget()
        row_w.setStyleSheet("background: transparent;")
        h = QHBoxLayout(row_w)
        h.setContentsMargins(6, 2, 4, 2)
        h.setSpacing(6)

        lbl = QLabel(display_text)
        lbl.setObjectName("rowText")
        lbl.setStyleSheet("background: transparent; color: #dcdfe6;")
        btn_x = QPushButton("✕")
        btn_x.setObjectName("rowDelBtn")
        btn_x.setFixedSize(22, 20)
        btn_x.setToolTip("Удалить из коллекции и добавить в анти-вкус ИИ")
        btn_x.clicked.connect(lambda _=False, d=data: self.remove_collection_track(d))

        h.addWidget(btn_x, 0)
        h.addWidget(lbl, 1)
        item.setSizeHint(row_w.sizeHint())
        list_widget.setItemWidget(item, row_w)

    def remove_collection_track(self, target: dict):
        if not target:
            return
        ans = QMessageBox.question(
            self,
            "Удалить из коллекции?",
            f"Удалить «{target['artist']} - {target['title']}» с диска и добавить в анти-вкус ИИ?",
            QMessageBox.Yes | QMessageBox.No,
            QMessageBox.Yes
        )
        if ans != QMessageBox.Yes:
            return

        is_playing_this = bool(
            self.current_track
            and self.current_track.get("source") == "main"
            and self.current_track.get("path") == target.get("path")
        )
        if is_playing_this:
            self.player.stop()
            self.player.setSource(QUrl())
            self.current_track = None

        src_path = Path(target["path"]) if target.get("path") else None
        try:
            conn = get_connection()
            row = conn.execute(
                "SELECT embedding FROM main_library WHERE id = ? OR (LOWER(artist) = LOWER(?) AND LOWER(title) = LOWER(?))",
                (target["id"], target["artist"], target["title"])
            ).fetchone()
            emb = row[0] if row else None
            conn.execute(
                "INSERT INTO disliked_tracks (artist, title, embedding) VALUES (?, ?, ?) "
                "ON CONFLICT(artist, title) DO UPDATE SET embedding = COALESCE(excluded.embedding, disliked_tracks.embedding)",
                (target["artist"], target["title"], emb)
            )
            conn.execute(
                "DELETE FROM main_library WHERE id = ? OR (LOWER(artist) = LOWER(?) AND LOWER(title) = LOWER(?)) OR file_path = ?",
                (target["id"], target["artist"], target["title"], str(src_path) if src_path else "")
            )
            conn.commit()
            conn.close()

            if src_path and src_path.exists():
                if emb is None:
                    dislike_dir = Path("/mnt/ssd_e/AimpAI/temp_cache/.disliked_queue")
                    dislike_dir.mkdir(parents=True, exist_ok=True)
                    shutil.move(str(src_path), str(dislike_dir / src_path.name))
                else:
                    os.remove(src_path)
        except Exception as e:
            QMessageBox.critical(self, "Ошибка удаления", str(e))

        saved_row = max(0, self.main_list.currentRow())
        self.load_playlists()
        self.ai_status_label.setText(f"Удалено из коллекции: {target['artist']} - {target['title']}")
        if is_playing_this:
            self.set_like_button_visual(False)
            self.btn_save.setEnabled(False)
            self.btn_del.setEnabled(self.main_list.count() > 0)
            if self.main_list.count() > 0:
                next_r = min(saved_row, self.main_list.count() - 1)
                self.main_list.setCurrentRow(next_r)
                self.play_track_data(self.main_list.currentItem().data(Qt.UserRole))

    def load_playlists(self):
        self.main_list.clear()
        self.artist_list.clear()
        self.artist_tracks_list.clear()
        self.artist_map = {}

        conn = get_connection()
        cur = conn.cursor()
        cur.execute("SELECT id, artist, title, file_path FROM main_library WHERE status = 'downloaded' ORDER BY id DESC")
        main_rows = cur.fetchall()
        conn.close()

        for idx, (tid, artist, title, path) in enumerate(main_rows, start=1):
            data = {"id": tid, "artist": artist, "title": title, "path": path, "source": "main"}
            item = QListWidgetItem()
            item.setData(Qt.UserRole, data)
            self.main_list.addItem(item)
            self._attach_row_widget(self.main_list, item, f"{idx:03d}.  {artist}  —  {title}", data)

            art_key = artist.strip() or "Неизвестный исполнитель"
            self.artist_map.setdefault(art_key, []).append(data)

        for art_name in sorted(self.artist_map.keys(), key=lambda s: s.lower()):
            tracks = self.artist_map[art_name]
            a_item = QListWidgetItem(f"{art_name} ({len(tracks)})")
            a_item.setData(Qt.UserRole, art_name)
            self.artist_list.addItem(a_item)

        self.tabs.setTabText(0, f"🎵 Моя коллекция ({len(main_rows)})")
        self.tabs.setTabText(1, f"🎤 По исполнителям ({len(self.artist_map)})")
        if self.artist_list.count() > 0:
            self.artist_list.setCurrentRow(0)
        self.filter_lists(self.search_input.text())

    def on_artist_selected(self, current: QListWidgetItem, previous: QListWidgetItem):
        self.artist_tracks_list.clear()
        if not current:
            return
        art_name = current.data(Qt.UserRole)
        tracks = getattr(self, "artist_map", {}).get(art_name, [])
        q = self.search_input.text().lower().strip()
        for idx, data in enumerate(tracks, start=1):
            t_item = QListWidgetItem()
            t_item.setData(Qt.UserRole, data)
            self.artist_tracks_list.addItem(t_item)
            self._attach_row_widget(self.artist_tracks_list, t_item, f"{idx:02d}.  {data['title']}", data)
            if q and q not in art_name.lower() and q not in data["title"].lower():
                t_item.setHidden(True)

    def filter_lists(self, query: str):
        q = query.lower().strip()
        for i in range(self.main_list.count()):
            it = self.main_list.item(i)
            d = it.data(Qt.UserRole) or {}
            txt = f"{d.get('artist', '')} {d.get('title', '')}".lower()
            it.setHidden(q not in txt)

        for i in range(self.artist_list.count()):
            a_item = self.artist_list.item(i)
            art_name = a_item.data(Qt.UserRole)
            tracks = getattr(self, "artist_map", {}).get(art_name, [])
            match_art = q in art_name.lower()
            match_song = any(q in t["title"].lower() for t in tracks)
            a_item.setHidden(bool(q) and not (match_art or match_song))

        if self.artist_list.currentItem():
            self.on_artist_selected(self.artist_list.currentItem(), None)

    def play_collection_item(self, item: QListWidgetItem):
        data = item.data(Qt.UserRole)
        if not data:
            return
        if self.current_track and self.current_track.get("source") == "temp":
            self.dispose_consumed_temp_track(self.current_track, was_skipped_early=False)
        if self.stream_mode or self.track_wave_running:
            conn = get_connection()
            conn.execute("UPDATE wave_state SET general_active = 0, track_active = 0 WHERE id = 1")
            conn.commit()
            conn.close()
            self.stream_mode = None
            self.waiting_for_stream = False
            self.stop_ai_process_if_unused()
            self.sync_wave_state_ui()
        self.play_track_data(data)

    def play_track_data(self, data: dict):
        if not data or not data.get("path") or not os.path.exists(data["path"]):
            QMessageBox.warning(self, "Ошибка", "Файл трека не найден на диске.")
            return
        self.pending_seek_ms = 0
        self.current_track = data
        self.player.setSource(QUrl.fromLocalFile(data["path"]))
        self.player.play()
        self.btn_track_wave.setEnabled(True)
        is_temp = data.get("source") == "temp"
        in_coll = (not is_temp) or self.is_track_in_collection(data.get("artist", ""), data.get("title", ""))
        self.set_like_button_visual(in_coll)
        self.btn_save.setEnabled(is_temp and not in_coll)
        self.btn_del.setEnabled(True)
        self.update_next_button_state()
        if not is_temp:
            self.save_playback_state()

    def toggle_pause(self):
        if not self.current_track:
            return
        if self.player.playbackState() == QMediaPlayer.PlayingState:
            self.player.pause()
        else:
            self.player.play()

    def toggle_shuffle(self):
        self.shuffle_mode = not self.shuffle_mode
        self.btn_shuffle.setStyleSheet("background-color: #f5c518; color: #121316;" if self.shuffle_mode else "")

    def toggle_repeat(self):
        self.repeat_one = not self.repeat_one
        self.btn_repeat.setStyleSheet("background-color: #f5c518; color: #121316;" if self.repeat_one else "")

    def on_media_status(self, status):
        if status == QMediaPlayer.LoadedMedia and self.pending_seek_ms > 0:
            target_ms = self.pending_seek_ms
            self.pending_seek_ms = 0
            QTimer.singleShot(100, lambda: self.player.setPosition(target_ms))
        elif status == QMediaPlayer.EndOfMedia:
            if self.repeat_one and self.current_track:
                self.player.setPosition(0)
                self.player.play()
                return
            if self.current_track:
                if self.current_track.get("source") == "temp":
                    self.dispose_consumed_temp_track(self.current_track, was_skipped_early=False)
                else:
                    self.record_track_feedback(self.current_track, "complete")
            if self.stream_mode:
                self.start_next_stream_track()
            else:
                self._advance_collection_next()

    def play_next(self):
        skipped_early = bool(self.current_track and 1000 < self.player.position() < 15000)
        if self.current_track:
            if self.current_track.get("source") == "temp":
                self.dispose_consumed_temp_track(self.current_track, was_skipped_early=skipped_early)
            elif skipped_early:
                self.record_track_feedback(self.current_track, "skip")
        if self.stream_mode:
            self.start_next_stream_track()
            return
        self._advance_collection_next()

    def _get_current_collection_widget(self) -> QListWidget:
        return self.artist_tracks_list if self.tabs.currentIndex() == 1 else self.main_list

    def _advance_collection_next(self):
        lst = self._get_current_collection_widget()
        if self.shuffle_mode:
            visible_rows = [r for r in range(lst.count()) if not lst.item(r).isHidden()]
            if not visible_rows:
                return
            curr = lst.currentRow()
            candidates = [r for r in visible_rows if r != curr] or visible_rows
            next_row = random.choice(candidates)
            lst.setCurrentRow(next_row)
            self.play_track_data(lst.currentItem().data(Qt.UserRole))
            return
        for next_row in range(lst.currentRow() + 1, lst.count()):
            if not lst.item(next_row).isHidden():
                lst.setCurrentRow(next_row)
                self.play_track_data(lst.currentItem().data(Qt.UserRole))
                break

    def play_prev(self):
        if self.stream_mode:
            self.player.setPosition(0)
            return
        lst = self._get_current_collection_widget()
        for prev_row in range(lst.currentRow() - 1, -1, -1):
            if not lst.item(prev_row).isHidden():
                lst.setCurrentRow(prev_row)
                self.play_track_data(lst.currentItem().data(Qt.UserRole))
                break

    def seek_track(self):
        self.is_seeking = False
        dur = self.player.duration()
        if dur > 0:
            self.player.setPosition(int((self.seek_slider.value() / 1000.0) * dur))

    def update_progress(self):
        st = self.player.playbackState()
        m_status = "Playing" if st == QMediaPlayer.PlayingState else ("Paused" if st == QMediaPlayer.PausedState else "Stopped")
        if hasattr(self, "mpris"):
            self.mpris.update_state(
                m_status,
                self.current_track,
                self.player.position(),
                self.player.duration(),
                self.audio_output.volume()
            )
        if not self.current_track:
            return
        pos = self.player.position() // 1000
        dur = self.player.duration() // 1000
        if dur > 0 and not self.is_seeking:
            self.seek_slider.setValue(int((self.player.position() / self.player.duration()) * 1000))
        title = f"{self.current_track['artist']} - {self.current_track['title']}"
        self.display_label.setText(f"{pos // 60:02d}:{pos % 60:02d} / {dur // 60:02d}:{dur % 60:02d} | {title[:32]}")
        if self._last_cover_key != title:
            self._last_cover_key = title
            self.cover_label.setPixmap(QPixmap())
            self.cover_label.setText("🎵")
            self._fetch_cover_async(self.current_track["artist"], self.current_track["title"])

    def promote_temp_to_main(self):
        if not self.current_track or self.current_track.get("source") != "temp":
            return
        src_path = Path(self.current_track["path"])
        if not src_path.exists():
            return
        HDD_MUSIC_DIR.mkdir(parents=True, exist_ok=True)
        dst_path = HDD_MUSIC_DIR / src_path.name
        try:
            shutil.move(str(src_path), str(dst_path))
            conn = get_connection()
            cur = conn.cursor()
            cur.execute(
                "INSERT INTO main_library (artist, title, file_path, status, play_count, taste_weight) "
                "VALUES (?, ?, ?, 'downloaded', 1, 3.0) "
                "ON CONFLICT(artist, title) DO UPDATE SET taste_weight = 3.0, file_path = excluded.file_path, status = 'downloaded'",
                (self.current_track["artist"], self.current_track["title"], str(dst_path))
            )
            cur.execute("DELETE FROM temp_tracks WHERE id = ?", (self.current_track["id"],))
            conn.commit()
            conn.close()
            self.current_track["source"] = "main"
            self.current_track["path"] = str(dst_path)
            self.set_like_button_visual(True)
            self.btn_save.setEnabled(False)
            self.btn_del.setEnabled(False)
            self.load_playlists()
        except Exception as e:
            QMessageBox.critical(self, "Ошибка переноса", str(e))

    def delete_temp_track(self):
        # 1. Если играет трек из ИИ-волны — дизлайкаем его
        if self.current_track and self.current_track.get("source") == "temp":
            target = self.current_track
            self.current_track = None
            self.dispose_consumed_temp_track(target, was_skipped_early=True)
            self.set_like_button_visual(False)
            self.btn_save.setEnabled(False)
            self.btn_del.setEnabled(False)
            self.update_next_button_state()
            if self.stream_mode:
                self.start_next_stream_track()
            else:
                self.player.stop()
            return

        # 2. Иначе удаляем выделенный в активном списке трек коллекции (или текущий играющий)
        active_lst = self.artist_tracks_list if self.tabs.currentIndex() == 1 else self.main_list
        sel_item = active_lst.currentItem()
        target = sel_item.data(Qt.UserRole) if sel_item else self.current_track
        if target and target.get("source") == "main":
            self.remove_collection_track(target)

    def on_volume_changed(self, v: int):
        self.audio_output.setVolume(v / 100.0)
        conn = get_connection()
        conn.execute("UPDATE wave_state SET volume = ? WHERE id = 1", (int(v),))
        conn.commit()
        conn.close()

    def closeEvent(self, event):
        self.save_playback_state()
        if self.ai_process.state() != QProcess.NotRunning:
            self.ai_process.terminate()
            self.ai_process.waitForFinished(2000)
        event.accept()


    def start_net_search(self):
        q = self.net_query_input.text().strip()
        if not q:
            return
        self.btn_net_search.setEnabled(False)
        self.net_search_list.clear()
        self.net_search_list.addItem("Поиск в YouTube Music...")
        threading.Thread(target=lambda: self.net_search_done.emit(search_tracks_online(q, 15)), daemon=True).start()

    @Slot(list)
    def _on_net_search_results(self, results: list):
        self.btn_net_search.setEnabled(True)
        self.net_search_list.clear()
        if not results:
            self.net_search_list.addItem("Ничего не найдено")
            return
        for r in results:
            dur = f" [{r['duration']}]" if r.get("duration") else ""
            item = QListWidgetItem(f"{r['artist']} — {r['title']}{dur}")
            item.setData(Qt.UserRole, r)
            self.net_search_list.addItem(item)

    def download_net_item(self, item, save_to_main: bool = False):
        if not item:
            return
        data = item.data(Qt.UserRole)
        if not isinstance(data, dict):
            return
        self.btn_net_preview.setEnabled(False)
        self.btn_net_add.setEnabled(False)
        mode_lbl = "Скачивание в коллекцию" if save_to_main else "Загрузка превью"
        self.ai_status_label.setText(f"{mode_lbl}: {data['artist']} — {data['title']}...")

        def _worker():
            target_dir = HDD_MUSIC_DIR if save_to_main else TEMP_CACHE_DIR
            fpath = fetch_track_direct(data["artist"], data["title"], target_dir)
            if fpath:
                if save_to_main:
                    conn = get_connection()
                    conn.execute(
                        "INSERT OR REPLACE INTO main_library (artist, title, file_path, status, taste_weight) VALUES (?, ?, ?, 'downloaded', 2.0)",
                        (data["artist"], data["title"], fpath)
                    )
                    conn.commit()
                    conn.close()
                self.net_download_done.emit({"artist": data["artist"], "title": data["title"], "path": fpath, "saved": save_to_main})
            else:
                self.net_download_done.emit({})

        threading.Thread(target=_worker, daemon=True).start()

    @Slot(dict)
    def _on_net_track_downloaded(self, info: dict):
        self.btn_net_preview.setEnabled(True)
        self.btn_net_add.setEnabled(True)
        if not info:
            self.ai_status_label.setText("Не удалось загрузить трек")
            return
        is_saved = info.get("saved", False)
        self.ai_status_label.setText(("В коллекции: " if is_saved else "Превью (нажмите 🔥 чтобы сохранить): ") + f"{info['artist']} — {info['title']}")
        if is_saved:
            self.load_playlists()
        self.current_track = {"artist": info["artist"], "title": info["title"], "path": info["path"], "source": "main" if is_saved else "temp"}
        self.btn_save.setEnabled(not is_saved)
        self.player.setSource(QUrl.fromLocalFile(info["path"]))
        self.player.play()


    def _fetch_cover_async(self, artist: str, title: str):
        def _run():
            conn = get_connection()
            row = conn.execute("SELECT cover_url FROM main_library WHERE LOWER(artist)=LOWER(?) AND LOWER(title)=LOWER(?)", (artist, title)).fetchone()
            url = row[0] if (row and row[0]) else ""
            if not url:
                url = fetch_cover_url(artist, title)
                if url:
                    conn.execute("UPDATE main_library SET cover_url = ? WHERE LOWER(artist)=LOWER(?) AND LOWER(title)=LOWER(?)", (url, artist, title))
                    conn.commit()
            conn.close()
            if url:
                try:
                    r = requests.get(url, timeout=6)
                    if r.status_code == 200:
                        self.cover_loaded.emit(r.content)
                except Exception:
                    pass
        threading.Thread(target=_run, daemon=True).start()

    @Slot(bytes)
    def _on_cover_bytes(self, data: bytes):
        px = QPixmap()
        if px.loadFromData(data):
            self.cover_label.setText("")
            self.cover_label.setPixmap(px.scaled(62, 62, Qt.KeepAspectRatioByExpanding, Qt.SmoothTransformation))


def main():
    app = QApplication(sys.argv)
    win = AimpAiPlayer()
    win.show()
    sys.exit(app.exec())


if __name__ == "__main__":
    main()
