"""Foreground-only desktop host for one remembered Lab phone."""
import asyncio
import json
import re
import secrets
import sys
from contextlib import suppress

import aiohttp
from cryptography.exceptions import InvalidTag
from mac.enrollment import Challenge, seal, unseal
from signaling.directory import CHANNEL_HEADER, authorization


class Expired(ValueError):
    """Directory no longer holds the current invitation."""


class Link:
    def __init__(self, client, token, key, *, enrolling=False, device=None, channel=None):
        self.client = client
        self.token = token
        self.key = key
        self.channel = channel
        self.enrolling = enrolling
        self.device = device
        self.current = ""

    async def _post(self, stage, rid, box=None):
        body = {"id": rid}
        if box is not None:
            body["box"] = box
        headers = {"Authorization": authorization(self.token, stage, rid, box),
                   "Accept-Encoding": "identity"}
        if self.channel is not None:
            headers[CHANNEL_HEADER] = self.channel
        async with self.client.post("/v2/" + stage, headers=headers, json=body,
                                    allow_redirects=False, timeout=13) as reply:
            if reply.status == 204:
                return None
            if reply.status == 409:
                raise Expired()
            if reply.status == 429 or reply.status >= 500:
                raise ConnectionError("signaling busy")
            if reply.status != 200 or box is not None or reply.content_type != "application/json":
                raise ValueError("unexpected signaling response")
            buf = bytearray()
            async for chunk in reply.content.iter_chunked(8192):
                buf.extend(chunk)
                if len(buf) > 102400:
                    raise ValueError("oversize signaling response")
            msg = json.loads(buf)
            if (not isinstance(msg, dict) or msg.keys() != {"id", "box"}
                    or not isinstance(msg["id"], str) or not re.fullmatch("[a-f0-9]{40}", msg["id"])
                    or not isinstance(msg["box"], str)):
                raise ValueError("bad signaling response")
            return msg

    async def _wait(self, stage, rid):
        while True:
            try:
                msg = await self._post("wait/" + stage, rid)
                if msg:
                    return msg
                await asyncio.sleep(.08)
            except (aiohttp.ClientError, OSError):
                await asyncio.sleep(1)

    async def offline(self):
        if self.current:
            try:
                async with asyncio.timeout(2):
                    await self._post("offline", self.current)
            except (OSError, ValueError, aiohttp.ClientError):
                pass  # The online lease will also expire if the server is unreachable.

    async def wait_for_phone(self, timeout=None):
        challenge = Challenge(self.key, enrolling=self.enrolling)
        async with asyncio.timeout(timeout):
            while True:
                self.current = challenge.id
                try:
                    await self._post("presence", challenge.id, challenge.presence)
                    msg = await self._post("wait/join", challenge.id)
                except Expired:
                    challenge = Challenge(self.key, enrolling=self.enrolling)
                    continue
                except (aiohttp.ClientError, OSError):
                    await asyncio.sleep(1)
                    continue
                if not msg:
                    await asyncio.sleep(.08)
                    continue
                if msg["id"] != challenge.id:
                    raise ValueError("wrong join")
                network, self.key = challenge.accept(msg["box"])
                return challenge.id, network

    def confirm(self):
        if self.enrolling:
            self.device.save(self.key)
            self.enrolling = False
            print("Paired phone saved", flush=True)
        if self.device and not self.device.authorized(self.key):
            raise PermissionError("pairing revoked")

    async def exchange(self, rid, config):
        if rid != self.current or not rid:
            raise ValueError("no active request")
        box = seal(self.key, rid, "offer", config)
        async with asyncio.timeout(30):
            while True:
                try:
                    await self._post("offer", rid, box)
                    break
                except (aiohttp.ClientError, OSError):
                    await asyncio.sleep(1)
            reply = await self._wait("answer", rid)
            if reply["id"] != rid:
                raise ValueError("wrong answer")
            try:
                return unseal(self.key, rid, "answer", reply["box"])
            except InvalidTag:
                raise ValueError("unauthenticated answer") from None


def validate_origin(origin):
    if len(origin) > 260 or not re.fullmatch(
            r"https://(?:[a-z0-9][a-z0-9-]{0,62}\.)+[a-z]{2,63}", origin):
        raise ValueError("use a bare HTTPS hostname on port 443")


def invitation(origin, phone, key):
    validate_origin(origin)
    return "|".join(("lab07", origin, phone, key.hex()))


async def first_join(link, qr):
    # The QR is sent via stdin and closed before starting any screen capture.
    window = await asyncio.create_subprocess_exec(
        sys.executable, "-m", "mac.qr", stdin=asyncio.subprocess.PIPE)
    try:
        window.stdin.write(qr.encode("ascii") + b"\n")
        await window.stdin.drain()
        print("Scan the local QR, then tap Connect", flush=True)
        waiting = asyncio.create_task(link.wait_for_phone(300))
        closed = asyncio.create_task(window.wait())
        try:
            await asyncio.wait([waiting, closed], return_when=asyncio.FIRST_COMPLETED)
            if closed.done():
                raise PermissionError("pairing cancelled")
            return waiting.result()
        finally:
            waiting.cancel()
            closed.cancel()
            await asyncio.gather(waiting, closed, return_exceptions=True)
    finally:
        if window.returncode is None:
            with suppress(ProcessLookupError):
                window.terminate()
        await window.wait()


async def serve(args, attempt, client, mac, phone, device, *, locked):
    """Accept successive authenticated joins. Only the phone retries on a lost link."""
    from mac.live import EndSession
    from aiortc.exceptions import InvalidStateError

    # Never turn a removed/changed record into an implicit new enrollment.
    saved = device.load()
    while True:
        if saved and not device.authorized(saved):
            print("Device revoked", flush=True)
            return
        if locked():
            if not saved:
                raise PermissionError("unlock the Mac to pair")
            await asyncio.sleep(1)
            continue
        link = Link(client, mac, saved or secrets.token_bytes(32), enrolling=saved is None,
                    device=device)
        args.online = link

        async def one():
            if link.enrolling:
                qr = invitation(args.signal, phone, link.key)
                args.live_id, args.network = await first_join(link, qr)
            else:
                print("Waiting for paired phone", flush=True)
                args.live_id, args.network = await link.wait_for_phone()
            if locked() or (not link.enrolling and not device.authorized(link.key)):
                raise EndSession()
            print("Authenticated phone request", args.network, flush=True)
            await attempt(args)

        task = asyncio.create_task(one())
        try:
            while not task.done():
                await asyncio.wait([task], timeout=.4)
                if not link.enrolling and not device.authorized(link.key):
                    print("Device revoked", flush=True)
                    return
                if locked():
                    break
            if task.done():
                task.result()
        except EndSession:
            pass
        except (OSError, ValueError, InvalidStateError) as error:
            if link.enrolling:
                raise
            print("Session unavailable", type(error).__name__, "relay disabled", flush=True)
            await asyncio.sleep(1)
        finally:
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)
            args.live_id = ""
            await link.offline()
        if link.enrolling:
            raise PermissionError("pairing not completed")
        saved = link.key


async def online_desktop(args, attempt):
    from mac.live import is_locked
    from mac.trust import Device, HOME
    from signaling.rendezvous import credentials

    try:
        mac, phone = credentials(args.credentials)
        device = Device(args.device or HOME / "paired.device", phone)
        validate_origin(args.signal)
        async with aiohttp.ClientSession(base_url=args.signal, auto_decompress=False,
                                         cookie_jar=aiohttp.DummyCookieJar()) as client:
            await serve(args, attempt, client, mac, phone, device, locked=is_locked)
            return 0
    except (OSError, ValueError, aiohttp.ClientError) as exc:
        print("Online session unavailable", type(exc).__name__, "relay disabled", flush=True)
        return 1
