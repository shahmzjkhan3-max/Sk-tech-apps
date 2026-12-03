"""SK Downloader for Windows: starts the downloader on this computer and opens it.

Packed into SK-Downloader-Setup.exe by .github/workflows/build.yml (PyInstaller + Inno Setup).
Accounts/settings live in %APPDATA%\\SK Downloader; videos go to Downloads\\SK Downloader
(or the folder chosen with “Change folder…” in the window).
"""
import json
import os
import socket
import sys
import threading
import webbrowser
from pathlib import Path

APP_NAME = "SK Downloader"
HOME = Path.home()
DATA = Path(os.environ.get("APPDATA", HOME)) / APP_NAME
SETTINGS = DATA / "settings.json"
BUNDLE = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent))



def load_settings():
    try:
        return json.loads(SETTINGS.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {}


def save_settings(**changes):
    data = load_settings() | changes
    DATA.mkdir(parents=True, exist_ok=True)
    SETTINGS.write_text(json.dumps(data, indent=2), encoding="utf-8")


DOWNLOADS = Path(load_settings().get("download_dir") or HOME / "Downloads" / APP_NAME)

if sys.stdout is None or sys.stderr is None:  # windowed .exe has no console: keep a log instead
    DATA.mkdir(parents=True, exist_ok=True)
    sys.stdout = sys.stderr = open(DATA / "log.txt", "a", encoding="utf-8", buffering=1)

os.environ.setdefault("DATA_DIR", str(DATA))
os.environ.setdefault("DOWNLOAD_DIR", str(DOWNLOADS))
if (BUNDLE / "ffmpeg" / "ffmpeg.exe").exists():
    os.environ.setdefault("FFMPEG_LOCATION", str(BUNDLE / "ffmpeg"))
    # deno.exe sits next to ffmpeg: yt-dlp needs it to solve YouTube's JavaScript checks
    os.environ["PATH"] = str(BUNDLE / "ffmpeg") + os.pathsep + os.environ.get("PATH", "")

import app as downloader  # noqa: E402  (needs the environment above)
from waitress.server import create_server  # noqa: E402


def free_port(start=5000):
    for port in range(start, start + 50):
        with socket.socket() as s:
            try:
                s.bind(("127.0.0.1", port))
                return port
            except OSError:
                continue
    raise SystemExit("No free port found.")


PORT = free_port()
URL = f"http://localhost:{PORT}"
downloader.app.config["LOCAL_ONLY"] = True  # phones are refused until the user allows them


def start():
    # listens on every network card once; the LOCAL_ONLY switch decides who may use it
    server = create_server(downloader.app, host="0.0.0.0", port=PORT, threads=8)
    threading.Thread(target=server.run, daemon=True).start()


def main():
    import tkinter as tk
    from tkinter import messagebox

    start()
    webbrowser.open(URL)

    root = tk.Tk()
    root.title(APP_NAME)
    root.geometry("440x380")
    root.resizable(False, False)
    try:
        root.iconbitmap(str(BUNDLE / "icon.ico"))
    except Exception:
        pass
    tk.Label(root, text="⬇ " + APP_NAME, font=("Segoe UI", 16, "bold")).pack(pady=(16, 2))
    tk.Label(root, text="is running on this computer", fg="#555").pack()
    tk.Button(root, text="Open SK Downloader", font=("Segoe UI", 11), width=26,
              command=lambda: webbrowser.open(URL)).pack(pady=(14, 6))
    folder = tk.Label(root, text="", fg="#555", wraplength=390)

    def show_folder():
        folder.config(text="Videos are saved in:\n" + str(downloader.DOWNLOAD_DIR))

    def open_folder():
        downloader.DOWNLOAD_DIR.mkdir(parents=True, exist_ok=True)
        os.startfile(downloader.DOWNLOAD_DIR)

    def change_folder():
        from tkinter import filedialog
        chosen = filedialog.askdirectory(title="Where should SK Downloader save videos?",
                                         initialdir=str(downloader.DOWNLOAD_DIR), mustexist=False)
        if not chosen:
            return
        new = Path(chosen).resolve()
        try:
            new.mkdir(parents=True, exist_ok=True)
            (new / ".sk-test").write_text("ok")
            (new / ".sk-test").unlink()
        except OSError as e:
            messagebox.showerror(APP_NAME, f"Cannot save in that folder:\n{e}")
            return
        downloader.DOWNLOAD_DIR = new
        save_settings(download_dir=str(new))
        show_folder()
        messagebox.showinfo(APP_NAME, f"New downloads will be saved in:\n{new}\n\n"
                            "Tip: in the browser, the “Save” button also lets you pick a folder and name.")

    row = tk.Frame(root)
    tk.Button(row, text="Open downloads folder", width=20, command=open_folder).pack(side="left", padx=3)
    tk.Button(row, text="Change folder…", width=14, command=change_folder).pack(side="left", padx=3)
    row.pack(pady=3)
    folder.pack()
    show_folder()

    phone = tk.BooleanVar(value=False)
    info = tk.Label(root, text="", fg="#0b5cd5", wraplength=380, justify="center")

    def toggle_phone():
        downloader.app.config["LOCAL_ONLY"] = not phone.get()
        if phone.get():
            ips = downloader.lan_addresses()
            info.config(text="On your phone (same Wi-Fi) open:\n" + "\n".join(f"http://{ip}:{PORT}" for ip in ips)
                        if ips else "Could not find this computer's Wi-Fi address.")
        else:
            info.config(text="")

    tk.Checkbutton(root, text="Allow my phone (same Wi-Fi) to use it", variable=phone,
                   command=toggle_phone).pack(pady=(8, 0))
    info.pack(pady=4)

    def quit_app():
        if messagebox.askokcancel(APP_NAME, "Stop SK Downloader? Running downloads will stop."):
            root.destroy()

    tk.Button(root, text="Quit", width=12, command=quit_app).pack(side="bottom", pady=10)
    root.protocol("WM_DELETE_WINDOW", quit_app)
    root.mainloop()


if __name__ == "__main__":
    main()
