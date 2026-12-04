"""CI check on real Windows: key protection, pairing store, screen capture, input setup and a full
encrypted round trip with a test phone (same protocol as the Android app)."""
import socket
import sys
import tempfile
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import remote  # noqa: E402
from cryptography.hazmat.primitives.asymmetric import ec  # noqa: E402

remote.make_dpi_aware()
tmp = Path(tempfile.mkdtemp())
st = remote.Store(tmp / "remote.json")
st2 = remote.Store(tmp / "remote.json")  # reload: DPAPI-protected key must come back the same
assert st.pub == st2.pub, "key reload failed"
st.set_password("secret1")
assert st.check_password("secret1") and not st.check_password("wrong")
st.set_enabled(True)
print("store + DPAPI ok, addresses:", remote.lan_addresses())

scr = remote.MssScreen()
print("monitors:", scr.count())
g = scr.open()
jpeg, key, rect = g.grab(1, 1280, 60, None)
assert jpeg[:2] == b"\xff\xd8", "not a JPEG"
print("screen grab ok:", len(jpeg), "bytes, rect", rect)
g.close()
inp = remote.WinInput()
inp.move(rect[0] + 5, rect[1] + 5)
print("input ok, cursor", remote.cursor_pos())
try:
    rec = remote.WasapiAudio().open()
    print("sound ok:", rec.read()[:2])
    rec.close()
except Exception as e:  # noqa: BLE001 - CI machines usually have no sound card
    print("sound not available here (expected on CI):", type(e).__name__, e)


class UI:
    def ask_allow(self, name, code, ip):
        return True

    def connected(self, s):
        print("connected", s.name)

    def disconnected(self, s):
        print("disconnected", s.name)


class NoInput:
    def __getattr__(self, n):
        return lambda *a: None


srv = remote.RemoteServer(st, scr, NoInput(), UI(), port=47590, discovery_port=47591)
srv.start()
sock = socket.create_connection(("127.0.0.1", 47590), timeout=10)
static, eph = ec.generate_private_key(ec.SECP256R1()), ec.generate_private_key(ec.SECP256R1())
hello = remote.make_hello(remote.pub_bytes(static), remote.pub_bytes(eph), b"\0" * 16, "CI phone")
remote.send_frame(sock, hello)
ch_hello = remote.recv_frame(sock)
c = remote.parse_hello(ch_hello)
se, ss = remote.load_pub(c["eph"]), remote.load_pub(c["static"])
k1, k2, code = remote.derive(eph.exchange(ec.ECDH(), se), static.exchange(ec.ECDH(), se), eph.exchange(ec.ECDH(), ss), hello, ch_hello)
ch = remote.Channel(sock, k1, k2)
ch.send_json({"t": "hello", "pw": "secret1"})
assert ch.recv_json()["t"] == "wait"
ok = ch.recv_json()
assert ok["t"] == "ok", ok
kind, data = ch.recv()
assert kind == remote.T_JPEG and data[:2] == b"\xff\xd8"
print("encrypted round trip ok, frame", len(data), "bytes")
ch.send_json({"t": "bye"})
time.sleep(0.5)
srv.stop()
print("REMOTE SELFTEST PASSED")
