"""Opt-in Codex calls. The phone never receives account credentials or raw RPC."""
import asyncio
import json
import logging
import os
import sqlite3
import tempfile
import time

import local_upgrade
from voice_history import History, match_project
from voice_link import CallError, PhoneLink, choose_project, confirm
from voice_project import Progress

BUNDLED = "/Applications/ChatGPT.app/Contents/Resources/codex-cli/CodexCLI.app/Contents/MacOS/codex"

DEVELOPMENT_INSTRUCTIONS = (
    "This is a development call. For explicit coding requests, work in the selected project "
    "directory. Preserve existing work. Never publish, distribute, deploy to production, or "
    "start an automatic update. The only permitted installation is a local in-place upgrade "
    "of MacPilot on this Mac, the user's USB-connected Android phone, or both. Require fresh "
    "explicit authorization for the specific devices and target version on every upgrade. "
    "Pairing, project access, previous approvals and stored transcripts are not consent. "
    "Use only request_macpilot_upgrade, which checks signatures, creates backups and requires "
    "one-time confirmation on the Mac. If the tool is unavailable, direct the user to the "
    "MacPilot upgrade request button during a project call. Never bypass a refusal or use "
    "shell commands to install. Do not read unrelated files or secrets. Explain any blockers "
    "and report only verified changes and tests in the user's language."
)


class MediaEnded(Exception):
    pass


async def launch(folder):
    binary = next((p for p in (BUNDLED, "/opt/homebrew/bin/codex", "/usr/local/bin/codex")
                   if os.access(p, os.X_OK)), None)
    if not binary:
        raise CallError("missing")
    return await asyncio.create_subprocess_exec(
        binary, "app-server", "--stdio", cwd=folder,
        stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.DEVNULL, limit=8 * 2**20)


class Conversation:
    def __init__(self, proc, ws, peer, project=None, history=None, check_access=None):
        self.proc, self.ws, self.peer = proc, ws, peer
        self.thread = None
        self.seq = 0
        self.live = asyncio.Event()
        self.answered = False
        self.media = asyncio.Event()
        self.history = history
        self.link = PhoneLink(ws, project, history)
        self.check_access = check_access
        self.link.local_upgrade = bool(history and project and local_upgrade.available(project))
        self.upgrade_task = None
        self.upgrade_calls = set()
        self.recovering = False
        self.restarts = []
        self.project = project
        self.progress = Progress(project) if project else None

    async def send(self, method, params, notify=False):
        obj = dict(method=method, params=params)
        if not notify:
            self.seq += 1
            obj["id"] = self.seq
        self.proc.stdin.write(json.dumps(obj).encode() + b"\n")
        await self.proc.stdin.drain()

    async def upgrade_result(self, request, state):
        if request is None:
            await self.link.send(dict(type="upgrade", state=state))
            return
        text = {
            "completed": "Requested local upgrades verified. Reopen the Mac app if it was updated.",
            "partial": "Mac upgrade verified. Android upgrade not verified. Check the phone version.",
            "declined": "Upgrade not authorized. Do not retry without a new user request.",
            "failed": "Local upgrade not verified. Check the selected build, signatures, USB device and permissions.",
        }[state]
        result = dict(success=state == "completed", contentItems=[dict(type="inputText", text=text)])
        self.proc.stdin.write(json.dumps(dict(id=request["id"], result=result)).encode() + b"\n")
        await self.proc.stdin.drain()

    async def request_upgrade(self, args, request=None):
        # Keep microphone and server events running during the local confirmation.
        socket = self.link.socket
        def authorized():
            if (not self.link.local_upgrade or not self.live.is_set() or self.link.finished
                    or socket is None or socket is not self.link.socket or socket.closed):
                return False
            if request is not None:
                params = request["params"]
                if (params.get("threadId") != self.thread or not self.progress.current
                        or params.get("turnId") != self.progress.current):
                    return False
            try:
                if self.check_access:
                    self.check_access()
            except CallError:
                return False
            return True

        if not authorized() or not local_upgrade.valid(args):
            await self.upgrade_result(request, "failed")
            return
        if request is not None:
            key = request["params"].get("callId")
            if not isinstance(key, str) or not key or key in self.upgrade_calls:
                await self.upgrade_result(request, "declined")
                return
            self.upgrade_calls.add(key)
        if self.upgrade_task and not self.upgrade_task.done():
            await self.upgrade_result(request, "failed")
            return

        async def process():
            try:
                if request is None:
                    await self.upgrade_result(None, "pending")
                state = await local_upgrade.run(self.project, args, authorized)
                await self.upgrade_result(request, state)
            except (ConnectionError, RuntimeError):
                logging.warning("Could not deliver local upgrade result")
        self.upgrade_task = asyncio.create_task(process())

    async def event(self):
        line = await self.proc.stdout.readline()
        if not line:
            raise CallError("closed")
        obj = json.loads(line)
        if "error" in obj:
            raise CallError("unavailable")
        if "id" in obj and "method" in obj:
            params = obj.get("params") or {}
            if (obj["method"] == "item/tool/call" and params.get("tool") == local_upgrade.TOOL["name"]
                    and not params.get("namespace") and self.link.local_upgrade):
                await self.request_upgrade(params.get("arguments"), obj)
                return {}
            if self.progress and self.live.is_set():
                await self.link.send(self.progress.message("blocked"))
                if self.history:
                    # Deny elevated actions without killing the live conversation.
                    response = dict(id=obj["id"])
                    if obj["method"] in ("item/commandExecution/requestApproval", "item/fileChange/requestApproval"):
                        response["result"] = {"decision": "decline"}
                    else:
                        response["error"] = dict(code=-32601, message="Not supported during a voice call")
                    self.proc.stdin.write(json.dumps(response).encode() + b"\n")
                    await self.proc.stdin.drain()
                    return {}
            raise CallError("approval")
        method = obj.get("method", "")
        params = obj.get("params") or {}
        if self.thread and params.get("threadId") == self.thread:
            if self.history:
                message = self.history.event(method, params)
                if message and self.live.is_set():
                    await self.link.send(dict(type="message", **message))
            if method in ("thread/realtime/error", "thread/realtime/closed"):
                if self.recovering:
                    return obj
                if self.history and self.live.is_set():
                    raise MediaEnded()
                raise CallError("closed" if method.endswith("/closed") else "unavailable")
            if method == "thread/realtime/sdp" and not self.answered:
                await self.peer.answer(params["sdp"])
                self.answered = True
            if self.progress and method in ("turn/started", "turn/completed", "item/completed",
                                             "thread/realtime/item/started", "thread/realtime/item/completed"):
                # Filesystem metadata on a slow project volume must not stall audio.
                update = await asyncio.to_thread(self.progress.event, method, params)
                if update and self.live.is_set():
                    await self.link.send(update)
        return obj

    async def rpc(self, method, params):
        await self.send(method, params)
        while True:
            obj = await self.event()
            if obj.get("id") == self.seq:
                return obj["result"]

    async def open_thread(self, folder):
        if not self.project:
            result = await self.rpc("thread/start", dict(ephemeral=True, cwd=folder,
                                    sandbox="read-only", approvalPolicy="on-request"))
            if result["sandbox"]["type"] != "readOnly":
                raise CallError("policy")
            self.thread = result["thread"]["id"]
            return
        options = self.project.options()
        previous = self.history.thread_id() if self.history else None
        if previous:
            options.pop("ephemeral")
            options.update(threadId=previous, excludeTurns=True)
            result = await self.rpc("thread/resume", options)
        else:
            if self.history:
                entries, cursor = [], None
                for _ in range(20):
                    page = await self.rpc("project/list", dict(limit=100, cursor=cursor))
                    entries.extend(page.get("data", []))
                    cursor = page.get("nextCursor")
                    if not cursor:
                        break
                ident = match_project(entries, self.project.root) if not cursor else None
                if ident:
                    options["projectId"] = ident
                options["threadSource"] = "macpilot_voice"
                if self.link.local_upgrade:
                    options["dynamicTools"] = [local_upgrade.TOOL]
            else:
                options["ephemeral"] = True
            result = await self.rpc("thread/start", options)
        if not self.project.accepts(result):
            raise CallError("policy")
        thread = result["thread"]
        if previous and thread["id"] != previous:
            raise CallError("policy")
        self.thread = thread["id"]
        if self.history:
            if thread.get("ephemeral") is True:
                raise CallError("history")
            if not previous:
                await self.rpc("thread/name/set", dict(threadId=self.thread,
                                                      name="MacPilot · " + self.project.root.name))
            self.history.bind(self.thread)

    async def open_media(self):
        self.answered = False
        realtime = dict(threadId=self.thread, outputModality="audio", version="v3",
                        includeStartupContext=False, transport={"type":"webrtc","sdp":await self.peer.offer()})
        if self.project:
            # Native v3 handles delegation. Do not re-submit transcripts as turns.
            realtime.update(flushTranscriptTailOnSessionEnd=False,
                            realtimeStartInstructions=DEVELOPMENT_INSTRUCTIONS)
        await self.rpc("thread/realtime/start", realtime)
        while not self.answered:
            await self.event()
        await self.peer.connect()
        self.media.set()

    async def run(self, folder):
        async with asyncio.timeout(25):
            await self.rpc("initialize", dict(clientInfo=dict(name="macpilot_voice", version="1"),
                                              capabilities=dict(experimentalApi=True)))
            await self.send("initialized", {}, notify=True)
            login = await self.rpc("account/read", dict(refreshToken=False))
            if (login.get("account") or {}).get("type") != "chatgpt":
                raise CallError("login")
            await self.open_thread(folder)
            await self.open_media()
            await self.link.ready(self.ws)
            self.live.set()
            if self.progress and self.progress.current:
                await self.link.send(self.progress.message("started"))
        while True:
            try:
                await self.event()
            except MediaEnded:
                await self.recover()

    async def recover(self):
        """Restart only WebRTC. Keep processing the original turn's events."""
        from voice_rtc import VoicePeer
        self.recovering = True
        self.media.clear()
        await self.link.send({"type": "recovering"})
        await self.peer.pc.close()
        now = time.monotonic()
        self.restarts = [at for at in self.restarts if now - at < 120]
        while len(self.restarts) < 2 and self.link.socket is not None:
            self.restarts.append(time.monotonic())
            self.peer = VoicePeer()
            try:
                async with asyncio.timeout(20):
                    await self.open_media()
            except (CallError, TimeoutError, ConnectionError):
                await self.peer.pc.close()
                if self.proc.returncode is not None:
                    raise
                await asyncio.sleep(1)
            else:
                self.recovering = False
                await self.link.send({"type": "resumed"})
                return
        # A media failure must not interrupt an active coding turn.
        while self.progress.current:
            await self.event()
        raise CallError("closed")

    async def microphone(self):
        await self.link.microphone(self)

    async def reply(self):
        from aiortc.mediastreams import MediaStreamError
        await self.live.wait()
        while True:
            await self.media.wait()
            peer = self.peer
            try:
                await peer.playback(self.link)
            except (ConnectionError, TimeoutError, MediaStreamError):
                if not self.history:
                    raise
            if peer is self.peer and self.media.is_set():
                self.media.clear()
                if not self.history:
                    return
                await self.send("thread/realtime/stop", dict(threadId=self.thread))

    async def stop(self):
        if self.upgrade_task:
            self.upgrade_task.cancel()
        if self.history:
            try:
                self.history.flush()
            except sqlite3.Error:
                # A local storage failure must not skip interrupting the task.
                logging.warning("Failed to flush voice transcript")
        if self.thread and self.proc.returncode is None:
            try:
                if self.progress and self.progress.current:
                    await asyncio.wait_for(self.send("turn/interrupt", dict(
                        threadId=self.thread, turnId=self.progress.current)), .5)
                await asyncio.wait_for(self.send("thread/realtime/stop", dict(threadId=self.thread)), .5)
            except (TimeoutError, ConnectionError, RuntimeError):
                pass
        self.proc.stdin.close()
        try:
            await asyncio.wait_for(self.proc.wait(), 1)
        except TimeoutError:
            if self.proc.returncode is None:
                self.proc.kill()
            await self.proc.wait()
        finally:
            if self.upgrade_task:
                await asyncio.gather(self.upgrade_task, return_exceptions=True)


async def first_completed(*coroutines):
    tasks = [asyncio.create_task(coro) for coro in coroutines]
    try:
        done, _ = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
        for task in done:
            task.result()
    finally:
        for task in tasks:
            task.cancel()
        await asyncio.gather(*tasks, return_exceptions=True)


async def serve(host, ws, pub, method, *, development=False, history_only=False):
    project = None
    call = None
    failure = None
    started = time.monotonic()

    def allowed():
        return (host.codex_enabled and not host.done.is_set() and not host.check_lock(force=True)
                and host.auth.devices.known(pub))

    def check():
        if not allowed():
            raise CallError("disabled")
        if development and not host.codex_projects:
            raise CallError("project")
        if project is not None and (host.codex_projects.get(project.grant) is not project or not project.valid()):
            raise CallError("project")

    async def monitor():
        while True:
            check()
            if time.monotonic() - started >= 1800 and not (call and call.history):
                raise CallError("timeout")
            await asyncio.sleep(.25)

    async def session():
        nonlocal call, project
        check()
        history = None
        if development:
            project = await choose_project(ws, host.codex_projects)
            check()
            consent = await confirm(ws, project)
            check()
            if consent:
                history = History(host.auth.devices.db, project, pub)
            if history_only:
                if not history:
                    raise CallError("history")
                await ws.send_json(dict(type="history", messages=history.messages()))
                return
        from voice_rtc import VoicePeer
        peer = VoicePeer()
        try:
            with tempfile.TemporaryDirectory(prefix="MacPilotVoice-") as folder:
                call = Conversation(await launch(folder), ws, peer, project, history, check_access=check)
                host.codex_call = call
                try:
                    check()
                    await first_completed(call.run(folder), call.microphone(), call.reply())
                finally:
                    call.link.finished = True
                    await call.stop()
        finally:
            await (call.peer if call else peer).pc.close()

    if method != "resume" or not allowed():
        await ws.close(code=4003)
        return ws
    if host.codex_device is not None:
        old = host.codex_call
        if (development and not history_only and old and old.history and old.project
                and host.codex_device == pub and old.link.waiting):
            project = old.project
            try:
                check()
                await old.link.rejoin(ws, check)
            except (CallError, TimeoutError, ConnectionError) as exc:
                if not ws.closed:
                    await ws.send_json(dict(type="error", error=str(exc) if isinstance(exc, CallError) else "closed"))
            finally:
                await ws.close()
        else:
            await ws.close(code=1013)
        return ws
    host.codex_device = pub
    try:
        await first_completed(session(), monitor())
    except Exception as exc:
        failure = str(exc) if isinstance(exc, CallError) else "unavailable"
    finally:
        host.codex_call = host.codex_device = None
        # Only aggregate lifecycle information, never names, identifiers, messages or SDP.
        logging.info("Codex call end reason=%s duration=%ds reconnects=%d", failure or "end",
                     int(time.monotonic() - started), len(call.restarts) if call else 0)
        if call:
            await call.link.finish(failure)
        elif not ws.closed:
            if failure:
                await ws.send_json(dict(type="error", error=failure))
            await ws.close()
    return ws
