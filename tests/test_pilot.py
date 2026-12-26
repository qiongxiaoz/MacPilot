import json
from types import SimpleNamespace
import unittest
from unittest.mock import Mock

from media import Screen, Voice
from pilot import Pilot
from relay import SocketSession


class PilotTests(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.session = SocketSession(Screen("main", 1920, 12), Voice("meter"), None)
        self.addAsyncCleanup(self.session.close)
        self.session.video.frames = 1
        self.host = SimpleNamespace(session=self.session, device=b"phone", done=self.session.finished,
                                    check_lock=Mock(return_value=False), auth=Mock())
        self.host.auth.devices.known.return_value = True
        self.host.auth.devices.fingerprint.return_value = "paired"
        self.emit = Mock()
        self.pilot = Pilot(self.host, self.emit)
        self.session.pilot = self.pilot.request
        self.msg = dict(type="pilot", action="status", seq=1, beacon=self.session.voice.tick())

    def send(self, **fields):
        self.session.receive(json.dumps({**self.msg, **fields}))

    async def test_status_roundtrip_and_replay(self):
        self.send()
        token = self.emit.call_args.kwargs["request"]
        self.pilot.finish("wrong", {"apps": []})
        self.assertTrue(self.session.outbox.empty())
        self.pilot.finish(token, {"apps": [], "cpu": 21})
        self.assertEqual(json.loads(self.session.outbox.get_nowait()),
                         dict(type="pilot", seq=1, apps=[], cpu=21))
        self.send()
        self.emit.assert_called_once()

    async def test_guarded_open(self):
        for app in ["", "/Applications/Test.app", "x" * 36, None, []]:
            self.send(action="open", app=app)
        self.send(action="quit")
        self.send(beacon=0)
        self.send(seq=True)
        self.host.check_lock.return_value = True
        self.send()
        self.host.check_lock.return_value = False
        self.host.auth.devices.known.return_value = False
        self.send()
        self.host.auth.devices.known.return_value = True
        self.emit.assert_not_called()
        key = "33CD5532-413F-41EB-95FD-D643AB7250AE"
        self.send(action="open", app=key)
        self.emit.assert_called_once()
        self.assertEqual(self.emit.call_args.kwargs["app"], key)
        self.assertEqual(self.emit.call_args.kwargs["device"], "paired")

    async def test_never_forward_after_revoke_or_disconnect(self):
        self.send()
        self.host.auth.devices.known.return_value = False
        self.pilot.finish(self.emit.call_args.kwargs["request"], {"apps": []})
        self.assertTrue(self.session.outbox.empty())
        self.session.end()
        self.send(seq=2)
        self.emit.assert_called_once()

    async def test_drop_response_on_new_session(self):
        self.send()
        self.host.session = None
        self.pilot.finish(self.emit.call_args.kwargs["request"], {"apps": []})
        self.assertTrue(self.session.outbox.empty())
