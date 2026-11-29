@echo off
REM SK Video Downloader - this computer + phones/tablets on the same Wi-Fi
REM When Windows Firewall asks, allow "Private networks".
cd /d "%~dp0"
if not exist venv (
  echo Installing for the first time, please wait...
  python -m venv venv || (echo Python is not installed. Install it from https://www.python.org and tick "Add to PATH". & pause & exit /b)
)
venv\Scripts\python -m pip install -q --upgrade -r requirements.txt
where ffmpeg >nul 2>nul || echo WARNING: FFmpeg not found. Run:  winget install ffmpeg   (needed for HD video and audio formats)
set HOST=0.0.0.0
start "" http://localhost:5000
venv\Scripts\python app.py
pause
