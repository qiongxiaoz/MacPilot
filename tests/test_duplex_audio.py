"""Exercise the paired desktop audio path with synthetic pipes, never a real device."""
import asyncio
import json
import struct
import sys
import unittest
from types import SimpleNamespace
from unittest.mock import AsyncMock, patch

from aiohttp import WSMsgType

import desktop
from duplex_audio import DuplexAudio
from media import Screen, Voice
from relay import Host, SocketSession


class Socket:
    def __init__(self):
        self.events = []
        self.incoming = []

    async def send_str(self, data):
        self.events.append(json.loads(data))

    async def send_bytes(self, data):
        self.events.append(data)

    async def __aiter__(self):
        for data in self.incoming:
            kind = WSMsgType.BINARY if isinstance(data, bytes) else WSMsgType.TEXT
            yield SimpleNamespace(type=kind, data=data)
        self.incoming.clear()


class SyntheticAudio(DuplexAudio):
    script = r"import os, sys; os.write(1, b'READY\n' + b'\x11\x22'*960); sys.stdin.buffer.read()"

    async def spawn(self):
        self.spawned = await asyncio.create_subprocess_exec(
            sys.executable, "-I", "-S", "-c", self.script,
            stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE)
        return self.spawned


class DuplexTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.now = 10.
        host = self.host = Host("", SimpleNamespace(state_dir=None), lock_probe=lambda: False)
        self.addCleanup(host.auth.devices.db.close)
        host.device = b"paired"
        host.auth.devices.remember(host.device)
        self.socket = Socket()
        voice = Voice("meter", lambda: self.now)
        voice.mode = "mobile"  # no hardware stream
        s = host.session = self.session = SocketSession(Screen("main", 1280, 6), voice, self.socket)
        s.lock_check = host.check_lock
        self.addAsyncCleanup(s.close)
        s.duplex = self.audio = SyntheticAudio(host, s, host.device)
        self.audio.installed = True
        s.sequence = s.video.frames = 1
        self.socket.incoming = ["ack:1"]
        await s.listen()
        voice.tick()
        self.writer = asyncio.create_task(s.send_loop())
        self.addAsyncCleanup(self.stop_task, self.writer)

    async def stop_task(self, task):
        task.cancel()
        await asyncio.gather(task, return_exceptions=True)

    def send(self, kind, **fields):
        self.session.receive(json.dumps(dict(type=kind, beacon=self.session.voice.beacon, **fields)))

    async def wait_for(self, condition):
        async with asyncio.timeout(2):
            while not condition():
                await asyncio.sleep(.005)

    def start(self, press=1):
        desktop.enable_duplex(self.host, True)
        self.send("down", press=press, duplex=True)
        self.assertEqual(self.audio.press, press)

    async def connected(self):
        self.start()
        await self.wait_for(lambda: self.audio.ready)
        return self.audio.spawned

    async def test_opt_in_requires_mobile_paired_live_desktop_without_other_call(self):
        self.send("down", press=1, duplex=True)
        self.assertFalse(self.session.voice.id)
        desktop.enable_duplex(self.host, True)
        for obj, attr, value in (
            (self.audio, "installed", False), (self.session.voice, "mode", "blackhole"),
            (self.session.voice, "mode", "off"), (self.session, "acked", 0),
            (self.session, "last_ack", 0.), (self.session.video, "frames", 0),
            (self.session, "video", None), (self.host, "device", b"other"),
            (self.host, "codex_device", self.host.device), (self.host, "codex_links", 1),
        ):
            with self.subTest(attr=attr), patch.object(obj, attr, value):
                self.send("down", press=1, duplex=True)
                self.assertFalse(self.session.voice.id)
                self.assertIsNone(self.audio.task)
                await self.session.outbox.join()
        self.host.auth.devices.revoke_all()
        self.send("down", press=1, duplex=True)
        self.assertFalse(self.session.voice.id)
        self.assertIsNone(self.audio.task)

    async def test_standard_press_keeps_legacy_rules_and_no_return_audio(self):
        desktop.enable_duplex(self.host, True)
        self.send("down", press=1, duplex="true")
        self.assertFalse(self.session.voice.id)
        self.send("down", press=1)
        self.assertTrue(desktop.report(self.host)["voiceBlocksInput"])
        self.assertFalse(desktop.report(self.host)["duplexActive"])
        self.assertIsNone(self.audio.task)
        self.send("up", press=1)
        self.send("down", press=1, duplex=True)
        self.assertFalse(self.session.voice.id)  # replay
        self.now += .36
        self.send("down", press=2, duplex=True)
        self.assertFalse(self.session.voice.id)  # stale beacon

    @patch("desktop.emit")
    async def test_gate_ready_pcm_and_independent_mouse_and_space_permissions(self, emit):
        s = self.session
        press = 0x1020304
        self.start(press)
        packet = struct.pack(">III", press, 1, s.voice.beacon) + bytes(960)
        self.socket.incoming.append(packet)
        await s.listen()
        self.assertEqual(s.voice.packets, 0)
        self.assertTrue(s.voice_blocks_input)
        await self.wait_for(lambda: len(self.socket.events) == 3)
        self.assertEqual(self.socket.events, [
            dict(type="gate", press=press, denied=0),
            dict(type="duplex", press=press, state="ready"),
            struct.pack(">II", 0, press) + b"\x11\x22"*960])
        self.socket.incoming.extend([packet, packet])
        await s.listen()
        self.assertEqual(s.voice.packets, 1)
        self.assertTrue(desktop.report(self.host)["duplexActive"])
        self.assertFalse(desktop.report(self.host)["voiceBlocksInput"])
        self.send("pointer", action="click", x=.5, y=.5)
        self.send("space", direction="left")
        emit.assert_not_called()
        desktop.enable_pointer(self.host, True)
        desktop.enable_spaces(self.host, True)
        self.send("pointer", action="click", x=.5, y=.5)
        self.send("space", direction="left")
        self.assertEqual([e.args[0] for e in emit.call_args_list], ["pointer", "space"])
        self.send("pointer", action="scroll", x=.25, y=.6, dy=-.125)
        self.assertEqual(emit.call_args.kwargs["action"], "scroll")
        self.assertEqual(emit.call_args.kwargs["dy"], -.125)
        self.assertTrue(s.duplex_active)
        self.now += .3
        s.voice.tick()
        self.send("pong", press=press)
        self.now += .3
        self.assertTrue(s.duplex_active)  # a muted phone keeps the return channel
        self.send("up", press=press)
        self.assertEqual(s.voice.id, 0)
        await self.wait_for(lambda: not self.audio.task)
        self.assertEqual(self.audio.spawned.returncode, 0)
        self.assertEqual(self.socket.events[-2:], [
            dict(type="duplex", press=press, state="ended"), dict(type="gate", press=0)])

    async def test_failure_codes_do_not_fall_back_to_ordinary_microphone(self):
        for press, state in enumerate(("unsupported", "codex", "permission", "input", "unavailable"), 2):
            self.audio.script = f"raise SystemExit({press})"
            self.start(press)
            await self.wait_for(lambda: not self.audio.task)
            await self.session.outbox.join()
            self.assertEqual(self.session.voice.id, 0)
            self.assertEqual(self.socket.events[-2], dict(type="duplex", press=press, state=state))
        self.assertFalse(any(isinstance(e, bytes) for e in self.socket.events))

    async def test_revocation_immediately_closes_audio_but_keeps_video(self):
        proc = await self.connected()
        desktop.enable_duplex(self.host, False)
        self.assertFalse(self.session.voice.id)
        await self.wait_for(lambda: not self.audio.task)
        self.assertEqual(proc.returncode, 0)
        self.assertFalse(self.session.finished.is_set())

    async def assert_monitor_stops_audio(self):
        monitor = asyncio.create_task(self.session.monitor())
        self.addAsyncCleanup(self.stop_task, monitor)
        await self.wait_for(lambda: not self.audio.task)
        self.assertEqual(self.audio.spawned.returncode, 0)
        self.assertFalse(self.session.voice.id)
        self.assertFalse(self.session.finished.is_set())

    async def test_expired_press(self):
        await self.connected()
        self.now += .46
        await self.assert_monitor_stops_audio()

    async def test_stalled_video(self):
        await self.connected()
        self.session.last_ack = 0.
        await self.assert_monitor_stops_audio()

    async def test_removed_device(self):
        await self.connected()
        self.host.auth.devices.revoke_all()
        await self.assert_monitor_stops_audio()

    async def test_tick_and_redial_ignore_stale_release_and_audio(self):
        desktop.enable_duplex(self.host, True)
        monitor = asyncio.create_task(self.session.monitor())
        self.addAsyncCleanup(self.stop_task, monitor)
        await self.wait_for(lambda: self.socket.events)
        self.assertTrue(self.socket.events[0]["duplex"])
        await self.connected()
        self.send("up", press=1)
        await self.wait_for(lambda: not self.audio.task)
        self.start(2)
        await self.wait_for(lambda: self.audio.ready)
        self.send("up", press=1)
        self.socket.incoming.append(struct.pack(">III", 1, 1, self.session.voice.beacon) + bytes(960))
        await self.session.listen()
        self.assertEqual(self.session.voice.id, 2)
        self.assertEqual(self.session.voice.packets, 0)
        await self.session.close()
        self.assertEqual(self.audio.spawned.returncode, 0)

    async def test_lock_ends_session_and_excludes_standalone_voice(self):
        proc = await self.connected()
        ws = AsyncMock()
        request = SimpleNamespace(path="/codex-project", host="", headers={"Origin": ""})
        with patch("relay.web.WebSocketResponse", return_value=ws), \
                patch.object(self.host.auth, "verify", AsyncMock(return_value=(self.host.device, "resume"))), \
                patch("relay.codex_voice.serve") as serve:
            await self.host.socket(request)
            serve.assert_not_called()
            ws.close.assert_awaited_once_with(code=1013)
        self.host.lock_signal = True
        self.host.check_lock(force=True)
        self.assertTrue(self.session.finished.is_set())
        await self.wait_for(lambda: not self.audio.task)
        self.assertEqual(proc.returncode, 0)

    async def test_release_during_startup_reaps_a_late_unresponsive_process(self):
        started, proceed = asyncio.Event(), asyncio.Event()
        self.audio.script = "import time; time.sleep(10)"
        spawn = self.audio.spawn

        async def delayed_spawn():
            started.set()
            await proceed.wait()
            return await spawn()

        with patch.object(self.audio, "spawn", delayed_spawn):
            self.start()
            await asyncio.wait_for(started.wait(), 1)
            self.send("up", press=1)
            proceed.set()
            await self.wait_for(lambda: not self.audio.task)
        self.assertLess(self.audio.spawned.returncode, 0)
        self.assertFalse(self.session.voice.id)
        self.assertNotIn("ready", [e.get("state") for e in self.socket.events])

    async def test_short_return_stall_skips_old_speech_and_keeps_latest_frames(self):
        # The first packet is already on the wire. Eight more arrive together
        # while the transport is busy with a desktop frame.
        self.audio.script = (
            "import os, sys\n"
            "os.write(1, b'READY\\n' + bytes(1920))\n"
            "if sys.stdin.buffer.read(1):\n"
            "    os.write(1, b''.join(bytes([n])*1920 for n in range(1,9)))\n"
            "    sys.stdin.buffer.read()\n")
        heard = []

        async def delayed(data):
            heard.append(data[8])
            if len(heard) == 1:
                self.audio.spawned.stdin.write(b'1')
                await asyncio.sleep(.04)

        self.socket.send_bytes = delayed
        self.start()
        await self.wait_for(lambda: 8 in heard)
        self.assertEqual(heard, [0, 7, 8])
        self.assertTrue(self.session.duplex_active)
        self.send("up", press=1)
        await self.wait_for(lambda: not self.audio.task)

    async def test_blocked_return_writer_releases_audio_without_ending_desktop(self):
        async def stalled(data):
            await asyncio.Event().wait()

        self.socket.send_bytes = stalled
        proc = await self.connected()
        await self.wait_for(lambda: not self.audio.task)
        self.assertEqual(proc.returncode, 0)
        self.assertEqual(self.session.voice.id, 0)
        self.assertFalse(self.session.finished.is_set())
