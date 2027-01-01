"""A paired phone can rejoin its own live call after brief network loss."""
import asyncio
import json
import secrets

from aiohttp import WSMsgType


class CallError(Exception):
    pass


async def project_reply(ws):
    try:
        msg = await ws.receive(timeout=60)
    except TimeoutError:
        raise CallError("timeout") from None
    if msg.type != WSMsgType.TEXT:
        raise CallError("project")
    try:
        return json.loads(msg.data)
    except ValueError:
        raise CallError("project") from None


async def choose_project(ws, projects):
    # Only a grant from this offer is selectable. Never resolve phone-supplied paths.
    choices = [p for p in projects.values() if p.valid()]
    if not choices:
        raise CallError("project")
    if len(choices) == 1:
        return choices[0]
    await ws.send_json(dict(type="projects", projects=[
        dict(name=p.root.name, grant=p.grant) for p in choices]))
    fields = await project_reply(ws)
    for project in choices:
        if fields == {"type": "selectProject", "grant": project.grant}:
            return project
    raise CallError("project")


async def confirm(ws, project, *, rejoining=False):
    await ws.send_json(dict(type="project", name=project.root.name, grant=project.grant))
    fields = await project_reply(ws)
    if rejoining and fields == {"type": "hangup"}:
        return None
    if fields == {"type": "confirmProject"}:
        return False  # 0.6.5: no transcript consent or automatic reconnection
    if fields != {"type": "confirmProject", "history": True} or fields["history"] is not True:
        raise CallError("project")
    return True


class PhoneLink:
    GRACE = 60

    def __init__(self, ws, project, history):
        self.socket = ws
        self.project = project
        self.history = history
        self.resume_key = (secrets.token_hex(32) if getattr(ws, "voice_resume", None) == "new"
                           and (project is None or history) else None)
        self.next_ack = 0.
        self.waiting = False
        self.deadline = 0.
        self.retained_allowed = None
        self.attaching = False
        self.finished = False
        self.hung_up = False
        self.resume = asyncio.Event()
        self.released = asyncio.Event()
        self.last_task = None
        self.local_upgrade = False
        self.upgrade_status = None
        self.recovering = False

    async def ready(self, ws):
        ready = {"type": "ready"}
        if self.resume_key:
            ready["voiceResume"] = self.resume_key
            if getattr(ws, "voice_ack", False):
                ready["voiceAck"] = True
                self.next_ack = 0.
        if self.local_upgrade:
            ready["localUpgrade"] = True
        await ws.send_json(ready)
        if self.history:
            await ws.send_json(dict(type="history", messages=self.history.messages()))
            if self.last_task:
                await ws.send_json(self.last_task)
            if self.upgrade_status:
                await ws.send_json(self.upgrade_status)
            if self.recovering:
                await ws.send_json({"type": "recovering"})

    def check_rejoin(self):
        if self.finished or self.hung_up or not self.waiting or asyncio.get_running_loop().time() >= self.deadline:
            raise CallError("closed")
        if self.retained_allowed and not self.retained_allowed():
            raise CallError("disabled")

    async def rejoin(self, ws, check):
        if not self.waiting or self.attaching or self.finished:
            await ws.close(code=1013)
            return
        self.attaching = True
        try:
            self.check_rejoin()
            if self.project:
                confirmed = await confirm(ws, self.project, rejoining=True)
                if confirmed is None:
                    self.hung_up = True
                    self.resume.set()
                    return
                if not confirmed:
                    raise CallError("project")
            check()
            self.check_rejoin()
            await self.ready(ws)
            check()
            self.check_rejoin()
            self.socket = ws
            self.retained_allowed = None
            self.waiting = False
            self.released = asyncio.Event()
            self.resume.set()
        finally:
            self.attaching = False
        # The original session owns the only microphone reader and app-server.
        await self.released.wait()

    async def disconnect(self, ws):
        if self.socket is not ws or self.finished:
            return
        self.socket = None
        self.resume.clear()
        self.deadline = asyncio.get_running_loop().time() + self.GRACE
        self.waiting = True
        self.released.set()
        if not ws.closed:
            try:
                await ws.close(code=1012)
            except (ConnectionError, TimeoutError):
                pass

    async def send(self, value, binary=False):
        if not binary:
            if value["type"] == "task":
                self.last_task = value
            elif value["type"] == "upgrade":
                self.upgrade_status = value
            elif value["type"] in ("recovering", "resumed"):
                self.recovering = value["type"] == "recovering"
        ws = self.socket
        if ws is None:
            return  # discard stale audio, text is replayed from Mac history
        try:
            async with asyncio.timeout(1.5):
                if binary:
                    await ws.send_bytes(value)
                else:
                    await ws.send_json(value)
        except (ConnectionError, TimeoutError):
            if not self.history and not self.resume_key:
                raise
            await self.disconnect(ws)

    async def send_bytes(self, data):
        await self.send(data, binary=True)

    async def microphone(self, call):
        while not self.hung_up:
            ws = self.socket
            if ws is None:
                if not (self.history or self.resume_key) or not call.live.is_set():
                    return
                try:
                    async with asyncio.timeout_at(self.deadline):
                        await self.resume.wait()
                except TimeoutError:
                    raise CallError("timeout") from None
                continue
            try:
                msg = await ws.receive(timeout=7 if call.live.is_set() else 35)
            except (ConnectionError, TimeoutError):
                msg = None
            if self.socket is not ws:
                continue
            if msg is None or msg.type in (WSMsgType.CLOSE, WSMsgType.CLOSED, WSMsgType.CLOSING, WSMsgType.ERROR):
                if not (self.history or self.resume_key) or not call.live.is_set():
                    return
                await self.disconnect(ws)
                continue
            if msg.type == WSMsgType.TEXT and call.live.is_set():
                fields = json.loads(msg.data)
                if fields == {"type": "hangup"}:
                    self.hung_up = True
                    return
                if (self.local_upgrade and isinstance(fields, dict) and fields.pop("type", None) == "requestUpgrade"
                        and self.socket is ws):
                    await call.request_upgrade(fields)
                    continue
            if msg.type != WSMsgType.BINARY or not call.live.is_set() or len(msg.data) != 1920:
                raise CallError("format")
            if call.media.is_set() and self.socket is ws:
                call.peer.mic.push(msg.data)
            # Muting sends zero samples, so a quiet conversation is still live.
            # Acknowledge at most four times a second on this authenticated stream.
            if self.resume_key and getattr(ws, "voice_ack", False):
                now = asyncio.get_running_loop().time()
                if now >= self.next_ack:
                    self.next_ack = now + .25
                    await self.send({"type": "voiceAck"})

    async def finish(self, error=None):
        self.finished = True
        try:
            if self.socket is not None and not self.socket.closed:
                if error:
                    await self.socket.send_json({"type": "error", "error": error})
                await self.socket.close()
        finally:
            self.released.set()
