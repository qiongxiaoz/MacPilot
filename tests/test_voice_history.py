"""Only synthetic app-server events and temporary pairing databases."""
from dataclasses import replace
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest import TestCase

from pairing import Devices
from voice_history import History, match_project
from voice_project import Project


class VoiceHistoryTest(TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.work = Path(tmp.name) / "project"
        self.work.mkdir()
        self.project = Project.select(str(self.work))
        self.state = Path(tmp.name) / "app"
        self.devices = Devices(self.state)
        self.addCleanup(self.devices.db.close)
        self.pub = b"synthetic-key-one"
        self.devices.remember(self.pub)
        self.history = self.open()
        self.assertIsNone(self.history.thread_id())
        self.history.bind("thread-one")

    def open(self, pub=None, project=None):
        return History(self.devices.db, project or self.project, pub or self.pub)

    def event(self, method, **fields):
        return self.history.event(method, {"threadId": "thread-one", **fields})

    def done(self, text, role="user"):
        return self.event("thread/realtime/transcript/done", role=role, text=text)

    def test_private_history_reopened_and_isolated(self):
        self.done("请新建一个应用")
        other = b"synthetic-key-two"
        self.devices.remember(other)
        for separate in (self.open(pub=other),
                         self.open(project=replace(self.project, inode=self.project.inode + 1)),
                         self.open(project=replace(self.project, device=self.project.device + 1)),
                         self.open(project=replace(self.project, root=self.work.parent))):
            self.assertIsNone(separate.thread_id())
            self.assertEqual(separate.messages(), [])
        self.assertFalse(list(self.work.iterdir()))
        second = Devices(self.state)
        self.addCleanup(second.db.close)
        restored = History(second.db, self.project, self.pub)
        self.assertEqual(restored.thread_id(), "thread-one")
        self.assertEqual(restored.messages(), [{"role": "user", "text": "请新建一个应用"}])
        restored.bind("thread-two")
        self.assertEqual(self.open().thread_id(), "thread-two")
        self.assertIsNone(self.done("stale event"))

    def test_revoke_and_reregister_do_not_recover_or_recreate_history(self):
        self.done("work")
        self.event("thread/realtime/transcript/delta", role="assistant", delta="pending")
        other = b"synthetic-key-two"
        self.devices.remember(other)
        separate = self.open(pub=other)
        separate.bind("another")
        self.devices.revoke(self.devices.fingerprint(self.pub))
        self.assertIsNone(self.history.thread_id())
        self.assertEqual(self.history.messages(), [])
        self.devices.remember(self.pub)
        self.assertIsNone(self.history.flush())
        self.history.bind("obsolete")
        self.assertIsNone(self.open().thread_id())
        self.assertIsNone(self.done("stale"))
        self.assertEqual(separate.thread_id(), "another")
        self.devices.revoke_all()
        self.assertIsNone(separate.thread_id())
        self.assertNotIn("obsolete", "".join(self.devices.db.iterdump()))

    def test_unpaired_key_and_unbound_history_are_inert(self):
        key = b"unpaired"
        denied = self.open(pub=key)
        denied.bind("unpaired-thread")
        self.assertIsNone(denied.thread_id())
        self.devices.remember(key)
        enrolled = self.open(pub=key)
        self.assertIsNone(enrolled.event("thread/realtime/transcript/done",
                                        dict(role="user", text="unbound")))
        enrolled.bind("fresh")
        self.assertIsNone(denied.event("thread/realtime/transcript/done",
                                      dict(threadId="fresh", role="user", text="unpaired")))
        self.assertEqual(enrolled.messages(), [])

    def test_only_canonical_public_voice_text_and_no_duplicates(self):
        text = "创建一个应用"
        self.assertEqual(self.done(text), {"role": "user", "text": text})
        completed = "thread/realtime/item/completed"
        self.assertIsNone(self.event(completed, item=dict(type="transcriptSegment",
                                                         role="user", text=text)))
        reply = {"role": "assistant", "text": "好的"}
        self.assertEqual(self.event(completed, item={"type": "frame", "channels": {
            "voice_transcript": reply, "analysis": "private"}}), reply)
        self.assertIsNone(self.done("好的", "assistant"))
        self.assertEqual(self.event(completed, item={"type": "transcriptSegment",
                            "role": "user", "text": "继续"})["text"], "继续")
        self.assertEqual(len(self.history.messages()), 3)

    def test_delta_assembly_boundaries_and_authoritative_done(self):
        delta = "thread/realtime/transcript/delta"
        self.assertIsNone(self.event(delta, role="user", delta="请"))
        self.assertIsNone(self.event(delta, role="user", delta="开始"))
        self.assertEqual(self.history.messages(), [])
        self.assertEqual(self.event(delta, role="assistant", delta="好")["text"], "请开始")
        self.assertEqual(self.done("好的。", "assistant")["text"], "好的。")
        self.assertIsNone(self.event(delta, role="user", delta="下一个"))
        self.assertEqual(self.event("thread/realtime/closed")["text"], "下一个")
        self.assertIsNone(self.history.flush())
        self.assertEqual(len(self.history.messages()), 3)

    def test_unattributed_or_internal_deltas_are_not_public_text(self):
        self.assertIsNone(self.event("thread/realtime/item/transcript/delta",
                                     itemId="unknown", delta="unattributed"))
        self.assertIsNone(self.event("thread/realtime/transcript/delta",
                                     role="developer", delta="private"))
        for part in ["<realtime_", "delegation>private"]:
            self.event("thread/realtime/transcript/delta", role="user", delta=part)
        self.assertIsNone(self.history.flush())
        self.assertEqual(self.history.messages(), [])

    def test_turn_final_only_and_ignore_cross_thread_or_internal_data(self):
        item = {"type": "agentMessage", "id": "item", "phase": "final_answer", "text": "已完成"}
        for extra in [{"phase": "commentary"}, {"phase": "partial_answer"}, {"type": "reasoning"},
                      {"type": "commandExecution"}, {"moderation": {"moderated": True}}]:
            self.assertIsNone(self.event("item/completed", turnId="turn", item={**item, **extra}))
        for kind in ("turnInputAccepted", "sessionInputSaved"):
            self.assertIsNone(self.event("thread/realtime/item/completed",
                                         item={"type": kind, "input": "internal"}))
        self.assertIsNone(self.event("thread/realtime/transcript/done",
                                    threadId="unrelated", role="user", text="internal"))
        self.assertIsNone(self.done("internal", "system"))
        self.assertIsNone(self.done("<realtime_delegation><input>internal</input></realtime_delegation>"))
        self.assertIsNone(self.done("<think>internal</think>", "assistant"))
        self.assertIsNone(self.done("  "))
        self.assertEqual(self.history.messages(), [])
        self.assertEqual(self.event("item/completed", turnId="turn", item=item),
                         {"role": "assistant", "text": "已完成"})
        self.done("继续")
        self.assertIsNone(self.event("turn/completed", turn=dict(
            id="turn", status="completed", items=[item])))
        self.assertEqual(self.event("turn/completed", turn=dict(id="turn-2",
            status="completed", items=[dict(item, phase=None, text="也完成了")]))["text"], "也完成了")
        self.assertEqual(len(self.history.messages()), 3)

    def test_retention(self):
        for number in range(65):
            self.done(str(number))
        self.done("语" * 4001)
        messages = self.open().messages()
        self.assertEqual(len(messages), 60)
        self.assertEqual(messages[0]["text"], "6")
        self.assertEqual(len(messages[-1]["text"]), 4000)
        self.assertEqual(self.devices.db.execute("SELECT count(*) FROM voice_messages").fetchone()[0], 60)

    def test_call_context_is_recent_bounded_and_does_not_change_display_history(self):
        for n in range(17):
            self.done(f"item {n}", "assistant" if n % 2 else "user")
        self.assertEqual(self.open().initial_items(), self.history.messages()[-12:])
        self.done("灯" * 4000)
        self.done("🟢" * 2000, "assistant")
        items = self.open().initial_items()
        self.assertEqual([i["role"] for i in items], ["user", "assistant"])
        self.assertTrue(items[0]["text"].startswith("灯"))
        self.assertTrue(items[1]["text"].startswith("🟢"))
        self.assertNotIn("�", str(items))
        self.assertLessEqual(sum(len(i["text"].encode()) for i in items), 6144)
        self.assertEqual(self.history.messages()[-2]["text"], "灯" * 4000)

    def test_call_context_uses_only_this_pairing_and_public_roles(self):
        self.done("蓝风铃")
        other = b"other-phone"
        self.devices.remember(other)
        separate = self.open(pub=other)
        separate.bind("other-thread")
        self.assertEqual(separate.initial_items(), [])
        with self.devices.db as db:
            for role, text in (("developer", "private"), ("assistant", "<think>internal</think>")):
                db.execute("INSERT INTO voice_messages(project, role, text) VALUES(?,?,?)",
                           (self.history.key, role, text))
        self.history.bind("new-thread-for-same-project")
        self.assertEqual(self.history.initial_items(), [dict(role="user", text="蓝风铃")])
        self.devices.revoke(self.devices.fingerprint(self.pub))
        self.assertEqual(self.history.initial_items(), [])

    def test_exact_project_only(self):
        def entry(identity, path):
            return {"id": identity, "roots": [{"path": str(path)}]}
        root = self.project.root
        one, two = entry("one", root), entry("two", root)
        self.assertEqual(match_project([one, entry("parent", root.parent)], root), "one")
        self.assertIsNone(match_project([one, two], root))
        self.assertIsNone(match_project([None, {}, entry("other", root.parent)], root))
