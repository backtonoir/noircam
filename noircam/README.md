# NoirCam

Pakai HP Android sebagai webcam untuk Windows, lewat WiFi atau USB.

```
[HP Android]  kamera -> JPEG -> server MJPEG (port 4848)
      |  WiFi (IP HP)  atau  USB (adb forward)
[PC Windows]  NoirCam.exe -> webcam virtual -> Zoom / Meet / Discord / OBS
```

## Versi 0.1 (MVP)
- Video kamera belakang/depan, 720p atau 480p
- Lewat WiFi atau USB
- Webcam virtual di Windows (lewat OBS Virtual Camera)
- Tombol putar 90° di PC, preview langsung
- Bisa dites di browser: buka `http://IP-HP:4848`

Belum ada: audio/mic, streaming saat layar HP mati, H.264.

## Build otomatis (tanpa Android Studio)
1. Buat repo baru di GitHub (misalnya `backtonoir/noircam`), lalu upload semua isi folder ini.
2. Buka tab **Actions** dan tunggu workflow **Build NoirCam** selesai (sekitar 5 menit).
3. Unduh **NoirCam-android** (berisi `NoirCam.apk`) dan **NoirCam-windows** (berisi `NoirCam.exe`).

Build manual:
- Android: buka folder `android/` di Android Studio, lalu Run.
- Windows: jalankan `windows/build_exe.bat` (perlu Python 3.10+).

## Cara pakai
1. **Di PC, sekali saja:** install [OBS Studio](https://obsproject.com). Ini memasang driver webcam virtual. OBS tidak perlu dibuka.
2. **Di HP:** install `NoirCam.apk` lalu buka aplikasinya. Layar akan menampilkan IP, misalnya `192.168.1.5`.
3. **Di PC:** buka `NoirCam.exe`, pilih **WiFi**, isi IP tersebut, lalu klik **HUBUNGKAN**.
4. Di Zoom/Meet/Discord, pilih kamera **OBS Virtual Camera**.

**Mode USB:** aktifkan *USB debugging* di HP, lalu taruh folder `platform-tools` (Android SDK Platform Tools, berisi `adb.exe`) di samping `NoirCam.exe`. Colok kabel, pilih **USB**, lalu klik **HUBUNGKAN**.

Selama dipakai, aplikasi di HP harus tetap terbuka (layar dibiarkan menyala otomatis).

## Struktur
```
android/   aplikasi HP (Kotlin, CameraX)
  MainActivity.kt   kamera, encode JPEG, UI
  MjpegServer.kt    server HTTP MJPEG (/video dan /)
windows/   aplikasi PC (Python, Tkinter, pyvirtualcam)
  noircam_client.py
.github/workflows/build.yml   build APK + EXE otomatis
```

## Rencana berikutnya
1. Audio: mic HP menjadi mic di PC
2. Foreground service supaya tetap streaming saat layar HP mati
3. Encoding H.264 supaya lebih hemat bandwidth dan lebih lancar
4. Pengaturan di PC: mirror, resolusi, dan zoom
5. Webcam virtual dengan nama sendiri ("NoirCam"), tidak lagi lewat OBS
