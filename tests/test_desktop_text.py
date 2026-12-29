"""Exercise the isolated desktop text path without activating any real input device."""
import asyncio
import json
import time
import unittest
from types import SimpleNamespace
from unittest.mock import patch

import desktop
from desktop_text import DesktopText, valid_text
from media import Screen, Voice
from relay import Host, SocketSession


class DesktopTextTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.emit = self.enterContext(patch("desktop.emit"))
        h = self.host = Host("", SimpleNamespace(state_dir=None), lock_probe=lambda: False)
        self.addCleanup(h.auth.devices.db.close)
        h.device = b"viewer"
        h.auth.devices.remember(h.device)
        s = self.session = h.session = SocketSession(Screen("main", 1920, 12), Voice("meter"), None)
        self.addAsyncCleanup(s.close)
        s.acked = s.video.frames = 1
        s.last_ack = time.monotonic()
        s.voice.tick()
        s.lock_check = h.check_lock
        self.text = s.desktop_text = DesktopText(h, s, h.device)
        desktop.enable_pointer(h, True)
        desktop.enable_text(h, True)
        self.seq = 0

    def send(self, kind, **fields):
        msg = dict(type=kind, beacon=self.session.voice.beacon)
        msg.update(fields)
        self.session.receive(json.dumps(msg))

    def request(self, action, **fields):
        self.seq += 1
        fields.setdefault("id", self.seq)
        self.send("desktopText", action=action, **fields)

    def reply(self):
        return json.loads(self.session.outbox.get_nowait())

    def failed(self):
        self.assertEqual(self.reply(), dict(type="desktopText", id=self.seq, ok=False))

    def focus(self, auto=False):
        self.request("focus", auto=auto)
        event = self.emit.call_args
        self.assertEqual(event.args, ("desktopText",))
        self.assertEqual(event.kwargs["action"], "focus")
        self.assertEqual(event.kwargs["auto"], auto)
        self.assertNotIn("text", event.kwargs)
        self.text.finish(event.kwargs["request"], True)
        reply = self.reply()
        self.assertEqual(reply, dict(type="desktopText", id=self.seq, ok=True, token=event.kwargs["token"]))
        self.assertRegex(reply["token"], "^[a-f0-9]{32}$")
        return reply["token"]

    async def test_auto_click_insert_no_echo_and_no_replay(self):
        self.send("pointer", action="click", x=.2, y=.7)
        token = self.focus(auto=True)
        first = self.emit.call_args.kwargs["request"]
        phrase = "你好 Mac 👋" + "🍏" * 248
        self.assertEqual(len(phrase), 256)
        self.request("insert", token=token, text=phrase)
        event = self.emit.call_args.kwargs
        self.assertEqual(event["text"], phrase)
        self.assertEqual(event["token"], token)
        self.assertEqual(event["action"], "insert")
        self.assertNotEqual(event["request"], first)
        self.assertNotIn(phrase, repr(self.text.pending))
        self.text.finish(first, True)
        self.assertTrue(self.session.outbox.empty())
        self.text.finish(event["request"], True)
        self.assertEqual(self.reply(), dict(type="desktopText", id=self.seq, ok=True))
        self.request("insert", id=self.seq, token=token, text=phrase)
        self.assertTrue(self.session.outbox.empty())
        self.request("insert", token=token, text=phrase)
        self.failed()
        self.assertEqual(self.emit.call_count, 3)

    def test_payload_size_controls_and_surrogates(self):
        self.assertTrue(valid_text("🍏" * 256))
        self.assertTrue(valid_text("👨‍👧‍👧"))
        for value in (False, [], None, "", "a"*257, "x\r", "x\t", "x\n", "\x1b", "\x7f",
                      "\x80", "\x9f", "\u2028", "\u2029", "\udbff", "\udfff"):
            self.assertFalse(valid_text(value))

    async def test_general_input_requires_explicit_client_support(self):
        self.focus()
        self.assertFalse(self.emit.call_args.kwargs.get("general", False))
        self.text.last_focus = 0
        self.request("focus", general=True)
        self.assertTrue(self.emit.call_args.kwargs["general"])
        self.text.finish(self.emit.call_args.kwargs["request"], True)
        self.assertTrue(self.reply()["ok"])
        self.text.last_focus = 0
        self.request("focus", general="true")
        self.failed()

    async def test_manual_focus_and_fail_closed_on_invalid_insert(self):
        token = self.focus()
        self.request("insert", token=token, text="submit\n")
        self.failed()
        self.request("insert", token=token, text="clean")
        self.failed()
        self.emit.assert_called_once()

    async def test_token_is_bound_to_one_desktop_connection(self):
        token = self.focus()
        old = self.session.desktop_text
        self.session.desktop_text = DesktopText(self.host, self.session, self.host.device)
        self.request("insert", token=token, text="new session")
        self.failed()
        self.session.desktop_text = old
        with patch.object(self.host, "session", None):
            self.request("insert", token=token, text="stale connection")
            self.failed()
        self.emit.assert_called_once()

    async def test_scroll_cancels_text_target(self):
        token = self.focus()
        self.send("pointer", action="scroll", x=.5, y=.4, dy=-.1)
        self.request("insert", token=token, text="stale")
        self.failed()
        self.request("focus", auto=True)
        self.failed()

    async def test_wrong_token_and_stalled_frame_deny_insert(self):
        self.focus()
        self.request("insert", token="wrong", text="skip")
        self.failed()
        self.text.last_focus = 0.
        token = self.focus()
        self.session.last_ack = time.monotonic() - 2
        self.request("insert", token=token, text="late")
        self.failed()
        self.assertEqual(self.emit.call_count, 2)

    async def test_no_auto_without_accepted_click_or_after_click_expires(self):
        self.request("focus", auto=True)
        self.failed()
        self.send("pointer", action="click", x=.1, y=.8)
        self.send("pointer", action="click", x=.3, y=.7)  # same beacon, second click rejected
        self.request("focus", auto=True)
        self.failed()
        self.session.voice.tick()
        self.send("pointer", action="click", x=.5, y=.9)
        self.text.click_until = time.monotonic() - 1
        self.request("focus", auto=True)
        self.failed()
        self.assertEqual(self.emit.call_count, 2)

    async def test_stale_beacon_and_invalid_identifiers_never_reach_native_host(self):
        for seq in (0, -1, True, "1", 0x80000000):
            self.request("focus", id=seq)
        self.assertTrue(self.session.outbox.empty())
        for fields in (dict(beacon=True), dict(beacon=0), dict(auto=1), dict(text="x"), dict(token="x")):
            self.request("focus", **fields)
            self.failed()
        self.emit.assert_not_called()

    async def test_only_live_paired_authorized_and_quiet_desktop(self):
        s, h = self.session, self.host
        self.assertTrue(self.text.tick())
        for owner, field, value in (
                (s, "acked", 0), (s, "last_ack", 0.), (s.video, "frames", 0),
                (s, "click", None), (s, "pointer", None), (s, "video", None),
                (h, "text_handler", None), (h, "codex_links", 1), (h, "codex_device", h.device),
                (h, "device", b"other"), (h, "session", None), (s.voice, "id", 1)):
            with patch.object(owner, field, value):
                self.assertFalse(self.text.tick(), field)
                if s.video:
                    self.request("focus")
                    self.failed()
        h.auth.devices.revoke_all()
        self.request("focus")
        self.failed()
        self.emit.assert_not_called()

    async def test_pending_focus_cancelled_by_duplex_and_cannot_resurrect(self):
        self.request("focus")
        request = self.emit.call_args.kwargs["request"]
        duplex = SimpleNamespace(task=None, available=lambda: True, ready=True, live=lambda: True,
                                 start=lambda: None, stop=lambda: None)
        self.session.duplex = duplex
        self.send("down", duplex=True, press=1)
        self.assertTrue(self.session.duplex_active)
        self.failed()
        self.assertEqual(self.reply()["type"], "gate")
        self.assertFalse(self.text.tick())
        self.text.finish(request, True)
        self.assertTrue(self.session.outbox.empty())
        self.assertIsNone(self.text.token)

    async def test_revoke_click_and_session_change_invalidate_capability(self):
        def clicks():
            desktop.enable_pointer(self.host, False)
            desktop.enable_pointer(self.host, True)

        def permission():
            desktop.enable_text(self.host, False)
            desktop.enable_text(self.host, True)

        def view():
            self.send("view", x=.5, y=.5, zoom=2)
            self.assertEqual(self.reply()["type"], "view")

        for change in (clicks, permission, lambda: self.send("pointer", action="move", x=.4, y=.2),
                       view):
            self.text.last_focus = 0.
            token = self.focus()
            change()
            self.assertIsNone(self.text.token)
            self.request("insert", token=token, text="safe")
            self.failed()

    async def test_focus_limited_expired_and_no_retries_after_denial(self):
        token = self.focus()
        self.text.expires = time.monotonic() - 1
        self.request("insert", token=token, text="old")
        self.failed()
        self.request("focus")
        self.failed()
        self.text.last_focus = 0.
        token = self.focus()
        self.request("insert", token=token, text="no")
        req = self.emit.call_args.kwargs["request"]
        self.text.finish(req, False)
        self.failed()
        self.text.finish(req, True)
        self.request("insert", token=token, text="no")
        self.failed()
        self.assertEqual(self.emit.call_count, 3)

    async def test_lock_while_awaiting_native_reply(self):
        self.request("focus")
        self.host.lock_signal = True
        self.text.finish(self.emit.call_args.kwargs["request"], True)
        self.assertTrue(self.session.finished.is_set())
        self.assertTrue(self.session.outbox.empty())
        self.assertIsNone(self.text.token)

    async def test_native_timeout_discards_late_success(self):
        self.request("focus")
        request = self.emit.call_args.kwargs["request"]
        reply = await asyncio.wait_for(self.session.outbox.get(), 3)
        self.assertEqual(json.loads(reply), dict(type="desktopText", id=self.seq, ok=False))
        self.text.finish(request, True)
        self.assertIsNone(self.text.token)
        self.assertTrue(self.session.outbox.empty())
