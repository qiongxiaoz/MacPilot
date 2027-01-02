"""Exercise the isolated desktop text path without activating any real input device."""
import asyncio
import json
import struct
import time
import unittest
from types import SimpleNamespace
from unittest.mock import patch

import desktop
from desktop_text import DesktopText, valid_text
from media import Screen, Voice
from relay import Host, SocketSession


class CapturePipe:
    """In-memory stdin/stdout for the capture helper. No screen or native events."""
    def __init__(self):
        self.stdout = asyncio.StreamReader()
        self.commands = []
        self.returncode = None
        self.stdin = SimpleNamespace(is_closing=lambda: False,
                                     write=lambda data: self.commands.append(data.decode().strip()),
                                     close=lambda: None)

    def packet(self, kind, data, ns=1_000_000_000):
        self.stdout.feed_data(struct.pack("!IQB", len(data), ns, kind) + data)

    async def wait(self):
        return 0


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

    async def test_capture_metadata_is_never_a_video_frame(self):
        helper = CapturePipe()
        helper.packet(2, b"a" * 32 + struct.pack("!HH", 128, 240))
        helper.packet(0, b"ordinary frame", ns=2_000_000_000)
        screen = self.session.video
        with patch("asyncio.create_subprocess_exec", return_value=helper):
            packet = await screen.recv()
        self.assertEqual(packet.payload, b"ordinary frame")
        self.assertEqual(packet.pts, 0)
        self.assertFalse(packet.is_keyframe)
        self.assertEqual(screen.frames, 2)
        self.assertEqual(screen.last_key, 0)
        self.assertTrue(self.session.outbox.empty())

    async def visual_focus(self):
        helper = CapturePipe()
        screen = self.session.video
        # Zoomed desktop. Probes must use the original viewport coordinates.
        screen.crop(.6, .4, 2)
        helper.packet(1, b"first frame")
        with patch("asyncio.create_subprocess_exec", return_value=helper):
            await screen.recv()
        self.send("pointer", action="click", x=.3, y=.6)
        self.request("focus", auto=True, general=True, visual=True)
        fields = self.emit.call_args.kwargs
        return helper, fields

    async def test_native_focus_success_cancels_local_probe_without_delaying_token(self):
        helper, fields = await self.visual_focus()
        self.assertIs(fields.get("visual"), True)
        self.assertEqual(helper.commands[-1], f"caret {fields['request']} 0.3 0.6")
        self.text.finish(fields["request"], True)
        self.assertEqual(helper.commands[-1], "caret-cancel")
        self.assertEqual(self.reply(), dict(type="desktopText", id=1, ok=True, token=fields["token"]))

    async def send_caret(self, helper, request):
        helper.packet(2, request.encode("ascii") + struct.pack("!HH", 80, 210))
        helper.packet(0, b"ordinary")
        self.assertEqual((await self.session.video.recv()).payload, b"ordinary")

    async def test_native_hint_needs_matching_capture_and_never_grants_input(self):
        helper, fields = await self.visual_focus()
        request = fields["request"]
        self.text.finish(request, False, hint=True)
        await self.send_caret(helper, "x" * 32)
        await self.send_caret(helper, "0" * 32)
        self.assertTrue(self.session.outbox.empty())
        await self.send_caret(helper, request)
        self.assertEqual(self.reply(), dict(type="desktopText", id=1, ok=False, hint=True))
        self.assertEqual(helper.commands[-1], "caret-cancel")
        self.request("insert", token=fields["token"], text="unsafe")
        self.failed()
        self.assertEqual(self.emit.call_count, 2)

    async def test_caret_cannot_override_sensitive_rejection_or_revocation(self):
        helper, fields = await self.visual_focus()
        request = fields["request"]
        await self.send_caret(helper, request)
        self.assertTrue(self.session.outbox.empty())
        self.text.finish(request, False)
        self.failed()
        self.text.finish(request, False, hint=True)
        self.assertTrue(self.session.outbox.empty())
        self.text.last_focus = 0
        self.session.voice.tick()
        self.send("pointer", action="click", x=.4, y=.7)
        self.request("focus", auto=True, general=True, visual=True)
        request = self.emit.call_args.kwargs["request"]
        self.text.finish(request, False, hint=True)
        desktop.enable_text(self.host, False)
        self.failed()
        await self.send_caret(helper, request)
        self.assertTrue(self.session.outbox.empty())

    async def test_caret_first_only_returns_hint_after_native_approval(self):
        helper, fields = await self.visual_focus()
        await self.send_caret(helper, fields["request"])
        self.assertTrue(self.session.outbox.empty())
        self.text.finish(fields["request"], False, hint=True)
        self.assertEqual(self.reply(), dict(type="desktopText", id=1, ok=False, hint=True))

    async def test_visual_capture_requires_explicit_fresh_general_auto_request(self):
        for fields in [dict(general=True, auto=True), dict(auto=True), dict(general=True)]:
            if not fields.get("auto") or not fields.get("general"):
                self.session.voice.tick()
                self.send("pointer", action="click", x=.5, y=.5)
            self.request("focus", visual=True, **fields)
            self.failed()
        self.assertIsNone(self.session.video.on_caret)

    async def test_live_focus_rotates_token_and_preserves_original_expiry(self):
        self.send("pointer", action="click", x=.2, y=.7)
        self.request("focus", auto=True, general=True, live=True)
        event = self.emit.call_args.kwargs
        self.assertIs(event.get("live"), True)
        self.text.finish(event["request"], True, live=True)
        grant = dict(type="desktopText", id=1, ok=True, token=event["token"], live=True, window=False)
        self.assertEqual(self.reply(), grant)
        until = self.text.expires
        for action, fields in [("type", {"text":"你好"}), ("backspace", {})]:
            self.request(action, token=grant["token"], **fields)
            event = self.emit.call_args.kwargs
            self.assertEqual(event["action"], action)
            self.assertEqual(event["token"], grant["token"])
            self.assertNotEqual(event["nextToken"], grant["token"])
            self.assertEqual(event.get("text"), fields.get("text"))
            self.assertNotIn("你好", repr(self.text.pending))
            self.text.finish(event["request"], True)
            grant.update(id=self.seq, token=event["nextToken"])
            self.assertEqual(self.reply(), grant)
            self.assertEqual(self.text.expires, until)
        self.request("type", token=event["token"], text="repeat")
        self.failed()
        self.assertEqual(self.emit.call_count, 4)

    async def test_auto_hint_can_be_followed_by_explicit_manual_window_input(self):
        helper, fields = await self.visual_focus()
        self.text.finish(fields["request"], False, hint=True)
        await self.send_caret(helper, fields["request"])
        self.assertTrue(self.reply()["hint"])
        self.text.last_focus = 0
        self.text.click_until = 0  # The original automatic tap already expired.
        self.request("focus", auto=False, general=True, live=True)
        manual = self.emit.call_args.kwargs
        self.assertIs(manual.get("live"), True)
        self.assertFalse(manual["auto"])
        self.text.finish(manual["request"], True, live=True, window=True)
        grant = dict(type="desktopText", id=self.seq, ok=True, token=manual["token"], live=True, window=True)
        self.assertEqual(self.reply(), grant)
        self.request("type", token=grant["token"], text=" ")
        event = self.emit.call_args.kwargs
        self.assertEqual(event["text"], " ")
        self.text.finish(event["request"], True)
        grant.update(id=self.seq, token=event["nextToken"])
        self.assertEqual(self.reply(), grant)
        self.request("end", token=grant["token"])
        self.assertEqual(self.reply(), dict(type="desktopText", id=self.seq, ok=True))
        self.request("type", token=grant["token"], text="late")
        self.failed()
        self.text.last_focus = 0
        self.request("focus", auto=False, general=True, live=True)
        self.failed()
        self.assertEqual(self.emit.call_count, 4)

    async def test_manual_takes_over_automatic_probe_before_blink(self):
        helper, auto = await self.visual_focus()
        self.text.finish(auto["request"], False, hint=True)
        self.request("focus", auto=False, general=True, live=True)
        self.assertEqual(self.reply(), dict(type="desktopText", id=1, ok=False))
        self.assertEqual(helper.commands[-1], "caret-cancel")
        await self.send_caret(helper, auto["request"])
        self.text.finish(auto["request"], True)
        self.assertTrue(self.session.outbox.empty())
        manual = self.emit.call_args.kwargs
        self.text.finish(manual["request"], True, live=True)
        self.assertEqual(self.reply(), dict(type="desktopText", id=2, ok=True,
                                            token=manual["token"], live=True, window=False))

    async def test_visual_timeout_after_native_answer_still_allows_manual(self):
        helper, auto = await self.visual_focus()
        self.text.finish(auto["request"], False, hint=True)
        reply = await asyncio.wait_for(self.session.outbox.get(), 2)
        self.assertEqual(json.loads(reply), dict(type="desktopText", id=1, ok=False))
        await self.send_caret(helper, auto["request"])
        self.session.voice.tick()
        self.session.last_ack = time.monotonic()
        self.request("focus", auto=False, general=True, live=True)
        manual = self.emit.call_args.kwargs
        self.assertNotEqual(manual["request"], auto["request"])
        self.text.finish(manual["request"], True, live=True)
        self.assertTrue(self.reply()["ok"])

    async def test_live_capability_follows_existing_keyboard_authorization(self):
        monitor = asyncio.create_task(self.session.monitor())
        try:
            for allowed in (True, False):
                desktop.enable_text(self.host, allowed)
                packet = json.loads(await asyncio.wait_for(self.session.outbox.get(), 1))
                self.assertEqual(packet["type"], "tick")
                self.assertIs(packet["desktopText"], allowed)
                self.assertIs(packet.get("desktopLive", False), allowed)
        finally:
            monitor.cancel()
            await asyncio.gather(monitor, return_exceptions=True)

    def live_focus(self, *, manual=False):
        self.session.voice.tick()
        self.text.last_focus = 0
        self.send("pointer", action="click", x=.3, y=.6)
        self.request("focus", auto=not manual, general=True, live=True)
        fields = self.emit.call_args.kwargs
        self.text.finish(fields["request"], True, live=True, window=manual)
        self.assertTrue(self.reply()["ok"])
        return fields["token"]

    async def test_no_window_grant_without_a_current_manual_click(self):
        def manual():
            self.request("focus", auto=False, general=True, live=True)
            self.failed()

        manual()
        for action in ("expired", "scroll", "move", "revoke", "tap_replay"):
            self.session.voice.tick()
            self.send("pointer", action="click", x=.3, y=.6)
            if action == "expired":
                self.text.manual_until = time.monotonic() - .1
            elif action == "revoke":
                desktop.enable_text(self.host, False)
                desktop.enable_text(self.host, True)
            elif action == "tap_replay":
                self.send("pointer", action="click", x=.6, y=.8)
            else:
                self.send("pointer", action=action, x=.4, y=.2, dy=.1)
            manual()

        self.session.voice.tick()
        self.send("pointer", action="click", x=.3, y=.6)
        self.request("focus", auto=True, general=True, live=True)
        fields = self.emit.call_args.kwargs
        self.text.finish(fields["request"], True, live=True, window=True)
        self.failed()

    async def test_live_manual_possible_after_auto_success_or_failure_without_typing(self):
        for ok in (True, False):
            self.session.voice.tick()
            self.text.last_focus = 0
            self.send("pointer", action="click", x=.3, y=.6)
            self.request("focus", auto=True, general=True, live=True)
            fields = self.emit.call_args.kwargs
            self.text.finish(fields["request"], ok, live=ok)
            self.assertIs(self.reply()["ok"], ok)
            self.request("focus", auto=False, general=True, live=True)
            manual = self.emit.call_args.kwargs
            self.assertNotEqual(fields["request"], manual["request"])
            self.text.finish(manual["request"], True, live=True, window=True)
            self.assertTrue(self.reply()["window"])

    async def test_no_legacy_live_token_mix_or_control_characters(self):
        token = self.focus()
        self.request("type", token=token, text="wrong mode")
        self.failed()
        for action, fields in (("insert", dict(text="wrong mode")), ("backspace", dict(text="wrong")),
                               ("type", dict(text="\n")), ("type", dict(text="\t")),
                               ("type", dict(text="\uf700")), ("type", dict(text="a" * 257))):
            token = self.live_focus()
            self.request(action, token=token, **fields)
            self.failed()
            self.request("backspace", token=token)
            self.failed()

    async def test_end_while_key_in_flight_cannot_revive_input_on_late_success(self):
        token = self.live_focus()
        self.request("type", token=token, text="a")
        write = self.emit.call_args.kwargs
        self.request("end", token=token)
        self.assertEqual(self.reply(), dict(type="desktopText", id=2, ok=False))
        self.assertEqual(self.reply(), dict(type="desktopText", id=3, ok=True))
        self.text.finish(write["request"], True)
        self.assertTrue(self.session.outbox.empty())
        self.request("backspace", token=write["nextToken"])
        self.failed()
        self.assertEqual(self.emit.call_count, 3)

    async def test_loss_of_authorization_consumes_click_even_before_next_tick(self):
        self.send("pointer", action="click", x=.4, y=.7)
        with patch.object(self.host, "codex_links", 1):
            self.request("focus", auto=True, general=True, live=True)
            self.failed()
        self.request("focus", auto=False, general=True, live=True)
        self.failed()
        self.emit.assert_called_once()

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
