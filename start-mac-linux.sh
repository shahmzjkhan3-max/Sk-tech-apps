#!/usr/bin/env bash
# SK Video Downloader for Mac / Linux
#   ./start-mac-linux.sh          -> this computer only
#   ./start-mac-linux.sh phone    -> also phones/tablets on the same Wi-Fi
cd "$(dirname "$0")"
[ -d venv ] || python3 -m venv venv
./venv/bin/python -m pip install -q --upgrade -r requirements.txt
command -v ffmpeg >/dev/null || echo "WARNING: FFmpeg not found (Mac: brew install ffmpeg, Linux: sudo apt install ffmpeg)"
[ "$1" = "phone" ] && export HOST=0.0.0.0
( sleep 2; (open http://localhost:5000 || xdg-open http://localhost:5000) >/dev/null 2>&1 ) &
./venv/bin/python app.py
