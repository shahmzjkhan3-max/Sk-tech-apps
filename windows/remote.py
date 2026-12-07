"""SK Remote: see and control this computer from the SK Downloader phone app.

Security
- Every connection is end-to-end encrypted: ECDH (P-256) key exchange with both devices' long-term
  keys plus fresh one-time keys, HKDF-SHA256, then AES-256-GCM for every message.
- A phone must be paired once: it needs the remote password set on this computer AND someone at this
  computer must press "Allow" (both screens show the same 6-digit code). After that the phone
  connects by itself.
- While a phone is connected this computer shows a visible bar with a Disconnect button.
- 5 wrong passwords lock pairing for 5 minutes. The computer's private key is protected with
  Windows DPAPI (only this Windows user can read it).

Protocol (the phone side is RemoteClient.kt and must match):
  frame          = 4-byte big-endian length + body
  hello (plain)  = b"SKR1" + static pub (65, X9.62 uncompressed P-256) + one-time pub (65) + id (16)
                   + name length (1) + name (UTF-8)
  phone -> computer hello, computer -> phone hello
  dh1 = ECDH(phone one-time, computer one-time), dh2 = ECDH(phone static, computer one-time),
  dh3 = ECDH(phone one-time, computer static)
  okm = HKDF-SHA256(ikm=dh1|dh2|dh3, salt=SHA256(phone hello | computer hello), info=b"SK Remote v1", 68)
  phone->computer key = okm[0:32], computer->phone key = okm[32:64],
  pairing code = big-endian uint32(okm[64:68]) % 1_000_000, 6 digits
  encrypted frame = AES-GCM(key, nonce = 4 zero bytes + 8-byte big-endian counter per direction,
                    plaintext = 1-byte type + data); type 1 = JSON message, type 2 = JPEG screen image,
                    type 3 = computer sound (sample rate uint32 BE + channels byte + 16-bit little-endian PCM)
"""
import ctypes
import hashlib
import hmac
import io
import json
import re
import os
import secrets
import socket
import struct
import sys
import threading
import time
import zlib
from pathlib import Path

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

PORT = 47390
DISCOVERY_PORT = 47391
MAGIC = b"SKR1"
INFO = b"SK Remote v1"
MAX_FRAME = 8 * 1024 * 1024
T_JSON, T_JPEG, T_AUDIO, T_FILE = 1, 2, 3, 4  # audio = rate (4 bytes BE) + channels (1) + 16-bit PCM; file = raw bytes
WINDOWS = sys.platform == "win32"


# ---------------------------------------------------------------- framing & crypto
def read_exact(sock, n):
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("closed")
        buf += chunk
    return bytes(buf)


def send_frame(sock, data):
    sock.sendall(struct.pack(">I", len(data)) + data)


def recv_frame(sock, limit=MAX_FRAME):
    n = struct.unpack(">I", read_exact(sock, 4))[0]
    if n > limit:
        raise ValueError("frame too large")
    return read_exact(sock, n)


def pub_bytes(key):
    return key.public_key().public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)


def load_pub(data):
    return ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), data)


def make_hello(static_pub, eph_pub, dev_id, name):
    nb = name.encode("utf-8")[:60]
    return MAGIC + static_pub + eph_pub + dev_id + bytes([len(nb)]) + nb


def parse_hello(b):
    if len(b) < 151 or b[:4] != MAGIC:
        raise ValueError("not an SK Remote device")
    n = b[150]
    return {"static": b[4:69], "eph": b[69:134], "id": b[134:150], "name": b[151:151 + n].decode("utf-8", "replace")}


def derive(dh1, dh2, dh3, phone_hello, computer_hello):
    salt = hashlib.sha256(phone_hello + computer_hello).digest()
    okm = HKDF(algorithm=hashes.SHA256(), length=68, salt=salt, info=INFO).derive(dh1 + dh2 + dh3)
    return okm[:32], okm[32:64], "%06d" % (int.from_bytes(okm[64:68], "big") % 1_000_000)


class Channel:
    """Encrypted, ordered messages over one socket."""

    def __init__(self, sock, send_key, recv_key):
        self.sock = sock
        self.tx, self.rx = AESGCM(send_key), AESGCM(recv_key)
        self.ntx = self.nrx = 0
        self.lock = threading.Lock()

    def send(self, kind, data):
        with self.lock:
            nonce = b"\0\0\0\0" + struct.pack(">Q", self.ntx)
            self.ntx += 1
            send_frame(self.sock, self.tx.encrypt(nonce, bytes([kind]) + data, None))

    def send_json(self, obj):
        self.send(T_JSON, json.dumps(obj).encode("utf-8"))

    def recv(self):
        body = recv_frame(self.sock)
        nonce = b"\0\0\0\0" + struct.pack(">Q", self.nrx)
        self.nrx += 1
        plain = self.rx.decrypt(nonce, body, None)  # raises if tampered
        return plain[0], plain[1:]

    def recv_json(self):
        kind, data = self.recv()
        if kind != T_JSON:
            raise ValueError("unexpected message")
        return json.loads(data.decode("utf-8"))


# ---------------------------------------------------------------- SK relay (reach this computer from anywhere)
RELAY_URL = os.environ.get("SK_RELAY_URL", "wss://sk-relay.skremote-9b181b.workers.dev")
RELAY_CHUNK = 256 * 1024


class WsSock:
    """Makes a relay WebSocket look like a TCP socket for the code above (bytes in, bytes out)."""

    def __init__(self, ws):
        self.ws, self.buf, self.timeout = ws, bytearray(), None
        self.lock = threading.Lock()

    def settimeout(self, t):
        self.timeout = t

    def setsockopt(self, *a):
        pass

    def recv(self, n):
        from websockets.exceptions import ConnectionClosed
        while not self.buf:
            try:
                m = self.ws.recv(timeout=self.timeout)
            except TimeoutError:
                raise socket.timeout("timed out") from None
            except ConnectionClosed:
                return b""
            if isinstance(m, bytes):
                self.buf += m
        out = bytes(self.buf[:n])
        del self.buf[:n]
        return out

    def sendall(self, data):
        from websockets.exceptions import ConnectionClosed
        try:
            with self.lock:
                for i in range(0, len(data), RELAY_CHUNK):
                    self.ws.send(bytes(data[i:i + RELAY_CHUNK]))
        except ConnectionClosed as e:
            raise OSError("relay closed") from e

    def shutdown(self, how=None):
        self.close()

    def close(self):
        try:
            self.ws.close()
        except Exception:  # noqa: BLE001
            pass


def _ws_connect(url):
    from websockets.sync.client import connect
    return connect(url, open_timeout=15, close_timeout=3, max_size=None, ping_interval=20, ping_timeout=20,
                   compression=None)


def sk_id(computer_id: bytes) -> str:
    """9-digit SK ID of this computer (for the relay; shown in the window as 123 456 789)."""
    return "%09d" % (int.from_bytes(hashlib.sha256(b"SKR1-id" + computer_id).digest()[:8], "big") % 1_000_000_000)


def pretty_id(s: str) -> str:
    return f"{s[:3]} {s[3:6]} {s[6:]}"


class RelayLink:
    """Keeps one line open to the SK relay; each phone that comes through it gets its own data line,
    which is served exactly like a phone on the same Wi-Fi (same encryption, password and Allow)."""

    def __init__(self, server, store, url=RELAY_URL):
        self.server, self.store, self.url = server, store, url.rstrip("/")
        self.running = False
        self.state = "starting"  # "online" / "offline: …"
        self.ws = None

    def key(self):
        with self.store.lock:
            if "relay_key" not in self.store.data:
                self.store.data["relay_key"] = secrets.token_hex(32)
                self.store.save()
            return self.store.data["relay_key"]

    def start(self):
        if not self.running:
            self.running = True
            threading.Thread(target=self._loop, daemon=True).start()

    def stop(self):
        self.running = False
        ws, self.ws = self.ws, None
        if ws:
            try:
                ws.close()
            except Exception:  # noqa: BLE001
                pass
        self.state = "off"

    def _loop(self):
        wait = 3
        while self.running:
            try:
                ws = _ws_connect(f"{self.url}/h/{sk_id(self.store.id)}?k={self.key()}")
                self.ws, self.state, wait = ws, "online", 3
                for msg in ws:
                    if not self.running:
                        break
                    if isinstance(msg, str) and msg.startswith("{"):
                        d = json.loads(msg)
                        if d.get("t") == "open" and re.fullmatch(r"[0-9a-f]{16}", str(d.get("ch", ""))):
                            threading.Thread(target=self._take, args=(d["ch"],), daemon=True).start()
            except Exception as e:  # noqa: BLE001 - no internet, relay down …: try again later
                self.state = f"offline ({type(e).__name__})"
            self.ws = None
            if self.running:
                self.state = self.state if self.state.startswith("offline") else "offline"
                time.sleep(wait)
                wait = min(wait * 2, 60)

    def _take(self, ch):
        try:
            ws = _ws_connect(f"{self.url}/a/{sk_id(self.store.id)}/{ch}?k={self.key()}")
        except Exception as e:  # noqa: BLE001
            print("relay accept:", type(e).__name__, e)
            return
        self.server.last_contact = (time.time(), "internet", "connected via SK relay")
        self.server._serve(WsSock(ws), ("internet (SK relay)", 0))


# ---------------------------------------------------------------- Windows DPAPI
class _Blob(ctypes.Structure):
    _fields_ = [("cbData", ctypes.c_uint32), ("pbData", ctypes.POINTER(ctypes.c_char))]


def _dpapi(data, protect):
    if not WINDOWS:
        return data
    crypt32, kernel32 = ctypes.windll.crypt32, ctypes.windll.kernel32
    buf = ctypes.create_string_buffer(data, len(data))
    src, out = _Blob(len(data), ctypes.cast(buf, ctypes.POINTER(ctypes.c_char))), _Blob()
    fn = crypt32.CryptProtectData if protect else crypt32.CryptUnprotectData
    if not fn(ctypes.byref(src), None, None, None, None, 0x1, ctypes.byref(out)):  # 0x1 = no UI
        raise OSError("Windows could not protect the remote key")
    try:
        return ctypes.string_at(out.pbData, out.cbData)
    finally:
        kernel32.LocalFree(out.pbData)


# ---------------------------------------------------------------- settings & paired phones
class Store:
    def __init__(self, path):
        self.path = Path(path)
        self.lock = threading.Lock()
        try:
            self.data = json.loads(self.path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            self.data = {}
        if "key" not in self.data:
            key = ec.generate_private_key(ec.SECP256R1())
            der = key.private_bytes(serialization.Encoding.DER, serialization.PrivateFormat.PKCS8, serialization.NoEncryption())
            self.data.update(id=secrets.token_hex(16), key=_dpapi(der, True).hex(), phones=[])
            self.save()
        self.key = serialization.load_der_private_key(_dpapi(bytes.fromhex(self.data["key"]), False), None)
        self.pub = pub_bytes(self.key)
        self.id = bytes.fromhex(self.data["id"])

    def save(self):
        self.path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.path.with_suffix(".tmp")
        tmp.write_text(json.dumps(self.data, indent=1), encoding="utf-8")
        os.replace(tmp, self.path)

    @property
    def name(self):
        return self.data.get("name") or socket.gethostname()

    @property
    def enabled(self):
        return bool(self.data.get("enabled"))

    def set_enabled(self, on):
        with self.lock:
            self.data["enabled"] = bool(on)
            self.save()

    def has_password(self):
        return "pw" in self.data

    def set_password(self, pw):
        salt = secrets.token_bytes(16)
        h = hashlib.pbkdf2_hmac("sha256", pw.encode("utf-8"), salt, 200_000)
        with self.lock:
            self.data["pw"] = {"salt": salt.hex(), "hash": h.hex()}
            self.save()

    def check_password(self, pw):
        p = self.data.get("pw")
        if not p or not isinstance(pw, str):
            return False
        h = hashlib.pbkdf2_hmac("sha256", pw.encode("utf-8"), bytes.fromhex(p["salt"]), 200_000)
        return hmac.compare_digest(h.hex(), p["hash"])

    def phones(self):
        return list(self.data.get("phones", []))

    def paired(self, pub):
        return any(p["pub"] == pub.hex() for p in self.phones())

    def add_phone(self, dev_id, name, pub):
        with self.lock:
            phones = [p for p in self.data.get("phones", []) if p["pub"] != pub.hex()]
            phones.append({"id": dev_id.hex(), "name": name, "pub": pub.hex(), "added": int(time.time())})
            self.data["phones"] = phones
            self.save()

    def remove_phone(self, pub_hex):
        with self.lock:
            self.data["phones"] = [p for p in self.data.get("phones", []) if p["pub"] != pub_hex]
            self.save()


def lan_addresses():
    """This computer's addresses that a phone can reach (Wi-Fi / cable / Tailscale 100.x)."""
    ips = set()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ips.add(info[4][0])
    except OSError:
        pass
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("10.255.255.255", 1))
            ips.add(s.getsockname()[0])
    except OSError:
        pass
    return sorted(ip for ip in ips if not ip.startswith(("127.", "169.254.")))


# ---------------------------------------------------------------- the server
class Session:
    def __init__(self, ch, name, pub_hex, addr):
        self.ch, self.name, self.pub_hex, self.addr = ch, name, pub_hex, addr
        self.alive = True
        # up to `window` pictures may be on the way at once: the phone acks each one; with more than
        # one in flight the next picture is already travelling while the phone shows the last (less lag)
        self.cv = threading.Condition()
        self.inflight = 0
        self.window = 6
        self.last_input = 0.0
        self.monitor = 1
        self.max_width = 1600
        self.quality = 60
        self.force = True
        self.rect = (0, 0, 1, 1)  # left, top, width, height of the shown monitor
        self.audio_gen = 0  # sound is sent while this matches the running sound thread

    def close(self):
        self.alive = False
        with self.cv:
            self.cv.notify_all()
        try:
            self.ch.sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            self.ch.sock.close()
        except OSError:
            pass


class RemoteServer:
    """screen: object with open() -> grabber; grabber.grab(monitor, max_width, quality, last_key) -> (jpeg, key, rect) | None
    inputs: object with move/button/click/wheel/key/text
    ui: object with ask_allow(phone_name, code, ip) -> bool (may block), connected(session), disconnected(session)"""

    def __init__(self, store, screen, inputs, ui, port=PORT, discovery_port=DISCOVERY_PORT, audio=None, relay_url=RELAY_URL):
        self.store, self.screen, self.inputs, self.ui = store, screen, inputs, ui
        self.relay = RelayLink(self, store, relay_url) if relay_url else None  # from anywhere (mobile data …)
        self.audio = audio  # object with open() -> recorder; recorder.read() -> (rate, channels, pcm); recorder.close()
        self.port, self.discovery_port = port, discovery_port
        self.sessions = []
        self.fails = 0
        self.locked_until = 0.0
        self.tcp = self.udp = None
        self.running = False

    # ---- lifecycle
    def start(self):
        if self.running:
            return
        self.last_contact = None  # (time, phone address, "searched" / "connected"): shown in the window
        tcp = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        if not WINDOWS:
            tcp.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        tcp.bind(("0.0.0.0", self.port))
        tcp.listen(4)
        self.tcp = tcp
        self.running = True
        try:
            udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            udp.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            udp.bind(("0.0.0.0", self.discovery_port))
            self.udp = udp
            threading.Thread(target=self._discovery, daemon=True).start()
        except OSError:
            self.udp = None  # finding by name will not work, typing the address still does
        threading.Thread(target=self._accept, daemon=True).start()
        if self.relay and self.store.data.get("relay", True):
            self.relay.start()

    def stop(self):
        self.running = False
        if self.relay:
            self.relay.stop()
        for s in (self.tcp, self.udp):
            try:
                s and s.close()
            except OSError:
                pass
        self.tcp = self.udp = None
        self.disconnect_all()

    def disconnect_all(self):
        for s in list(self.sessions):
            s.close()

    # ---- network loops
    def _discovery(self):
        udp = self.udp
        while self.running and udp:
            try:
                data, addr = udp.recvfrom(64)
            except OSError:
                return
            if data == MAGIC + b"?" and self.store.enabled:
                self.last_contact = (time.time(), addr[0], "searched")
                reply = {"id": self.store.id.hex(), "name": self.store.name, "port": self.port}
                try:
                    udp.sendto(MAGIC + b"!" + json.dumps(reply).encode("utf-8"), addr)
                except OSError:
                    pass

    def _accept(self):
        tcp = self.tcp
        while self.running and tcp:
            try:
                sock, addr = tcp.accept()
            except OSError:
                return
            self.last_contact = (time.time(), addr[0], "connected")
            threading.Thread(target=self._serve, args=(sock, addr), daemon=True).start()

    def _serve(self, sock, addr):
        session = None
        try:
            sock.settimeout(20)
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            phone_hello = recv_frame(sock, 400)
            phone = parse_hello(phone_hello)
            eph = ec.generate_private_key(ec.SECP256R1())
            computer_hello = make_hello(self.store.pub, pub_bytes(eph), self.store.id, self.store.name)
            send_frame(sock, computer_hello)
            phone_eph, phone_static = load_pub(phone["eph"]), load_pub(phone["static"])
            dh1 = eph.exchange(ec.ECDH(), phone_eph)
            dh2 = eph.exchange(ec.ECDH(), phone_static)
            dh3 = self.store.key.exchange(ec.ECDH(), phone_eph)
            to_computer, to_phone, code = derive(dh1, dh2, dh3, phone_hello, computer_hello)
            ch = Channel(sock, to_phone, to_computer)
            first = ch.recv_json()
            if first.get("t") != "hello":
                return
            if not self.store.enabled:
                ch.send_json({"t": "err", "msg": "Remote access is turned off on the computer."})
                return
            if not self.store.paired(phone["static"]):
                if not self._pair(ch, sock, phone, first.get("pw"), code, addr[0]):
                    return
            ch.send_json({"t": "ok", "name": self.store.name, "id": self.store.id.hex(),
                          "addrs": lan_addresses(), "monitors": self.screen.count()})
            sock.settimeout(None)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
            session = Session(ch, phone["name"], phone["static"].hex(), addr[0])
            self.sessions.append(session)
            self.ui.connected(session)
            threading.Thread(target=self._send_screen, args=(session,), daemon=True).start()
            self._read_input(session)
        except Exception as e:  # noqa: BLE001 - a bad or dropped phone connection must never stop the server
            print("remote:", type(e).__name__, e)
        finally:
            if session:
                session.close()
                if session in self.sessions:
                    self.sessions.remove(session)
                self.ui.disconnected(session)
            else:
                try:
                    sock.close()
                except OSError:
                    pass

    def _pair(self, ch, sock, phone, pw, code, ip):
        if not self.store.has_password():
            ch.send_json({"t": "err", "msg": "Set a remote password on the computer first (SK Downloader window → Set password)."})
            return False
        if time.time() < self.locked_until:
            ch.send_json({"t": "err", "msg": "Too many wrong passwords. Try again in a few minutes."})
            return False
        if not self.store.check_password(pw):
            self.fails += 1
            if self.fails >= 5:
                self.fails, self.locked_until = 0, time.time() + 300
            ch.send_json({"t": "err", "msg": "Wrong password.", "code": "password"})
            return False
        self.fails = 0
        ch.send_json({"t": "wait", "code": code})
        sock.settimeout(95)
        if not self.ui.ask_allow(phone["name"], code, ip):
            ch.send_json({"t": "err", "msg": "Not allowed on the computer."})
            return False
        self.store.add_phone(phone["id"], phone["name"], phone["static"])
        return True

    def _send_screen(self, s):
        grabber = self.screen.open()
        last = None
        try:
            while s.alive:
                with s.cv:
                    if not s.cv.wait_for(lambda: s.inflight < s.window or not s.alive, 5):
                        s.inflight -= 1  # an answer got lost: don't stall forever
                        continue
                if not s.alive:
                    break
                shot = grabber.grab(s.monitor, s.max_width, s.quality, None if s.force else last)
                if shot is None:  # nothing changed: look again soon (sooner while the phone is being used)
                    time.sleep(1 / 90 if time.monotonic() - s.last_input < 4 else 1 / 12)
                    continue
                jpeg, last, s.rect = shot
                s.force = False
                with s.cv:
                    s.inflight += 1
                s.ch.send(T_JPEG, jpeg)
        except Exception as e:  # noqa: BLE001
            if s.alive:
                print("remote screen:", type(e).__name__, e)
            s.close()
        finally:
            grabber.close()

    def _send_audio(self, s, gen):
        try:
            rec = self.audio.open()
        except Exception as e:  # noqa: BLE001
            print("remote sound:", type(e).__name__, e)
            if s.alive:
                s.ch.send_json({"t": "info", "msg": "Could not capture the computer's sound."})
            return
        try:
            while s.alive and s.audio_gen == gen:
                chunk = rec.read()
                if chunk is None:
                    continue
                rate, channels, pcm = chunk
                if s.alive and s.audio_gen == gen and pcm:
                    s.ch.send(T_AUDIO, struct.pack(">IB", rate, channels) + pcm)
        except Exception as e:  # noqa: BLE001
            if s.alive:
                print("remote sound:", type(e).__name__, e)
        finally:
            rec.close()

    def _read_input(self, s):
        inp = self.inputs
        while s.alive:
            m = s.ch.recv_json()
            t = m.get("t")
            if t == "ack":
                with s.cv:
                    s.inflight = max(0, s.inflight - 1)
                    s.cv.notify()
                continue
            s.last_input = time.monotonic()
            if t == "bye":
                break
            if t == "audio":
                s.audio_gen += 1
                if m.get("on") and self.audio:
                    threading.Thread(target=self._send_audio, args=(s, s.audio_gen), daemon=True).start()
                elif m.get("on"):
                    s.ch.send_json({"t": "info", "msg": "Sound is not available on this computer."})
                continue
            if t == "view":
                s.monitor = int(m.get("monitor", s.monitor))
                s.max_width = max(320, min(3840, int(m.get("w", s.max_width))))
                s.quality = max(20, min(90, int(m.get("q", s.quality))))
                s.force = True
                continue
            x, y = self._point(s, m)
            if t == "move":
                inp.move(x, y)
            elif t == "down":
                inp.move(x, y)
                inp.button(m.get("b", "left"), True)
            elif t == "up":
                inp.move(x, y)
                inp.button(m.get("b", "left"), False)
            elif t == "tap":
                inp.move(x, y)
                inp.click(m.get("b", "left"), int(m.get("n", 1)))
            elif t == "wheel":
                if "x" in m:
                    inp.move(x, y)
                inp.wheel(int(m.get("d", 0)))
            elif t == "key":
                inp.key(str(m.get("k", "")), [str(k) for k in m.get("mods", [])])
            elif t == "text":
                inp.text(str(m.get("s", ""))[:2000])
            elif t == "ls":
                s.ch.send_json(self._list_dir(m.get("path", "")))
            elif t == "get":
                self._send_file(s, m.get("path", ""))

    # ---------------------------------------------------------------- browse + pull files from this computer
    @staticmethod
    def _quick_roots():
        """Top-level entries the phone sees first: every drive, plus the handy user folders."""
        entries = []
        home = os.path.expanduser("~")
        for nm in ("Desktop", "Documents", "Downloads", "Pictures", "Videos", "Music"):
            p = os.path.join(home, nm)
            if os.path.isdir(p):
                entries.append({"name": nm, "path": p, "dir": True, "size": 0})
        if WINDOWS:
            try:
                mask = ctypes.windll.kernel32.GetLogicalDrives()
                for i in range(26):
                    if mask & (1 << i):
                        d = f"{chr(65 + i)}:\\"
                        entries.append({"name": d, "path": d, "dir": True, "size": 0})
            except Exception:  # noqa: BLE001
                pass
        else:
            entries.append({"name": "/", "path": "/", "dir": True, "size": 0})
        return entries

    def _list_dir(self, path):
        path = (path or "").strip()
        if not path:
            return {"t": "ls", "roots": True, "up": "", "path": "", "entries": self._quick_roots()}
        try:
            if not os.path.isdir(path):
                return {"t": "ls", "roots": False, "up": "", "path": path, "entries": [], "error": "Folder not available"}
            entries = []
            with os.scandir(path) as it:
                for e in it:
                    try:
                        is_dir = e.is_dir()
                        size = 0 if is_dir else e.stat().st_size
                    except Exception:  # noqa: BLE001 - unreadable entry (permission): skip it
                        continue
                    entries.append({"name": e.name, "path": e.path, "dir": is_dir, "size": size})
            entries.sort(key=lambda x: (not x["dir"], x["name"].lower()))
            parent = os.path.dirname(path.rstrip("\\/"))
            # at a drive root (C:\) there is no higher folder → "" sends the phone back to the roots list
            up = "" if (parent == path or not parent or (WINDOWS and len(path.rstrip("\\/")) <= 2)) else parent
            return {"t": "ls", "roots": False, "up": up, "path": path, "entries": entries}
        except PermissionError:
            return {"t": "ls", "roots": False, "up": "", "path": path, "entries": [], "error": "No permission to open this folder"}
        except Exception as e:  # noqa: BLE001
            return {"t": "ls", "roots": False, "up": "", "path": path, "entries": [], "error": f"Could not open: {type(e).__name__}"}

    def _send_file(self, s, path):
        try:
            if not path or not os.path.isfile(path):
                s.ch.send_json({"t": "err", "msg": "File not available"})
                return
            size = os.path.getsize(path)
            if size > 4 * 1024 * 1024 * 1024:
                s.ch.send_json({"t": "err", "msg": "File too big"})
                return
            name = os.path.basename(path)
            s.ch.send_json({"t": "file", "name": name, "size": size})
            with open(path, "rb") as f:
                while s.alive:
                    chunk = f.read(256 * 1024)
                    if not chunk:
                        break
                    s.ch.send(T_FILE, chunk)
            s.ch.send_json({"t": "fileEnd", "name": name})
        except Exception:  # noqa: BLE001
            try:
                s.ch.send_json({"t": "err", "msg": "Could not send the file"})
            except Exception:  # noqa: BLE001
                pass

    @staticmethod
    def _point(s, m):
        left, top, w, h = s.rect
        fx = min(1.0, max(0.0, float(m.get("x", 0.5))))
        fy = min(1.0, max(0.0, float(m.get("y", 0.5))))
        return left + round(fx * (w - 1)), top + round(fy * (h - 1))


# ---------------------------------------------------------------- Windows screen + input
def make_dpi_aware():
    """Real pixels for screenshots and mouse positions (call before any window is made)."""
    if not WINDOWS:
        return
    try:
        ctypes.windll.shcore.SetProcessDpiAwareness(2)
    except Exception:  # noqa: BLE001
        try:
            ctypes.windll.user32.SetProcessDPIAware()
        except Exception:  # noqa: BLE001
            pass


class _Point(ctypes.Structure):
    _fields_ = [("x", ctypes.c_long), ("y", ctypes.c_long)]


def cursor_pos():
    if not WINDOWS:
        return None
    p = _Point()
    return (p.x, p.y) if ctypes.windll.user32.GetCursorPos(ctypes.byref(p)) else None


class MssScreen:
    """Screenshots with mss, shrunk and sent as JPEG; only when something changed."""

    def count(self):
        import mss
        with mss.mss() as sct:
            return len(sct.monitors) - 1

    def open(self):
        return _MssGrabber()


class _MssGrabber:
    def __init__(self):
        import mss
        self.sct = mss.mss()

    def close(self):
        self.sct.close()

    def grab(self, monitor, max_width, quality, last_key):
        from PIL import Image, ImageDraw
        mons = self.sct.monitors
        m = mons[min(max(1, monitor), len(mons) - 1)]
        shot = self.sct.grab(m)
        cur = cursor_pos()
        key = (zlib.crc32(shot.raw), cur, monitor, max_width, quality)
        if key == last_key:
            return None
        img = Image.frombuffer("RGB", shot.size, shot.bgra, "raw", "BGRX", 0, 1)
        if cur and m["left"] <= cur[0] < m["left"] + m["width"] and m["top"] <= cur[1] < m["top"] + m["height"]:
            x, y = cur[0] - m["left"], cur[1] - m["top"]
            s = max(1, m["width"] // 1200)
            arrow = [(x, y), (x, y + 18 * s), (x + 5 * s, y + 13 * s), (x + 9 * s, y + 21 * s), (x + 12 * s, y + 19 * s),
                     (x + 8 * s, y + 12 * s), (x + 14 * s, y + 12 * s)]
            ImageDraw.Draw(img).polygon(arrow, fill="white", outline="black")
        if img.width > max_width:
            img = img.resize((max_width, round(img.height * max_width / img.width)), Image.BILINEAR, reducing_gap=2.0)
        buf = io.BytesIO()
        img.save(buf, "JPEG", quality=quality, optimize=False, subsampling=2)
        return buf.getvalue(), key, (m["left"], m["top"], m["width"], m["height"])


class WinInput:
    """Mouse and keyboard through Windows SendInput."""

    VK = {"enter": 0x0D, "backspace": 0x08, "tab": 0x09, "esc": 0x1B, "space": 0x20, "pgup": 0x21, "pgdn": 0x22,
          "end": 0x23, "home": 0x24, "left": 0x25, "up": 0x26, "right": 0x27, "down": 0x28, "insert": 0x2D,
          "delete": 0x2E, "win": 0x5B, "ctrl": 0x11, "alt": 0x12, "shift": 0x10, "printscreen": 0x2C,
          "volup": 0xAF, "voldown": 0xAE, "mute": 0xAD, "playpause": 0xB3,
          **{f"f{i}": 0x6F + i for i in range(1, 13)}}
    EXTENDED = {0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28, 0x2D, 0x2E, 0x5B, 0x2C}

    def __init__(self):
        from ctypes import wintypes

        class MOUSEINPUT(ctypes.Structure):
            _fields_ = [("dx", wintypes.LONG), ("dy", wintypes.LONG), ("mouseData", wintypes.DWORD),
                        ("dwFlags", wintypes.DWORD), ("time", wintypes.DWORD), ("dwExtraInfo", ctypes.c_size_t)]

        class KEYBDINPUT(ctypes.Structure):
            _fields_ = [("wVk", wintypes.WORD), ("wScan", wintypes.WORD), ("dwFlags", wintypes.DWORD),
                        ("time", wintypes.DWORD), ("dwExtraInfo", ctypes.c_size_t)]

        class HARDWAREINPUT(ctypes.Structure):
            _fields_ = [("uMsg", wintypes.DWORD), ("wParamL", wintypes.WORD), ("wParamH", wintypes.WORD)]

        class _U(ctypes.Union):
            _fields_ = [("mi", MOUSEINPUT), ("ki", KEYBDINPUT), ("hi", HARDWAREINPUT)]

        class INPUT(ctypes.Structure):
            _fields_ = [("type", wintypes.DWORD), ("u", _U)]

        self.INPUT, self.MOUSEINPUT, self.KEYBDINPUT = INPUT, MOUSEINPUT, KEYBDINPUT
        self.user32 = ctypes.windll.user32

    def _send(self, *inputs):
        arr = (self.INPUT * len(inputs))(*inputs)
        self.user32.SendInput(len(inputs), arr, ctypes.sizeof(self.INPUT))

    def _mouse(self, flags, data=0):
        i = self.INPUT(type=0)
        i.u.mi = self.MOUSEINPUT(0, 0, data & 0xFFFFFFFF, flags, 0, 0)
        return i

    def _key(self, vk=0, scan=0, flags=0):
        i = self.INPUT(type=1)
        i.u.ki = self.KEYBDINPUT(vk, scan, flags, 0, 0)
        return i

    def move(self, x, y):
        self.user32.SetCursorPos(int(x), int(y))

    def button(self, b, down):
        flags = {("left", True): 0x2, ("left", False): 0x4, ("right", True): 0x8, ("right", False): 0x10,
                 ("middle", True): 0x20, ("middle", False): 0x40}.get((b, down))
        if flags:
            self._send(self._mouse(flags))

    def click(self, b, n=1):
        for _ in range(max(1, min(3, n))):
            self.button(b, True)
            self.button(b, False)

    def wheel(self, notches):
        if notches:
            self._send(self._mouse(0x0800, int(notches) * 120))

    def _vk(self, name):
        name = name.lower()
        if name in self.VK:
            return self.VK[name]
        if len(name) == 1 and (name.isalnum()):
            return ord(name.upper())
        return None

    def key(self, name, mods):
        vk = self._vk(name)
        if vk is None:
            if len(name) == 1:
                self.text(name)
            return
        mod_vks = [self.VK[m] for m in mods if m in ("ctrl", "alt", "shift", "win")]
        down = [self._key(m, 0, 0x1 if m in self.EXTENDED else 0) for m in mod_vks]
        ext = 0x1 if vk in self.EXTENDED else 0
        seq = down + [self._key(vk, 0, ext), self._key(vk, 0, ext | 0x2)]
        seq += [self._key(m, 0, (0x1 if m in self.EXTENDED else 0) | 0x2) for m in reversed(mod_vks)]
        self._send(*seq)

    def text(self, s):
        seq = []
        for ch in s:
            if ch == "\n":
                seq += [self._key(0x0D), self._key(0x0D, 0, 0x2)]
                continue
            data = ch.encode("utf-16-le")
            for k in range(0, len(data), 2):
                unit = int.from_bytes(data[k:k + 2], "little")
                seq += [self._key(0, unit, 0x4), self._key(0, unit, 0x4 | 0x2)]
        if seq:
            self._send(*seq)


class WasapiAudio:
    """What the computer is playing (speakers / headphones), through WASAPI loopback (PyAudioWPatch).
    Sent as 24 kHz mono 16-bit (about 48 KB/s) when audioop is available, otherwise as captured."""

    def open(self):
        return _WasapiRecorder()


class _WasapiRecorder:
    def __init__(self):
        import pyaudiowpatch as pyaudio
        if WINDOWS:
            ctypes.windll.ole32.CoInitializeEx(None, 0)
        self.pa = pyaudio.PyAudio()
        wasapi = self.pa.get_host_api_info_by_type(pyaudio.paWASAPI)
        dev = self.pa.get_device_info_by_index(wasapi["defaultOutputDevice"])
        if not dev.get("isLoopbackDevice"):
            for lb in self.pa.get_loopback_device_info_generator():
                if dev["name"] in lb["name"]:
                    dev = lb
                    break
            else:
                raise OSError("no loopback device for the speakers")
        self.rate = int(dev["defaultSampleRate"])
        self.channels = max(1, min(2, int(dev["maxInputChannels"])))
        self.block = self.rate // 25  # 40 ms
        self.stream = self.pa.open(format=pyaudio.paInt16, channels=self.channels, rate=self.rate, input=True,
                                   input_device_index=dev["index"], frames_per_buffer=self.block)
        try:
            import audioop  # noqa: F401  (Python 3.12: shrink to mono 24 kHz)
            self.audioop, self.state = audioop, None
        except ImportError:
            self.audioop = None

    def read(self):
        data = self.stream.read(self.block, exception_on_overflow=False)
        if not self.audioop:
            return self.rate, self.channels, data
        if self.channels == 2:
            data = self.audioop.tomono(data, 2, 0.5, 0.5)
        data, self.state = self.audioop.ratecv(data, 2, 1, self.rate, 24000, self.state)
        return 24000, 1, data

    def close(self):
        try:
            self.stream.stop_stream()
            self.stream.close()
        finally:
            self.pa.terminate()
