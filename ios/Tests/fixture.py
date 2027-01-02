"""Local integration test fixture. No display capture, microphone or persistent credentials."""

import asyncio
import json
import struct
import pathlib
import re
import subprocess
import sys
import ssl
from types import SimpleNamespace
from aiohttp import web

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[2]))
from relay import SocketSession
from duplex_audio import DuplexAudio
from desktop_text import DesktopText
from media import Packet, Screen, Voice
from lan import server_identity
from pairing import Auth


def test_frame():
    try:
        return subprocess.check_output([
            "ffmpeg", "-loglevel", "error", "-f", "lavfi", "-i", "testsrc2=size=640x360",
            "-frames:v", "1", "-c:v", "libx264", "-profile:v", "baseline", "-f", "h264", "-"
        ])
    except FileNotFoundError:
        # The Mac development environment also ships FFmpeg through PyAV.
        from fractions import Fraction
        import av
        graph = av.filter.Graph()
        source = graph.add("testsrc2", "size=640x360")
        sink = graph.add("buffersink")
        source.link_to(sink)
        graph.configure()
        frame = sink.pull()
        encoder = av.CodecContext.create("libx264", "w")
        encoder.width, encoder.height = frame.width, frame.height
        encoder.pix_fmt, encoder.time_base = "yuv420p", Fraction(1, 30)
        encoder.options = {"profile": "baseline"}
        return b"".join(bytes(packet) for packet in encoder.encode(frame) + encoder.encode(None))


class Synthetic(Screen):
    def __init__(self):
        super().__init__("unused", 640, 1)
        # Use a static synthetic frame. Convert alternate 3-byte separator form
        # to the Mac host's 4-byte Annex B convention.
        frame = test_frame()
        self.nals = b"".join(b"\x00\x00\x00\x01" + n for n in re.split(b"\x00\x00\x00?\x01", frame) if n)

    async def recv(self):
        await asyncio.sleep(1/30)
        p = Packet(self.nals, self.frames * 3000, True)
        self.frames += 1
        return p


class SilentDuplex(DuplexAudio):
    """Exercise gate, readiness, framing and shutdown without opening any Mac audio device."""
    async def spawn(self):
        return await asyncio.create_subprocess_exec(
            sys.executable, "-u", "-c",
            "import select,sys\nprint('READY')\n"
            "while not select.select([sys.stdin],[],[],.020)[0]: sys.stdout.buffer.write(bytes(1920))",
            stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE)


class TestSession(SocketSession):
    """Never delegate Skydive requests to the Mac desktop helper."""

    pause_until = 0.
    legacy_text = False

    def send(self, **payload):
        if payload.get("type") == "tick":
            if asyncio.get_running_loop().time() < self.pause_until:
                return
            payload["skydive"] = True
            if self.legacy_text:
                payload.pop("desktopLive", None)
        super().send(**payload)

    def receive(self, raw):
        message = json.loads(raw)
        if self.legacy_text and message.get("type") == "desktopText":
            # Simulate an old host that understands only one-shot insertion.
            message.pop("visual", None)
            message.pop("live", None)
            raw = json.dumps(message, ensure_ascii=False)
        if message.get("type") != "skydive":
            super().receive(raw)
            return
        action = message.get("action")
        if action not in {"open", "listen", "end", "shortcut"} or not self.voice.fresh(message.get("beacon")):
            self.send(type="skydive", action=action, ok=False, message="stale")
            return
        print("simulated:", action, flush=True)
        self.send(type="skydive", action=action, ok=action != "listen", message="mock " + action)


class VolatileDevices:
    def __init__(self):
        self.keys = set()
        self.recovery = set()

    def known(self, key):
        return key in self.keys

    def remember(self, key):
        self.keys.add(key)


devices = VolatileDevices()


class TestAuth(Auth):
    """Loopback-only scenarios selected by distinct synthetic enrollment codes."""
    scenario = "x"

    def allowed(self, hello, pub):
        for mode in ("L", "D", "C", "A", "R", "P", "B", "T", "H", "K"):
            if hello.get("token") == mode * 32:
                self.token = mode * 32
                self.scenario = mode
                break
        return super().allowed(hello, pub)


async def simulate_lock(ws, scenario):
    if scenario == "A":
        # Synthetic transition after starting a stream, with no system lock.
        screen = Synthetic()
        for seq in range(1, 6):
            packet = await screen.recv()
            await ws.send_bytes(struct.pack(">IIB", seq, packet.pts, 1) + packet.payload)
            await ws.send_json(dict(type="tick", mode="meter", beacon=seq, press=0, peak=0))
            if not (await ws.receive_str(timeout=2)).startswith("ack:"):
                raise ValueError("Missing ACK")
            await ws.receive_json(timeout=2)
        await screen.close()
    if scenario != "C":
        await ws.send_json(dict(type="locked", sharing=scenario != "D", tailnet=True,
                                url="screens://never-use.invalid", host="never-use.invalid"))
    await ws.close(code=4001)


async def socket(request):
    if request.headers.get("Origin") != "http://127.0.0.1:18861":
        raise web.HTTPForbidden()
    ws = web.WebSocketResponse(max_msg_size=2048, compress=False)
    await ws.prepare(request)
    auth = TestAuth(devices)
    auth.token = "x" * 32  # A fresh test-only enrollment for each connection.
    accepted = await auth.verify(ws)
    if not accepted:
        await ws.close(code=1008)
        return ws
    auth.commit(*accepted)
    if auth.scenario == "H":
        devices.recovery.add(accepted[0])
    if accepted[0] in devices.recovery:
        auth.scenario = "B"
    print("verified", accepted[1], flush=True)
    await ws.send_json({"type": "ready"})
    if auth.scenario not in ("x","R","P","B","T","K"):
        await simulate_lock(ws, auth.scenario)
        return ws
    session = TestSession(Synthetic(), Voice("meter"), ws)
    # Report accepted swipes only to this loopback test, never to a Mac event sink.
    switches = request.app["swipes"]
    switches.clear()
    session.space = lambda _, direction: switches.append(direction)
    # Advertise control only in the pointer test. Never send desktop input.
    pointer = request.app["pointer"]
    pointer.clear()
    if auth.scenario in ("P","B","T","K"):
        session.click = lambda x, y: pointer.update(action="click", x=x, y=y)
        session.pointer = lambda action, x, y, dy=0: pointer.update(action=action, x=x, y=y, dy=dy)
    if auth.scenario in ("B","T","K"):
        session.voice.mode = "mobile"  # Meter sink constructed above, with no hardware stream.
        request.app["duplex"]["meter"] = session.voice
        if accepted[0] in devices.recovery:
            request.app["duplex"]["recovery"] = session
        host = SimpleNamespace(auth=auth, device=accepted[0], session=session, duplex_enabled=True,
                               done=asyncio.Event(), codex_links=set(), codex_device=None, check_lock=lambda force=False: False)
        session.duplex = SilentDuplex(host, session, accepted[0])
        session.duplex.installed = True
        if auth.scenario == "K":
            edits = 0

            def simulate_live(event, **fields):
                nonlocal edits
                finish = session.desktop_text.finish
                request_id = fields["request"]
                action = fields["action"]
                if action == "focus":
                    opaque = .38 < pointer.get("x", 0) < .44
                    if not fields.get("live"):
                        finish(request_id, False)
                    elif fields["auto"] and opaque:
                        # A blink alone can never authorize typing.
                        finish(request_id, False, hint=True)
                        if fields.get("visual"):
                            session.video.on_caret(request_id)
                            pointer.update(action="hint")
                    else:
                        finish(request_id, True, live=True, window=opaque)
                    return
                edits += 1
                ok = action == "backspace" or (action == "type" and fields.get("text") == "你好 👋")
                pointer.update(action=action if ok else "invalid", count=edits)
                finish(request_id, ok)

            host.text_handler = simulate_live
            session.desktop_text = DesktopText(host, session, accepted[0])
        if auth.scenario == "T":
            session.legacy_text = True
            first_manual = True
            inserted = 0

            def simulate_text(event, **fields):
                nonlocal first_manual, inserted
                # Check only the known synthetic phrase. Never persist or echo input.
                ok = fields["action"] == "focus" or fields.get("text") == "你好 Mac 👋"
                if fields["action"] == "focus" and not fields["auto"] and first_manual:
                    # No editable element under the first manual request.
                    first_manual = ok = False
                if ok and fields["action"] == "insert":
                    inserted += 1
                    pointer.update(action="insert", count=inserted)
                session.desktop_text.finish(fields["request"], ok)

            host.text_handler = simulate_text
            session.desktop_text = DesktopText(host, session, accepted[0])
    if auth.scenario == "R":
        # Interrupt only initial enrollment. A manual resume uses normal playback.
        asyncio.get_running_loop().call_later(1.6,session.end)
    try:
        await session.stream()
    except ConnectionResetError:
        # The simulator may close while a synthetic frame is being written.
        if not (ws.closed or ws.exception() or session.acked):
            raise
    finally:
        if request.app["duplex"].get("meter") is session.voice:
            request.app["duplex"].clear()
        print("acknowledged", session.acked, "audio packets", session.voice.packets,
              "view", session.video.rect, flush=True)
        await session.close()
    return ws


async def voice(request):
    """Same paired simulator as the desktop. Exchange silence, never contact Codex."""
    if request.headers.get("Origin") != "http://127.0.0.1:18861":
        raise web.HTTPForbidden()
    ws = web.WebSocketResponse(max_msg_size=4096, compress=False)
    await ws.prepare(request)
    accepted = await TestAuth(devices).verify(ws)
    if not accepted or accepted[1] != "resume":
        await ws.close(code=4003)
        return ws
    await ws.send_json({"type": "ready"})
    frames = 0
    async for msg in ws:
        if msg.type == web.WSMsgType.TEXT and msg.json() == {"type": "hangup"}:
            break
        if msg.type != web.WSMsgType.BINARY or len(msg.data) != 1920:
            await ws.close(code=1008)
            break
        frames += 1
        if frames <= 10:
            await ws.send_bytes(struct.pack(">IB", 24000, 1) + bytes(1920))
    print("simulated Codex call, microphone packets", frames, flush=True)
    return ws


async def certificate(_):
    # Retrieve only the public leaf from the real Mac identity over loopback.
    # XCTest checks the DER digest against the Mac pin and verifies Apple trust.
    context, pin = server_identity("192.168.7.21")
    server = await asyncio.start_server(lambda _, w: w.close(), "127.0.0.1", 0, ssl=context)
    async with server:
        address = server.sockets[0].getsockname()
        pem = await asyncio.to_thread(ssl.get_server_certificate, address, timeout=2)
    return web.Response(body=ssl.PEM_cert_to_DER_cert(pem), headers={"X-Leaf-Digest": pin})


async def gap(request):
    # Only affect the synthetic recovery scenario on this loopback-only server.
    session = request.app["duplex"].get("recovery")
    if not session or session.finished.is_set():
        raise web.HTTPConflict()
    duration = {"brief": .55, "pause": 1.8, "disconnect": 6.5}[request.match_info["kind"]]
    session.pause_until = asyncio.get_running_loop().time() + duration
    return web.Response(status=204)


async def health(request):
    meter = request.app["duplex"].get("meter")
    return web.Response(text="diverelay-test", headers={"X-Test-Spaces": ",".join(request.app["swipes"]),
                                                        "X-Test-Uplink": str(meter.packets if meter else -1),
                                                        "X-Test-Pointer": json.dumps(request.app["pointer"])})


if __name__ == "__main__":
    app = web.Application()
    app["swipes"] = []
    app["pointer"] = {}
    app["duplex"] = {}
    app.router.add_get("/fixture", health)
    app.router.add_post("/fixture/gap/{kind:brief|pause|disconnect}", gap)
    app.router.add_get("/certificate", certificate)
    app.router.add_get("/stream", socket)
    app.router.add_get("/codex-voice", voice)
    web.run_app(app, host="127.0.0.1", port=18861, access_log=None)
