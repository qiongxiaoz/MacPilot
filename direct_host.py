"""Opt-in discovery for an existing MacPilot pairing. No network enrollment."""
import asyncio
import hashlib
import logging
from pathlib import Path
import re
import secrets
import subprocess
import statistics
import time
import sys
from types import SimpleNamespace

import aiohttp
import mac_session

from direct_stream import Multiplexer

# Share the independently exercised direct transport. The app bundle has these
# modules frozen, so never add an external import location on installed hosts.
if not getattr(sys, "frozen", False):
    sys.path.insert(0, str(Path(__file__).resolve().parent / "p2p-lab"))
from mac.lab import attempt, DEFAULTS
from mac.online import Link, validate_origin
from mac.trust import Device
from signaling.directory import MAX_CHANNELS, channel_tokens
from signaling.rendezvous import credentials


def wifi_interface():
    ports = subprocess.check_output(["/usr/sbin/networksetup", "-listallhardwareports"],
                                    text=True, timeout=4)
    match = re.search(r"Hardware Port: Wi-Fi\nDevice: (en\d+)", ports)
    if not match:
        raise ConnectionError("no physical Wi-Fi")
    return match[1]


class DirectoryLink(Link):
    def __init__(self, *args, status, **kwargs):
        super().__init__(*args, **kwargs)
        self.status = status

    async def _post(self, stage, rid, box=None):
        try:
            response = await super()._post(stage, rid, box)
        except (aiohttp.ClientError, OSError):
            self.status("error")
            raise
        if stage == "presence":
            self.status("online")
        return response


class DirectHost:
    """One explicit discovery grant per LAN identity, independent of the LAN pairing."""
    def __init__(self, host, emit, folder=None):
        # Reconciliation retires records absent from the pairing DB. Never
        # compare a custom --state-dir (e.g. smoke tests) to the user's grants.
        if folder is None:
            folder = host.args.state_dir / "Direct"
        self.host, self.emit, self.folder = host, emit, folder
        self.devices = host.auth.devices
        self.origin = self.last = None
        self.disabled = False
        self.mac = self.phone = None
        self.records = {}
        self.phones = {}
        self.active = None
        self.voice_tasks = set()
        self.login_changed = None

    def status(self, state, route=""):
        if self.last != (state, route):
            self.last = state, route
            self.emit("p2p", state=state, route=route)

    def report(self):
        if not self.origin:
            return
        states = [phone.state for phone in self.phones.values()]
        for name in ("connected", "online", "error"):
            for state in states:
                if state[0] == name:
                    self.status(*state)
                    return
        self.status("error" if len(self.records) != len(self.phones) else "waiting")

    def granted(self):
        return set(self.records)

    def remaining(self):
        return max(0, MAX_CHANNELS - sum(c is not None for c in self.records.values()))

    def path(self, pub, channel):
        # Legacy bindings keep their original name, key and phone token. The
        # additional component is an opaque routing ID, never a pairing secret.
        scope = hashlib.sha256(pub).hexdigest()
        return self.folder / (scope + ("." + channel if channel else "") + ".device")

    async def configure(self, origin):
        await self.stop()
        self.disabled = not origin
        try:
            if origin:
                validate_origin(origin)
                self.mac, self.phone = credentials(self.folder / "directory.auth")
                self.origin = origin
            else:
                self.status("off")
            await self.reconcile()
        except (OSError, ValueError, TypeError):
            await self.stop()
            self.status("error")

    async def reconcile(self):
        try:
            known = {hashlib.sha256(pub).hexdigest(): pub for pub in self.devices.public_keys()}
            records = {}
            if self.folder.is_symlink():
                raise PermissionError("unsafe discovery folder")
            for file in self.folder.glob("*.device"):
                match = re.fullmatch(r"([0-9a-f]{64})(?:\.([0-9a-f]{64}))?", file.stem)
                if not match:
                    continue
                pub = known.get(match[1])
                if pub is None:
                    # Revoke stored discovery keys even while P2P is switched off.
                    file.unlink(missing_ok=True)
                elif pub in records:
                    raise ValueError("ambiguous discovery grant")
                else:
                    records[pub] = match[2]
            self.records = records
            if not self.origin:
                return
            for pub, phone in list(self.phones.items()):
                if pub not in records or records[pub] != phone.channel:
                    await self.retire(pub)
            for pub, channel in records.items():
                if pub not in self.phones:
                    try:
                        self.activate(pub, channel)
                    except (ValueError, OSError):
                        # Keep the failed grant revocable. Never replace it
                        # silently or take unrelated phone sessions offline.
                        continue
            self.report()
        except (OSError, ValueError):
            await self.stop()
            self.status("error")

    def activate(self, pub, channel, *, create=False):
        mac, phone = channel_tokens(self.mac, channel) if channel else (self.mac, self.phone)
        device = Device(self.path(pub, channel), phone)
        if create:
            self.devices.set_login(pub, None)
            device.save(secrets.token_bytes(32))
        key = device.load()
        if not key:
            raise ValueError("missing discovery key")
        self.records[pub] = channel
        self.phones[pub] = _Phone(self, pub, channel, device, key, mac, phone)

    async def grant(self, pub):
        if (not self.origin or self.host.done.is_set() or self.host.check_lock(force=True)
                or not self.devices.known(pub)):
            return False
        if pub in self.records:
            return pub in self.phones and self.phones[pub].allowed()
        if not self.remaining():
            return False
        try:
            self.activate(pub, secrets.token_hex(32), create=True)
            self.report()
            return True
        except (OSError, ValueError):
            return False

    async def revoke(self, pub):
        if pub not in self.records:
            return False
        try:
            if self.folder.is_symlink():
                raise PermissionError("unsafe discovery folder")
            self.devices.set_login(pub, None)
            self.path(pub, self.records[pub]).unlink(missing_ok=True)
            del self.records[pub]
            return True
        except OSError:
            return False
        finally:
            # Close the affected transport even if persistence failed.
            await self.retire(pub)
            self.report()

    def login_mode(self):
        args = self.host.args
        return (bool(getattr(args, "lan", None)) and not self.host.tailnet
                and getattr(args, "direct_user", None) is None and not getattr(args, "tools_only", False))

    async def change_login(self, pub, digest):
        if pub not in self.records:
            return False
        phone = self.phones.get(pub)
        if digest is not None and (not self.login_mode() or not phone or not phone.allowed()):
            return False
        login = self.host.screen_login
        if digest is None and login and login.pub == pub:
            login.revoked = True
        return self.devices.set_login(pub, digest)

    def register_login(self, pub, signer):
        if (signer and self.login_mode() and pub in self.phones and self.phones[pub].allowed()
                and self.devices.offer_login_key(pub, signer) and self.login_changed):
            self.login_changed()

    def login_key(self, pub):
        phone = self.phones.get(pub)
        if (self.login_mode() and phone and phone.bound() and self.host.check_lock(force=True)
                and mac_session.login_locked()):
            return self.devices.login_key(pub)
        return None

    def profile(self, pub):
        # Called only after a successful TLS resume. Never export the Mac token.
        if not self.devices.known(pub) or self.host.check_lock(force=True):
            return None
        if not self.origin:
            return "" if self.disabled else None
        phone = self.phones.get(pub)
        if phone and phone.allowed():
            return "|".join(("device07", self.origin, phone.phone, phone.key.hex()))
        return ""

    async def retire(self, pub):
        phone = self.phones.pop(pub, None)
        if phone:
            phone.worker.cancel()
            await asyncio.gather(phone.worker, return_exceptions=True)

    async def stop(self):
        self.origin = self.mac = self.phone = None
        await asyncio.gather(*(self.retire(pub) for pub in list(self.phones)))

    def retain_voice(self, ws, task):
        phone = self.phones.get(ws.mux.pub)
        call = self.host.codex_call
        if (not phone or not call or not call.live.is_set() or call.link.finished or call.link.hung_up
                or not call.link.resume_key or self.host.codex_device != phone.owner
                or not self.host.codex_enabled or not phone.allowed()):
            return False
        if call.link.socket is ws or (call.link.waiting and call.ws is ws):
            # A retained call cannot outlive this authorization. Rejoining over
            # another transport transfers ownership to that authenticated socket.
            call.link.retained_allowed = phone.allowed
        elif call.ws is not ws:
            return False
        self.voice_tasks.add(task)

        def finished(done):
            self.voice_tasks.discard(done)
            if not done.cancelled():
                done.exception()

        task.add_done_callback(finished)
        return True


class _Phone:
    """A worker and its retained calls share exactly one grant lifetime."""
    def __init__(self, direct, pub, channel, device, key, mac, phone):
        self.direct, self.host = direct, direct.host
        self.owner, self.channel = pub, channel
        self.device, self.key = device, key
        self.mac, self.phone = mac, phone
        self.state = ("waiting", "")
        self.worker = asyncio.create_task(self.run())

    def status(self, state, route=""):
        self.state = state, route
        self.direct.report()

    def bound(self):
        return (self.direct.origin and self.direct.phones.get(self.owner) is self
                and not self.host.done.is_set()
                and self.direct.devices.known(self.owner) and self.device.authorized(self.key))

    def allowed(self):
        return self.bound() and not self.host.check_lock(force=True)

    def available(self):
        # Retained voice can outlive a failed transport. Reserve recovery for
        # its authenticated phone without deleting the other phones' grants.
        login = self.host.screen_login
        return (self.direct.active in (None, self)
                and self.host.codex_device in (None, self.owner)
                and self.host.device in (None, self.owner)
                and (self.allowed() or self.direct.login_key(self.owner) is not None
                     or (login is not None and login.phone is self and login.awaiting_unlock())))

    async def session(self, peer, route, quality):
        if self.direct.active is not self or not self.available():
            raise PermissionError("disabled")
        mux = Multiplexer(self.host, self.owner, peer, quality, retain_voice=self.direct.retain_voice)
        self.status("connected", route)
        started = time.monotonic()
        setup = started - self.requested

        async def report():
            while True:
                await asyncio.sleep(5)
                elapsed = time.monotonic() - started
                rtt = statistics.median(mux.rtt) if mux.rtt else quality.median
                jitter = statistics.mean(abs(b-a) for a,b in zip(mux.rtt, mux.rtt[1:])) if len(mux.rtt)>1 else quality.variation
                up, down = (n*8/elapsed/1e6 for n in (mux.sent, mux.received))
                stats = (f"{setup:.1f}s · RTT {rtt:.0f}±{jitter:.0f}ms · probe loss {quality.loss:.0%}"
                         f" · ↑{up:.2f} ↓{down:.2f} Mbps")
                self.direct.emit("p2p", state="connected", route=route, stats=stats)

        monitor = asyncio.create_task(report())
        try:
            await mux.run()
        finally:
            monitor.cancel()
            await asyncio.gather(monitor, return_exceptions=True)

    async def negotiate(self, link):
        rid, network = await link.wait_for_phone()
        if not self.available():
            return
        # No await between the final check and reservation. A simultaneous
        # authenticated join cannot start a second transport or steal focus.
        self.direct.active = self
        try:
            self.requested = time.monotonic()
            interface = await asyncio.to_thread(wifi_interface)
            args = SimpleNamespace(live=True, online=link, live_id=rid, network=network,
                                   interface=interface, tcp_so=True, routed_wifi=False,
                                   stun=DEFAULTS, public_tcp=False, tcp=False, seconds=4, mbps=4,
                                   direct_session=self.session, report=lambda *a, **kw: None)
            await attempt(args)
        finally:
            self.direct.active = None

    async def run(self):
        async with aiohttp.ClientSession(base_url=self.direct.origin, auto_decompress=False,
                                         cookie_jar=aiohttp.DummyCookieJar()) as client:
            while self.direct.origin and not self.host.done.is_set():
                if not self.available():
                    self.status("waiting")
                    await asyncio.sleep(.4)
                    continue
                link = DirectoryLink(client, self.mac, self.key, device=self.device,
                                     channel=self.channel, status=self.status)
                task = asyncio.create_task(self.negotiate(link))
                try:
                    while self.available() and not task.done():
                        await asyncio.wait([task], timeout=.3)
                    if task.done():
                        task.result()
                    self.status("waiting")
                except Exception as error:
                    # Isolate transport failures from the LAN listener and its permissions.
                    logging.warning("Direct path unavailable: %s", type(error).__name__)
                    self.status("error")
                    await asyncio.sleep(1)
                finally:
                    task.cancel()
                    await asyncio.gather(task, return_exceptions=True)
                    await link.offline()
