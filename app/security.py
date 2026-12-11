"""Who may talk to the server.

Local mode (no WIZSYNC_PIN): only this machine. Requests must name a loopback Host, which also stops DNS
rebinding, where a web page on another site points its own hostname at 127.0.0.1 to reach this server.

LAN mode (WIZSYNC_PIN set, e.g. the Pi sync box): any device on the network, after entering the PIN once.
The browser then holds an HttpOnly cookie derived from the PIN.

In both modes, a browser request that carries an Origin header must come from this same server, so another
site open in the same browser cannot drive the bulbs or read the config (CSRF, cross-site WebSocket).
"""
import asyncio
import hashlib
import hmac
import ipaddress
import json
import os
import secrets
import time
from http.cookies import SimpleCookie

COOKIE = "wizsync_auth"
LOOPBACK = {"localhost", "127.0.0.1", "[::1]", "::1"}
MAX_FAILS, LOCK_SECONDS = 5, 60  # per client address; each further lockout doubles, up to a day
GLOBAL_FAILS, GLOBAL_WINDOW = 30, 600  # across all clients: past this, logins are slowed, never refused
GLOBAL_DELAY = 2.0  # seconds per login attempt, one at a time, while the box is under a spread-out guessing attack
OPEN_PATHS = {"/api/login", "/manifest.webmanifest", "/sw.js"}  # needed before the PIN is known


def _host_name(host: str) -> str:
    host = host.strip().lower()
    if host.startswith("["):
        return host[: host.find("]") + 1]
    return host.rsplit(":", 1)[0] if host.count(":") == 1 else host


def _client_key(addr: str) -> str:
    """Bucket for rate limiting: the IPv4 address, or the /64 for IPv6 (one device can hold a whole /64).
    Parsed, so differently written forms of one address land in one bucket."""
    try:
        ip = ipaddress.ip_address(addr.split("%")[0])
    except ValueError:
        return addr
    if ip.version == 6 and ip.ipv4_mapped:
        return str(ip.ipv4_mapped)
    if ip.version == 6:
        return str(ipaddress.ip_network(f"{ip}/64", strict=False))
    return str(ip)


class Guard:
    def __init__(self, app, pin: str | None = None):
        self.app = app
        self.pin = (pin if pin is not None else os.environ.get("WIZSYNC_PIN", "")).strip()
        self._secret = secrets.token_bytes(32)  # new every start: cookies end when the server restarts
        self._fails: dict[str, list[float]] = {}   # client address -> recent wrong PINs
        self._locked: dict[str, tuple[float, float]] = {}  # client address -> (until, last lock length)
        self._all_fails: list[float] = []
        self._slow = asyncio.Lock()
        self._waiting: set[str] = set()

    def token(self) -> str:
        return hmac.new(self._secret, self.pin.encode(), hashlib.sha256).hexdigest()

    async def __call__(self, scope, receive, send):
        if scope["type"] not in ("http", "websocket"):
            return await self.app(scope, receive, send)
        headers = {k.decode("latin-1").lower(): v.decode("latin-1") for k, v in scope.get("headers", [])}
        host = headers.get("host", "")
        if not self.pin and _host_name(host) not in LOOPBACK:
            return await self._deny(scope, send, 403, "This server only answers on this computer (set WIZSYNC_PIN for LAN use)")
        origin = headers.get("origin")
        if origin and origin not in (f"http://{host}", f"https://{host}"):
            return await self._deny(scope, send, 403, "Cross-site request refused")
        path = scope.get("path", "")
        if self.pin and path == "/api/login" and scope["type"] == "http":
            return await self._login(scope, receive, send)
        if self.pin and path not in OPEN_PATHS and not path.startswith("/static/") and path != "/":
            cookie = SimpleCookie(headers.get("cookie", ""))
            got = cookie[COOKIE].value if COOKIE in cookie else ""
            if not hmac.compare_digest(got, self.token()):
                return await self._deny(scope, send, 401, "PIN required")
        return await self.app(scope, receive, send)

    async def _login(self, scope, receive, send):
        who = _client_key((scope.get("client") or ("?",))[0])
        body = b""
        while True:
            msg = await receive()
            body += msg.get("body", b"")
            if not msg.get("more_body") or len(body) > 4096:
                break
        now = time.monotonic()
        self._prune(now)
        until, _ = self._locked.get(who, (0.0, 0.0))
        if now < until:  # checked before queueing, so a locked address cannot fill the queue
            return await self._json(send, 429, {"detail": f"Too many wrong PINs, wait {int(until - now) + 1} s"})
        if len(self._all_fails) >= GLOBAL_FAILS:
            # many addresses guessing at once: serialise and slow every attempt instead of refusing, so the right
            # PIN still gets in, while guessing drops to about 1,800 tries an hour however many addresses are used
            # Deliberate trade-off: the queue is FIFO and unbounded in time, so a correct PIN is slowed but never
            # refused. Its length is bounded by one waiter per address (a /64 for IPv6), i.e. by the addresses an
            # attacker on the LAN can hold, each costing an open connection.
            if who in self._waiting:  # one queued attempt per address, so no one address can crowd others out
                return await self._json(send, 429, {"detail": "One login at a time, please"})
            self._waiting.add(who)
            try:
                async with self._slow:
                    await asyncio.sleep(GLOBAL_DELAY)
            finally:
                self._waiting.discard(who)
            now = time.monotonic()
            until, _ = self._locked.get(who, (0.0, 0.0))
            if now < until:  # the address may have been locked while it waited
                return await self._json(send, 429, {"detail": f"Too many wrong PINs, wait {int(until - now) + 1} s"})
        try:
            pin = str(json.loads(body or b"{}").get("pin", ""))
        except (ValueError, AttributeError):
            pin = ""
        if not hmac.compare_digest(pin.strip().encode(), self.pin.encode()):
            self._all_fails.append(now)
            fails = [t for t in self._fails.get(who, []) if now - t < LOCK_SECONDS] + [now]
            self._fails[who] = fails
            if len(fails) >= MAX_FAILS:
                last = self._locked.get(who, (0.0, 0.0))[1]
                length = min(86400.0, last * 2 if last else float(LOCK_SECONDS))
                self._locked[who] = (now + length, length)
                self._fails[who] = []
            return await self._json(send, 403, {"detail": "Wrong PIN"})
        self._fails.pop(who, None)
        self._locked.pop(who, None)
        cookie = f"{COOKIE}={self.token()}; Path=/; HttpOnly; SameSite=Strict; Max-Age=31536000"
        return await self._json(send, 200, {"ok": True}, [(b"set-cookie", cookie.encode())])

    def _prune(self, now: float):
        self._all_fails = [t for t in self._all_fails if now - t < GLOBAL_WINDOW]
        self._fails = {k: v for k, v in self._fails.items() if v and now - v[-1] < LOCK_SECONDS}
        # a lock is forgotten a day after it ends, so the doubling resets for well-behaved clients
        self._locked = {k: v for k, v in self._locked.items() if now < v[0] + 86400}

    async def _deny(self, scope, send, status, detail):
        if scope["type"] == "websocket":
            return await send({"type": "websocket.close", "code": 4000 + status})
        return await self._json(send, status, {"detail": detail})

    @staticmethod
    async def _json(send, status, payload, extra=()):
        body = json.dumps(payload).encode()
        await send({"type": "http.response.start", "status": status,
                    "headers": [(b"content-type", b"application/json"), (b"content-length", str(len(body)).encode()), *extra]})
        await send({"type": "http.response.body", "body": body})
