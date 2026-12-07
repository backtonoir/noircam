"""
NoirCam for Windows  (v0.2)
---------------------------
Receives the H.264 stream from the NoirCam Android app, decodes it with FFmpeg
(PyAV) and exposes it as a virtual webcam (OBS Virtual Camera via pyvirtualcam).

Quality follows the phone: it reports every mode its camera + encoder can do
(up to 4K60 on phones that support it). In "Otomatis" mode the PC starts safe,
measures how long it needs per frame, and moves up or down so a weak laptop
keeps running smoothly while a strong one gets the phone's best quality.
"""

from __future__ import annotations

import json
import os
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time
from pathlib import Path

import av
import numpy as np
from PIL import Image

APP_NAME = "NoirCam"
DEFAULT_PORT = 4848
CONNECT_TIMEOUT = 5
READ_TIMEOUT = 8

T_JSON, T_CONFIG, T_KEY, T_FRAME = b"J", b"C", b"K", b"F"

OUTPUT_CHOICES = {          # label -> max output height (None = same as camera)
    "Webcam 720p": 720,
    "Webcam 1080p": 1080,
    "Webcam 1440p": 1440,
    "Webcam sama dengan kamera": None,
}
DEFAULT_OUTPUT = "Webcam 1080p"
AUTO = "Otomatis"


# --------------------------------------------------------------------------- #
#  Phone connection
# --------------------------------------------------------------------------- #
class PhoneLink:
    def __init__(self, host: str, port: int):
        self.sock = socket.create_connection((host, port), timeout=CONNECT_TIMEOUT)
        self.sock.settimeout(READ_TIMEOUT)
        self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        try:
            self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 4 * 1024 * 1024)
        except OSError:
            pass
        self._send_lock = threading.Lock()
        self._buf = bytearray()

    def send(self, obj: dict) -> None:
        data = (json.dumps(obj) + "\n").encode()
        with self._send_lock:
            self.sock.sendall(data)

    def _read_exact(self, n: int) -> bytes:
        while len(self._buf) < n:
            chunk = self.sock.recv(max(65536, n - len(self._buf)))
            if not chunk:
                raise ConnectionError("Koneksi ditutup oleh HP")
            self._buf += chunk
        out = bytes(self._buf[:n])
        del self._buf[:n]
        return out

    def read_packet(self) -> tuple[bytes, bytes]:
        head = self._read_exact(5)
        ptype, length = head[:1], struct.unpack(">I", head[1:])[0]
        if ptype not in (T_JSON, T_CONFIG, T_KEY, T_FRAME) or length > 50_000_000:
            raise ValueError("Data tidak dikenal. Pastikan APK NoirCam di HP versi terbaru (v0.2).")
        return ptype, self._read_exact(length)

    def close(self) -> None:
        try:
            self.sock.close()
        except OSError:
            pass


# --------------------------------------------------------------------------- #
#  Helpers
# --------------------------------------------------------------------------- #
def mode_label(m: dict) -> str:
    names = {2160: "4K", 1440: "1440p", 1080: "1080p", 720: "720p", 480: "480p"}
    name = names.get(m["h"], f"{m['h']}p")
    return f"{name} {m['fps']}fps ({m['w']}x{m['h']})"


def camera_label(c: dict, index: int) -> str:
    base = {"back": "Kamera belakang", "front": "Kamera depan"}.get(c["facing"], "Kamera eksternal")
    return f"{base} {index + 1}" if index else base


def fit(src_w: int, src_h: int, max_w: int, max_h: int) -> tuple[int, int]:
    """Largest even size with src aspect ratio that fits inside max_w x max_h."""
    scale = min(max_w / src_w, max_h / src_h)
    return max(2, int(src_w * scale) // 2 * 2), max(2, int(src_h * scale) // 2 * 2)


def auto_start_index(modes: list[dict]) -> int:
    """Safe first pick for Otomatis: best mode at or below 1080p30. modes are sorted best first."""
    for i, m in enumerate(modes):
        if m["h"] <= 1080 and m["fps"] <= 30:
            return i
    return len(modes) - 1


# --------------------------------------------------------------------------- #
#  Worker thread: network -> decode -> virtual camera
# --------------------------------------------------------------------------- #
class StreamWorker(threading.Thread):
    def __init__(self, host: str, port: int):
        super().__init__(daemon=True)
        self.host, self.port = host, port
        self.stop_event = threading.Event()
        self.link: PhoneLink | None = None

        # settings (written by GUI thread)
        self.vcam_enabled = True
        self.rotation = 0
        self.output_max_h: int | None = 1080
        self.camera_index = 0
        self.quality = AUTO                 # AUTO or index into current camera's modes

        # state (read by GUI thread)
        self.status = "Menghubungkan..."
        self.device = ""
        self.cameras: list[dict] = []
        self.current: dict | None = None    # mode the phone is actually sending
        self.fps = 0.0
        self.load = 0.0                     # processing time / frame interval
        self.latest: np.ndarray | None = None
        self.frames_total = 0
        self.note = ""

        self._cam = None
        self._cam_size = (0, 0)
        self._vcam_error = ""
        self._auto_index = 0
        self._auto_ceiling = 0              # best index Otomatis may try again
        self._auto_good_since = 0.0
        self._slow_windows = 0
        self._restart = threading.Event()

    # ---- control from GUI ------------------------------------------------ #
    def apply_settings(self) -> None:
        """Ask the phone for the mode matching the current camera/quality choice."""
        self._restart.set()

    def stop(self) -> None:
        self.stop_event.set()
        if self.link:
            self.link.close()

    @property
    def modes(self) -> list[dict]:
        if 0 <= self.camera_index < len(self.cameras):
            return self.cameras[self.camera_index]["modes"]
        return []

    def _wanted_mode(self) -> dict | None:
        modes = self.modes
        if not modes:
            return None
        if self.quality == AUTO:
            self._auto_index = min(max(self._auto_index, 0), len(modes) - 1)
            return modes[self._auto_index]
        return modes[min(int(self.quality), len(modes) - 1)]

    def _request_stream(self) -> None:
        m = self._wanted_mode()
        if not m or not self.link:
            return
        cam = self.cameras[self.camera_index]
        self.link.send({"cmd": "start", "camera": cam["id"], "w": m["w"], "h": m["h"], "fps": m["fps"]})
        self.status = f"Meminta {mode_label(m)}..."

    # ---- virtual camera -------------------------------------------------- #
    def _send_vcam(self, frame: np.ndarray) -> None:
        if not self.vcam_enabled:
            self._close_cam()
            return
        h, w = frame.shape[:2]
        if self._cam is not None and self._cam_size != (w, h):
            self._close_cam()
        if self._cam is None:
            try:
                import pyvirtualcam

                self._cam = pyvirtualcam.Camera(width=w, height=h, fps=60)
                self._cam_size = (w, h)
                self._vcam_error = ""
            except Exception as e:
                self._vcam_error = ("Webcam virtual gagal dibuka. Install OBS Studio sekali "
                                    f"(tidak perlu dibuka). Detail: {e}")
                return
        try:
            self._cam.send(frame)
        except Exception as e:
            self._vcam_error = f"Webcam virtual error: {e}"
            self._close_cam()

    def _close_cam(self) -> None:
        if self._cam is not None:
            try:
                self._cam.close()
            except Exception:
                pass
            self._cam = None

    @property
    def vcam_name(self) -> str:
        return getattr(self._cam, "device", "") if self._cam else ""

    @property
    def vcam_error(self) -> str:
        return self._vcam_error

    # ---- main loop ------------------------------------------------------- #
    def run(self) -> None:
        while not self.stop_event.is_set():
            try:
                self.status = f"Menghubungkan ke {self.host}:{self.port}..."
                self.link = PhoneLink(self.host, self.port)
                self.link.send({"cmd": "hello"})
                self._session()
            except Exception as e:  # never let the thread die silently
                if self.stop_event.is_set():
                    break
                self.fps = 0
                self.status = f"Gagal: {type(e).__name__}: {e}. Mencoba lagi..."
                self.stop_event.wait(2)
            finally:
                if self.link:
                    self.link.close()
                    self.link = None
        self._close_cam()
        self.status = "Tidak terhubung"

    def _session(self) -> None:
        decoder = None
        config = b""
        need_key = True
        count, busy, window = 0, 0.0, time.monotonic()

        while not self.stop_event.is_set():
            if self._restart.is_set():
                self._restart.clear()
                self._request_stream()

            ptype, payload = self.link.read_packet()

            if ptype == T_JSON:
                msg = json.loads(payload)
                kind = msg.get("type")
                if kind == "hello":
                    self.device = msg.get("device", "")
                    self.cameras = msg.get("cameras", [])
                    if not self.cameras:
                        raise ConnectionError("HP tidak melaporkan kamera")
                    self.camera_index = min(self.camera_index, len(self.cameras) - 1)
                    self._auto_index = auto_start_index(self.modes)
                    self._auto_ceiling = 0
                    self._request_stream()
                elif kind == "started":
                    self.current = msg
                    decoder, config, need_key = None, b"", True
                    count, busy, window = 0, 0.0, time.monotonic()
                    self._auto_good_since = time.monotonic()
                    self._slow_windows = 0
                    self.status = "Terhubung"
                elif kind == "error":
                    self.note = msg.get("message", "error")
                    if self.quality == AUTO and self._auto_index < len(self.modes) - 1:
                        self._auto_index += 1          # that mode failed: go one lower
                        self._auto_ceiling = self._auto_index
                        self._request_stream()
                continue

            if ptype == T_CONFIG:
                config = payload
                continue

            if ptype == T_KEY:
                need_key = False
                data = payload if payload.startswith(config) else config + payload
            elif need_key:
                continue  # can't decode until the first key frame
            else:
                data = payload

            if decoder is None:
                decoder = av.CodecContext.create("h264", "r")
                decoder.thread_type = "AUTO"
                decoder.thread_count = 3   # few frame threads: faster on weak CPUs, small delay

            t0 = time.perf_counter()
            try:
                frames = decoder.decode(av.Packet(data))
            except av.error.FFmpegError:
                need_key = True
                self.link.send({"cmd": "keyframe"})
                continue
            for frame in frames:
                self._output(frame)
            busy += time.perf_counter() - t0
            count += 1

            now = time.monotonic()
            if now - window >= 3.0:
                elapsed = now - window
                self.fps = count / elapsed
                target = (self.current or {}).get("fps", 30)
                self.load = (busy / max(count, 1)) * target
                self._auto_adjust(target)
                count, busy, window = 0, 0.0, now

    def _output(self, frame: av.VideoFrame) -> None:
        src_w, src_h = frame.width, frame.height
        rot = self.rotation
        vw, vh = (src_h, src_w) if rot in (90, 270) else (src_w, src_h)

        # Output canvas: 16:9, height capped by the "Webcam" setting.
        cam_h = self.current["h"] if self.current else src_h
        out_h = min(cam_h, self.output_max_h) if self.output_max_h else cam_h
        out_h = max(360, out_h // 2 * 2)
        out_w = (out_h * 16 // 9) // 2 * 2

        fw, fh = fit(vw, vh, out_w, out_h)
        sw, sh = (fh, fw) if rot in (90, 270) else (fw, fh)
        img = frame.to_ndarray(format="rgb24", width=sw, height=sh)  # scaled in C (swscale)
        if rot:
            img = np.rot90(img, k=-(rot // 90))

        if (fw, fh) == (out_w, out_h):
            canvas = np.ascontiguousarray(img)
        else:
            canvas = np.zeros((out_h, out_w, 3), dtype=np.uint8)
            y, x = (out_h - fh) // 2, (out_w - fw) // 2
            canvas[y:y + fh, x:x + fw] = img

        self.latest = canvas
        self.frames_total += 1
        self._send_vcam(canvas)

    # ---- automatic quality ----------------------------------------------- #
    def _auto_adjust(self, target_fps: int) -> None:
        if self.quality != AUTO or not self.current:
            return
        modes = self.modes
        slow = self.load > 0.85 or self.fps < target_fps * 0.7
        self._slow_windows = self._slow_windows + 1 if slow else 0

        if self._slow_windows >= 2 and self._auto_index < len(modes) - 1:
            # Laptop (or network) can't keep up: one step down, and don't retry this level soon.
            self._auto_ceiling = self._auto_index + 1
            self._auto_index += 1
            self.note = "Laptop/jaringan tidak kuat, kualitas diturunkan otomatis"
            self._request_stream()
        elif (not slow and self.load < 0.45 and self.fps >= target_fps * 0.9
              and time.monotonic() - self._auto_good_since > 12
              and self._auto_index > self._auto_ceiling):
            self._auto_index -= 1
            self.note = "Laptop masih kuat, kualitas dinaikkan otomatis"
            self._request_stream()


# --------------------------------------------------------------------------- #
#  USB helper
# --------------------------------------------------------------------------- #
def find_adb() -> str | None:
    base = Path(sys.executable).parent if getattr(sys, "frozen", False) else Path(__file__).parent
    candidates = [
        base / "adb.exe",
        base / "platform-tools" / "adb.exe",
        Path(os.environ.get("LOCALAPPDATA", "")) / "Android" / "Sdk" / "platform-tools" / "adb.exe",
    ]
    for c in candidates:
        if c.is_file():
            return str(c)
    return shutil.which("adb")


def adb_forward(port: int) -> str:
    adb = find_adb()
    if not adb:
        raise RuntimeError("adb.exe tidak ditemukan. Taruh folder 'platform-tools' (Android SDK) "
                           "di samping NoirCam.exe.")
    flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    r = subprocess.run([adb, "forward", f"tcp:{port}", f"tcp:{port}"],
                       capture_output=True, text=True, timeout=15, creationflags=flags)
    if r.returncode != 0:
        msg = (r.stderr or r.stdout).strip() or "adb gagal"
        raise RuntimeError(f"USB gagal: {msg}. Pastikan USB debugging aktif dan diizinkan.")
    return "127.0.0.1"


# --------------------------------------------------------------------------- #
#  Settings
# --------------------------------------------------------------------------- #
def _settings_path() -> Path:
    root = Path(os.environ.get("APPDATA", Path.home())) / APP_NAME
    root.mkdir(parents=True, exist_ok=True)
    return root / "settings.json"


def load_settings() -> dict:
    try:
        return json.loads(_settings_path().read_text("utf-8"))
    except Exception:
        return {}


def save_settings(data: dict) -> None:
    try:
        _settings_path().write_text(json.dumps(data), "utf-8")
    except Exception:
        pass


# --------------------------------------------------------------------------- #
#  GUI
# --------------------------------------------------------------------------- #
BG, FG, MUTED, LINE = "#000000", "#FFFFFF", "#8A8A8A", "#2A2A2A"
FONT = ("Consolas", 10)


class App:
    PREVIEW_W, PREVIEW_H = 640, 360

    def __init__(self):
        import tkinter as tk
        from PIL import ImageTk

        self.tk, self.ImageTk = tk, ImageTk
        self.worker: StreamWorker | None = None
        self.settings = load_settings()
        self._menu_cameras: list = []
        self._menu_modes: list = []

        root = self.root = tk.Tk()
        root.title(APP_NAME)
        root.configure(bg=BG)
        root.resizable(False, False)
        root.protocol("WM_DELETE_WINDOW", self.on_close)

        tk.Label(root, text="N O I R C A M", bg=BG, fg=FG,
                 font=("Consolas", 16, "bold")).pack(anchor="w", padx=16, pady=(14, 2))
        tk.Label(root, text="HP Android sebagai webcam", bg=BG, fg=MUTED,
                 font=FONT).pack(anchor="w", padx=16)

        # connection row
        form = tk.Frame(root, bg=BG)
        form.pack(fill="x", padx=16, pady=(12, 6))
        self.mode = tk.StringVar(value=self.settings.get("mode", "wifi"))
        for text, val in (("WiFi", "wifi"), ("USB", "usb")):
            tk.Radiobutton(form, text=text, value=val, variable=self.mode, command=self._mode_changed,
                           bg=BG, fg=FG, selectcolor=BG, activebackground=BG, activeforeground=FG,
                           highlightthickness=0, font=FONT).pack(side="left", padx=(0, 10))
        tk.Label(form, text="IP", bg=BG, fg=MUTED, font=FONT).pack(side="left", padx=(10, 4))
        self.ip = self._entry(form, 16, self.settings.get("ip", ""))
        tk.Label(form, text="Port", bg=BG, fg=MUTED, font=FONT).pack(side="left", padx=(10, 4))
        self.port = self._entry(form, 6, str(self.settings.get("port", DEFAULT_PORT)))
        self.btn = self._button(form, "HUBUNGKAN", self.toggle)
        self.btn.pack(side="right")

        # quality row
        qrow = tk.Frame(root, bg=BG)
        qrow.pack(fill="x", padx=16, pady=6)
        self.camera_var = tk.StringVar(value="Kamera")
        self.quality_var = tk.StringVar(value=AUTO)
        self.output_var = tk.StringVar(value=self.settings.get("output", DEFAULT_OUTPUT))
        self.camera_menu = self._menu(qrow, self.camera_var, ["Kamera"], self._camera_changed)
        self.quality_menu = self._menu(qrow, self.quality_var, [AUTO], self._quality_changed)
        self.output_menu = self._menu(qrow, self.output_var, list(OUTPUT_CHOICES), self._output_changed)

        # options row
        opts = tk.Frame(root, bg=BG)
        opts.pack(fill="x", padx=16, pady=(6, 0))
        self.vcam = tk.BooleanVar(value=self.settings.get("vcam", True))
        tk.Checkbutton(opts, text="Kirim ke webcam virtual", variable=self.vcam,
                       command=self._vcam_changed, bg=BG, fg=FG, selectcolor=BG,
                       activebackground=BG, activeforeground=FG, highlightthickness=0,
                       font=FONT).pack(side="left")
        self._button(opts, "PUTAR 90°", self.rotate).pack(side="right")

        holder = tk.Frame(root, bg=LINE, padx=1, pady=1)
        holder.pack(padx=16, pady=12)
        self.preview = tk.Label(holder, bg=BG, fg=MUTED, font=FONT, width=self.PREVIEW_W,
                                height=self.PREVIEW_H, text="Belum ada gambar", compound="center")
        self.preview.pack()
        self._blank = self.ImageTk.PhotoImage(Image.new("RGB", (self.PREVIEW_W, self.PREVIEW_H)))
        self.preview.configure(image=self._blank)

        self.info = tk.Label(root, text="", bg=BG, fg=FG, font=FONT, anchor="w", justify="left",
                             wraplength=self.PREVIEW_W)
        self.info.pack(fill="x", padx=16)
        self.status = tk.Label(root, text="Tidak terhubung", bg=BG, fg=MUTED, font=FONT,
                               anchor="w", justify="left", wraplength=self.PREVIEW_W)
        self.status.pack(fill="x", padx=16, pady=(2, 14))

        self._mode_changed()
        self._shown_frame = -1
        self._last_preview = 0.0
        self._known_cameras = None
        self.root.after(66, self._tick)

    # ---- widget helpers -------------------------------------------------- #
    def _entry(self, parent, width, value):
        e = self.tk.Entry(parent, width=width, bg=BG, fg=FG, insertbackground=FG, relief="flat",
                          highlightthickness=1, highlightbackground=LINE, highlightcolor=FG, font=FONT)
        e.insert(0, value)
        e.pack(side="left", ipady=3)
        return e

    def _button(self, parent, text, cmd):
        return self.tk.Button(parent, text=text, command=cmd, bg=BG, fg=FG, activebackground=FG,
                              activeforeground=BG, relief="flat", highlightthickness=1,
                              highlightbackground=FG, bd=0, font=("Consolas", 10, "bold"),
                              padx=14, pady=4, cursor="hand2")

    def _menu(self, parent, var, items, cmd):
        m = self.tk.OptionMenu(parent, var, *items)
        m.configure(bg=BG, fg=FG, activebackground=FG, activeforeground=BG, relief="flat",
                    highlightthickness=1, highlightbackground=LINE, font=FONT, bd=0, width=19)
        m["menu"].configure(bg=BG, fg=FG, activebackground=FG, activeforeground=BG, font=FONT)
        m.pack(side="left", padx=(0, 8))
        m._cmd = cmd
        self._set_items(m, var, items, cmd)
        return m

    def _set_items(self, menu, var, items, cmd):
        menu["menu"].delete(0, "end")
        for i, label in enumerate(items):
            menu["menu"].add_command(label=label, command=lambda l=label, i=i: (var.set(l), cmd(i)))

    # ---- actions --------------------------------------------------------- #
    def _mode_changed(self):
        self.ip.configure(state="disabled" if self.mode.get() == "usb" else "normal")

    def _vcam_changed(self):
        if self.worker:
            self.worker.vcam_enabled = self.vcam.get()

    def rotate(self):
        if self.worker:
            self.worker.rotation = (self.worker.rotation + 90) % 360

    def _camera_changed(self, index):
        w = self.worker
        if w and w.cameras:
            w.camera_index = index
            w._auto_index = auto_start_index(w.modes)
            w._auto_ceiling = 0
            self._fill_quality(w)
            self.quality_var.set(AUTO)
            w.quality = AUTO
            w.apply_settings()

    def _quality_changed(self, index):
        w = self.worker
        if not w:
            return
        w.quality = AUTO if index == 0 else index - 1
        if index == 0:
            w._auto_index = auto_start_index(w.modes)
            w._auto_ceiling = 0
        w.apply_settings()

    def _output_changed(self, index):
        label = list(OUTPUT_CHOICES)[index]
        if self.worker:
            self.worker.output_max_h = OUTPUT_CHOICES[label]
        self._save()

    def _fill_quality(self, w):
        labels = [AUTO] + [mode_label(m) for m in w.modes]
        self._set_items(self.quality_menu, self.quality_var, labels, self._quality_changed)

    def _save(self):
        try:
            port = int(self.port.get().strip())
        except ValueError:
            port = DEFAULT_PORT
        save_settings({"mode": self.mode.get(), "ip": self.ip.get().strip(), "port": port,
                       "vcam": self.vcam.get(), "output": self.output_var.get()})

    def toggle(self):
        if self.worker:
            self.worker.stop()
            self.worker = None
            self.btn.configure(text="HUBUNGKAN")
            self.status.configure(text="Tidak terhubung", fg=MUTED)
            self.info.configure(text="")
            return
        try:
            port = int(self.port.get().strip())
        except ValueError:
            self.status.configure(text="Port harus angka", fg=FG)
            return
        try:
            if self.mode.get() == "usb":
                host = adb_forward(port)
            else:
                host = self.ip.get().strip()
                if not host:
                    self.status.configure(text="Masukkan IP yang tampil di HP", fg=FG)
                    return
        except Exception as e:
            self.status.configure(text=str(e), fg=FG)
            return

        self._save()
        w = StreamWorker(host, port)
        w.vcam_enabled = self.vcam.get()
        w.output_max_h = OUTPUT_CHOICES.get(self.output_var.get(), 1080)
        self.quality_var.set(AUTO)
        self._known_cameras = None
        self.worker = w
        w.start()
        self.btn.configure(text="PUTUSKAN")

    def _tick(self):
        w = self.worker
        if w:
            # Fill menus once the phone has told us what it can do.
            if w.cameras and self._known_cameras is not w.cameras:
                self._known_cameras = w.cameras
                labels = [camera_label(c, i) for i, c in enumerate(w.cameras)]
                self._set_items(self.camera_menu, self.camera_var, labels, self._camera_changed)
                self.camera_var.set(labels[w.camera_index])
                self._fill_quality(w)

            now = time.monotonic()
            if (w.latest is not None and w.frames_total != self._shown_frame
                    and now - self._last_preview > 1 / 15):     # preview at 15 fps max
                self._shown_frame, self._last_preview = w.frames_total, now
                thumb = Image.fromarray(w.latest)
                thumb.thumbnail((self.PREVIEW_W, self.PREVIEW_H), Image.BILINEAR)
                canvas = Image.new("RGB", (self.PREVIEW_W, self.PREVIEW_H))
                canvas.paste(thumb, ((self.PREVIEW_W - thumb.width) // 2,
                                     (self.PREVIEW_H - thumb.height) // 2))
                self._photo = self.ImageTk.PhotoImage(canvas)
                self.preview.configure(image=self._photo, text="")

            info = ""
            if w.current:
                c = w.current
                out = w.latest.shape[1::-1] if w.latest is not None else ("-", "-")
                info = (f"{w.device}  |  kamera {c['w']}x{c['h']} {c['fps']}fps  |  "
                        f"{c['bitrate'] / 1e6:.0f} Mbps\n"
                        f"diterima {w.fps:.0f} fps  |  beban PC {w.load * 100:.0f}%  |  "
                        f"webcam {out[0]}x{out[1]}")
                if w.quality == AUTO:
                    info += "  |  otomatis"
            self.info.configure(text=info)

            text = w.status
            if w.vcam_enabled and w.vcam_name:
                text += f"  |  webcam virtual: {w.vcam_name}"
            if w.note:
                text += "\n" + w.note
            if w.vcam_enabled and w.vcam_error:
                text += "\n" + w.vcam_error
            self.status.configure(text=text, fg=FG)
        self.root.after(66, self._tick)

    def on_close(self):
        if self.worker:
            self.worker.stop()
        self.root.destroy()

    def run(self):
        self.root.mainloop()


if __name__ == "__main__":
    App().run()
