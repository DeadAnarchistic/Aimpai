import asyncio
import threading
from dbus_next.aio import MessageBus
from dbus_next.service import ServiceInterface, method, dbus_property, signal
from dbus_next import Variant, PropertyAccess
from PySide6.QtCore import QMetaObject, Qt, Q_ARG


class MprisRootInterface(ServiceInterface):
    def __init__(self, player_win):
        super().__init__("org.mpris.MediaPlayer2")
        self.win = player_win

    @method()
    def Raise(self):
        QMetaObject.invokeMethod(self.win, "showNormal", Qt.QueuedConnection)
        QMetaObject.invokeMethod(self.win, "activateWindow", Qt.QueuedConnection)

    @method()
    def Quit(self):
        QMetaObject.invokeMethod(self.win, "close", Qt.QueuedConnection)

    @dbus_property(access=PropertyAccess.READ)
    def CanQuit(self) -> "b":
        return True

    @dbus_property(access=PropertyAccess.READ)
    def CanRaise(self) -> "b":
        return True

    @dbus_property(access=PropertyAccess.READ)
    def HasTrackList(self) -> "b":
        return False

    @dbus_property(access=PropertyAccess.READ)
    def Identity(self) -> "s":
        return "AIMP-AI"

    @dbus_property(access=PropertyAccess.READ)
    def DesktopEntry(self) -> "s":
        return "aimpai"

    @dbus_property(access=PropertyAccess.READ)
    def SupportedUriSchemes(self) -> "as":
        return ["file"]

    @dbus_property(access=PropertyAccess.READ)
    def SupportedMimeTypes(self) -> "as":
        return ["audio/mpeg", "audio/mp3", "audio/flac", "audio/ogg"]


class MprisPlayerInterface(ServiceInterface):
    def __init__(self, player_win):
        super().__init__("org.mpris.MediaPlayer2.Player")
        self.win = player_win
        self._status = "Stopped"
        self._metadata = {"mpris:trackid": Variant("o", "/org/mpris/MediaPlayer2/TrackList/NoTrack")}
        self._position_us = 0
        self._volume = 0.8

    @method()
    def Next(self):
        QMetaObject.invokeMethod(self.win, "mpris_next", Qt.QueuedConnection)

    @method()
    def Previous(self):
        QMetaObject.invokeMethod(self.win, "mpris_prev", Qt.QueuedConnection)

    @method()
    def Pause(self):
        QMetaObject.invokeMethod(self.win, "mpris_pause", Qt.QueuedConnection)

    @method()
    def PlayPause(self):
        QMetaObject.invokeMethod(self.win, "mpris_play_pause", Qt.QueuedConnection)

    @method()
    def Stop(self):
        QMetaObject.invokeMethod(self.win, "mpris_stop", Qt.QueuedConnection)

    @method()
    def Play(self):
        QMetaObject.invokeMethod(self.win, "mpris_play", Qt.QueuedConnection)

    @method()
    def Seek(self, offset: "x"):
        new_ms = max(0, (self._position_us + offset) // 1000)
        QMetaObject.invokeMethod(self.win, "mpris_set_pos", Qt.QueuedConnection, Q_ARG(int, int(new_ms)))

    @method()
    def SetPosition(self, track_id: "o", position: "x"):
        QMetaObject.invokeMethod(self.win, "mpris_set_pos", Qt.QueuedConnection, Q_ARG(int, int(position // 1000)))

    @signal()
    def Seeked(self) -> "x":
        return self._position_us

    @dbus_property(access=PropertyAccess.READ)
    def PlaybackStatus(self) -> "s":
        return self._status

    @dbus_property(access=PropertyAccess.READ)
    def Metadata(self) -> "a{sv}":
        return self._metadata

    @dbus_property(access=PropertyAccess.READWRITE)
    def Volume(self) -> "d":
        return self._volume

    @Volume.setter
    def Volume(self, val: "d"):
        self._volume = max(0.0, min(1.0, float(val)))
        QMetaObject.invokeMethod(self.win, "mpris_set_vol", Qt.QueuedConnection, Q_ARG(int, int(self._volume * 100)))

    @dbus_property(access=PropertyAccess.READ)
    def Position(self) -> "x":
        return self._position_us

    @dbus_property(access=PropertyAccess.READ)
    def Rate(self) -> "d":
        return 1.0

    @dbus_property(access=PropertyAccess.READ)
    def MinimumRate(self) -> "d":
        return 1.0

    @dbus_property(access=PropertyAccess.READ)
    def MaximumRate(self) -> "d":
        return 1.0

    @dbus_property(access=PropertyAccess.READ)
    def CanGoNext(self) -> "b":
        return True

    @dbus_property(access=PropertyAccess.READ)
    def CanGoPrevious(self) -> "b":
        return True

    @dbus_property(access=PropertyAccess.READ)
    def CanPlay(self) -> "b":
        return True

    @dbus_property(access=PropertyAccess.READ)
    def CanPause(self) -> "b":
        return True

    @dbus_property(access=PropertyAccess.READ)
    def CanSeek(self) -> "b":
        return True

    @dbus_property(access=PropertyAccess.READ)
    def CanControl(self) -> "b":
        return True


class MprisServer:
    def __init__(self, player_win):
        self.win = player_win
        self.loop = None
        self.player_iface = MprisPlayerInterface(player_win)
        self.root_iface = MprisRootInterface(player_win)
        self.thread = threading.Thread(target=self._run, daemon=True)
        self.thread.start()

    def _run(self):
        self.loop = asyncio.new_event_loop()
        asyncio.set_event_loop(self.loop)
        self.loop.run_until_complete(self._serve())

    async def _serve(self):
        bus = await MessageBus().connect()
        bus.export("/org/mpris/MediaPlayer2", self.root_iface)
        bus.export("/org/mpris/MediaPlayer2", self.player_iface)
        await bus.request_name("org.mpris.MediaPlayer2.aimpai")
        await asyncio.Future()

    def update_state(self, status: str, track: dict | None, pos_ms: int, dur_ms: int, vol: float):
        if not self.loop:
            return
        self.player_iface._status = status
        self.player_iface._position_us = max(0, int(pos_ms) * 1000)
        self.player_iface._volume = float(vol)

        if track:
            tid = f"/org/mpris/MediaPlayer2/Track/{abs(hash(track.get('path', '0')))}"
            meta = {
                "mpris:trackid": Variant("o", tid),
                "xesam:title": Variant("s", track.get("title", "Unknown")),
                "xesam:artist": Variant("as", [track.get("artist", "Unknown")]),
                "mpris:length": Variant("x", max(0, int(dur_ms) * 1000)),
            }
        else:
            meta = {"mpris:trackid": Variant("o", "/org/mpris/MediaPlayer2/TrackList/NoTrack")}
        self.player_iface._metadata = meta

        def _emit():
            self.player_iface.emit_properties_changed({
                "PlaybackStatus": status,
                "Metadata": meta,
                "Volume": float(vol),
            })

        self.loop.call_soon_threadsafe(_emit)
