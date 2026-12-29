"""Exercise the pointer protocol and native bridge without posting desktop input."""
import json
import types
import unittest
from unittest.mock import patch

from desktop import enable_pointer, enable_spaces, report
from media import Screen, Voice
from relay import Host, SocketSession


class PointerTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.now = 10.
        self.session = SocketSession(Screen("main", 1920, 12), Voice("meter", lambda: self.now), None)
        self.addAsyncCleanup(self.session.close)
        self.session.acked = self.session.video.frames = 1
        self.session.voice.tick()
        self.events = []
        self.session.pointer = lambda *event: self.events.append(event)
        self.session.click = lambda x, y: self.events.append(("click", x, y))

    def send(self, action, x=.5, y=.5, **fields):
        message = dict(type="pointer", action=action, x=x, y=y, beacon=self.session.voice.beacon)
        message.update(fields)
        with patch("relay.time.monotonic", lambda: self.now):
            self.session.receive(json.dumps(message))

    def test_moves_and_press_share_fresh_tick_but_press_cannot_replay(self):
        self.session.video.rect = (.625, .50, 2.)
        self.send("move", .25, 1)
        self.send("click", .25, 1)
        self.send("down")
        self.send("click", type="click")
        self.send("drag")
        self.send("up")
        self.assertEqual(self.events, [("move", .50, .75), ("click", .50, .75)])

    def test_vertical_scroll_anchor_zoom_rate_and_drag(self):
        self.session.video.rect = (.625, .50, 2.)
        self.send("scroll", .25, .75, dy=-.25)
        self.send("scroll", dy=.2)  # too soon
        self.now += .02
        self.send("scroll", .25, .75, dy=.125)
        self.send("down")
        self.now += .02
        self.send("scroll", dy=.2)
        self.assertEqual(self.events, [("scroll", .5, .625, -.125), ("scroll", .5, .625, .0625),
                                       ("down", .625, .5)])

    def test_invalid_stale_and_blocked_scroll(self):
        for dy in [None, "0.1", [], True, False, 0, .251, -.251, float("nan"), float("inf")]:
            self.send("scroll", dy=dy)
        self.send("scroll")
        self.send("scroll", x=-.1, dy=.1)
        self.send("scroll", beacon=0, dy=.1)
        self.send("scroll", dy=.1, type="click", x=2)
        self.session.acked = 0
        self.send("scroll", dy=.1)
        self.session.acked = 1
        self.send("talk", type="down", press=1)
        self.send("scroll", dy=.1)
        self.session.voice.mute()
        self.now += .4
        self.send("scroll", dy=.1)
        self.assertEqual(self.events, [])

    @patch("desktop.emit")
    def test_scroll_only_on_authorized_native_pointer(self, emit):
        host = Host("", types.SimpleNamespace(state_dir=None), lock_probe=lambda: False)
        self.addCleanup(host.auth.devices.db.close)
        host.session, host.device = self.session, b"paired"
        host.auth.devices.remember(host.device)
        enable_pointer(host, True)
        self.send("scroll", .8, .5, dy=-.125)
        self.assertEqual(emit.call_args.args, ("pointer",))
        self.assertEqual(emit.call_args.kwargs["action"], "scroll")
        self.assertEqual(emit.call_args.kwargs["dy"], -.125)
        self.now += .02
        enable_pointer(host, False)
        self.send("scroll", dy=.125)
        self.assertEqual(emit.call_count, 1)

    def test_drag_renewal_and_terminal_position(self):
        self.send("down")
        for i in range(1, 9):
            self.now += .15
            self.session.voice.tick()
            self.send("drag", x=i/10)
        self.send("up", x=.95)
        self.send("drag")
        self.session.cancel_drag()
        self.assertEqual([e[0] for e in self.events], ["down"]+["drag"]*8+["up"])
        self.assertEqual(self.events[-1], ("up", .95, .5))

    def test_unsafe_movement_is_rejected(self):
        for x in [True, False, None, -.01, 1.01, float("nan"), "1"]:
            self.send("down", x)
        self.send("invalid")
        self.send("down", beacon=True)
        self.send("down", beacon=100)
        self.session.acked = 0
        self.send("down")
        self.session.acked = 1
        self.session.video.frames = 0
        self.send("down")
        self.session.video.frames = 1
        self.now += .36
        self.send("down")
        self.assertFalse(self.events)

    def test_timeout_and_stale_up_release_at_last_safe_position(self):
        self.send("down")
        self.send("drag", .7, .4)
        self.now += .4
        self.send("up", .1, .1)
        self.assertEqual(self.events[-1], ("cancel", .7, .4))
        self.session.voice.tick()
        self.send("down", .2, .1)
        self.now += .56
        self.session.voice.tick()
        self.send("drag", 1, 1)
        self.assertEqual(self.events[-1][0], "cancel")
        self.assertAlmostEqual(self.events[-1][1], .2)
        self.assertAlmostEqual(self.events[-1][2], .1)
        self.assertIsNone(self.session.drag_point)

    def test_view_change_and_voice_preempt_drag(self):
        self.send("down")
        self.send("view", type="view", zoom=2)
        self.session.voice.tick()
        self.send("down")
        self.assertEqual([e[0] for e in self.events], ["down", "cancel"])
        self.now += .31
        self.session.voice.tick()
        self.send("down")
        self.send("talk", type="down", press=1)
        self.assertEqual(self.session.voice.id, 1)
        self.session.voice.tick()
        self.send("move")
        self.send("click")
        self.assertEqual([e[0] for e in self.events], ["down", "cancel"]*2)

    @patch("desktop.emit")
    def test_codex_on_desktop_phone_keeps_pointer_and_spaces(self, emit):
        host = Host("", types.SimpleNamespace(state_dir=None), lock_probe=lambda: False)
        self.addCleanup(host.auth.devices.db.close)
        host.session, host.device = self.session, b"desktop"
        host.auth.devices.remember(host.device)
        enable_pointer(host, True)
        enable_spaces(host, True)

        self.send("down")
        host.codex_device = host.device
        status = report(host)
        self.assertTrue(status["speaking"] and status["streaming"])
        self.assertFalse(status["voiceBlocksInput"])
        self.send("drag", x=.6)
        self.send("up")
        self.session.voice.tick()
        self.send("click")
        self.send("swipe", type="space", direction="right")
        self.assertEqual([(c.args[0], c.kwargs.get("action") or c.kwargs.get("direction"))
                          for c in emit.call_args_list],
                         [("pointer", action) for action in ("down", "drag", "up", "click")]
                         + [("space", "right")])
        host.codex_device = None
        self.assertFalse(report(host)["speaking"])
        self.assertFalse(report(host)["voiceBlocksInput"])

    @patch("desktop.emit")
    def test_codex_does_not_override_mic_or_another_phones_call(self, emit):
        host = Host("", types.SimpleNamespace(state_dir=None), lock_probe=lambda: False)
        self.addCleanup(host.auth.devices.db.close)
        host.session, host.device = self.session, b"desktop"
        host.auth.devices.remember(host.device)
        host.auth.devices.remember(b"other")
        enable_pointer(host, True)
        enable_spaces(host, True)
        host.codex_device = host.device
        self.send("down")
        self.send("talk", type="down", press=1)
        self.assertTrue(report(host)["voiceBlocksInput"])
        self.send("swipe", type="space", direction="right")
        self.send("move")
        self.session.voice.mute()
        host.codex_device = b"other"
        self.assertTrue(report(host)["voiceBlocksInput"])
        self.session.voice.tick()
        self.send("click")
        self.send("swipe", type="space", direction="left")
        self.assertEqual([c.kwargs["action"] for c in emit.call_args_list], ["down", "cancel"])

    @patch("desktop.emit")
    def test_native_opt_in_revocation_and_lock(self, emit):
        host = Host("", types.SimpleNamespace(state_dir=None), lock_probe=lambda: False)
        self.addCleanup(host.auth.devices.db.close)
        host.session, host.device = self.session, b"paired"
        host.auth.devices.remember(host.device)
        enable_pointer(host, True)
        self.send("down")
        enable_pointer(host, False)
        self.session.voice.tick()
        self.send("click")
        enable_pointer(host, True)
        self.send("down")
        host.lock_signal = True
        host.check_lock(force=True)
        self.send("click")
        self.assertEqual([c.kwargs["action"] for c in emit.call_args_list],
                         ["down", "cancel", "down", "cancel"])
        self.assertTrue(self.session.finished.is_set())

    async def test_capability_and_disconnect(self):
        self.send("down")
        ticks = []
        def tick(**payload):
            ticks.append(payload)
            self.session.end()
        self.session.send = tick
        await self.session.monitor()
        self.assertTrue(ticks[0]["pointer"] and ticks[0]["clicks"] and ticks[0]["scroll"])
        self.assertEqual([e[0] for e in self.events], ["down", "cancel"])
