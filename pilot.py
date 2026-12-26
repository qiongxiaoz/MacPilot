"""Paired tool requests on a control or desktop session. The Mac owns the catalog."""
import asyncio
import re
import secrets
import time


APP_ID = re.compile(r"(?i)[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}")


def valid_action(action, value):
    if not isinstance(value, str):
        return False
    if action in ("open", "quit", "shortcut"):
        return APP_ID.fullmatch(value) is not None
    if action == "writeClip":
        try:
            return 0 < len(value.encode("utf-8")) <= 16 * 1024
        except UnicodeEncodeError:
            return False
    if action == "volume":
        return re.fullmatch(r"[0-9]{1,3}", value) is not None and int(value) <= 100
    return action in ("status", "processes", "readClip", "shortcuts", "mute", "unmute") and not value


class Pilot:
    def __init__(self, host, emit):
        self.host = host
        self.emit = emit
        self.pending = None

    def allowed(self, session):
        host = self.host
        return (session is host.session and not session.finished.is_set()
                and (session.video is None or session.video.frames) and host.device and not host.done.is_set()
                and not host.check_lock(force=True) and host.auth.devices.known(host.device))

    def request(self, session, message):
        action = message.get("action")
        seq = message.get("seq")
        beacon = message.get("beacon")
        value = message.get("app", "") if action == "open" else message.get("value", "")
        if (type(seq) is not int or not 0 < seq <= 2147483647
                or not valid_action(action, value) or not self.allowed(session)):
            return
        if (seq <= session.pilot_seq or not session.voice.recent(beacon, 1.5)
                or time.monotonic() - session.pilot_times.get(action, -1.0) < .3
                or (self.pending and self.pending[0] is session)):
            session.send(type="pilot", seq=seq, error="busy")
            return
        session.pilot_seq = seq
        session.pilot_times[action] = time.monotonic()
        token = secrets.token_hex(12)
        self.pending = (session, seq, token)
        self.emit("pilot", request=token, action=action, app=value, timestamp=time.time(),
                  device=self.host.auth.devices.fingerprint(self.host.device))
        asyncio.get_running_loop().call_later(25 if action == "shortcut" else 7, self.finish, token, {"error": "timeout"})

    def finish(self, token, result):
        if not self.pending or token != self.pending[2]:
            return
        session, seq, _ = self.pending
        self.pending = None
        if self.allowed(session):
            session.send(type="pilot", seq=seq, **result)
