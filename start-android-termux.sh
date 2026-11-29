#!/data/data/com.termux/files/usr/bin/bash
# SK Video Downloader on an Android phone, inside the free Termux app (from F-Droid).
#   bash start-android-termux.sh
# Then open http://localhost:5000 in Chrome and choose "Add to Home screen".
cd "$(dirname "$0")"
if [ ! -f .termux-ready ]; then
  pkg update -y && pkg install -y python ffmpeg
  termux-setup-storage   # allow saving to the phone's storage
  touch .termux-ready
fi
pip install -q --upgrade -r requirements.txt
# save videos where the Gallery / Files app can see them
export DOWNLOAD_DIR="$HOME/storage/downloads/SK-Video-Downloader"
python app.py
