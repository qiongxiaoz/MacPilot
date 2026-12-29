"""A one-use, native-verified text target on one paired desktop stream."""
import asyncio
import secrets
import time

from pairing import Devices


def valid_text(text):
    # Only plain, single-line committed text. Reject controls, separators and
    # isolated UTF-16 surrogates accepted by the JSON decoder.
    return (isinstance(text, str) and 1 <= len(text) <= 256
            and not any(ord(c) < 32 or 127 <= ord(c) <= 159 or c in "\u2028\u2029"
                        or 0xd800 <= ord(c) <= 0xdfff for c in text)
            and len(text.encode("utf8")) <= 1024)


class DesktopText:
    def __init__(self, host, session, pub):
        self.host, self.session, self.pub = host, session, pub
        self.last_id = self.last_beacon = 0
        self.last_focus = self.click_until = self.expires = 0.
        self.token = self.pending = None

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

    def invalidate(self):
        self.token = None
        self.click_until = 0.
        if self.pending:
            _, seq, _, timer = self.pending
            self.pending = None
            timer.cancel()
            self._reply(seq)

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
        clicked = now < self.click_until
        token, self.token = self.token, None
        self.click_until = 0.
        if (self.pending or not self.available(force=True) or s.drag_point is not None
                or now - s.last_crop < .3 or not s.voice.fresh(beacon)
                or beacon < max(s.last_pointer_beacon, self.last_beacon)):
            return self._reply(seq)
        self.last_beacon = beacon
        fields = {}
        if action == "focus":
            general = message.get("general", False)
            if (type(auto) is not bool or type(general) is not bool or (auto and not clicked) or now - self.last_focus < .12
                    or "token" in message or "text" in message):
                return self._reply(seq)
            self.last_focus = now
            token = secrets.token_hex(16)
            fields["auto"] = auto
            fields["general"] = general
        elif action == "insert":
            if (not token or now >= self.expires or token != message.get("token")
                    or not valid_text(message.get("text"))):
                return self._reply(seq)
            fields["text"] = message["text"]
        else:
            return self._reply(seq)

        # Keep only correlation data until the native app answers. Never queue
        # or retry the text: a timeout can also mean the reply was lost.
        request = secrets.token_hex(16)
        timer = asyncio.get_running_loop().call_later(2, self.finish, request, False)
        self.pending = (request, seq, token if action == "focus" else None, timer)
        self.host.text_handler("desktopText", device=Devices.fingerprint(self.pub),
                               timestamp=time.time(), action=action, request=request, token=token, **fields)

    def finish(self, request, ok):
        if not self.pending or self.pending[0] != request:
            return
        _, seq, token, timer = self.pending
        self.pending = None
        timer.cancel()
        if (ok is not True or asyncio.get_running_loop().time() >= timer.when()
                or not self.available(force=True) or self.session.drag_point is not None):
            return self._reply(seq)
        if token:
            self.token = token
            self.expires = time.monotonic() + 180
            return self._reply(seq, True, token=token)
        self._reply(seq, True)
