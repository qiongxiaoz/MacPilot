"""No network, external process, microphone or account needed."""
import json
import sqlite3
import time
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from codex_voice import CallError, Conversation
from voice_project import Progress, Project


class VoicePolicyTest(IsolatedAsyncioTestCase):
    def make_call(self, *events):
        proc = Mock()
        proc.stdin.drain = AsyncMock()
        proc.stdout.readline = AsyncMock(side_effect=[json.dumps(e).encode() for e in events])
        return Conversation(proc, AsyncMock(), AsyncMock())

    async def test_no_api_key_fallback(self):
        for account in (None, {"type": "apiKey"}):
            call = self.make_call({"id": 1, "result": {}}, {"id": 2, "result": {"account": account}})
            with self.assertRaisesRegex(CallError, "login"):
                await call.run("/tmp")
            call.peer.offer.assert_not_called()
            self.assertFalse(call.live.is_set())

    async def test_refuse_unexpected_sandbox(self):
        call = self.make_call({"id": 1, "result": {}},
                              {"id": 2, "result": {"account": {"type": "chatgpt"}}},
                              {"id": 3, "result": {"sandbox": {"type": "workspaceWrite"}}})
        with self.assertRaisesRegex(CallError, "policy"):
            await call.run("/tmp")
        call.peer.offer.assert_not_called()

    async def test_no_approval_or_provider_message_relay(self):
        call = self.make_call({"method": "item/commandExecution/requestApproval", "id": 7},
                              {"method": "thread/realtime/error",
                               "params": {"threadId": "current", "message": "private detail"}})
        call.thread = "current"
        for error in ("approval", "unavailable"):
            with self.assertRaisesRegex(CallError, "^" + error + "$"):
                await call.event()
        call.proc.stdin.write.assert_not_called()
        call.ws.send_json.assert_not_called()


class ProjectTest(IsolatedAsyncioTestCase):
    def setUp(self):
        self.base = Path(self.enterContext(TemporaryDirectory())).resolve()
        self.folder = self.base / "Test Project"
        self.folder.mkdir()
        self.project = Project.select(str(self.folder))
        self.assertIsNotNone(self.project)

    def test_canonical_scope_and_replaced_folder(self):
        for path in ("", "relative", "/", str(Path.home()), None):
            self.assertIsNone(Project.select(path))
        alias = self.base / "alias"
        alias.symlink_to(self.folder)
        self.assertEqual(Project.select(str(alias)), self.project)
        self.folder.rename(self.base / "previous")
        self.folder.mkdir()
        self.assertFalse(self.project.valid())

    def test_reject_broader_sandbox(self):
        config = self.project.options()
        policy = dict(type="workspaceWrite", networkAccess=False, writableRoots=[],
                      excludeTmpdirEnvVar=True, excludeSlashTmp=True)
        result = dict(config, sandbox=policy)
        self.assertTrue(self.project.accepts(result))
        for field, value in (("networkAccess", True), ("type", "dangerFullAccess"),
                             ("writableRoots", ["/"]), ("excludeTmpdirEnvVar", False),
                             ("excludeSlashTmp", False)):
            self.assertFalse(self.project.accepts(dict(result, sandbox={**policy, field: value})))
        for field, value in (("cwd", "/"), ("runtimeWorkspaceRoots", ["/"]),
                             ("approvalPolicy", "never")):
            self.assertFalse(self.project.accepts({**result, field: value}))

    def test_progress_deduplicates_and_redacts(self):
        progress = Progress(self.project)
        accepted = dict(item=dict(type="turnInputAccepted", turn_id="t", input="private prompt"))
        self.assertEqual(progress.event("thread/realtime/item/started", accepted)["state"], "started")
        self.assertIsNone(progress.event("turn/started", dict(turn=dict(id="t"))))
        (self.folder / "alias").symlink_to(self.base)
        paths = ["sub/demo.html", "sub/demo.html", "alias/other", "../secret", "/private/file"]
        patch = dict(type="fileChange", status="completed",
                     changes=[dict(path=p, diff="source") for p in paths])
        self.assertIsNone(progress.event("item/completed", dict(turnId="unrelated", item=patch)))
        self.assertEqual(progress.event("item/completed", dict(turnId="t", item=patch)),
                         dict(type="task", state="editing", files=1, name="demo.html"))
        done = dict(turn=dict(id="t", items=[patch], status="completed"))
        self.assertEqual(progress.event("turn/completed", done)["files"], 1)
        self.assertIsNone(progress.event("thread/realtime/item/completed", accepted))
        self.assertEqual(progress.event("turn/started", dict(turn=dict(id="u")))["files"], 0)

    def test_file_created_without_patch_notification(self):
        progress = Progress(self.project)
        for text in ("hello", "updated"):
            progress.event("turn/started", dict(turn=dict(id=text)))
            (self.folder / "hello.txt").write_text(text)
            (self.folder / ".env").write_text("hidden")
            if not (self.folder / "link").exists():
                (self.folder / "link").symlink_to(self.base)
            result = progress.event("turn/completed", dict(turn=dict(id=text, status="completed")))
            self.assertEqual(result, dict(type="task", state="completed", name="hello.txt", files=1))

    def test_no_metadata_from_replacement_project(self):
        progress = Progress(self.project)
        progress.event("turn/started", dict(turn=dict(id="t")))
        self.folder.rename(self.base / "previous")
        self.folder.mkdir()
        (self.folder / "unrelated.txt").write_text("untouched")
        result = progress.event("turn/completed", dict(turn=dict(id="t", status="completed")))
        self.assertEqual((result["name"], result["files"]), ("", 0))

    def development_call(self):
        proc = Mock(returncode=None)
        proc.stdin.drain = AsyncMock()
        call = Conversation(proc, AsyncMock(), AsyncMock(), self.project, Mock())
        call.ws.closed = False
        call.thread = "test"
        call.progress.current = "work"
        call.live.set()
        call.media.set()
        return call

    async def test_recover_only_replaces_media(self):
        call = self.development_call()
        old = call.peer
        new = AsyncMock()
        new.offer.return_value = "offer"
        call.proc.stdout.readline = AsyncMock(side_effect=[
            b'{"id":1,"result":{}}',
            b'{"method":"thread/realtime/sdp","params":{"threadId":"test","sdp":"answer"}}'])
        call.history.event.return_value = None
        with patch("voice_rtc.VoicePeer", return_value=new):
            await call.recover()
        old.pc.close.assert_awaited_once()
        new.answer.assert_awaited_once_with("answer")
        new.connect.assert_awaited_once()
        self.assertTrue(call.media.is_set())
        self.assertEqual(call.progress.current, "work")
        sent = [json.loads(c.args[0]) for c in call.proc.stdin.write.call_args_list]
        self.assertEqual([(s["method"], s["params"]["threadId"]) for s in sent],
                         [("thread/realtime/start", "test")])
        instructions = sent[0]["params"]["realtimeStartInstructions"]
        self.assertIn("explicit authorization", instructions)
        self.assertIn("Never publish", instructions)
        self.assertIn("production", instructions)
        self.assertEqual([c.args[0]["type"] for c in call.ws.send_json.call_args_list],
                         ["recovering", "resumed"])

    async def test_exhausted_media_retries_wait_for_task(self):
        call = self.development_call()
        call.restarts = [time.monotonic()] * 2
        call.history.event.return_value = None
        done = dict(threadId="test", turn=dict(id="work", status="completed"))
        call.proc.stdout.readline = AsyncMock(return_value=json.dumps(
            dict(method="turn/completed", params=done)).encode())
        with self.assertRaisesRegex(CallError, "closed"):
            await call.recover()
        call.proc.stdin.write.assert_not_called()
        self.assertFalse(call.progress.current)
        self.assertEqual(call.ws.send_json.call_args.args[0]["state"], "completed")

    async def test_decline_does_not_interrupt_development_call(self):
        call = self.development_call()
        for kind in ("fileChange", "commandExecution"):
            request = dict(method=f"item/{kind}/requestApproval", id=9)
            call.proc.stdout.readline = AsyncMock(return_value=json.dumps(request).encode())
            await call.event()
            self.assertEqual(json.loads(call.proc.stdin.write.call_args.args[0]),
                             dict(id=9, result=dict(decision="decline")))
            self.assertEqual(call.ws.send_json.call_args.args[0]["state"], "blocked")
            self.assertTrue(call.live.is_set())
            self.assertEqual(call.progress.current, "work")

    async def test_upgrade_tool_scoped_to_live_turn_and_only_declares_verified_result(self):
        with patch("local_upgrade.available", return_value=True):
            call = self.development_call()
        params = dict(threadId="test", turnId="work", callId="one", tool="request_macpilot_upgrade",
                      arguments=dict(target="both", version="0.6.8"))
        async def request(**changes):
            req = dict(method="item/tool/call", id=11, params=params | changes)
            call.proc.stdout.readline = AsyncMock(return_value=json.dumps(req).encode())
            await call.event()
            if call.upgrade_task:
                await call.upgrade_task
            return json.loads(call.proc.stdin.write.call_args.args[0])
        with patch("local_upgrade.run", return_value="declined") as upgrade:
            for bad in (dict(threadId="other"), dict(turnId="old"), dict(arguments=dict(target="production"))):
                self.assertFalse((await request(**bad))["result"]["success"])
            upgrade.assert_not_called()
            reply = await request()
            self.assertFalse(reply["result"]["success"])
            self.assertNotIn("decision", reply["result"])
            upgrade.assert_awaited_once()
            self.assertFalse((await request())["result"]["success"])  # do not replay approval requests
            upgrade.assert_awaited_once()

    async def test_manual_upgrade_not_carried_over_to_rejoined_phone(self):
        with patch("local_upgrade.available", return_value=True):
            call = self.development_call()
        async def pending(project, args, authorized):
            self.assertTrue(authorized())
            await call.link.disconnect(call.ws)
            self.assertFalse(authorized())
            return "declined"
        with patch("local_upgrade.run", side_effect=pending):
            await call.request_upgrade(dict(target="mac", version="0.6.8"))
            await call.upgrade_task
        new_socket = AsyncMock()
        await call.link.ready(new_socket)
        messages = [c.args[0] for c in new_socket.send_json.call_args_list]
        self.assertTrue(messages[0]["localUpgrade"])
        self.assertIn(dict(type="upgrade", state="declined"), messages)

    async def test_hangup_still_stops_task_after_storage_error(self):
        call = self.development_call()
        call.history.flush.side_effect = sqlite3.OperationalError()
        call.proc.wait = AsyncMock()
        with self.assertLogs(level="WARNING"):
            await call.stop()
        self.assertEqual([json.loads(c.args[0])["method"] for c in call.proc.stdin.write.call_args_list],
                         ["turn/interrupt", "thread/realtime/stop"])
        call.proc.stdin.close.assert_called_once()

    async def test_hangup_requests_interrupt_without_granting_approval(self):
        proc = Mock(returncode=None)
        proc.stdin.drain = AsyncMock()
        proc.wait = AsyncMock()
        proc.stdout.readline = AsyncMock(return_value=b'{"method":"item/fileChange/requestApproval","id":9}')
        call = Conversation(proc, AsyncMock(), AsyncMock(), self.project)
        call.thread = "test"
        call.progress.current = "work"
        call.live.set()
        with self.assertRaisesRegex(CallError, "approval"):
            await call.event()
        self.assertEqual(call.ws.send_json.call_args.args[0]["state"], "blocked")
        await call.stop()
        sent = [json.loads(c.args[0]) for c in proc.stdin.write.call_args_list]
        self.assertEqual([s["method"] for s in sent], ["turn/interrupt", "thread/realtime/stop"])
        self.assertEqual(sent[0]["params"], dict(threadId="test", turnId="work"))
