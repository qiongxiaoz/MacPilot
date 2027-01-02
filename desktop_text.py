"""One-use text grants on one paired desktop stream. Live edits rotate grants."""
import asyncio
from dataclasses import dataclass
import secrets
import time

from pairing import Devices


def valid_text(text):
    # Only plain, single-line committed text. Reject controls, separators and
    # isolated UTF-16 surrogates and AppKit's reserved function-key scalars.
    return (isinstance(text, str) and 1 <= len(text) <= 256
            and not any(ord(c) < 32 or 127 <= ord(c) <= 159 or c in "\u2028\u2029"
                        or 0xd800 <= ord(c) <= 0xdfff or 0xf700 <= ord(c) <= 0xf8ff for c in text)
            and len(text.encode("utf8")) <= 1024)


@dataclass
class _Pending:
    request: str
    seq: int
    timer: asyncio.TimerHandle
    next_token: str | None
    focus: bool
    visual: bool
    live: bool
    auto: bool
    cancel_token: str | None = None
    native_hint: bool = False
    caret: bool = False


class DesktopText:
    def __init__(self, host, session, pub):
        self.host, self.session, self.pub = host, session, pub
        self.last_id = self.last_beacon = 0
        self.last_focus = self.click_until = self.manual_until = self.expires = 0.
        self.click_point = None
        self.token = self.pending = None
        self.live = self.window = False

    def available(self, force=False):
        h, s = self.host, self.session
        return bool(h.text_handler and h.session is s and h.device == self.pub
                    and not h.done.is_set() and not s.finished.is_set()
                    and s.video and s.video.frames and s.acked and time.monotonic()-s.last_ack < 1.5
                    and s.pointer and s.click and not s.voice.id and not (s.duplex and s.duplex.task)
                    and not h.codex_links and h.codex_device is None
                    and not h.check_lock(force=force) and h.auth.devices.known(self.pub))

    def _reply(self, seq, ok=False, **fields):
        if not self.session.finished.is_set():
            self.session.send(type="desktopText", id=seq, ok=ok, **fields)

    def clicked(self, now, point):
        # A short automatic probe does not consume the longer opportunity
        # for an explicit manual keyboard request at the very same click.
        if self.available():
            self.click_until, self.manual_until = now + .8, now + 30
            self.click_point = point

    def invalidate(self):
        self.token = None
        self.live = self.window = False
        self.click_until = self.manual_until = 0.
        self.click_point = None
        if self.pending:
            seq = self.pending.seq
            self._clear_pending()
            self._reply(seq)

    def _clear_pending(self):
        pending, self.pending = self.pending, None
        pending.timer.cancel()
        if pending.visual and self.session.video:
            self.session.video.on_caret = None
            self.session.video.command("caret-cancel")

    def _timeout(self):
        # The Mac responded but no blink was observed. Keep just the user's
        # short opportunity to request a keyboard explicitly for this click.
        if self.pending.native_hint:
            seq = self.pending.seq
            self._clear_pending()
            self._reply(seq)
        else:
            self.invalidate()

    def tick(self):
        allowed = self.available()
        if not allowed or (self.token and time.monotonic() >= self.expires):
            self.invalidate()
        return allowed

    def request(self, message):
        s = self.session
        seq, beacon = message.get("id"), message.get("beacon")
        if type(seq) is not int or not self.last_id < seq <= 0x7fffffff:
            return
        self.last_id = seq
        now = time.monotonic()
        action = message.get("action")
        auto = message.get("auto", False)
        point = self.click_point if now < self.click_until else None
        self.click_point = None
        token, self.token = self.token, None
        self.click_until = 0.
        if not self.available(force=True) or s.drag_point is not None:
            self.invalidate()
            return self._reply(seq)
        if (now - s.last_crop < .3 or not s.voice.fresh(beacon)
                or beacon < max(s.last_pointer_beacon, self.last_beacon)):
            return self._reply(seq)
        self.last_beacon = beacon
        fields = {}
        visual = message.get("visual", False)
        live = message.get("live", False)
        focus = action == "focus"
        manual = focus and live and auto is False
        next_token = None
        if type(visual) is not bool or type(live) is not bool or (visual and not focus):
            return self._reply(seq)
        if focus:
            general = message.get("general", False)
            if (type(auto) is not bool or type(general) is not bool or (auto and point is None)
                    or (visual and not (auto and general)) or (not manual and now - self.last_focus < .12)
                    or (live and (not general or "auto" not in message))
                    or (manual and now >= self.manual_until)
                    or "token" in message or "text" in message):
                return self._reply(seq)
            if self.pending:
                if not (manual and self.pending.auto):
                    return self._reply(seq)
                # An explicit manual request supersedes only a matching tap
                # probe, never a write for which confirmation is outstanding.
                self.invalidate()
                if s.finished.is_set():
                    return
            self.last_focus = now
            if not auto:
                self.manual_until = 0.
            token = next_token = secrets.token_hex(16)
            fields["auto"] = auto
            fields["general"] = general
        elif action in ("insert", "type", "backspace", "end"):
            self.manual_until = 0.
            if self.pending:
                # Closing the keyboard can race the native acknowledgement.
                # The spent token can only cancel, never submit another edit.
                if action != "end":
                    return self._reply(seq)
                token = self.pending.cancel_token
            if (not token or now >= self.expires or token != message.get("token")
                    or self.live != (action != "insert")):
                return self._reply(seq)
            live = self.live
            if action in ("backspace", "end"):
                if "text" in message:
                    return self._reply(seq)
                if action == "end":
                    self.invalidate()
                    return self._reply(seq, True)
            else:
                if not valid_text(message.get("text")):
                    return self._reply(seq)
                fields["text"] = message["text"]
            if live:
                fields["nextToken"] = next_token = secrets.token_hex(16)
        else:
            return self._reply(seq)
        if live:
            fields["live"] = True

        # Keep only correlation data until the native app answers. Never queue
        # or retry the text: a timeout can also mean the reply was lost.
        request = secrets.token_hex(16)
        timer = asyncio.get_running_loop().call_later(1.55 if visual else 2, self._timeout)
        self.pending = _Pending(request, seq, timer, next_token, focus=focus, visual=visual, live=live,
                                auto=focus and auto, cancel_token=token if live and not focus else None)
        if visual:
            fields["visual"] = True
            s.video.on_caret = self._caret
            s.video.command(f"caret {request} {point[0]} {point[1]}")
        self.host.text_handler("desktopText", device=Devices.fingerprint(self.pub),
                               timestamp=time.time(), action=action, request=request, token=token, **fields)

    def _caret(self, request):
        pending = self.pending
        if pending and pending.request == request and pending.visual:
            pending.caret = True
            if pending.native_hint:
                self._complete(pending, False)

    def finish(self, request, ok, *, hint=False, live=False, window=False):
        pending = self.pending
        if not pending or pending.request != request or pending.native_hint:
            return
        if asyncio.get_running_loop().time() >= pending.timer.when():
            return self.invalidate()
        # A blink can suggest the keyboard, but never identifies a writable target.
        if pending.visual and ok is False and hint is True:
            pending.native_hint = True
            if not pending.caret:
                return
        expected_live = pending.live and pending.focus
        valid = (ok is True and hint is False and live is expected_live
                 and (window is False or (expected_live and not pending.auto and window is True)))
        self._complete(pending, valid, window)

    def _complete(self, pending, ok, window=False):
        self._clear_pending()
        if not self.available(force=True) or self.session.drag_point is not None:
            self.invalidate()
            return self._reply(pending.seq)
        if asyncio.get_running_loop().time() >= pending.timer.when():
            return self._reply(pending.seq)
        if pending.native_hint and pending.caret:
            return self._reply(pending.seq, hint=True)
        if not ok:
            return self._reply(pending.seq)
        if pending.next_token:
            if pending.focus:
                self.expires = time.monotonic() + 180
                self.window = window
            elif time.monotonic() >= self.expires:
                return self._reply(pending.seq)
            self.token = pending.next_token
            self.live = pending.live
            if self.live:
                return self._reply(pending.seq, True, token=self.token, live=True, window=self.window)
            return self._reply(pending.seq, True, token=self.token)
        self._reply(pending.seq, True)
