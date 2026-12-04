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


def phone_session(sock, label):
    """The phone's side of the protocol (as in the Android app): pair with the password, get a frame."""
    static, eph = ec.generate_private_key(ec.SECP256R1()), ec.generate_private_key(ec.SECP256R1())
    hello = remote.make_hello(remote.pub_bytes(static), remote.pub_bytes(eph), b"\0" * 16, "CI phone")
    remote.send_frame(sock, hello)
    ch_hello = remote.recv_frame(sock)
    c = remote.parse_hello(ch_hello)
    assert c["static"] == st.pub, "computer key mismatch"
    se, ss = remote.load_pub(c["eph"]), remote.load_pub(c["static"])
    k1, k2, code = remote.derive(eph.exchange(ec.ECDH(), se), static.exchange(ec.ECDH(), se),
                                 eph.exchange(ec.ECDH(), ss), hello, ch_hello)
    ch = remote.Channel(sock, k1, k2)
    ch.send_json({"t": "hello", "pw": "secret1"})
    assert ch.recv_json()["t"] == "wait"
    ok = ch.recv_json()
    assert ok["t"] == "ok", ok
    t0, frames, size = time.time(), 0, 0
    while frames < 5:
        kind, data = ch.recv()
        if kind == remote.T_JPEG:
            assert data[:2] == b"\xff\xd8"
            frames += 1
            size += len(data)
            ch.send_json({"t": "ack"})
    print(f"{label}: encrypted round trip ok, {frames} frames ({size // frames} bytes each) in {time.time() - t0:.1f} s")
    ch.send_json({"t": "bye"})
    time.sleep(0.5)


def phone_via_relay(url, computer_id):
    """A phone on mobile data: through the SK relay (no address, no VPN)."""
    ws = remote._ws_connect(f"{url.rstrip('/')}/p/{computer_id}")
    first = ws.recv(timeout=20)
    assert first == "ready", first
    return remote.WsSock(ws)


relay_url = None if "--no-relay" in sys.argv else remote.RELAY_URL
srv = remote.RemoteServer(st, scr, NoInput(), UI(), port=47590, discovery_port=47591, relay_url=relay_url)
srv.start()
phone_session(socket.create_connection(("127.0.0.1", 47590), timeout=10), "same Wi-Fi")
if relay_url:
    for _ in range(40):
        if srv.relay.state == "online":
            break
        time.sleep(0.5)
    print("relay:", srv.relay.state, relay_url, "SK ID", remote.pretty_id(remote.sk_id(st.id)))
    assert srv.relay.state == "online", "relay not reachable"
    sock = phone_via_relay(relay_url, remote.sk_id(st.id))
    sock.settimeout(30)
    phone_session(sock, "from anywhere (SK relay)")
srv.stop()
print("REMOTE SELFTEST PASSED")
