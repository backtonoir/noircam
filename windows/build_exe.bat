@echo off
REM Build NoirCam.exe locally (needs Python 3.10+ installed on Windows)
cd /d %~dp0
python -m pip install --upgrade pip
python -m pip install -r requirements.txt pyinstaller
python -m PyInstaller --noconfirm --onefile --windowed --collect-all av --name NoirCam noircam_client.py
echo.
echo Selesai: dist\NoirCam.exe
pause
