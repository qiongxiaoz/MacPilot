"""Exercise the paired desktop audio path with synthetic pipes, never a real device."""
import asyncio
import time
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

    async def test_recoverable_duplex_pauses_then_resumes_only_fresh_audio(self):
        desktop.enable_duplex(self.host, True)
        self.send("down", press=1, duplex=True, voiceGrace=True)
        await self.wait_for(lambda: self.audio.ready)
        helper = self.audio.spawned
        original = self.session.voice.beacon
        self.now += .48
        monitor = asyncio.create_task(self.session.monitor())
        self.addAsyncCleanup(self.stop_task, monitor)
        await self.wait_for(lambda: any(isinstance(e,dict) and e.get("type")=="tick"
                                        for e in self.socket.events))
        tick = next(e for e in self.socket.events if isinstance(e,dict) and e["type"]=="tick")
        self.assertEqual(tick["press"], 1)
        self.assertTrue(tick["voiceGrace"] and tick["voicePaused"])
        self.assertIsNone(helper.returncode)
        self.assertFalse(self.session.finished.is_set())
        current = tick["beacon"]
        def feed(beacon, sequence):
            return self.session.voice.feed(struct.pack(">III", 1, sequence, beacon)+bytes(960))
        self.assertFalse(feed(current, 1))
        self.session.receive(json.dumps(dict(type="pong",press=1,beacon=original)))
        self.assertFalse(feed(current, 2))
        self.send("pong", press=1)
        self.assertTrue(feed(current, 3))
        self.assertFalse(feed(original, 4))
        await self.wait_for(lambda: any(isinstance(e,dict) and e.get("ackBeacon")==current
                                        and not e["voicePaused"] for e in self.socket.events))
        self.assertTrue(self.session.duplex_active)
        self.assertIsNone(helper.returncode)
        self.send("up", press=1)
        self.send("pong", press=1)
        self.assertFalse(feed(current, 5))
        await self.wait_for(lambda: helper.returncode is not None)

    async def test_slow_pongs_keep_only_the_duplex_session_until_fresh_audio(self):
        desktop.enable_duplex(self.host, True)
        self.send("down", press=1, duplex=True, voiceGrace=True)
        await self.wait_for(lambda: self.audio.ready)
        s = self.session
        # Every reply is late for audio, but video and this press keep making
        # progress for longer than a full viewer timeout.
        for i in range(12):
            self.now += .48
            self.send("pong", press=1)
            s.sequence += 1
            self.socket.incoming.append(f"ack:{s.sequence}")
            await s.listen()
            current = s.voice.tick()
            self.assertTrue(s.duplex_active)
            self.assertTrue(s.voice.paused)
            self.assertFalse(s.voice.feed(struct.pack(">III", 1, i, current) + bytes(960)))
        self.send("pong", press=1)
        self.assertFalse(s.voice.paused)
        self.assertTrue(s.voice.feed(struct.pack(">III", 1, 12, current) + bytes(960)))
        self.send("up", press=1)

    async def test_expired_press_does_not_close_desktop_with_live_pongs(self):
        desktop.enable_duplex(self.host, True)
        self.send("down", press=1, duplex=True, voiceGrace=True)
        await self.wait_for(lambda: self.audio.ready)
        self.send("pong", press=1)
        self.now += 4.8
        self.send("pong", press=1)  # duplicate
        self.session.voice.tick()
        self.send("pong", press=0)  # alive, but no longer holding the press
        self.now += .3
        await self.assert_monitor_stops_audio()
        self.assertFalse(self.session.timed_out)
        self.send("pong", press=1)
        self.assertFalse(self.session.voice.id)

    async def test_old_heartbeat_down_can_retry_but_a_released_press_cannot(self):
        self.now += .4
        self.send("down",press=1,voiceGrace=True)
        await self.session.outbox.join()
        self.assertEqual(self.socket.events[-1],dict(type="gate",press=0,denied=1,stale=True))
        self.assertFalse(self.session.voice.id)
        self.session.voice.tick()
        self.send("down",press=1,voiceGrace=True)
        self.assertEqual(self.session.voice.id,1)
        self.now += .8
        self.session.voice.tick()
        self.assertTrue(self.session.voice.paused)
        self.send("up",press=1)
        self.send("pong",press=1)
        self.send("down",press=1,voiceGrace=True)
        await self.session.outbox.join()
        self.assertEqual(self.socket.events[-1],dict(type="gate",press=0,denied=1))
        self.assertEqual(self.session.voice.id,0)

    async def test_expired_press(self):
        await self.connected()
        self.now += .46
        await self.assert_monitor_stops_audio()

    async def test_recoverable_video_gap_needs_a_new_ack_and_live_heartbeat(self):
        desktop.enable_duplex(self.host,True)
        self.send("down", press=1, duplex=True, voiceGrace=True)
        await self.wait_for(lambda: self.audio.ready)
        self.session.last_ack = time.monotonic() - 1.7
        monitor = asyncio.create_task(self.session.monitor())
        self.addAsyncCleanup(self.stop_task, monitor)
        await self.wait_for(lambda: self.session.voice.beacon > 1)
        self.assertEqual(self.session.voice.id,1)
        self.assertTrue(self.session.voice.paused)
        self.send("pong", press=1)
        self.assertTrue(self.session.voice.paused)
        self.session.sequence += 1
        self.socket.incoming.append("ack:2")
        await self.session.listen()
        self.assertTrue(self.session.voice.paused)
        await self.wait_for(lambda: self.session.voice.beacon > 2)
        self.send("pong", press=1)
        self.assertFalse(self.session.voice.paused)
        self.assertTrue(self.session.duplex_active)
        self.send("up", press=1)

    async def let_audio_task_observe_expiry_first(self, *, desktop_alive):
        desktop.enable_duplex(self.host, True)
        self.audio.script = ("import os, sys; os.write(1, b'READY\\n' + bytes(1920)); "
                             "sys.stdin.buffer.read(1); os.write(1, bytes(1920)); sys.stdin.buffer.read()")
        self.send("down", press=1, duplex=True, voiceGrace=True)
        await self.wait_for(lambda: self.audio.ready)
        self.now += 4.8
        self.session.pong -= 5.1  # advance the viewer timeout alongside the voice clock
        if desktop_alive:
            self.session.voice.tick()
            self.send("pong", press=0)
        self.now += .3
        self.audio.spawned.stdin.write(b"x")
        await self.wait_for(lambda: not self.audio.task)

    async def test_lost_voice_lease_before_monitor_forces_reconnect_not_mic_failure(self):
        await self.let_audio_task_observe_expiry_first(desktop_alive=False)
        self.assertTrue(self.session.timed_out)
        self.assertTrue(self.session.finished.is_set())
        self.assertFalse(any(isinstance(e,dict) and e.get("state")=="unavailable"
                             for e in self.socket.events))

    async def test_audio_task_observing_expiry_first_preserves_a_live_desktop(self):
        await self.let_audio_task_observe_expiry_first(desktop_alive=True)
        self.assertFalse(self.session.timed_out)
        self.assertFalse(self.session.finished.is_set())
        self.assertFalse(self.session.voice.id)
        await self.session.outbox.join()
        self.assertIn(dict(type="duplex", press=1, state="ended"), self.socket.events)

    async def test_revoked_while_paused_never_resumes_or_requests_reconnect(self):
        desktop.enable_duplex(self.host, True)
        self.send("down", press=1, duplex=True, voiceGrace=True)
        await self.wait_for(lambda: self.audio.ready)
        self.now += .6
        self.assertTrue(self.session.voice.paused)
        self.host.auth.devices.revoke_all()
        await self.assert_monitor_stops_audio()
        self.assertFalse(self.session.timed_out)

    async def test_late_retry_after_release_is_still_rejected(self):
        self.now += .4
        self.send("down",press=1,voiceGrace=True)
        self.send("up",press=1)
        self.session.voice.tick()
        self.send("down",press=1,voiceGrace=True)
        self.assertEqual(self.session.voice.id,0)
        self.send("down",press=2,voiceGrace=True)
        self.assertEqual(self.session.voice.id,2)
        self.session.voice.tick()
        self.send("pong", press=1)
        self.assertNotEqual(self.session.voice.ack_beacon,self.session.voice.beacon)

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

    async def test_recoverable_return_stall_keeps_phone_audio_route(self):
        heard = asyncio.Event()
        async def delayed(data):
            await asyncio.sleep(.25)
            heard.set()
        self.socket.send_bytes = delayed
        desktop.enable_duplex(self.host, True)
        self.send("down",press=1,duplex=True,voiceGrace=True)
        await self.wait_for(lambda: self.audio.ready)
        await asyncio.sleep(.32)
        self.assertTrue(heard.is_set())
        self.assertTrue(self.session.duplex_active)
        self.send("up", press=1)
        await self.wait_for(lambda: not self.audio.task)

    async def test_isolated_return_timeout_keeps_responsive_desktop(self):
        async def write_timeout(data):
            self.send("pong", press=1)
            raise TimeoutError

        self.socket.send_bytes = write_timeout
        desktop.enable_duplex(self.host, True)
        self.send("down", press=1, duplex=True, voiceGrace=True)
        await self.wait_for(lambda: not self.audio.task)
        self.assertFalse(self.session.finished.is_set())
        self.assertFalse(self.session.voice.id)
        self.assertFalse(self.session.timed_out)

    async def test_blocked_return_writer_releases_audio_without_ending_desktop(self):
        async def stalled(data):
            await asyncio.Event().wait()

        self.socket.send_bytes = stalled
        proc = await self.connected()
        await self.wait_for(lambda: not self.audio.task)
        self.assertEqual(proc.returncode, 0)
        self.assertEqual(self.session.voice.id, 0)
        self.assertFalse(self.session.finished.is_set())
