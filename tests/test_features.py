import asyncio

import numpy as np
from fastapi.testclient import TestClient

from app.audio import Analyzer, RATE
from app.engine import Settings
from app.security import Guard


# ---- re-find by MAC / device ID
def test_refind_moves_wiz_by_mac_and_tuya_by_device_id_only():
    s = Settings()
    w = s.upsert_bulb({"type": "wiz", "ip": "192.168.1.2", "mac": "CC:40:85:5D:54:92", "name": "Lamp"})
    t = s.upsert_bulb({"type": "tuya", "ip": "192.168.1.9", "dev_id": "dev1", "key": "k" * 16})
    assert w["mac"] == "cc40855d5492"
    moved = s.refind([
        {"type": "wiz", "ip": "192.168.1.6", "mac": "cc40855d5492"},
        {"type": "tuya", "ip": "192.168.1.7", "dev_id": "dev1"},
        {"type": "tuya", "ip": "192.168.1.66", "dev_id": "cc40855d5492"},  # a Tuya announcement cannot move a WiZ bulb
    ])
    assert {m["new"] for m in moved} == {"192.168.1.6", "192.168.1.7"}
    assert s.bulbs[0]["ip"] == "192.168.1.6" and s.bulbs[1]["ip"] == "192.168.1.7"
    assert s.refind([{"type": "wiz", "ip": "192.168.1.6", "mac": "cc40855d5492"}]) == []


def test_refind_ignores_spoofed_duplicates_and_bulbs_that_still_answer():
    s = Settings()
    a = s.upsert_bulb({"type": "wiz", "ip": "192.168.1.2", "mac": "cc40855d5492"})
    s.upsert_bulb({"type": "wiz", "ip": "192.168.1.3"})  # no MAC: never guessed at
    assert s.refind([{"type": "wiz", "ip": "192.168.1.6", "mac": "cc40855d5492"},
                     {"type": "wiz", "ip": "192.168.1.66", "mac": "cc40855d5492"}]) == []
    assert s.refind([{"type": "wiz", "ip": "192.168.1.6", "mac": "cc40855d5492"}], only=set()) == []
    assert s.refind([{"type": "wiz", "ip": "192.168.1.6", "mac": "cc40855d5492"}], only={a["id"]})
    assert s.bulbs[1]["ip"] == "192.168.1.3"


def test_mac_is_learned_and_kept_on_edit():
    s = Settings()
    b = s.upsert_bulb({"type": "wiz", "ip": "1.2.3.4"})
    assert s.learn_mac(b["id"], "aabbccddeeff") and not s.learn_mac(b["id"], "aabbccddeeff")
    s.upsert_bulb({"id": b["id"], "type": "wiz", "ip": "1.2.3.5", "name": "x"})
    assert s.bulbs[0]["mac"] == "aabbccddeeff"
    assert not s.learn_mac(b["id"], "not-a-mac")


# ---- music mode
def tone(freq, amp=0.5, n=2048):
    return (amp * np.sin(2 * np.pi * freq * np.arange(n) / RATE)).astype(np.float32)


def test_bass_is_red_treble_is_blue_silence_is_black():
    a = Analyzer()
    a.colour(tone(80) + tone(1000) + tone(4000))  # prime each band's peak
    r, g, b = a.colour(tone(80))
    assert r > 100 and r > 3 * max(g, b)  # quieter than the primer, so dimmer, but clearly red
    r, g, b = a.colour(tone(4000))
    assert b > 100 and b > 3 * max(r, g)
    assert a.colour(np.zeros(2048, dtype=np.float32)) == (0, 0, 0)


def test_music_settings_validate():
    s = Settings()
    s.update({"follow": "radio", "audio_device": "x" * 500})
    assert s.follow == "screen" and len(s.audio_device) == 200
    s.update({"follow": "music"})
    assert s.follow == "music"


# ---- PIN / same-origin guard
async def _ok_app(scope, receive, send):
    await send({"type": "http.response.start", "status": 200, "headers": []})
    await send({"type": "http.response.body", "body": b"ok"})


def client(pin, base="http://127.0.0.1"):
    return TestClient(Guard(_ok_app, pin=pin), base_url=base)


def test_local_mode_answers_only_loopback_hosts():
    assert client("").get("/api/config").status_code == 200
    assert client("", "http://localhost:8000").get("/api/config").status_code == 200
    assert client("", "http://evil.example").get("/api/config").status_code == 403  # DNS rebinding


def test_cross_site_origin_is_refused():
    c = client("")
    assert c.post("/api/engine/start", headers={"Origin": "http://evil.example"}).status_code == 403
    assert c.post("/api/engine/start", headers={"Origin": "http://127.0.0.1"}).status_code == 200


def test_lan_mode_needs_the_pin_and_locks_out_guessing():
    c = client("482913", "http://wizsync.local:8000")
    assert c.get("/api/config").status_code == 401
    assert c.get("/").status_code == 200  # the page itself loads so it can ask for the PIN
    assert c.post("/api/login", json={"pin": "000000"}).status_code == 403
    r = c.post("/api/login", json={"pin": "482913"})
    assert r.status_code == 200 and "HttpOnly" in r.headers["set-cookie"]
    assert c.get("/api/config").status_code == 200
    bad = client("482913", "http://wizsync.local:8000")
    codes = [bad.post("/api/login", json={"pin": str(i)}).status_code for i in range(7)]
    assert codes[-1] == 429


def test_one_clients_lockout_does_not_block_another():
    g = Guard(_ok_app, pin="482913")
    a = TestClient(g, base_url="http://wizsync.local", client=("10.0.0.5", 1))
    b = TestClient(g, base_url="http://wizsync.local", client=("10.0.0.6", 1))
    for i in range(6):
        a.post("/api/login", json={"pin": str(i)})
    assert a.post("/api/login", json={"pin": "482913"}).status_code == 429
    assert b.post("/api/login", json={"pin": "482913"}).status_code == 200


def test_guessing_from_many_addresses_is_slowed_but_the_right_pin_still_works(monkeypatch):
    import time
    from app import security
    monkeypatch.setattr(security, "GLOBAL_DELAY", 0.05)
    g = Guard(_ok_app, pin="482913")
    for n in range(30):
        TestClient(g, base_url="http://wizsync.local", client=(f"10.0.1.{n}", 1)).post("/api/login", json={"pin": "000000"})
    late = TestClient(g, base_url="http://wizsync.local", client=("10.0.2.1", 1))
    t = time.monotonic()
    assert late.post("/api/login", json={"pin": "111111"}).status_code == 403
    assert time.monotonic() - t >= 0.05  # slowed, not refused
    assert late.post("/api/login", json={"pin": "482913"}).status_code == 200


def test_client_keys_group_ipv6_by_prefix_and_unmap_ipv4():
    from app.security import _client_key
    assert _client_key("2001:db8::1") == _client_key("2001:0db8:0:0:ffff::2") == "2001:db8::/64"
    assert _client_key("::ffff:192.168.1.5") == "192.168.1.5"
    assert _client_key("192.168.1.5") == "192.168.1.5"
