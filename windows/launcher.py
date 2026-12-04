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
import time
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
LOCAL_TOKEN = __import__("secrets").token_urlsafe(32)  # SK Browser proves with it that it runs on this computer
downloader.app.config["LOCAL_TOKEN"] = LOCAL_TOKEN


def open_browser(url=""):
    """Starts SK Browser (a separate window/process; a second call opens the link in the same window)."""
    import subprocess
    env = dict(os.environ, SK_LOCAL_URL=f"http://127.0.0.1:{PORT}", SK_LOCAL_TOKEN=LOCAL_TOKEN,
               SK_DOWNLOAD_DIR=str(downloader.DOWNLOAD_DIR))
    if getattr(sys, "frozen", False):
        cmd = [sys.executable, "--browser"]
    else:
        cmd = [sys.executable, str(Path(__file__).resolve()), "--browser"]
    if url:
        cmd.append(url)
    subprocess.Popen(cmd, env=env, close_fds=True)


downloader.app.config["OPEN_BROWSER"] = open_browser


def start():
    # listens on every network card once; the LOCAL_ONLY switch decides who may use it
    server = create_server(downloader.app, host="0.0.0.0", port=PORT, threads=8)
    threading.Thread(target=server.run, daemon=True).start()


def main():
    if "--finder-selftest" in sys.argv:  # CI: is the SK Finder engine packed into the .exe?
        import json as _json
        import finder
        res = finder.selftest()
        out = os.environ.get("SK_SELFTEST_OUT")
        if out:
            Path(out).write_text(_json.dumps(res), encoding="utf-8")
        sys.exit(0 if res.get("engine") and res.get("magnet_ok") else 1)
    if "--browser" in sys.argv:  # SK Browser window (started by open_browser)
        import browser
        sys.exit(browser.main(sys.argv[1:]))
    import tkinter as tk
    from tkinter import messagebox

    import remote
    remote.make_dpi_aware()  # real pixels for the phone remote (before any window)
    minimized = "--minimized" in sys.argv
    start()
    if not minimized:
        webbrowser.open(URL)

    root = tk.Tk()
    root.title(APP_NAME)
    scale = max(1.0, root.winfo_fpixels("1i") / 96)
    root.tk.call("tk", "scaling", scale * 96 / 72)  # points -> pixels on high-DPI screens
    root.geometry(f"{int(480 * scale)}x{int(740 * scale)}")
    root.resizable(False, False)
    try:
        root.iconbitmap(str(BUNDLE / "icon.ico"))
    except Exception:
        pass
    tk.Label(root, text="⬇ " + APP_NAME, font=("Segoe UI", 16, "bold")).pack(pady=(16, 2))
    tk.Label(root, text="is running on this computer", fg="#555").pack()
    tk.Button(root, text="Open SK Downloader", font=("Segoe UI", 11), width=26,
              command=lambda: webbrowser.open(URL)).pack(pady=(14, 4))
    tk.Button(root, text="🌐 SK Browser (private, with ⬇ Download)", font=("Segoe UI", 10), width=34,
              command=open_browser).pack(pady=(0, 6))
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

    remote_ui = RemoteSection(root, tk, messagebox)

    def quit_app():
        if messagebox.askokcancel(APP_NAME, "Stop SK Downloader? Running downloads and the phone remote will stop."):
            remote_ui.stop()
            root.destroy()

    def close_window():
        if remote_ui.store.enabled:
            root.iconify()  # keep the phone remote reachable; "Quit" really stops it
        else:
            quit_app()

    tk.Button(root, text="Quit", width=12, command=quit_app).pack(side="bottom", pady=10)
    root.protocol("WM_DELETE_WINDOW", close_window)
    if minimized:
        root.iconify()
    root.mainloop()


class RemoteSection:
    """“📱 Phone remote” part of the window: see and control this computer from the phone app."""

    RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"

    def __init__(self, root, tk, messagebox):
        import queue

        import remote
        self.root, self.tk, self.mb, self.remote = root, tk, messagebox, remote
        self.store = remote.Store(DATA / "remote.json")
        self.server = None
        self.asks = queue.Queue()
        self.bar = None
        box = tk.LabelFrame(root, text=" 📱 Phone remote — see & control this computer ", padx=8, pady=6)
        box.pack(fill="x", padx=12, pady=(10, 0))
        self.on = tk.BooleanVar(value=self.store.enabled)
        tk.Checkbutton(box, text="Let my phone see and control this computer", variable=self.on,
                       command=self.toggle).pack(anchor="w")
        row = tk.Frame(box)
        tk.Button(row, text="Set password…", command=self.set_password).pack(side="left", padx=3)
        tk.Button(row, text="Paired phones…", command=self.phones).pack(side="left", padx=3)
        tk.Button(row, text="Fix Windows Firewall", command=self.fix_firewall).pack(side="left", padx=3)
        row.pack(pady=4)
        self.boot = tk.BooleanVar(value=self.starts_with_windows())
        tk.Checkbutton(box, text="Start SK Downloader when Windows starts", variable=self.boot,
                       command=self.toggle_boot).pack(anchor="w")
        self.info = tk.Label(box, text="", fg="#0b5cd5", wraplength=400, justify="left")
        self.info.pack(anchor="w", pady=(4, 0))
        self.status = tk.Label(box, text="", fg="#555", wraplength=400, justify="left")
        self.status.pack(anchor="w")
        if self.store.enabled:
            self.start()
        self.show_info()
        root.after(200, self.poll)

    # ---- server on / off
    def start(self):
        if self.server and self.server.running:
            return True
        self.server = self.remote.RemoteServer(self.store, self.remote.MssScreen(), self.remote.WinInput(), self,
                                                audio=self.remote.WasapiAudio())
        try:
            self.server.start()
            return True
        except OSError as e:
            self.server = None
            self.mb.showerror(APP_NAME, f"The phone remote could not start (port {self.remote.PORT} is busy?):\n{e}")
            return False

    def stop(self):
        if self.server:
            self.server.stop()
            self.server = None
        self.hide_bar()

    def toggle(self):
        if self.on.get():
            if not self.store.has_password():
                self.set_password()
                if not self.store.has_password():
                    self.on.set(False)
                    return
            if not self.start():
                self.on.set(False)
                return
            self.store.set_enabled(True)
        else:
            self.store.set_enabled(False)
            self.stop()
        self.show_info()

    def show_info(self):
        if not self.store.enabled:
            self.info.config(text="Off. Turn it on, set a password, then open SK Downloader on your phone → 🖥 Remote.")
            return
        ips = self.remote.lan_addresses()
        sid = self.remote.pretty_id(self.remote.sk_id(self.store.id))
        rs = self.relay_state()
        if rs == "online":
            anywhere = "🌍 From anywhere (mobile data, other country): ready"
        elif rs in ("starting", "off"):
            anywhere = "🌍 From anywhere: connecting…"
        else:
            anywhere = "🌍 From anywhere: not connected yet (no internet?) — retrying"
        text = (f"On. Computer name: {self.store.name}\n"
                f"SK ID: {sid}   (phone: Remote → ➕ → SK ID)\n"
                f"{anywhere}\n"
                f"Same Wi-Fi: {', '.join(ips) or 'not connected to a network'} — the phone finds it by itself.")
        if self.firewall_ok() is False:
            text += "\n⚠ Windows Firewall may block the phone on Wi-Fi: press “Fix Windows Firewall”."
        self._shown_relay = rs
        self.info.config(text=text)

    # ---- password & phones
    def set_password(self):
        from tkinter import simpledialog
        pw = simpledialog.askstring(APP_NAME, "New remote password (at least 6 characters).\n"
                                    "The phone asks for it only once, when it is paired:", show="•", parent=self.root)
        if pw is None:
            return
        if len(pw) < 6:
            self.mb.showerror(APP_NAME, "Use at least 6 characters.")
            return
        again = simpledialog.askstring(APP_NAME, "Type the password again:", show="•", parent=self.root)
        if again != pw:
            self.mb.showerror(APP_NAME, "The two passwords are different.")
            return
        self.store.set_password(pw)
        self.mb.showinfo(APP_NAME, "Password saved. Phones that are already paired keep working.")

    def phones(self):
        tk = self.tk
        win = tk.Toplevel(self.root)
        win.title("Paired phones")
        lb = tk.Listbox(win, width=46, height=8)
        lb.pack(padx=10, pady=8)
        items = self.store.phones()
        for p in items:
            lb.insert("end", f"{p['name']}  ·  paired {time.strftime('%d %b %Y', time.localtime(p.get('added', 0)))}")
        if not items:
            lb.insert("end", "No phone paired yet.")

        def remove():
            sel = lb.curselection()
            if not sel or not items:
                return
            p = items[sel[0]]
            if self.mb.askyesno(APP_NAME, f"Remove “{p['name']}”? It will need the password and your OK again.", parent=win):
                self.store.remove_phone(p["pub"])
                for s in list(self.server.sessions if self.server else []):
                    if s.pub_hex == p["pub"]:
                        s.close()
                win.destroy()
                self.phones()

        tk.Button(win, text="Remove selected phone", command=remove).pack(pady=(0, 10))

    # ---- start with Windows
    def starts_with_windows(self):
        try:
            import winreg
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, self.RUN_KEY) as k:
                winreg.QueryValueEx(k, APP_NAME)
                return True
        except OSError:
            return False

    def toggle_boot(self):
        try:
            import winreg
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, self.RUN_KEY, 0, winreg.KEY_SET_VALUE) as k:
                if self.boot.get():
                    winreg.SetValueEx(k, APP_NAME, 0, winreg.REG_SZ, f'"{sys.executable}" --minimized')
                else:
                    winreg.DeleteValue(k, APP_NAME)
        except OSError as e:
            self.mb.showerror(APP_NAME, f"Could not change the Windows start-up setting:\n{e}")

    # ---- called from the server's threads
    def ask_allow(self, phone_name, code, ip):
        import threading
        done, answer = threading.Event(), []
        self.asks.put((phone_name, code, ip, done, answer))
        done.wait(90)
        return bool(answer and answer[0])

    def connected(self, session):
        self.asks.put(("refresh",))

    def disconnected(self, session):
        self.asks.put(("refresh",))

    def poll(self):
        try:
            while True:
                item = self.asks.get_nowait()
                if item[0] == "refresh":
                    self.refresh_bar()
                    continue
                phone_name, code, ip, done, answer = item
                self.root.deiconify()
                self.root.lift()
                self.root.attributes("-topmost", True)
                ok = self.mb.askyesno(
                    APP_NAME,
                    f"Phone “{phone_name}” ({ip}) wants to SEE and CONTROL this computer.\n\n"
                    f"Code on the phone must be:  {code}\n\n"
                    "Allow only if this is YOUR phone and the code matches.",
                    icon="warning", parent=self.root)
                self.root.attributes("-topmost", False)
                answer.append(ok)
                done.set()
        except Exception:  # noqa: BLE001 - queue empty
            pass
        self.ticks = getattr(self, "ticks", 0) + 1
        if self.ticks % 10 == 0 and self.server and not self.server.sessions:
            self.status.config(text=self.contact_text())
        if self.ticks % 10 == 5 and self.store.enabled and self.relay_state() != getattr(self, "_shown_relay", None):
            self.show_info()
        self.root.after(200, self.poll)

    def relay_state(self):
        try:
            return self.server.relay.state if self.server and self.server.relay else "off"
        except Exception:  # noqa: BLE001
            return "off"

    # ---- firewall + "did the phone reach me?" (most "computer did not answer" problems)
    def firewall_ok(self):
        import subprocess
        try:
            r = subprocess.run(["netsh", "advfirewall", "firewall", "show", "rule", "name=SK Downloader phone remote"],
                               capture_output=True, timeout=10, creationflags=0x08000000)
            return r.returncode == 0
        except Exception:  # noqa: BLE001
            return None

    def fix_firewall(self):
        import ctypes
        exe = sys.executable
        port, dport = self.remote.PORT, self.remote.DISCOVERY_PORT
        cmds = [f'netsh advfirewall firewall delete rule name=all program="{exe}"',
                f'netsh advfirewall firewall add rule name="SK Downloader phone remote" dir=in action=allow '
                f'program="{exe}" protocol=TCP localport={port} profile=any',
                f'netsh advfirewall firewall add rule name="SK Downloader phone finder" dir=in action=allow '
                f'program="{exe}" protocol=UDP localport={dport} profile=any']
        ok = ctypes.windll.shell32.ShellExecuteW(None, "runas", "cmd.exe", "/c " + " & ".join(cmds), None, 0)
        if ok <= 32:
            self.mb.showerror(APP_NAME, "Windows did not allow the change (you pressed No?). Try again and press Yes.")
            return
        self.root.after(4000, lambda: self.mb.showinfo(
            APP_NAME, "✅ Windows Firewall now lets your phone reach SK Downloader." if self.firewall_ok()
            else "The firewall rule could not be confirmed. If the phone still cannot connect, press the button again."))

    def contact_text(self):
        lc = getattr(self.server, "last_contact", None) if self.server else None
        if not lc:
            return ("No phone has reached this computer yet. If the phone says “could not be reached”: "
                    "same Wi-Fi? Press “Fix Windows Firewall”.")
        when = time.strftime("%H:%M:%S", time.localtime(lc[0]))
        return f"Last phone contact: {when} from {lc[1]} ({lc[2]})."

    def refresh_bar(self):
        sessions = list(self.server.sessions) if self.server else []
        if not sessions:
            self.hide_bar()
            self.status.config(text=self.contact_text() if self.server else "")
            return
        names = ", ".join(sorted({s.name for s in sessions}))
        self.status.config(text=f"Connected now: {names}")
        tk = self.tk
        if self.bar is None:
            bar = tk.Toplevel(self.root)
            bar.overrideredirect(True)
            bar.attributes("-topmost", True)
            bar.configure(bg="#b91c1c")
            self.bar_label = tk.Label(bar, bg="#b91c1c", fg="white", font=("Segoe UI", 10, "bold"))
            self.bar_label.pack(side="left", padx=(10, 6), pady=4)
            tk.Button(bar, text="Disconnect", command=lambda: self.server and self.server.disconnect_all()).pack(side="left", padx=(0, 6), pady=3)
            self.bar = bar
        self.bar_label.config(text=f"📱 {names} is seeing this screen")
        self.bar.update_idletasks()
        w = self.bar.winfo_reqwidth()
        self.bar.geometry(f"+{(self.root.winfo_screenwidth() - w) // 2}+0")

    def hide_bar(self):
        if self.bar is not None:
            self.bar.destroy()
            self.bar = None


if __name__ == "__main__":
    main()
