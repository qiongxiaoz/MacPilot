"""A single paired, biometric-gated session to the local macOS Screen Sharing service."""
import asyncio
import base64
import secrets
import time

from aiohttp import WSMsgType
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec

import mac_session
from media import VIEW_TIMEOUT


class ScreenLogin:
    def __init__(self, host, ws, pub, signer):
        self.host, self.ws, self.pub, self.signer = host, ws, pub, signer
        self.epoch = host.lock_epoch
        self.phone = host.direct.active
        self.handed_off = False
        self.close_code = 1008
        self.sharing = False
        self.transition = None
        self.revoked = False
        self.preface = bytearray()

    def current(self):
        host = self.host
        return (not self.revoked and not self.ws.closed and self.phone is not None
                and host.direct.active is self.phone and self.phone.owner == self.pub
                and self.phone.bound() and host.auth.devices.login_key(self.pub) == self.signer
                and host.device in (None, self.pub) and host.codex_device in (None, self.pub)
                and host.files_device in (None, self.pub))

    def locked(self):
        return (not self.handed_off and self.transition is None and self.current()
                and self.host.direct.login_key(self.pub) == self.signer
                and self.host.lock_epoch == self.epoch)

    def awaiting_unlock(self):
        # The console can unlock before the menu app delivers screen-unlock.
        # Preserve only the authenticated socket and never admit a new one.
        if (not self.sharing or self.handed_off or not self.current()
                or self.host.lock_epoch not in (self.epoch, self.epoch+1)
                or self.host.lock_probe()):
            return False
        now = time.monotonic()
        if self.transition is None:
            self.transition = now
        return now-self.transition < 2

    async def authenticate(self):
        if not self.locked() or not await asyncio.to_thread(mac_session.sharing_enabled):
            return False
        nonce = secrets.token_hex(32)
        await self.ws.send_json(dict(type="unlockChallenge", nonce=nonce))
        answer = await self.ws.receive_json(timeout=45)
        if (not isinstance(answer, dict) or answer.keys() != {"type","signature"}
                or answer["type"] != "unlockProof" or not isinstance(answer["signature"], str)
                or len(answer["signature"]) > 100 or not self.locked()):
            return False
        key = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), self.signer)
        key.verify(base64.b64decode(answer["signature"], validate=True),
                   ("MacPilot/login/v1|"+nonce).encode("ascii"), ec.ECDSA(hashes.SHA256()))
        return self.locked()

    def account_auth(self, chunk):
        # Restrict the RFB negotiation to the same Apple account authentication
        # used by the offline viewer. Never accept classic VNC or guest login.
        if len(self.preface) < 13:
            self.preface.extend(chunk[:13-len(self.preface)])
            if not any(header.startswith(self.preface) for header in
                       (b"RFB 003.008\n\x1e", b"RFB 003.007\n\x1e")):
                raise ValueError("unsupported screen sharing authentication")

    async def run(self):
        async with asyncio.timeout(6):
            reader, writer = await asyncio.open_connection("127.0.0.1", 5900)
        try:
            if self.locked():
                await self.forward(reader, writer)
        finally:
            writer.close()
            async with asyncio.timeout(1):
                await writer.wait_closed()

    async def forward(self, reader, writer):
        # Bound memory to one requested read. A slow VNC socket must not block
        # the independent lock/revocation and heartbeat checks.
        ws = self.ws
        self.sharing = True
        pending = incoming = None
        seq = ack = 0
        start = acknowledged = time.monotonic()
        next_status = start
        next_wake = start
        layout = None
        wake_process = None
        try:
            while self.current():
                now = time.monotonic()
                locked = self.host.check_lock(force=True)
                if locked:
                    if self.handed_off:
                        self.close_code = 4001
                        return
                    if now-start > 300:
                        return
                    if not self.locked():
                        if self.awaiting_unlock():
                            await asyncio.sleep(.04)
                            continue
                        return
                elif self.host.lock_epoch != self.epoch+1:
                    return
                elif not self.handed_off:
                    # macOS has authenticated the user. Keep its socket alive
                    # during the HD session but retire login input permanently.
                    self.handed_off = True
                    # Give the display a chance to leave its blank state before
                    # the phone starts the HD capture. Recheck the lock first.
                    next_status = now + .3
                    if pending:
                        pending.cancel()
                        await asyncio.gather(pending, return_exceptions=True)
                        pending = None
                # Once HD takes over we only retain the read-only sharing socket.
                # A missing ACK is transport loss, never a new login attempt.
                if now-acknowledged > (VIEW_TIMEOUT if self.handed_off else 4):
                    if self.handed_off:
                        self.close_code = 4002
                    return
                if now >= next_status:
                    seq += 1
                    status = dict(type="desktop", sequence=seq, locked=locked)
                    if seq == 1:
                        status["wakeDisplay"] = True
                    if locked and seq % 3 == 1:
                        pixels = []
                        displays = mac_session.display_layout(self.host.args.display, backing=pixels)
                        if layout != (displays, pixels):
                            layout = displays, pixels
                            status.update(displays=displays, pixelDisplays=pixels)
                    await ws.send_json(status)
                    next_status = now + .8
                if not incoming:
                    incoming = asyncio.create_task(ws.receive())
                tasks = [incoming] if not pending else [incoming, pending]
                done, _ = await asyncio.wait(tasks, timeout=.15, return_when=asyncio.FIRST_COMPLETED)
                if not self.current():
                    return
                if pending in done:
                    data = pending.result()
                    pending = None
                    if not data:
                        return
                    if self.locked():
                        await ws.send_bytes(data)
                if incoming not in done:
                    continue
                msg = incoming.result()
                incoming = None
                if msg.type == WSMsgType.TEXT and msg.data == f"ack:{ack+1}" and ack < seq:
                    ack += 1
                    acknowledged = time.monotonic()
                elif msg.type == WSMsgType.TEXT and msg.data == "next" and pending is None:
                    if self.locked():
                        pending = asyncio.create_task(reader.read(65536))
                elif msg.type == WSMsgType.TEXT and msg.data == "wake-display":
                    # Explicit tap only. No keyboard or mouse events, no persistent
                    # power settings, and no arguments provided by the remote peer.
                    if (len(self.preface) == 13 and time.monotonic() >= next_wake
                            and (wake_process is None or wake_process.returncode is not None)
                            and self.locked()):
                        next_wake = time.monotonic() + 5
                        wake_process = await asyncio.create_subprocess_exec(
                            "/usr/bin/caffeinate", "-u", "-t", "5",
                            stdin=asyncio.subprocess.DEVNULL, stdout=asyncio.subprocess.DEVNULL,
                            stderr=asyncio.subprocess.DEVNULL)
                elif msg.type == WSMsgType.BINARY and 0 < len(msg.data) <= 65536:
                    if self.locked():
                        self.account_auth(msg.data)
                        writer.write(msg.data)
                        async with asyncio.timeout(1):
                            await writer.drain()
                else:
                    return
        finally:
            self.sharing = False
            if wake_process:
                if wake_process.returncode is None:
                    try:
                        wake_process.terminate()
                    except ProcessLookupError:
                        pass
                await wake_process.wait()
            tasks = [task for task in (incoming, pending) if task is not None]
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)


async def serve(host, ws, pub):
    signer = host.direct.login_key(pub) if host.direct else None
    if not signer or host.screen_login is not None or host.session is not None:
        await ws.close(code=1008)
        return ws
    login = host.screen_login = ScreenLogin(host, ws, pub, signer)
    try:
        if await login.authenticate():
            await login.run()
    except (OSError, ValueError, InvalidSignature, RecursionError, asyncio.IncompleteReadError):
        # Never log challenge responses, login payloads, or exception text.
        pass
    finally:
        host.screen_login = None
        await ws.close(code=login.close_code if login.handed_off and login.current() else 1008)
    return ws
