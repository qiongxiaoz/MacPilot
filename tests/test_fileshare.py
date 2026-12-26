"""The file channel uses temporary test folders, never the real user's files."""
import asyncio
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase
from unittest.mock import Mock, patch

from aiohttp import WSMsgType
import fileshare


class FakeSocket:
    def __init__(self, *messages):
        self.messages = iter(messages)
        self.sent = []
        self.closed = False

    async def send_json(self, data, **kwargs):
        self.sent.append(data)

    async def send_bytes(self, data):
        self.sent.append(data)

    async def close(self, code=1000):
        self.closed = True
        self.code = code

    async def receive(self, timeout):
        msg = next(self.messages, None)
        if callable(msg):
            msg = msg()
        if msg is None:
            return SimpleNamespace(type=WSMsgType.CLOSE)
        if isinstance(msg, bytes):
            return SimpleNamespace(type=WSMsgType.BINARY, data=msg)
        return SimpleNamespace(type=WSMsgType.TEXT, data=json.dumps(msg))


class FileShareTests(IsolatedAsyncioTestCase):
    def setUp(self):
        home = self.enterContext(TemporaryDirectory())
        self.enterContext(patch.object(Path, "home", return_value=Path(home)))
        self.root = Path(home) / "MacPilot Share"
        self.host = SimpleNamespace(auth=Mock(), files_enabled=True, device=None,
                                    done=asyncio.Event(), check_lock=Mock(return_value=False))
        self.host.auth.devices.known.return_value = True

    async def call(self, *messages, method="resume"):
        ws = FakeSocket(*messages)
        await fileshare.serve(self.host, ws, b"phone", method)
        self.assertTrue(ws.closed)
        return ws

    async def test_requires_resume_and_authorized_device(self):
        self.assertEqual((await self.call(method="enroll")).code, 1008)
        self.host.auth.devices.known.return_value = False
        self.assertEqual((await self.call()).code, 1008)
        self.host.auth.devices.known.return_value = True
        self.host.files_enabled = False
        self.assertEqual((await self.call()).sent[-1]["error"], "disabled")
        self.host.files_enabled = True
        self.host.device = b"other"
        self.assertEqual((await self.call()).sent[-1]["error"], "busy")
        self.host.device = None
        self.host.files_device = b"other"
        self.assertEqual((await self.call()).sent[-1]["error"], "busy")
        self.assertEqual(self.host.files_device, b"other")
        self.assertFalse(self.root.exists())

    async def test_round_trip(self):
        listing = await self.call({"op": "list", "path": []})
        self.assertEqual(listing.sent[-1]["entries"], [])
        folder = self.root / "示例"
        folder.mkdir()
        data = b"A" * fileshare.CHUNK + b"42"
        item = dict(name="笔记.txt", path=["示例"])
        upload = await self.call(dict(op="put", size=-1, **item), data[:-2], data[-2:],
                                 {"finish": len(data)})
        self.assertEqual(upload.sent[-1], {"type": "done", "size": len(data)})
        self.assertEqual((folder / "笔记.txt").read_bytes(), data)
        listing = await self.call({"op": "list", "path": ["示例"]})
        self.assertEqual(listing.sent[-1]["entries"][0]["size"], len(data))
        download = await self.call(dict(op="get", **item), {"ack": len(data)-2}, {"ack": len(data)})
        self.assertEqual(download.sent[2]+download.sent[3], data)
        self.assertEqual(download.sent[-1]["type"], "done")
        upload = await self.call(dict(op="put", size=0, **item), {"finish": 0})
        self.assertEqual(upload.sent[-1]["error"], "exists")
        self.assertEqual((folder / "笔记.txt").read_bytes(), data)

    async def test_no_traversal_or_link_access(self):
        self.root.mkdir()
        (self.root / "directory").mkdir()
        self.assertEqual((await self.call(dict(op="get", path=[], name="directory"))).sent[-1]["error"], "path")
        (self.root / "directory").rmdir()
        (self.root / "subdir").symlink_to(self.root.parent)
        (self.root / "link").symlink_to(self.root.parent / "other")
        (self.root.parent / "other").write_bytes(b"private")
        for path in [[".."], ["/tmp"], ["subdir"], ["a/b"], None, [5]]:
            self.assertIn("error", (await self.call(dict(op="list", path=path))).sent[-1])
        for name in ["../other", "link", ".hidden", "", "a/b", None]:
            self.assertIn("error", (await self.call(dict(op="get", path=[], name=name))).sent[-1])
        self.assertEqual((await self.call(dict(op="list", path=[]))).sent[-1]["entries"], [])

    async def test_incomplete_and_revoked_uploads_leave_no_residue(self):
        put = dict(op="put", path=[], name="upload", size=8)
        self.assertEqual((await self.call(put, b"123")).sent[-1]["error"], "protocol")
        self.assertEqual((await self.call(put, b"123", {"finish": 3})).sent[-1]["error"], "changed")
        self.assertEqual((await self.call({**put,"size":fileshare.MAX_SIZE+1})).sent[-1]["error"], "size")

        def lock():
            self.host.check_lock.return_value = True
            return {"finish": 8}

        self.assertEqual((await self.call(put, b"abcdefgh", lock)).sent[-1]["error"], "locked")
        self.assertEqual(list(self.root.iterdir()), [])
        self.assertIsNone(self.host.files_device)

    async def test_upload_late_collision_preserves_existing_file(self):
        def collide():
            (self.root / "name").write_bytes(b"existing")
            return {"finish": 4}

        ws = await self.call(dict(op="put", path=[], name="name", size=4), b"test", collide)
        self.assertEqual(ws.sent[-1]["error"], "exists")
        self.assertEqual((self.root / "name").read_bytes(), b"existing")
        self.assertEqual(len(list(self.root.iterdir())), 1)

    async def test_empty_file_and_pagination(self):
        upload = await self.call(dict(op="put", path=[], name="zero", size=0), {"finish": 0})
        self.assertEqual(upload.sent[-1], {"type": "done", "size": 0})
        download = await self.call(dict(op="get", path=[], name="zero"))
        self.assertEqual(download.sent[-1], {"type": "done", "size": 0})
        for i in range(fileshare.PAGE):
            (self.root / str(i)).touch()
        page = (await self.call(dict(op="list", path=[]))).sent[-1]
        self.assertEqual(len(page["entries"]), fileshare.PAGE)
        self.assertTrue(page["more"])
        page = (await self.call(dict(op="list", path=[], offset=fileshare.PAGE))).sent[-1]
        self.assertEqual(page["entries"][0]["name"], "zero")
        self.assertFalse(page["more"])
