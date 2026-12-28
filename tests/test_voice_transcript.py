"""One passive Codex import per confirmed project hangup, using synthetic data."""
import asyncio
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from aiohttp import WSMsgType

from codex_voice import CallError, Conversation
from pairing import Devices
from voice_history import History
from voice_project import Project
from voice_transcript import exchanges


class TranscriptTest(IsolatedAsyncioTestCase):
    def setUp(self):
        folder = Path(self.enterContext(TemporaryDirectory())).resolve()
        self.project = Project.select(str(folder))
        self.devices = Devices(None)
        self.addCleanup(self.devices.db.close)
        self.devices.remember(b"phone")
        old = History(self.devices.db, self.project, b"phone")
        old.bind("voice")
        for role, text in [("user", "previous"), ("assistant", "previous reply")]:
            old.event("thread/realtime/transcript/done", dict(threadId="voice", role=role, text=text))
        self.history = History(self.devices.db, self.project, b"phone")
        self.check = Mock()
        self.call = Conversation(Mock(), AsyncMock(), AsyncMock(), self.project, self.history, self.check)
        self.call.thread = "voice"
        self.call.voice_source = dict(id="voice", projectId="project", cliVersion="1.0.0")
        self.call.live.set()
        self.call.ws.receive.return_value = SimpleNamespace(type=WSMsgType.TEXT, data='{"type":"hangup"}')
        self.proc = Mock(returncode=None)
        self.proc.stdin.drain = AsyncMock()
        self.proc.wait = AsyncMock()
        self.launch = self.enterContext(patch("codex_voice.launch", new=AsyncMock(return_value=self.proc)))

    def done(self, role, text):
        self.history.event("thread/realtime/transcript/done", dict(threadId="voice", role=role, text=text))

    async def test_only_this_call_and_no_live_turn_or_goal(self):
        await self.call.microphone()
        self.done("user", "Do not run this")
        self.done("user", "Do not run this")
        self.done("assistant", "First answer")
        self.done("user", "Second question")
        self.done("assistant", "Second answer")
        self.done("user", "The user just ended their realtime session. Here is the remaining handoff/transcript tail.")
        self.done("assistant", "<realtime_delegation>no</realtime_delegation>")
        self.history.event("thread/realtime/item/completed", dict(threadId="voice",
                           item=dict(type="sessionInputSaved", input="internal")))
        before = self.history.messages()
        requests, paths = [], []

        async def receive():
            req = json.loads(self.proc.stdin.write.call_args.args[0])
            requests.append(req["method"])
            params = req["params"]
            result = {}
            if req["method"] == "thread/fork":
                self.assertEqual(params["sandbox"], "read-only")
                self.assertTrue(params["deferGoalContinuation"])
                self.assertNotEqual(params["threadId"], "voice")
                path = Path(params["path"])
                paths.append(path)
                self.assertEqual(path.stat().st_mode & 0o777, 0o600)
                self.assertFalse(path.is_relative_to(self.project.root))
                rows = [json.loads(line) for line in path.read_text().splitlines()]
                self.assertEqual(rows[0]["payload"]["cwd"], str(self.project.root))
                self.assertEqual([r["type"] for r in rows[1:]], ["event_msg"] * 8)
                self.assertEqual([r["payload"]["message"] for r in rows if "message" in r["payload"]],
                                 ["Do not run this", "First answer", "Second question", "Second answer"])
                result = dict(thread=dict(id="copy"), cwd=str(self.project.root), sandbox=dict(type="readOnly"))
            elif req["method"] != "initialize":
                self.assertEqual(params["threadId"], "copy")
            return json.dumps(dict(id=req["id"], result=result)).encode()

        self.proc.stdout.readline = receive
        await self.call.save_transcript()
        self.assertEqual(requests, ["initialize", "thread/fork", "thread/name/set", "thread/metadata/update"])
        self.assertFalse(paths[0].exists())
        self.assertEqual(self.history.thread_id(), "voice")
        self.assertEqual(self.history.messages(), before)
        self.assertIn("previous", [m["text"] for m in self.history.initial_items()])

    async def test_disconnect_read_only_and_missing_reply_do_not_export(self):
        self.done("user", "question")
        await self.call.microphone()
        await self.call.save_transcript()
        self.done("assistant", "reply")
        self.call.link.hung_up = False
        await self.call.save_transcript()
        self.call.link.hung_up = True
        self.call.history = None
        await self.call.save_transcript()
        self.launch.assert_not_awaited()

    async def test_stale_socket_cannot_finish_reconnected_call(self):
        new = AsyncMock()
        new.receive.side_effect = asyncio.CancelledError

        async def stale(**kwargs):
            self.call.link.socket = new
            return SimpleNamespace(type=WSMsgType.TEXT, data='{"type":"hangup"}')
        self.call.ws.receive.side_effect = stale
        with self.assertRaises(asyncio.CancelledError):
            await self.call.microphone()
        self.assertFalse(self.call.link.hung_up)

    async def test_revoke_during_startup_and_failed_import_never_change_voice_binding(self):
        self.done("user", "question")
        self.done("assistant", "answer")
        await self.call.microphone()
        for revoked in (True, False):
            self.proc.stdin.write.reset_mock()
            self.check.side_effect = [None, CallError("disabled")] if revoked else None
            self.proc.stdout.readline = AsyncMock(side_effect=[b'{"id":1,"result":{}}',
                                                                b'{"id":2,"error":{"code":-1}}'])
            with self.assertLogs(level="WARNING"):
                await self.call.save_transcript()
            methods = [json.loads(c.args[0])["method"] for c in self.proc.stdin.write.call_args_list]
            self.assertEqual(methods, ["initialize", "initialized"] + ([] if revoked else ["thread/fork"]))
            self.assertEqual(self.history.thread_id(), "voice")
            self.assertEqual(len(self.history.messages()), 4)
            self.proc.wait.assert_awaited()

    def test_only_complete_exchanges_with_fragments(self):
        messages = [("assistant", "opening"), ("user", "part"), ("user", "two"),
                    ("assistant", "reply"), ("assistant", "end"), ("user", "unfinished")]
        self.assertEqual(list(exchanges(messages)), [("part\ntwo", "reply\nend")])
