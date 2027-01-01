"""Authenticated rendezvous for one Mac and its independently paired phones."""
import argparse
import asyncio
from collections import Counter, OrderedDict
import hmac
import json
import re
import secrets
import time

from aiohttp import web

from signaling.rendezvous import credentials, provision


CHANNEL_HEADER = "X-MacPilot-Channel"
MAX_CHANNELS = 8  # Additional phones, separate from the original pairing.


def channel_tokens(mac, channel):
    """Per-phone Mac and Android credentials. Never send the master key to a phone."""
    if not isinstance(channel, str) or not re.fullmatch("[0-9a-f]{64}", channel):
        raise ValueError("invalid discovery channel")
    key = bytes.fromhex(mac)
    context = b"MacPilot/v2/" + bytes.fromhex(channel)
    return (hmac.digest(key, context + b"/mac", "sha256").hex(),
            hmac.digest(key, context + b"/phone", "sha256").hex())


def _digest(token, stage, rid, box, stamp, nonce):
    data = f"lab07:{stage}:{rid}:{box or ''}:{stamp}:{nonce}".encode("ascii")
    return hmac.digest(bytes.fromhex(token), data, "sha256").hex()


def authorization(token, stage, rid, box=None):
    stamp, nonce = int(time.time()), secrets.token_hex(16)
    return f"Lab07 {stamp}:{nonce}:" + _digest(token, stage, rid, box, stamp, nonce)


_PREVIOUS = {"join": "presence", "offer": "join", "answer": "offer"}


def _unique_fields(items):
    values = dict(items)
    if len(values) != len(items):
        raise ValueError("duplicate field")
    return values


def _valid_box(stage, box):
    if not isinstance(box, str) or not re.fullmatch("[0-9a-f]+", box):
        return False
    if stage == "presence":
        return len(box) in (66, 430)
    if stage == "join":
        return len(box) in (64, 72, 430, 438)
    return 128 <= len(box) <= 98360 and len(box) % 2 == 0


class _Directory:
    def __init__(self, clock, wait, retired, channel=None, release=None):
        self.clock = clock
        self.wait = wait
        self.waiters = {}
        self.messages = {}
        self.channel = channel
        self.retired = retired
        self.release = release
        self.offline = None
        self.timer = None

    def clear(self):
        for event in self.waiters.values():
            event.set()
        if self.timer:
            self.timer.cancel()
            self.timer = None
        if self.messages:
            self.retired[self.channel, self.messages["presence"]["id"]] = None
            if len(self.retired) > 4096:
                self.retired.popitem(last=False)
            self.messages.clear()

    def close(self):
        self.clear()
        if self.release:
            self.release(self.channel)

    def expire(self):
        if self.messages and self.clock() >= self.deadline:
            self.close()

    def lease(self, seconds):
        if self.timer:
            self.timer.cancel()
        self.deadline = self.clock() + seconds
        self.timer = asyncio.get_running_loop().call_later(seconds, self.expire)

    def publish(self, msg):
        rid = msg["id"]
        if (self.channel, rid) in self.retired:
            raise web.HTTPConflict()
        if self.messages and self.messages["presence"]["id"] == rid:
            if self.messages["presence"] != msg:
                raise web.HTTPConflict()
        else:
            self.clear()
            self.offline = None
            self.messages["presence"] = msg
        if "join" not in self.messages:
            self.lease(20)

    def require_current(self, rid):
        self.expire()
        if not self.messages or rid != self.messages["presence"]["id"]:
            raise web.HTTPConflict()

    async def read(self, stage, rid):
        if stage not in self.messages and self.wait:
            if stage in self.waiters:
                raise web.HTTPTooManyRequests()
            event = self.waiters[stage] = asyncio.Event()
            try:
                await asyncio.wait_for(event.wait(), self.wait)
            except TimeoutError:
                pass
            finally:
                del self.waiters[stage]
            self.require_current(rid)
        return self.messages.get(stage)

    async def exchange(self, stage, msg):
        if stage == "discover":
            return None if "join" in self.messages else self.messages.get("presence")
        if stage == "presence":
            self.publish(msg)
            return
        if stage == "offline" and msg["id"] == self.offline:
            return
        self.require_current(msg["id"])
        if stage == "offline":
            self.close()
            self.offline = msg["id"]
            return
        if stage.startswith("wait/"):
            return await self.read(stage[5:], msg["id"])
        if self.messages.get(stage) == msg:
            return
        if stage in self.messages or _PREVIOUS[stage] not in self.messages:
            raise web.HTTPConflict()
        self.messages[stage] = msg
        if stage in self.waiters:
            self.waiters[stage].set()
        if stage == "join":
            self.lease(45)


class _Replays:
    """Bound replay memory without letting a single phone exhaust another's quota."""

    def __init__(self):
        self.used = OrderedDict()
        self.counts = Counter()

    def accept(self, signer, nonce, now):
        while self.used and next(iter(self.used.values())) <= now:
            (owner, _), _ = self.used.popitem(last=False)
            self.counts[owner] -= 1
            if not self.counts[owner]:
                del self.counts[owner]
        if (signer, nonce) in self.used:
            raise web.HTTPForbidden()
        # One Mac, the original phone and up to MAX_CHANNELS additional phones.
        if self.counts[signer] >= 4096 or len(self.used) >= (2 + MAX_CHANNELS) * 4096:
            raise web.HTTPTooManyRequests()
        # A timestamp can first arrive 120s early and still be valid 120s late.
        self.used[signer, nonce] = now + 241
        self.counts[signer] += 1


def service(mac, phone, *, wait=6, clock=time.monotonic):
    mac_ops = ("presence", "offline", "offer", "wait/join", "wait/answer")
    phone_ops = ("discover", "join", "answer", "wait/offer")
    # Dropping an expired channel must not erase its replay or invitation history.
    retired = OrderedDict()
    channels = {None: (phone, _Directory(clock, wait, retired))}
    replays = _Replays()

    async def exchange(request):
        stage = request.match_info["stage"]
        header = request.headers.get("Authorization", "")
        match = re.fullmatch(r"Lab07 ([0-9]{10}):([0-9a-f]{32}):([0-9a-f]{64})", header)
        if not match or len(request.headers.getall("Authorization")) != 1:
            raise web.HTTPForbidden()
        if request.content_type != "application/json" or request.headers.get("Content-Encoding"):
            raise web.HTTPBadRequest()
        try:
            msg = json.loads((await request.read()).decode("utf-8"), object_pairs_hook=_unique_fields)
        except (ValueError, RecursionError):
            raise web.HTTPBadRequest() from None
        has_box = stage == "presence" or stage in _PREVIOUS
        fields = {"id", "box"} if has_box else {"id"}
        if not isinstance(msg, dict) or msg.keys() != fields:
            raise web.HTTPBadRequest()
        rid, box = msg["id"], msg.get("box")
        if not isinstance(rid, str) or not re.fullmatch("" if stage == "discover" else "[0-9a-f]{40}", rid):
            raise web.HTTPBadRequest()
        if has_box and not _valid_box(stage, box):
            raise web.HTTPBadRequest()
        stamp, nonce, digest = match.groups()
        if abs(int(time.time()) - int(stamp)) > 120:
            raise web.HTTPForbidden()

        def matches(token):
            return hmac.compare_digest(digest, _digest(token, stage, rid, box, stamp, nonce))

        for _, directory in list(channels.values()):
            directory.expire()

        channel = request.headers.get(CHANNEL_HEADER)
        if stage in mac_ops:
            if channel is not None:
                if len(request.headers.getall(CHANNEL_HEADER)) != 1:
                    raise web.HTTPForbidden()
                try:
                    sender, recipient = channel_tokens(mac, channel)
                except ValueError:
                    raise web.HTTPForbidden() from None
            else:
                sender, recipient = mac, phone
            if not matches(sender):
                raise web.HTTPForbidden()
        else:
            # Android 0.7.1 sends no channel identifier. Check every phone signature
            # before choosing a directory. A request ID is not a routing credential.
            if channel is not None:
                raise web.HTTPForbidden()
            owners = [c for c, (token, _) in channels.items() if matches(token)]
            if len(owners) != 1:
                raise web.HTTPForbidden()
            channel = owners[0]
        replays.accept("mac" if stage in mac_ops else channel, nonce, clock())
        if channel not in channels:
            if stage != "presence":
                raise web.HTTPConflict()
            if len(channels) - 1 >= MAX_CHANNELS:
                raise web.HTTPTooManyRequests()
            directory = _Directory(clock, wait, retired, channel, channels.pop)
            directory.publish(msg)
            channels[channel] = (recipient, directory)
            return web.Response(status=204)
        reply = await channels[channel][1].exchange(stage, msg)
        if reply:
            return web.json_response(reply, headers={"Cache-Control": "no-store"})
        return web.Response(status=204)

    app = web.Application(client_max_size=102400, handler_args={"auto_decompress": False})
    app.router.add_post("/v2/{stage:" + "|".join(mac_ops + phone_ops) + "}", exchange)

    async def shutdown(_):
        for _, directory in channels.values():
            directory.clear()

    app.on_shutdown.append(shutdown)
    return app


if __name__ == "__main__":
    cli = argparse.ArgumentParser()
    cli.add_argument("--credentials", required=True)
    cli.add_argument("--init", action="store_true", help="create a new private token file and exit")
    cli.add_argument("--port", type=int, default=8796)
    args = cli.parse_args()
    if args.init:
        provision(args.credentials)
    else:
        web.run_app(service(*credentials(args.credentials)), host="127.0.0.1", port=args.port,
                    access_log=None, shutdown_timeout=2)
