"""Private stdio bridge for the native menu bar app. No additional listening port."""
import asyncio
import hashlib
import json
import secrets
import os
import sys
import time

import relay
from direct_host import DirectHost
from pilot import Pilot
from media import CAPTURE
from voice_project import Project


def emit(event, **fields):
    print(json.dumps({"event":event, **fields}, separators=(",",":")), flush=True)


def voice_blocks_input(host):
    # An ordinary microphone press owns the gesture. Hands-free Codex audio
    # can coexist with input from the same paired phone.
    current = host.session
    if current and current.voice_blocks_input:
        return True
    return host.codex_device is not None and host.codex_device != host.device


def report(host):
    devices = host.auth.devices
    current = host.session
    active = host.device or getattr(host, "files_device", None) or getattr(host, "codex_device", None)
    fp = devices.fingerprint(active) if active else ""
    return dict(devices=devices.list_ids(), active=fp, error=host.problem or "", locked=host.locked,
                speaking=bool(current and current.voice.id or host.codex_device),
                duplexActive=bool(current and current.duplex_active),
                voiceBlocksInput=voice_blocks_input(host),
                tools=bool(current.video is None if current else active),
                streaming=bool(current and current.video and current.video.frames))


class Actions:
    def __init__(self):
        self.pending=None

    def request(self,session,action):
        if self.pending and self.pending[0] is session:
            session.send(type="skydive",action=action,ok=False,message="请等待上一个操作完成。")
            return
        token=secrets.token_hex(12)
        self.pending=(session,action,token)
        emit("skydive",action=action,request=token)
        asyncio.get_running_loop().call_later(7,self.finish,token,False,"未收到 Mac 确认，请查看画面。")

    def finish(self,token,ok,message):
        if not self.pending or self.pending[2]!=token:
            return
        session,action,_=self.pending
        self.pending=None
        if not session.finished.is_set():
            session.send(type="skydive",action=action,ok=ok,message=message[:120])


def enable_pointer(host, enabled):
    def pointer(action, x, y, dy=None):
        if not host.device:
            return
        # The native host must still lift a held button on lock or revocation.
        if action != "cancel" and (voice_blocks_input(host) or host.check_lock(force=True)
                                   or not host.auth.devices.known(host.device)):
            return
        delta = {"dy": dy} if action == "scroll" else {}
        emit("pointer", action=action, device=host.auth.devices.fingerprint(host.device),
             x=x, y=y, timestamp=time.time(), **delta)

    if host.session:
        host.session.cancel_drag()
        host.session.invalidate_text()
    host.pointer_handler = pointer if enabled else None
    host.click_handler = (lambda x, y: pointer("click", x, y)) if enabled else None
    if host.session and host.session.video is not None:
        host.session.pointer = host.pointer_handler
        host.session.click = host.click_handler


def enable_spaces(host, enabled):
    def space(session, direction):
        if (session is not host.session or host.space_handler is not space or not host.device
                or voice_blocks_input(host) or host.check_lock(force=True) or not host.auth.devices.known(host.device)):
            return
        emit("space", direction=direction, device=host.auth.devices.fingerprint(host.device),
             timestamp=time.time())

    host.space_handler = space if enabled else None
    if host.session and host.session.video is not None:
        host.session.space = host.space_handler


def enable_text(host, enabled):
    if host.session:
        host.session.invalidate_text()
    host.text_handler = emit if enabled else None


def enable_duplex(host, enabled):
    host.duplex_enabled = enabled
    if not enabled and host.session and host.session.duplex:
        host.session.duplex.stop()


def set_codex_projects(host, entries):
    """Replace the Mac's grants atomically, retaining live grants for unchanged folders."""
    previous = {p: p for p in host.codex_projects.values()}
    projects = {}
    if host.codex_enabled and isinstance(entries, list) and len(entries) <= 64:
        for entry in entries:
            if not isinstance(entry, dict):
                continue
            project = Project.select(entry.get("path"))
            if (not project or str(project.root) != entry["path"]
                    or project.device != entry.get("device") or project.inode != entry.get("inode")):
                continue
            project = previous.get(project, project)
            projects[project.grant] = project
    host.codex_projects = projects


def report_grants(host, *, failed=False):
    devices = host.auth.devices
    granted = host.direct.granted()
    ids = [devices.fingerprint(pub) for pub in devices.public_keys() if pub in granted]
    keys = {devices.fingerprint(pub): hashlib.sha256(key).hexdigest() for pub in granted
            if (key := devices.login_key(pub, approved=False))}
    approved = [devices.fingerprint(pub) for pub in granted if devices.login_key(pub)]
    emit("p2p_grants", devices=ids, remaining=host.direct.remaining(), failed=failed,
         loginKeys=keys, loginGranted=approved)


async def change_grant(host, command):
    action, _, fingerprint = command.partition(" ")
    digest = None
    if action == "login-grant":
        fingerprint, _, digest = fingerprint.partition(" ")
    devices = host.auth.devices
    matches = [pub for pub in devices.public_keys() if devices.fingerprint(pub) == fingerprint]
    ok = False
    if len(matches) == 1:
        if action == "p2p-grant":
            if not host.check_lock(force=True):
                ok = await host.direct.grant(matches[0])
        elif action == "p2p-revoke":
            ok = await host.direct.revoke(matches[0])
        elif action in ("login-grant", "login-revoke"):
            ok = await host.direct.change_login(matches[0], digest)
    report_grants(host, failed=not ok)


async def commands(host, pin, actions, pilot):
    # This private pipe closes automatically if the app crashes or quits.
    reader = asyncio.StreamReader(limit=256 * 1024)
    transport, _ = await asyncio.get_running_loop().connect_read_pipe(
        lambda: asyncio.StreamReaderProtocol(reader),sys.stdin.buffer)
    try:
        while not host.done.is_set():
            line = await reader.readline()
            if not line:
                break
            command = line.decode("utf8",errors="replace").strip()
            if command.startswith("{"):
                answer = json.loads(command)
                if "p2p" in answer:
                    await host.direct.configure(answer["p2p"])
                    report_grants(host)
                    continue
                if answer.get("desktopText") is True:
                    if host.session and host.session.desktop_text:
                        host.session.desktop_text.finish(answer.get("request"), answer.get("ok"),
                                                         hint=answer.get("hint", False),
                                                         live=answer.get("live", False),
                                                         window=answer.get("window", False))
                    continue
                if "codexProjects" in answer:
                    set_codex_projects(host, answer["codexProjects"])
                    continue
                if isinstance(answer.get("pilot"), dict):
                    pilot.finish(answer.get("request"), answer["pilot"])
                    continue
                actions.finish(answer.get("request"),answer.get("ok") is True,answer.get("message",""))
                continue
            if command == "stop":
                break
            if command in ("codex-on", "codex-off"):
                host.codex_enabled = command == "codex-on"
                if not host.codex_enabled:
                    host.codex_projects = {}
            elif command in ("duplex-on", "duplex-off"):
                enable_duplex(host, command == "duplex-on")
            elif command in ("files-on", "files-off"):
                host.files_enabled = command == "files-on"
            elif command in ("clicks-on", "clicks-off"):
                enable_pointer(host, command == "clicks-on")
            elif command in ("text-on", "text-off"):
                enable_text(host, command == "text-on")
            elif command in ("spaces-on", "spaces-off"):
                enable_spaces(host, command == "spaces-on")
            elif command in ("screen-lock", "screen-unlock"):
                host.lock_signal = command == "screen-lock"
                host.check_lock(force=True)
                continue
            if command == "pair" and not host.session and not host.check_lock(force=True):
                host.auth.renew()
                suffix = "." + pin if pin else ""
                emit("pair", link=host.origin+"/#"+host.auth.token+suffix)
            elif command == "cancel":
                host.auth.token=""
            elif command.startswith(("p2p-grant ", "p2p-revoke ", "login-grant ", "login-revoke ")):
                await change_grant(host, command)
            elif command.startswith("revoke "):
                if host.device and host.auth.devices.fingerprint(host.device) == command[7:]:
                    host.session.cancel_drag()
                    host.session.invalidate_text()
                host.auth.devices.revoke(command[7:])
                await host.direct.reconcile()
                report_grants(host)
            elif command == "revoke-all":
                if host.session:
                    host.session.cancel_drag()
                    host.session.invalidate_text()
                host.auth.devices.revoke_all()
                await host.direct.reconcile()
                report_grants(host)
                host.auth.token=""
    finally:
        transport.close()
        host.done.set()


async def supervise(host, pin, proxy):
    last=None
    previous=False
    def pilot_event(event, **fields):
        # Publish the paired identity before a request can arrive on a fresh session.
        nonlocal last
        last=report(host)
        emit("status", **last)
        emit(event, **fields)

    host.direct = DirectHost(host, emit)
    host.direct.login_changed = lambda: report_grants(host)
    await host.direct.reconcile()
    pilot=Pilot(host, pilot_event)
    host.pilot_handler=pilot.request
    actions=Actions()
    host.action_handler=actions.request
    emit("ready", endpoint=host.origin, locked=host.check_lock(force=True))
    report_grants(host)
    task=asyncio.create_task(commands(host,pin,actions,pilot))
    monitor=asyncio.create_task(host.wait())
    try:
        while not host.done.is_set():
            if proxy and proxy.returncode is not None:
                raise RuntimeError("Tailscale 已退出，请检查连接后重新启动。")
            if monitor.done():
                monitor.result()
                break
            if host.auth.token and time.monotonic() >= host.auth.expires:
                host.auth.token=""
            if previous and not host.auth.token:
                emit("expired")
            previous=bool(host.auth.token)
            snapshot=report(host)
            if snapshot != last:
                emit("status",**snapshot)
                last=snapshot
            await asyncio.sleep(.15)
    finally:
        host.done.set()
        for worker in (task,monitor):
            worker.cancel()
        await asyncio.gather(task,monitor,return_exceptions=True)
        await host.direct.stop()


def main():
    os.umask(0o077)
    if sys.argv[1:]==["--self-check"]:
        import voice_rtc
        if getattr(sys, "frozen", False) and sys.platform == "darwin":
            decoder = voice_rtc.voice_opus.Decoder()
            assert len(decoder.decode(b"\xf8\xff\xfe")) == voice_rtc.SAMPLES * 2
        import sounddevice as sd
        import lan
        assert CAPTURE.is_file()
        assert len(lan.server_identity("192.168.1.10")[1])==64
        emit("ok", audio=sd.get_portaudio_version()[0])
        return
    options=relay.parse()
    if sys.stdin.isatty() or sys.stdout.isatty():
        raise RuntimeError("Launch the menu app instead.")
    asyncio.run(relay.run(options,supervise))


if __name__=="__main__":
    try:
        main()
    except BrokenPipeError:
        pass
    except Exception as exc:
        message = "麦克风设备不可用，请切换到测音模式。" if "PortAudio" in type(exc).__name__ else "无法启动，请检查网络、端口和系统权限。"
        if isinstance(exc, RuntimeError):
            message=str(exc)
        if isinstance(exc, OSError):
            message="无法监听端口或访问配对数据。请检查是否已启动了另一个主机。"
        emit("failure",error=message,action=getattr(exc,"action",""))
        sys.exit(1)
