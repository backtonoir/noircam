"""
NoirCam for Windows
-------------------
Receives the MJPEG stream from the NoirCam Android app and exposes it as a
virtual webcam (via OBS Virtual Camera / Unity Capture, through pyvirtualcam),
so it can be picked in Zoom, Google Meet, Discord, OBS, etc.

Modes:
  * WiFi - phone and PC on the same network, type the IP shown on the phone
  * USB  - USB debugging on, uses `adb forward` and connects to 127.0.0.1
"""

from __future__ import annotations

import io
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
from pathlib import Path

import numpy as np
from PIL import Image

APP_NAME = "NoirCam"
DEFAULT_PORT = 4848
OUT_W, OUT_H = 1280, 720          # resolution apps will see
VCAM_FPS = 30
CONNECT_TIMEOUT = 5
_CONTENT_LENGTH = re.compile(rb"content-length:\s*(\d+)", re.IGNORECASE)


# --------------------------------------------------------------------------- #
#  Stream reading
# --------------------------------------------------------------------------- #
class _SocketReader:
    """Small buffered reader on top of a socket."""

    def __init__(self, sock: socket.socket):
        self.sock = sock
        self.buf = bytearray()

    def _fill(self) -> None:
        chunk = self.sock.recv(65536)
        if not chunk:
            raise ConnectionError("Koneksi ditutup oleh HP")
        self.buf += chunk

    def read_until(self, delim: bytes, limit: int = 16384) -> bytes:
        while True:
            i = self.buf.find(delim)
            if i >= 0:
                out = bytes(self.buf[:i])
                del self.buf[: i + len(delim)]
                return out
            if len(self.buf) > limit:
                raise ValueError("Header stream tidak valid")
            self._fill()

    def read_exact(self, n: int) -> bytes:
        while len(self.buf) < n:
            self._fill()
        out = bytes(self.buf[:n])
        del self.buf[:n]
        return out


def iter_mjpeg(host: str, port: int, stop: threading.Event):
    """Yield raw JPEG bytes from the phone until `stop` is set or the link drops."""
    # Direct socket: ignores any system proxy / VPN proxy settings on the PC.
    with socket.create_connection((host, port), timeout=CONNECT_TIMEOUT) as sock:
        sock.settimeout(CONNECT_TIMEOUT)
        sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        sock.sendall(f"GET /video HTTP/1.1\r\nHost: {host}\r\n\r\n".encode())
        reader = _SocketReader(sock)

        status = reader.read_until(b"\r\n\r\n")
        if b" 200 " not in status.split(b"\r\n", 1)[0] + b" ":
            raise ConnectionError("HP menolak koneksi")

        while not stop.is_set():
            part_header = reader.read_until(b"\r\n\r\n")
            m = _CONTENT_LENGTH.search(part_header)
            if not m:
                continue
            length = int(m.group(1))
            if length <= 0 or length > 20_000_000:
                raise ValueError("Ukuran frame tidak valid")
            yield reader.read_exact(length)


def letterbox(img: Image.Image, w: int, h: int) -> Image.Image:
    """Fit img inside w x h keeping aspect ratio, black bars elsewhere."""
    if img.size == (w, h):
        return img
    scale = min(w / img.width, h / img.height)
    nw, nh = max(1, int(img.width * scale)), max(1, int(img.height * scale))
    canvas = Image.new("RGB", (w, h), (0, 0, 0))
    canvas.paste(img.resize((nw, nh), Image.BILINEAR), ((w - nw) // 2, (h - nh) // 2))
    return canvas


# --------------------------------------------------------------------------- #
#  Worker thread
# --------------------------------------------------------------------------- #
class StreamWorker(threading.Thread):
    def __init__(self, host: str, port: int):
        super().__init__(daemon=True)
        self.host, self.port = host, port
        self.stop_event = threading.Event()
        self.vcam_enabled = True
        self.rotation = 0                       # 0 / 90 / 180 / 270 (clockwise)
        self.latest: Image.Image | None = None  # last frame, for the preview
        self.status = "Menghubungkan..."
        self.fps = 0
        self.frames_total = 0
        self._cam = None
        self._vcam_error = ""

    # ---- virtual camera -------------------------------------------------- #
    def _ensure_cam(self):
        if not self.vcam_enabled:
            self._close_cam()
            return None
        if self._cam is None and not self._vcam_error:
            try:
                import pyvirtualcam

                self._cam = pyvirtualcam.Camera(width=OUT_W, height=OUT_H, fps=VCAM_FPS)
            except Exception as e:  # no backend installed, etc.
                self._vcam_error = (
                    "Webcam virtual gagal dibuka. Install OBS Studio sekali "
                    f"(tidak perlu dibuka). Detail: {e}"
                )
        return self._cam

    def _close_cam(self):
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
    def run(self):
        while not self.stop_event.is_set():
            try:
                self.status = f"Menghubungkan ke {self.host}:{self.port}..."
                count, window = 0, time.monotonic()
                first = True
                for jpeg in iter_mjpeg(self.host, self.port, self.stop_event):
                    if first:
                        self.status, first = "Terhubung", False
                    self._handle_frame(jpeg)
                    count += 1
                    now = time.monotonic()
                    if now - window >= 1.0:
                        self.fps, count, window = count, 0, now
                    self.status = "Terhubung"
            except Exception as e:  # never let the thread die silently
                if self.stop_event.is_set():
                    break
                self.fps = 0
                self.status = f"Gagal: {type(e).__name__}: {e}. Mencoba lagi..."
                self.stop_event.wait(2)
        self._close_cam()
        self.status = "Tidak terhubung"

    def _handle_frame(self, jpeg: bytes):
        try:
            img = Image.open(io.BytesIO(jpeg)).convert("RGB")
        except Exception:
            return  # skip a corrupt frame
        if self.rotation:
            img = img.rotate(-self.rotation, expand=True)
        frame = letterbox(img, OUT_W, OUT_H)
        self.latest = frame
        self.frames_total += 1
        cam = self._ensure_cam()
        if cam is not None:
            try:
                cam.send(np.ascontiguousarray(np.asarray(frame)))
            except Exception as e:
                self._close_cam()
                self._vcam_error = f"Webcam virtual error: {e}"

    def stop(self):
        self.stop_event.set()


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
        raise RuntimeError(
            "adb.exe tidak ditemukan. Taruh folder 'platform-tools' (Android SDK) "
            "di samping NoirCam.exe."
        )
    flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    r = subprocess.run(
        [adb, "forward", f"tcp:{port}", f"tcp:{port}"],
        capture_output=True, text=True, timeout=15, creationflags=flags,
    )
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

        root = self.root = tk.Tk()
        root.title(APP_NAME)
        root.configure(bg=BG)
        root.resizable(False, False)
        root.protocol("WM_DELETE_WINDOW", self.on_close)

        tk.Label(root, text="N O I R C A M", bg=BG, fg=FG,
                 font=("Consolas", 16, "bold")).pack(anchor="w", padx=16, pady=(14, 2))
        tk.Label(root, text="HP Android sebagai webcam", bg=BG, fg=MUTED,
                 font=FONT).pack(anchor="w", padx=16)

        form = tk.Frame(root, bg=BG)
        form.pack(fill="x", padx=16, pady=12)

        self.mode = tk.StringVar(value=self.settings.get("mode", "wifi"))
        for text, val in (("WiFi", "wifi"), ("USB", "usb")):
            tk.Radiobutton(form, text=text, value=val, variable=self.mode,
                           command=self._mode_changed, bg=BG, fg=FG, selectcolor=BG,
                           activebackground=BG, activeforeground=FG, highlightthickness=0, font=FONT
                           ).pack(side="left", padx=(0, 10))

        tk.Label(form, text="IP", bg=BG, fg=MUTED, font=FONT).pack(side="left", padx=(10, 4))
        self.ip = self._entry(form, 16, self.settings.get("ip", ""))
        tk.Label(form, text="Port", bg=BG, fg=MUTED, font=FONT).pack(side="left", padx=(10, 4))
        self.port = self._entry(form, 6, str(self.settings.get("port", DEFAULT_PORT)))

        self.btn = self._button(form, "HUBUNGKAN", self.toggle)
        self.btn.pack(side="right")

        opts = tk.Frame(root, bg=BG)
        opts.pack(fill="x", padx=16)
        self.vcam = tk.BooleanVar(value=self.settings.get("vcam", True))
        tk.Checkbutton(opts, text="Kirim ke webcam virtual", variable=self.vcam,
                       command=self._vcam_changed, bg=BG, fg=FG, selectcolor=BG,
                       activebackground=BG, activeforeground=FG, highlightthickness=0, font=FONT).pack(side="left")
        self._button(opts, "PUTAR 90°", self.rotate).pack(side="right")

        holder = tk.Frame(root, bg=LINE, padx=1, pady=1)
        holder.pack(padx=16, pady=12)
        self.preview = tk.Label(holder, bg=BG, fg=MUTED, font=FONT,
                                width=self.PREVIEW_W, height=self.PREVIEW_H,
                                text="Belum ada gambar", compound="center")
        self.preview.pack()
        self._blank = self.ImageTk.PhotoImage(Image.new("RGB", (self.PREVIEW_W, self.PREVIEW_H)))
        self.preview.configure(image=self._blank)

        self.status = tk.Label(root, text="Tidak terhubung", bg=BG, fg=MUTED, font=FONT,
                               anchor="w", justify="left", wraplength=self.PREVIEW_W)
        self.status.pack(fill="x", padx=16, pady=(0, 14))

        self._mode_changed()
        self._shown_frame = -1
        self.root.after(66, self._tick)

    # ---- widgets helpers ------------------------------------------------- #
    def _entry(self, parent, width, value):
        e = self.tk.Entry(parent, width=width, bg=BG, fg=FG, insertbackground=FG,
                          relief="flat", highlightthickness=1, highlightbackground=LINE,
                          highlightcolor=FG, font=FONT)
        e.insert(0, value)
        e.pack(side="left", ipady=3)
        return e

    def _button(self, parent, text, cmd):
        return self.tk.Button(parent, text=text, command=cmd, bg=BG, fg=FG,
                              activebackground=FG, activeforeground=BG, relief="flat",
                              highlightthickness=1, highlightbackground=FG, bd=0,
                              font=("Consolas", 10, "bold"), padx=14, pady=4, cursor="hand2")

    # ---- actions --------------------------------------------------------- #
    def _mode_changed(self):
        usb = self.mode.get() == "usb"
        self.ip.configure(state="disabled" if usb else "normal")

    def _vcam_changed(self):
        if self.worker:
            self.worker.vcam_enabled = self.vcam.get()

    def rotate(self):
        if self.worker:
            self.worker.rotation = (self.worker.rotation + 90) % 360

    def toggle(self):
        if self.worker:
            self.worker.stop()
            self.worker = None
            self.btn.configure(text="HUBUNGKAN")
            self.status.configure(text="Tidak terhubung", fg=MUTED)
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

        save_settings({"mode": self.mode.get(), "ip": self.ip.get().strip(),
                       "port": port, "vcam": self.vcam.get()})
        self.worker = StreamWorker(host, port)
        self.worker.vcam_enabled = self.vcam.get()
        self.worker.start()
        self.btn.configure(text="PUTUSKAN")

    def _tick(self):
        w = self.worker
        if w:
            if w.latest is not None and w.frames_total != self._shown_frame:
                self._shown_frame = w.frames_total
                thumb = w.latest.resize((self.PREVIEW_W, self.PREVIEW_H), Image.BILINEAR)
                self._photo = self.ImageTk.PhotoImage(thumb)
                self.preview.configure(image=self._photo, text="")
            text = w.status
            if w.status == "Terhubung":
                text += f"  |  {w.fps} fps"
                if w.vcam_enabled and w.vcam_name:
                    text += f"  |  webcam virtual: {w.vcam_name}"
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
