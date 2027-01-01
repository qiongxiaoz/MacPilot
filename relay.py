"""One paired viewer at a time. No public relay or retained media."""
import argparse
import asyncio
import json
import logging
import os
from pathlib import Path
import signal
import shutil
import ssl
import sys
import struct
import time
import urllib.parse

from aiohttp import web
from pairing import Devices, Auth, HOME
from private_network import NetworkIssue, direct_address, same_user, serve_domain, tailnet_ip
import mac_session
import screen_login
import fileshare
import codex_voice
import qrcode

from duplex_audio import DuplexAudio
from desktop_text import DesktopText
from media import BH, MIC, CAPTURE, VIEW_TIMEOUT, Screen, Voice, output_device


class Session:
    def __init__(self, screen, voice):
        self.video, self.voice = screen, voice
        self.duplex = None
        self.desktop_text = None
        self.finished = asyncio.Event()
        self.last_crop = 0.
        self.pilot = None
        self.pilot_seq = 0
        self.pilot_times = {}
        self.skydive = None
        self.click = None
        self.last_click_beacon = 0
        self.pointer = None
        self.space = None
        self.last_space = 0.
        self.last_space_beacon = 0
        self.drag_point = None
        self.drag_until = 0.
        self.last_motion = 0.
        self.last_pointer_beacon = 0
        self.lock_check = None
        self.lock_notice = None
        self.login_notice = False
        self.tailnet_ip = None
        self.last_action = 0.
        self.last_action_beacon = 0
        self.started = self.pong = time.monotonic()
        self.last_pong_beacon = 0
        self.timed_out = False

    @property
    def duplex_active(self):
        return bool(self.duplex and self.duplex.ready and self.duplex.live())

    @property
    def voice_blocks_input(self):
        return bool(self.voice.id and not self.duplex_active)

    def invalidate_text(self):
        if self.desktop_text:
            self.desktop_text.invalidate()

    def cancel_drag(self):
        # Release at the last accepted position, never at unverified coordinates.
        point, self.drag_point = self.drag_point, None
        if point is not None and self.pointer:
            self.pointer("cancel", *point)

    def expire_drag(self, now):
        if self.drag_point is not None and now >= self.drag_until:
            self.cancel_drag()

    def handle_pointer(self, message, beacon):
        now = time.monotonic()
        self.expire_drag(now)
        legacy = message["type"] == "click"
        action = "click" if legacy else message.get("action")
        # Even a rejected second tap must not probe the previous target.
        self.invalidate_text()
        if action == "cancel":
            self.cancel_drag()
            return
        if action not in ("move", "click", "down", "drag", "up", "scroll"):
            return
        if action == "scroll":
            dy = message.get("dy")
            if type(dy) not in (int, float) or not 0 < abs(dy) <= .25:
                return
        x, y = message.get("x"), message.get("y")
        if (not (self.click if legacy else self.pointer) or not self.video.frames or not self.acked
                or self.voice_blocks_input or now - self.last_crop < .30
                or not self.voice.fresh(beacon) or beacon < self.last_pointer_beacon
                or not all(type(n) in (int, float) and 0 <= n <= 1 for n in (x, y))):
            if action == "up":
                self.cancel_drag()
            return
        if (self.drag_point is not None) != (action in ("drag", "up")):
            return
        # Movement may share the latest heartbeat, but a replay cannot press twice.
        if action in ("click", "down"):
            if beacon <= self.last_click_beacon:
                return
            self.last_click_beacon = beacon
        if action in ("move", "drag", "scroll"):
            if now - self.last_motion < .01:
                return
            self.last_motion = now
        self.last_pointer_beacon = beacon
        if action == "click" and self.desktop_text:
            self.desktop_text.click_until = now + .8
        cx, cy, zoom = self.video.rect
        point = (cx + (x - .5)/zoom, cy + (y - .5)/zoom)
        if action in ("down", "drag"):
            self.drag_point = point
            self.drag_until = now + .55
        elif action == "up":
            self.drag_point = None
        if legacy:
            self.click(*point)
        elif action == "scroll":
            # The phone measures travel as a fraction of the streamed frame.
            self.pointer(action, *point, dy / zoom)
        else:
            self.pointer(action, *point)

    def end(self):
        self.finished.set()
        self.invalidate_text()
        self.cancel_drag()
        if self.duplex:
            self.duplex.stop()
        self.voice.mute()

    def receive(self, raw):
        if not isinstance(raw,str) or len(raw)>128*1024 or self.finished.is_set():
            return
        if self.lock_check and self.lock_check():
            self.cancel_drag()
            return
        try:
            m = json.loads(raw)
        except (ValueError,RecursionError):
            return
        if not isinstance(m,dict):
            return
        kind, press, beacon = m.get("type"),m.get("press"),m.get("beacon")
        if (len(raw)>256 and (kind!="pilot" or m.get("action")!="writeClip")
                and not (kind=="desktopText" and len(raw)<=4096)):
            return
        if self.video is None and kind not in ("pilot", "close", "pong"):
            return
        if kind == "close":
            self.end()
        elif kind == "pong" and self.voice.recent(beacon) and beacon > self.last_pong_beacon:
            # Delayed video may still be making progress. Voice.keep independently
            # enforces the much shorter microphone lease.
            self.last_pong_beacon = beacon
            self.pong = time.monotonic()
            if not self.duplex or not self.duplex.press or self.duplex.video_fresh():
                self.voice.keep(press,beacon)
        elif kind == "down":
            requested = m.get("duplex", False)
            if type(requested) is not bool:
                return
            allowed = not requested or (self.duplex and not self.duplex.task and self.duplex.available())
            grace = m.get("voiceGrace") is True
            if (allowed and grace and not self.voice.id and self.voice.mode != "off"
                    and type(press) is int and self.voice.highest_press < press <= 0xffffffff
                    and self.voice.recent(beacon) and not self.voice.fresh(beacon)):
                # Retry only after a fresh tick, without ever granting the stale press.
                self.send(type="gate",press=0,denied=press,stale=True)
                return
            accepted = allowed and self.voice.begin(press,beacon, recoverable=grace)
            if accepted:
                self.invalidate_text()
                self.cancel_drag()
                if requested:
                    self.duplex.start()
            elif requested and type(press) is int and 0 < press <= 0xffffffff:
                self.send(type="duplex", press=press, state="unavailable")
            self.send(type="gate",press=self.voice.id if accepted else 0,denied=0 if accepted else press)
        elif kind == "up" and type(press) is int and 0 < press <= 0xffffffff:
            # A release also cancels an ungranted retry after a stale heartbeat.
            self.voice.highest_press = max(press, self.voice.highest_press)
            if press != self.voice.id:
                return
            if self.duplex and self.duplex.press:
                self.duplex.stop()
            else:
                self.voice.mute()
                self.send(type="gate",press=0)
        elif kind == "pilot" and self.pilot:
            self.invalidate_text()
            self.pilot(self, m)
        elif kind == "desktopText" and self.desktop_text:
            self.desktop_text.request(m)
        elif kind == "skydive" and self.skydive and self.video.frames:
            action = m.get("action")
            if action not in ("open", "listen", "end", "shortcut"):
                return
            now = time.monotonic()
            if not self.voice.fresh(beacon) or beacon <= self.last_action_beacon or now-self.last_action < .65:
                self.send(type="skydive", action=action, ok=False, message="请求已过期或过于频繁，请稍后再试。")
                return
            self.last_action, self.last_action_beacon = now, beacon
            self.invalidate_text()
            self.skydive(self,action)
        elif kind == "space" and self.space:
            direction = m.get("direction")
            now = time.monotonic()
            if (direction not in ("left", "right") or not self.video.frames or not self.acked
                    or self.voice_blocks_input or self.drag_point is not None or self.video.rect[2] != 1
                    or now - self.last_crop < .30 or now - self.last_space < .50
                    or not self.voice.fresh(beacon) or beacon <= self.last_space_beacon):
                return
            self.last_space, self.last_space_beacon = now, beacon
            self.invalidate_text()
            self.space(self, direction)
        elif kind in ("click", "pointer"):
            self.handle_pointer(m, beacon)
        elif kind == "view" and time.monotonic()-self.last_crop >= .08:
            self.invalidate_text()
            self.cancel_drag()
            self.video.crop(m.get("x"),m.get("y"),m.get("zoom"))
            self.last_crop = time.monotonic()
            self.send(type="view",rect=self.video.rect)
        elif kind == "key" and time.monotonic()-self.video.last_key > .25:
            self.video.command("key")

    def voice_timed_out(self):
        return bool(self.voice.id and self.voice.recoverable and (
            self.voice.clock() >= self.voice.expires or
            (self.duplex and self.duplex.press and time.monotonic()-self.last_ack >= VIEW_TIMEOUT)))

    def timeout(self):
        self.timed_out = True
        self.end()

    async def monitor(self):
        try:
            while not self.finished.is_set():
                now = time.monotonic()
                if self.lock_check and self.lock_check():
                    break
                video_gap = self.video_gap(now)
                if now-self.pong >= VIEW_TIMEOUT or video_gap >= VIEW_TIMEOUT or self.voice_timed_out():
                    self.timed_out = True
                    break
                self.expire_drag(now)
                if self.voice.recoverable and self.duplex and self.duplex.press and not self.duplex.video_fresh():
                    self.voice.pause()
                b = self.voice.tick()
                if self.duplex and self.duplex.press and not self.duplex.live():
                    self.duplex.stop()
                self.send(type="tick",beacon=b,mode=("blackhole" if self.voice.mode=="mobile" else self.voice.mode),press=self.voice.id,
                          videoPaused=video_gap >= 1, videoReady=bool(self.acked),
                          voiceGrace=True, voicePaused=self.voice.paused, ackBeacon=self.voice.ack_beacon,
                          peak=self.voice.peak,count=self.voice.packets,
                          duplex=bool(self.duplex and self.duplex.available()),
                          desktopText=bool(self.desktop_text and self.desktop_text.tick()),
                          skydive=bool(self.skydive), mic=self.voice.mode, clicks=bool(self.click),
                          pointer=bool(self.pointer), scroll=bool(self.pointer), spaces=bool(self.space))
                self.voice.peak = 0
                await asyncio.sleep(.12)
        except Exception as exc:
            logging.error("Device/transport stopped: %s", type(exc).__name__)
        finally:
            self.end()

    async def close(self):
        self.end()
        if self.duplex and self.duplex.task:
            await asyncio.gather(self.duplex.task, return_exceptions=True)
        self.voice.close()
        if self.video is not None:
            await self.video.close()


class SocketSession(Session):
    """Native H.264 path with bounded outstanding frames."""

    def __init__(self, screen, voice, ws):
        super().__init__(screen,voice)
        self.ws = ws
        self.outbox = asyncio.Queue(maxsize=16)
        self.sequence = self.acked = 0
        self.last_ack = self.pending_since = 0.
        self.keysince = 0.0

    def video_gap(self, now):
        # A still desktop may have nothing to send. Only time an outstanding
        # frame after the decoder has successfully acknowledged its first one.
        if not self.acked or self.acked >= self.sequence:
            return 0.
        return now - max(self.last_ack, self.pending_since)

    def send(self, **payload):
        if payload.get("type")=="tick" and not self.outbox.empty():
            # The next heartbeat will carry current state. A blocked TCP writer
            # must not accumulate a queue of stale ticks and evict the viewer.
            return
        if self.outbox.full():
            self.timeout()
        else:
            self.outbox.put_nowait(json.dumps(payload,separators=(",",":")))

    async def send_loop(self):
        while not self.finished.is_set():
            payload = await self.outbox.get()
            try:
                await self.ws.send_str(payload)
            finally:
                self.outbox.task_done()

    async def frames(self):
        recovery = False
        while not self.finished.is_set():
            packet = await self.video.recv()
            if self.finished.is_set() or (self.lock_check and self.lock_check()):
                break
            # Bound in-flight frames on TCP. After skipping a predicted frame,
            # resume only at a fresh IDR, without replaying stale content.
            if self.sequence - self.acked >= 4:
                recovery = True
                continue
            if recovery and not packet.is_keyframe:
                if time.monotonic() - self.keysince > .18:
                    self.keysince = time.monotonic()
                    self.video.command("key")
                continue
            recovery = False
            if self.acked == self.sequence:
                self.pending_since = time.monotonic()
            self.sequence += 1
            header = struct.pack(">IIB",self.sequence,packet.pts & 0xffffffff,packet.is_keyframe)
            await self.ws.send_bytes(header + packet.payload)

    async def listen(self):
        async for msg in self.ws:
            if self.finished.is_set() or (self.lock_check and self.lock_check()):
                break
            if msg.type == web.WSMsgType.BINARY:
                if self.video is not None and (not self.duplex or not self.duplex.press or self.duplex_active):
                    self.voice.feed(msg.data)
            elif msg.type == web.WSMsgType.TEXT:
                if msg.data.startswith("ack:") and msg.data[4:].isascii() and msg.data[4:].isdigit():
                    seq = int(msg.data[4:])
                    if self.acked < seq <= self.sequence:
                        self.acked = seq
                        self.last_ack = time.monotonic()
                else:
                    self.receive(msg.data)
            else:
                break

    async def stream(self):
        tasks = [asyncio.create_task(coro) for coro in
                 (self.listen(), self.send_loop(), self.monitor(), self.finished.wait())]
        if self.video is not None:
            tasks.append(asyncio.create_task(self.frames()))
        interrupted = False
        try:
            done,_ = await asyncio.wait(tasks,return_when=asyncio.FIRST_COMPLETED)
            for t in done:
                t.result()
        except (OSError, RuntimeError):
            # Internal errors and broken writers must not look like a deliberate stop.
            interrupted = not self.finished.is_set()
            raise
        finally:
            self.end()
            for t in tasks:
                t.cancel()
            await asyncio.gather(*tasks,return_exceptions=True)
            if self.lock_notice is not None:
                await close_locked(self.ws, self.lock_notice, self.tailnet_ip, self.login_notice)
            elif self.timed_out:
                await self.ws.close(code=4002, message=b"Viewer heartbeat timeout")
            elif interrupted:
                await self.ws.close(code=1011)
            else:
                await self.ws.close()


async def close_locked(ws, tailnet, tailnet_ip=None, login=False):
    if ws.closed:
        return
    sharing = await asyncio.to_thread(mac_session.sharing_enabled)
    try:
        status = {"type":"locked","sharing":sharing,"tailnet":bool(tailnet)}
        if tailnet and sharing and tailnet_ip:
            status["tailnetIPv4"] = tailnet_ip
        if login and sharing and not tailnet:
            status["directLogin"] = True
        await asyncio.wait_for(ws.send_json(status),1)
    except (ConnectionError, TimeoutError):
        pass
    finally:
        await ws.close(code=4001, message=b"Mac locked")


@web.middleware
async def headers(request, handler):
    response = await handler(request)
    response.headers.update({
        "Cache-Control":"no-store", "Referrer-Policy":"no-referrer",
        "Content-Security-Policy":"default-src 'self'; frame-ancestors 'none'; object-src 'none'; base-uri 'none'",
        "Permissions-Policy":"microphone=(self),camera=(),geolocation=()",
        "X-Content-Type-Options":"nosniff",
    })
    return response


class Host:
    def __init__(self, origin, options, lock_probe=mac_session.is_locked):
        self.origin, self.args = origin, options
        self.lock_probe = lock_probe
        self.lock_signal = False
        self.locked = True
        self.lock_epoch = 0
        self.last_probe = 0.
        self.tailnet = bool(getattr(options, "tailnet", False))
        self.tailnet_ip = getattr(options,"tailnet_ip",None)
        self.auth = Auth(Devices(getattr(options,"state_dir",HOME)))
        self.direct=None
        self.screen_login = None
        self.session=self.device=None
        self.problem = None
        self.codex_enabled = False
        self.codex_device = None
        self.codex_links = 0
        self.duplex_enabled = False
        self.codex_projects = {}
        self.codex_call = None
        self.files_enabled = False
        self.files_device = None
        self.pilot_handler = None
        self.action_handler = None
        self.click_handler = None
        self.pointer_handler = None
        self.text_handler = None
        self.space_handler = None
        self.done=asyncio.Event()
        self.check_lock(force=True)

    def check_lock(self, force=False):
        now = time.monotonic()
        if not force and now-self.last_probe < .05:
            return self.locked
        self.last_probe = now
        locked = self.lock_signal or self.lock_probe()
        if locked != self.locked:
            self.lock_epoch += 1
        self.locked = locked
        if self.locked:
            self.auth.token = ""
            if self.session and not self.session.finished.is_set():
                self.session.lock_notice = self.tailnet
                if self.direct and self.device and self.session.video:
                    self.session.login_notice = self.direct.devices.login_key(self.device) is not None
                self.session.end()
        return self.locked

    def app(self):
        direct_user = getattr(self.args, "direct_user", None)
        lookups = asyncio.Semaphore(4)

        @web.middleware
        async def owner(request,handler):
            if direct_user is not None:
                # A direct socket has no Serve proxy to authenticate the peer.
                # Ask the local Tailscale daemon about the TCP source instead.
                source = request.transport.get_extra_info("peername") if request.transport else None
                if not source or not tailnet_ip(source[0]) or lookups.locked():
                    raise web.HTTPForbidden()
                async with lookups:
                    try:
                        identity = await tailscale("whois", "--json", source[0])
                    except NetworkIssue:
                        raise web.HTTPForbidden() from None
                    if not same_user(identity, source[0], direct_user):
                        raise web.HTTPForbidden()
            expected = getattr(self.args,"owner",None)
            if expected and request.headers.get("Tailscale-User-Login") != expected:
                raise web.HTTPForbidden()
            return await handler(request)
        app = web.Application(middlewares=[headers,owner],client_max_size=64*1024)
        async def health(request):
            return web.json_response({"app":"Skydive Mobile","version":1})
        app.router.add_get("/",health)
        app.router.add_get("/stream",self.socket)
        app.router.add_get("/control",self.socket)
        app.router.add_get("/codex-voice",self.socket)
        app.router.add_get("/codex-project",self.socket)
        app.router.add_get("/codex-history",self.socket)
        app.router.add_get("/files",self.socket)
        app.router.add_get("/desktop-status",self.socket)
        return app

    async def desktop_status(self, ws, pub, method):
        """Liveness for the paired login UI. No desktop traffic or passwords."""
        if (method!="resume" or not self.tailnet or not self.tailnet_ip
                or not self.check_lock(force=True) or not self.auth.devices.known(pub)
                or not await asyncio.to_thread(mac_session.sharing_enabled)
                or not self.check_lock(force=True)):
            await ws.close(code=1008)
            return ws
        try:
            seq=0
            previous_layout = None
            while not ws.closed and not self.done.is_set():
                if not self.auth.devices.known(pub) or (self.device and self.device!=pub):
                    break
                seq+=1
                status=dict(type="desktop",sequence=seq,tailnetIPv4=self.tailnet_ip,
                            locked=self.check_lock(force=True))
                if seq % 3 == 1:
                    physical = []
                    layout = mac_session.display_layout(self.args.display, backing=physical)
                    if (layout, physical) != previous_layout:
                        if layout or previous_layout is not None:
                            status["displays"] = layout
                            if physical:
                                status["pixelDisplays"] = physical
                        previous_layout = (layout, physical)
                await asyncio.wait_for(ws.send_json(status),2)
                msg=await ws.receive(timeout=4)
                if msg.type != web.WSMsgType.TEXT or msg.data != f"ack:{seq}":
                    break
                await asyncio.sleep(.8)
        except (TimeoutError, ConnectionError):
            pass
        finally:
            await ws.close(code=1008)
        return ws

    async def socket(self,request):
        if (request.headers.get("Origin")!=self.origin or
                request.host!=urllib.parse.urlsplit(self.origin).netloc or self.done.is_set()):
            raise web.HTTPForbidden()
        limit = 2048 if request.path == "/desktop-status" else 128 * 1024
        ws=web.WebSocketResponse(max_msg_size=limit,compress=False,timeout=1)
        await ws.prepare(request)
        return await self.serve_socket(ws, request.path, trusted=getattr(request, "secure", False))

    async def serve_socket(self, ws, path, *, direct_pub=None, trusted=False):
        self.check_lock(force=True)
        if path == "/screen-login" and direct_pub is None:
            await ws.close(code=1008)
            return ws
        proof=await self.auth.verify(ws, resume_only=direct_pub)
        if proof is None:
            await ws.close(code=1008)
            return ws
        pub,method=proof
        if direct_pub is not None and (self.done.is_set()
                or not self.auth.devices.known(direct_pub) or pub != direct_pub or method != "resume"):
            await ws.close(code=1008)
            return ws
        if path == "/screen-login":
            return await screen_login.serve(self, ws, pub)
        if self.screen_login and self.screen_login.pub != pub:
            await ws.close(code=1013)
            return ws
        if self.check_lock(force=True) and direct_pub is not None:
            if path != "/stream" or not self.direct or not self.direct.login_key(pub):
                await ws.close(code=1008)
                return ws
            await ws.send_json(dict(type="ready"))
            await close_locked(ws, False, login=True)
            return ws
        if path in ("/codex-voice", "/codex-project", "/codex-history"):
            if ((self.device is not None and self.device != pub)
                    or (self.session and self.session.duplex and self.session.duplex.task)):
                await ws.close(code=1013)
                return ws
            # Reserve before serve can await a previous call's finalization.
            if self.session:
                self.session.invalidate_text()
            self.codex_links += 1
            try:
                return await codex_voice.serve(self, ws, pub, method, development=path != "/codex-voice",
                                               history_only=path == "/codex-history")
            finally:
                self.codex_links -= 1
        if path == "/files":
            return await fileshare.serve(self, ws, pub, method)
        if path=="/desktop-status":
            return await self.desktop_status(ws,pub,method)
        if self.check_lock(force=True):
            if method != "resume" or not self.auth.devices.known(pub):
                await ws.close(code=1008)
                return ws
            await ws.send_json(dict(type="ready"))
            login = bool(trusted and path == "/stream" and self.direct and self.direct.login_key(pub))
            await close_locked(ws, self.tailnet, self.tailnet_ip, login)
            return ws
        tools = path == "/control"
        if not tools and getattr(self.args, "tools_only", False):
            await ws.close(code=4003, message=b"Use tools")
            return ws
        if (self.session or self.done.is_set() or (self.files_device and self.files_device != pub)
                or (self.codex_device is not None and self.codex_device != pub)):
            await ws.close(code=1013)
            return ws
        session=None
        try:
            # No await between rechecking the credential and reserving the host.
            self.problem=None
            if tools:
                video = None
            elif direct_pub is None:
                video = Screen(self.args.display, self.args.width, self.args.mbps)
            else:
                rate = ws.quality.rate(min(4, self.args.mbps))
                width = {1: 640, 2: 960}.get(rate, 1280)
                video = Screen(self.args.display, min(self.args.width, width), rate)
            session = SocketSession(video, Voice("off" if tools else self.args.audio), ws)
            self.auth.commit(pub,method)
            self.device=pub
            session.lock_check=self.check_lock
            session.tailnet_ip=self.tailnet_ip
            session.pilot=self.pilot_handler
            if not tools:
                session.duplex=DuplexAudio(self, session, pub)
                session.desktop_text=DesktopText(self, session, pub)
                session.skydive=self.action_handler
                session.click=self.click_handler
                session.pointer=self.pointer_handler
                session.space=self.space_handler
            self.session=session
            ready = dict(type="ready")
            if trusted and self.direct and method == "resume" and direct_pub is None:
                profile = self.direct.profile(pub)
                if profile and not tools:
                    self.direct.register_login(pub, getattr(ws, "login_key", None))
                if profile is not None:
                    ready["p2pProfile"] = profile
            await ws.send_json(ready)
            print("设备验证通过，已连接。",flush=True)
            self.check_lock(force=True)
            await session.stream()
            if session.timed_out:
                self.problem="手机连接超时" if tools else "手机连接超时。网络较慢时，在设置里选「1280 · 省流」后重启主机。"
        except Exception as exc:
            if not isinstance(exc, (ConnectionError, asyncio.CancelledError)):
                self.problem="连接已断开" if tools else "未能传输画面或音频，请检查录屏权限、显示器及音频设备。"
            logging.error("Session stopped: %s",type(exc).__name__)
        finally:
            if session:
                try:
                    await session.close()
                finally:
                    self.session=None
                    self.device=None
            if not ws.closed:
                await ws.close(code=1011)
            if getattr(self.args,"once",False):
                self.done.set()
            else:
                print("本次串流已结束，Mac 等待已配对手机重连。",flush=True)
        return ws

    async def wait(self):
        while not self.done.is_set():
            self.check_lock(force=True)
            if self.session and self.device and not self.auth.devices.known(self.device):
                current=self.session
                current.end()
                await current.ws.close(code=1008)
            if getattr(self.args,"once",False) and not self.session and time.monotonic()>=self.auth.expires:
                break
            await asyncio.sleep(.15 if self.session else .4)

def tailscale_cli():
    # The macOS app dispatches to its CLI only with an absolute argv[0].
    return shutil.which("tailscale") or "tailscale"


async def tailscale(*args):
    try:
        p = await asyncio.create_subprocess_exec(tailscale_cli(), *args,
            stdout=asyncio.subprocess.PIPE, stderr=asyncio.subprocess.DEVNULL)
    except FileNotFoundError:
        raise NetworkIssue("install", "没有找到 Tailscale。请安装并打开 Mac 版 Tailscale，确认命令行工具已安装。") from None
    except OSError:
        raise NetworkIssue("connect", "无法运行 Tailscale。请在 Mac 上打开 Tailscale 并检查命令行工具。") from None
    try:
        try:
            out, _ = await asyncio.wait_for(p.communicate(), timeout=4)
        finally:
            if p.returncode is None:
                try:
                    p.kill()
                except ProcessLookupError:
                    pass
                await p.wait()
        if not p.returncode:
            result = json.loads(out)
            if isinstance(result, dict):
                return result
    except (TimeoutError, ValueError):
        pass
    if args[0] == "serve":
        raise NetworkIssue("serve", "无法检查 Tailscale Serve。请更新 Mac 版 Tailscale，并确认网络允许使用 Serve。")
    raise NetworkIssue("connect", "未能读取 Tailscale 状态。请打开 Mac 版 Tailscale，确认已登录并连接后重试。")


async def start_proxy(port, localport):
    # The macOS CLI may be a shell wrapper. Own both it and the actual
    # foreground server, never the existing Tailscale daemon or other routes.
    return await asyncio.create_subprocess_exec(
        tailscale_cli(), "serve", f"--https={port}", f"http://127.0.0.1:{localport}",
        start_new_session=True, stdin=asyncio.subprocess.DEVNULL, stdout=asyncio.subprocess.DEVNULL)


async def stop_proxy(proxy):
    if os.name != "posix":
        if proxy.returncode is None:
            proxy.terminate()
        await proxy.wait()
        return
    # Wait for the child too. The wrapper can disappear before the child
    # releases its HTTPS listener, racing the next Start button press.
    try:
        os.killpg(proxy.pid, signal.SIGTERM)
        for _ in range(40):
            await asyncio.sleep(.025)
            os.killpg(proxy.pid, 0)
        os.killpg(proxy.pid, signal.SIGKILL)
    except ProcessLookupError:
        pass
    await proxy.wait()


def port_occupied(config, port):
    routes = [config, *(config.get("Foreground") or {}).values()]
    return any(str(port) in (route.get("TCP") or {}) for route in routes)


async def run(options, controller=None):
    if options.revoke_all:
        Devices(options.state_dir).revoke_all()
        print("已撤销所有已配对手机。")
        return
    options.state_dir.mkdir(mode=0o700,parents=True,exist_ok=True)
    if not CAPTURE.is_file():
        raise RuntimeError("请先运行 ./run.sh")
    if options.audio in ("blackhole","mobile"):
        import sounddevice
        output_device(sounddevice, MIC if options.audio == "mobile" else BH)
    options.owner = None
    ctx = None
    pin = ""
    address = "127.0.0.1"
    proxy = None
    port = options.port
    options.direct_user = None
    direct = getattr(options, "headscale", None)
    if options.tailnet or direct is not None:
        state = await tailscale("status", "--json")
    if options.tailnet:
        domain = serve_domain(state)
        options.tailnet_ip = next((ip for ip in (state.get("Self") or {}).get("TailscaleIPs", [])
                                   if tailnet_ip(ip)), None)
        if port_occupied(await tailscale("serve","status","--json"), port):
            raise NetworkIssue("port", f"Tailscale 的 {port} 端口正在使用。请确认没有重复启动主机。")
        uid = (state.get("Self") or {}).get("UserID")
        options.owner = ((state.get("User") or {}).get(str(uid)) or {}).get("LoginName")
        if not options.owner:
            raise NetworkIssue("account", "无法验证 Tailscale 设备所有者")
        origin = f"https://{domain}:{port}"
    elif direct is not None:
        from lan import local_ipv4, server_identity
        address, options.direct_user = direct_address(state, direct, local_ipv4())
        ctx, pin = server_identity(address, options.state_dir, direct=True)
        origin = f"https://{address}:{port}"
    elif options.lan:
        from lan import select_address, server_identity
        address = select_address(options.lan)
        ctx, pin = server_identity(address,options.state_dir)
        origin = f"https://{address}:{port}"
    elif options.hostname:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(options.cert,options.key)
        address = options.bind
        origin = f"https://{options.hostname}:{port}"
    else:
        origin = f"http://127.0.0.1:{port}"

    host = Host(origin,options)
    if options.standby or controller:
        host.auth.token=""
    # Development calls own the Codex task across a brief WebSocket disconnect.
    runner = web.AppRunner(host.app(),access_log=None,shutdown_timeout=2,handler_cancellation=False)
    await runner.setup()
    loop = asyncio.get_running_loop()
    for signum in (signal.SIGINT,signal.SIGTERM,signal.SIGHUP):
        loop.add_signal_handler(signum,host.done.set)
    try:
        site = web.TCPSite(runner,address,0 if options.tailnet else port,ssl_context=ctx)
        try:
            await site.start()
        except OSError as exc:
            if direct is None:
                raise
            import errno
            if exc.errno == errno.EADDRINUSE:
                raise NetworkIssue("port", "直连端口已被占用。请检查这台 Mac 上是否已运行其他主机。") from exc
            raise NetworkIssue("address", "无法绑定本机的私网地址。请检查 Tailscale 连接和填写的 IPv4 地址。") from exc
        if options.tailnet:
            localport = runner.addresses[0][1]
            proxy = await start_proxy(port, localport)
            await asyncio.sleep(1)
            if proxy.returncode is not None:
                raise NetworkIssue("serve", "未能启动 Tailscale Serve。请检查 HTTPS 设置和网络管理员的 Serve 授权。")
        if controller:
            await controller(host, pin, proxy)
            return
        url = origin+"/#"+host.auth.token+("."+pin if pin else "")
        print("Skydive Mobile · 新设备扫码一次，5 分钟内有效。已配对手机可直接重连。")
        print("音频模式",options.audio," · 退出前请在 Mac 单独停止 Skydive 的监听。")
        if not options.tailnet and not ctx:
            print("当前只监听回环地址。Android USB 使用 adb reverse。")
        if host.locked:
            print("Mac 已锁定，仅允许已配对设备查询状态。解锁后重启命令行主机即可添加新手机。",flush=True)
        elif options.standby:
            print("仅允许已配对手机重连。",flush=True)
        elif sys.stdout.isatty():
            qr = qrcode.QRCode(border=2)
            qr.add_data(url)
            qr.make()
            qr.print_ascii(invert=True)
            print(url,flush=True)
        elif options.pair_file:
            with os.fdopen(os.open(options.pair_file,os.O_WRONLY|os.O_CREAT|os.O_EXCL,0o600),"w") as f:
                f.write(url)
        else:
            raise RuntimeError("请在交互终端启动，配对凭据不会写入日志")
        await host.wait()
    finally:
        host.done.set()
        if host.session:
            host.session.end()
        if proxy:
            await stop_proxy(proxy)
        await runner.cleanup()
        print("主机已退出。")


def parse():
    p = argparse.ArgumentParser(description="Skydive Mobile 手机预览与按住说话")
    p.add_argument("--audio",choices=("off","meter","blackhole","mobile"),default="meter")
    p.add_argument("--tools-only",action="store_true")
    p.add_argument("--display",default="main")
    p.add_argument("--width",type=int,choices=(1280,1600,1920,2560,3024),default=1920)
    p.add_argument("--mbps",type=int,default=12)
    p.add_argument("--port",type=int,default=8443)
    p.add_argument("--pair-file",type=Path)
    p.add_argument("--state-dir",type=Path,default=HOME)
    p.add_argument("--revoke-all",action="store_true")
    p.add_argument("--once",action="store_true",help="断开后退出主机")
    p.add_argument("--standby",action="store_true",help="禁用新设备注册，仅接受已配对手机")
    group=p.add_mutually_exclusive_group()
    group.add_argument("--tailnet",action="store_true")
    group.add_argument("--headscale", "--direct", nargs="?", const="", metavar="IP",
                       help="直连本机 Tailscale IPv4，默认自动识别")
    group.add_argument("--usb",action="store_true",help="仅监听本机回环地址，适合 ADB USB 调试")
    group.add_argument("--hostname")
    group.add_argument("--lan",nargs="?",const="auto",metavar="IP",
                       help="仅绑定本机局域网 IPv4，二维码包含临时证书指纹")
    p.add_argument("--bind",default="127.0.0.1")
    p.add_argument("--cert")
    p.add_argument("--key")
    args=p.parse_args()
    if not (args.usb or args.hostname or args.lan or args.pair_file or args.headscale is not None):
        args.tailnet=True
    if args.hostname and not (args.cert and args.key):
        p.error("请提供 --cert 和 --key")
    if args.port<1024 or args.port>65535:
        p.error("使用独立的非特权端口")
    return args


if __name__=="__main__":
    try:
        asyncio.run(run(parse()))
    except (RuntimeError,OSError) as exc:
        sys.exit(str(exc))
