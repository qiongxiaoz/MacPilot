"""Live loopback WebSockets, in-memory pairing, synthetic host replies. No real media or files."""
import asyncio
import base64
import sys
from pathlib import Path
from tempfile import TemporaryDirectory
from types import SimpleNamespace
from unittest import IsolatedAsyncioTestCase
from unittest.mock import AsyncMock, Mock, patch

from aiohttp import WSMsgType
from aiohttp.test_utils import TestClient, TestServer
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

import desktop
from media import Voice
from pilot import Pilot
from relay import Host
from voice_history import History


class RelayTestServer(TestServer):
    async def _make_runner(self, **kwargs):
        # Match relay.run's AppRunner. aiohttp's test default cancels the
        # original request on disconnect, killing the very turn we must rejoin.
        kwargs["handler_cancellation"] = False
        return await super()._make_runner(**kwargs)


class ToolsStreamTest(IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        home = self.enterContext(TemporaryDirectory())
        self.enterContext(patch.object(Path, "home", return_value=Path(home)))
        self.screen = self.enterContext(patch("relay.Screen", side_effect=AssertionError("capture")))
        self.feed = self.enterContext(patch.object(Voice, "feed", side_effect=AssertionError("audio")))
        self.host = Host("", SimpleNamespace(state_dir=None, tools_only=True, audio="meter",
                                              display="main", width=1280, mbps=6),
                         lock_probe=lambda: False)
        self.addCleanup(self.host.auth.devices.db.close)
        self.host.action_handler = Mock()
        self.events = asyncio.Queue()
        self.pilot = Pilot(self.host, lambda event, **fields: self.events.put_nowait((event, fields)))
        self.host.pilot_handler = self.pilot.request
        self.key = ec.generate_private_key(ec.SECP256R1())
        self.pub = self.key.public_key().public_bytes(serialization.Encoding.X962,
                                                       serialization.PublicFormat.UncompressedPoint)
        self.client = TestClient(RelayTestServer(self.host.app(), host="127.0.0.1"))
        self.addAsyncCleanup(self.client.close)
        await self.client.start_server()
        self.host.origin = str(self.client.make_url("/")).rstrip("/")

    async def connect(self, path, method="resume", *, key=None, voice_resume=None, voice_ack=False):
        ws = await self.client.ws_connect(path, origin=self.host.origin)
        key = key or self.key
        pub = key.public_key().public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)
        hello = dict(type=method, publicKey=base64.b64encode(pub).decode())
        if voice_resume is not None:
            hello["voiceResume"] = voice_resume
            if voice_ack:
                hello["voiceAck"] = True
        if method == "enroll":
            hello["token"] = self.host.auth.token
        await ws.send_json(hello)
        first = await ws.receive(timeout=2)
        if first.type == WSMsgType.CLOSE:
            return ws, first
        self.assertEqual(first.json()["type"], "challenge")
        nonce = first.json()["nonce"]
        signature = key.sign(("DiveRelay/v1|" + nonce).encode(), ec.ECDSA(hashes.SHA256()))
        await ws.send_json(dict(type="proof", signature=base64.b64encode(signature).decode()))
        return ws, await ws.receive(timeout=15 if path == "/codex-voice" else 2)

    async def tools(self):
        ws, ready = await self.connect("/control", "enroll")
        self.assertEqual(ready.json(), {"type": "ready"})
        tick = await ws.receive_json(timeout=2)
        self.assertEqual(tick["type"], "tick")
        self.assertEqual(tick["mic"], "off")
        self.assertFalse(tick["skydive"] or tick["clicks"] or tick["pointer"] or tick["spaces"])
        return ws, tick["beacon"]

    async def result(self, ws):
        async with asyncio.timeout(2):
            while True:
                # A binary frame here would also fail the JSON read.
                reply = await ws.receive_json()
                if reply["type"] != "tick":
                    return reply
                self.assertFalse(reply["clicks"] or reply["pointer"] or reply["skydive"] or reply["spaces"])
                await ws.send_json(dict(type="pong", beacon=reply["beacon"]))

    async def test_tools_only_never_starts_media_or_pointer(self):
        desktop.enable_pointer(self.host, True)
        desktop.enable_spaces(self.host, True)
        _, refused = await self.connect("/stream", "enroll")
        self.assertEqual(refused.data, 4003)
        self.assertFalse(self.host.auth.devices.known(self.pub))
        ws, beacon = await self.tools()
        state = desktop.report(self.host)
        self.assertEqual(state["active"], self.host.auth.devices.fingerprint(self.pub))
        self.assertTrue(state["tools"])
        self.assertFalse(state["streaming"] or state["speaking"])
        desktop.enable_pointer(self.host, True)
        desktop.enable_spaces(self.host, True)
        self.assertIsNone(self.host.session.pointer)
        self.assertIsNone(self.host.session.space)
        self.assertIsNone(self.host.session.click)
        await ws.send_json(dict(type="space", direction="left", beacon=beacon))
        await ws.send_bytes(b"not audio")
        for kind in ("down", "click", "pointer", "skydive", "key", "view"):
            await ws.send_json(dict(type=kind, action="listen" if kind == "skydive" else "click",
                                    press=1, beacon=beacon, x=.5, y=.5))
        # A subsequent command acts as a barrier for every earlier frame.
        await ws.send_json(dict(type="pilot", action="status", seq=1, beacon=beacon))
        _, request = await asyncio.wait_for(self.events.get(), 2)
        self.pilot.finish(request["request"], {"apps": []})
        self.assertEqual(await self.result(ws), dict(type="pilot", seq=1, apps=[]))
        self.host.action_handler.assert_not_called()
        self.screen.assert_not_called()
        self.feed.assert_not_called()

    async def test_pilot_roundtrips_and_rejects_invalid_arguments(self):
        self.host.args.tools_only = False  # /control remains audio/video-free on a full host.
        ws, beacon = await self.tools()
        key = "CC46F3AD-D9BC-4CFA-8C1B-CE96C4299083"
        clip = "测试内容" * 1365 + "abcd"  # exactly 16 KiB in UTF-8
        for action, value in [("volume", "101"), ("quit", "2345"), ("writeClip", clip + "x"),
                              ("shortcut", "not a catalog ID")]:
            await ws.send_json(dict(type="pilot", seq=1, action=action, value=value, beacon=beacon))
        actions = [("status", "", {"apps": []}), ("processes", "", {"processes": []}),
                   ("quit", key, {"ok": True}), ("writeClip", clip, {"ok": True}),
                   ("readClip", "", {"text": clip}), ("volume", "30", {"ok": True}),
                   ("mute", "", {"ok": True}), ("unmute", "", {"ok": True}),
                   ("shortcuts", "", {"shortcuts": []}), ("shortcut", key, {"ok": True}),
                   ("open", key, {"opened": True})]
        for seq, (action, value, payload) in enumerate(actions, 1):
            message = dict(type="pilot", seq=seq, action=action, beacon=beacon)
            if value:
                message["app" if action == "open" else "value"] = value
            await ws.send_json(message)
            event, request = await asyncio.wait_for(self.events.get(), 2)
            self.assertEqual((event, request["action"], request["app"]), ("pilot", action, value))
            self.assertEqual(request["device"], self.host.auth.devices.fingerprint(self.pub))
            self.pilot.finish(request["request"], payload)
            self.assertEqual(await self.result(ws), dict(type="pilot", seq=seq, **payload))
        self.screen.assert_not_called()

    async def test_files_requires_paired_resume_and_explicit_enablement(self):
        self.host.files_enabled = True
        for method in ("enroll", "resume"):
            _, rejected = await self.connect("/files", method)
            self.assertEqual(rejected.data, 1008)
            self.assertFalse(self.host.auth.devices.known(self.pub))
        await self.tools()
        self.host.files_enabled = False
        _, off = await self.connect("/files")
        self.assertEqual(off.json(), {"type": "error", "error": "disabled"})
        self.host.files_enabled = True
        files, ready = await self.connect("/files")
        self.assertEqual(ready.json(), {"type": "ready"})
        report = desktop.report(self.host)
        self.assertEqual(report["active"], self.host.auth.devices.fingerprint(self.pub))
        self.assertTrue(report["tools"] and not report["streaming"])
        await files.send_json({"op": "list", "path": []})
        self.assertEqual(await files.receive_json(timeout=2), dict(type="list", entries=[], more=False))
        await files.close()
        self.assertTrue(desktop.report(self.host)["tools"])
        self.host.auth.devices.revoke_all()
        _, rejected = await self.connect("/files")
        self.assertEqual(rejected.data, 1008)
        self.screen.assert_not_called()

    async def test_standalone_file_connection_visible_until_closed(self):
        self.host.files_enabled = True
        control, _ = await self.tools()
        await control.close()
        async with asyncio.timeout(2):
            while self.host.session is not None:
                await asyncio.sleep(.01)
        self.assertEqual(desktop.report(self.host)["active"], "")
        files, ready = await self.connect("/files")
        self.assertEqual(ready.json(), {"type": "ready"})
        report = desktop.report(self.host)
        self.assertTrue(report["tools"] and not report["streaming"])
        self.assertEqual(report["active"], self.host.auth.devices.fingerprint(self.pub))
        await files.send_json({"op": "list", "path": []})
        self.assertEqual((await files.receive_json(timeout=2))["type"], "list")
        await files.close()
        self.assertEqual(desktop.report(self.host)["active"], "")
        self.assertFalse(desktop.report(self.host)["tools"])

    async def test_voice_permission_and_enrollment(self):
        self.host.auth.devices.remember(self.pub)
        with patch("codex_voice.launch") as start:
            _, refused = await self.connect("/codex-voice")
            self.assertEqual(refused.data, 4003)
            self.host.codex_enabled = True
            _, refused = await self.connect("/codex-voice", "enroll")
            self.assertEqual(refused.data, 4003)
            self.host.lock_signal = True
            _, refused = await self.connect("/codex-voice")
            self.assertEqual(refused.data, 4003)
            start.assert_not_called()

    def allow_folders(self, *folders):
        self.host.auth.devices.remember(self.pub)
        self.host.codex_enabled = True
        entries = [dict(path=str(p), device=p.stat().st_dev, inode=p.stat().st_ino) for p in folders]
        desktop.set_codex_projects(self.host, entries)

    async def test_choose_project_before_history_and_reject_other_paths(self):
        root = Path(self.enterContext(TemporaryDirectory())).resolve()
        a, b, private = (root / name for name in ("Website", "手机应用", "Private"))
        for folder in (a, b, private):
            folder.mkdir()
        self.allow_folders(a, b)
        with patch("codex_voice.launch") as launch:
            ws, reply = await self.connect("/codex-history")
            menu = reply.json()
            self.assertEqual(menu["type"], "projects")
            first, second = menu["projects"]
            self.assertEqual([item["name"] for item in (first, second)], ["Website", "手机应用"])
            for entry in (first, second):
                self.assertEqual(set(entry), {"name", "grant"})
            self.assertNotEqual(first["grant"], second["grant"])
            await ws.send_json(dict(type="selectProject", grant=second["grant"]))
            self.assertEqual(await self.control(ws), dict(type="project", **second))
            await ws.send_json(dict(type="confirmProject", history=True))
            self.assertEqual(await self.control(ws), dict(type="history", messages=[]))
            await ws.close()
            for message in (dict(type="selectProject", grant=str(private)),
                            dict(type="selectProject", grant=first["grant"], cwd=str(private)),
                            dict(type="confirmProject", history=True)):
                ws, _ = await self.connect("/codex-project")
                await ws.send_json(message)
                self.assertEqual(await self.control(ws), dict(type="error", error="project"))
                await ws.close()
            launch.assert_not_called()

    async def test_project_menu_rejects_stale_grants_and_closes_on_revoke_all(self):
        root = Path(self.enterContext(TemporaryDirectory())).resolve()
        a, b = root / "A", root / "B"
        a.mkdir()
        b.mkdir()
        self.allow_folders(a, b)
        ws, menu = await self.connect("/codex-history")
        old = menu.json()["projects"][0]
        self.allow_folders(b)
        self.allow_folders(a, b)
        await ws.send_json(dict(type="selectProject", grant=old["grant"]))
        self.assertEqual(await self.control(ws), dict(type="error", error="project"))
        await ws.close()
        ws, menu = await self.connect("/codex-project")
        self.assertNotEqual(menu.json()["projects"][0]["grant"], old["grant"])
        self.allow_folders()
        self.assertEqual(await ws.receive_json(timeout=2), dict(type="error", error="project"))
        await ws.close()

    async def test_project_requires_authorization_and_exact_confirmation(self):
        self.host.auth.devices.remember(self.pub)
        self.host.codex_enabled = True
        with patch("codex_voice.launch") as launch:
            ws, response = await self.connect("/codex-project")
            self.assertEqual(response.json(), dict(type="error", error="project"))
            await ws.close()
            folder = Path(self.enterContext(TemporaryDirectory())).resolve()
            self.allow_folders(folder)
            ws, response = await self.connect("/codex-project")
            self.assertEqual(response.json(), dict(type="project", name=folder.name,
                                                   grant=next(iter(self.host.codex_projects))))
            await ws.send_json(dict(type="confirmProject", cwd="/tmp"))
            self.assertEqual((await ws.receive_json())["error"], "project")
            await ws.close()
            ws, _ = await self.connect("/codex-project")
            self.allow_folders()
            self.allow_folders(folder)  # re-selected while awaiting consent
            await ws.send_json(dict(type="confirmProject"))
            self.assertEqual((await ws.receive_json())["error"], "project")
            await ws.close()
            ws, _ = await self.connect("/codex-project")
            self.host.lock_signal = True
            self.assertEqual((await ws.receive_json(timeout=2))["error"], "disabled")
            await ws.close()
            launch.assert_not_called()

    async def test_project_call_progress_and_revocation(self):
        self.host.auth.devices.remember(self.pub)
        self.host.codex_enabled = True
        folder = Path(self.enterContext(TemporaryDirectory())).resolve() / "Example"
        folder.mkdir()
        self.allow_folders(folder)

        async def fake(work, *, persistent):
            self.assertFalse(persistent)
            return await asyncio.create_subprocess_exec(
                sys.executable, "-u", "-c", VOICE_PEER, str(folder), cwd=work,
                stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE)

        with patch("codex_voice.launch", new=AsyncMock(side_effect=fake)) as launch:
            ws, response = await self.connect("/codex-project")
            self.assertEqual(response.json(), dict(type="project", name="Example",
                                                   grant=next(iter(self.host.codex_projects))))
            launch.assert_not_called()
            await ws.send_json({"type": "confirmProject"})
            self.assertEqual(await ws.receive_json(timeout=12), {"type": "ready"})
            await ws.send_bytes(bytes(1920))

            for state in ("started", "editing", "completed"):
                expect_file = state != "started"
                self.assertEqual(await self.control(ws), dict(type="task", state=state, files=int(expect_file),
                                                              name="index.html" if expect_file else ""))
            self.allow_folders()
            self.assertEqual(await self.control(ws), dict(type="error", error="project"))
            await ws.close()
            self.assertEqual((folder / "index.html").read_text(), "example")
            self.assertIsNone(self.host.codex_device)

    async def control(self, ws):
        async with asyncio.timeout(5):
            while True:
                msg = await ws.receive()
                if msg.type != WSMsgType.BINARY:
                    self.assertEqual(msg.type, WSMsgType.TEXT)
                    return msg.json()

    async def wait_until(self, predicate):
        async with asyncio.timeout(4):
            while not predicate():
                await asyncio.sleep(.01)

    def persistent_project(self, sequence=("Example", "Example")):
        self.scratch = Path(self.enterContext(TemporaryDirectory())).resolve()
        folders = [self.scratch / name for name in dict.fromkeys(sequence)]
        for folder in folders:
            folder.mkdir()
        self.allow_folders(*folders)

        async def fake(work, *, persistent):
            self.assertTrue(persistent)
            # Markers live outside the project and control when the mock finishes.
            index = launch.await_count - 1
            folder = self.scratch / sequence[index]
            mode = "resume" if sequence[index] in sequence[:index] else "new"
            return await asyncio.create_subprocess_exec(
                sys.executable, "-u", "-c", VOICE_PEER, str(folder), mode, cwd=work,
                stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE)

        launch = self.enterContext(patch("codex_voice.launch", new=AsyncMock(side_effect=fake)))
        return launch

    async def project_socket(self, path="/codex-project", *, key=None, choose=None):
        ws, offer = await self.connect(path, key=key)
        if choose:
            self.assertEqual(offer.json()["type"], "projects")
            entry = next(p for p in offer.json()["projects"] if p["name"] == choose)
            await ws.send_json(dict(type="selectProject", grant=entry["grant"]))
            self.assertEqual(await self.control(ws), dict(type="project", **entry))
        else:
            self.assertEqual(offer.json(), dict(type="project", name="Example", grant=next(iter(self.host.codex_projects))))
        await ws.send_json({"type": "confirmProject", "history": True})
        if path == "/codex-project":
            self.assertEqual(await ws.receive_json(timeout=12), {"type": "ready"})
            await ws.send_bytes(bytes(1920))
        return ws

    async def test_project_upgrade_request_is_scoped_and_reports_denial(self):
        self.persistent_project()
        self.enterContext(patch("local_upgrade.available", return_value=True))
        upgrade = self.enterContext(patch("local_upgrade.run", return_value="declined"))
        (self.scratch / "upgrade").touch()
        ws, offer = await self.connect("/codex-project")
        self.assertEqual(offer.json()["type"], "project")
        await ws.send_json(dict(type="confirmProject", history=True))
        self.assertEqual(await ws.receive_json(timeout=12), dict(type="ready", localUpgrade=True))
        self.assertEqual(await self.control(ws), dict(type="history", messages=[]))
        await ws.send_json(dict(type="requestUpgrade", target="both", version="0.6.8"))
        for state in ("pending", "declined"):
            self.assertEqual(await self.control(ws), dict(type="upgrade", state=state))
        upgrade.assert_awaited_once()
        project, fields, _ = upgrade.await_args.args
        self.assertEqual(project.root, self.scratch / "Example")
        self.assertEqual(fields, dict(target="both", version="0.6.8"))
        await ws.send_json(dict(type="hangup"))
        await self.wait_until(lambda: self.host.codex_device is None)
        await ws.close()

    async def test_switch_projects_isolates_history_and_resumes_original_thread(self):
        launch = self.persistent_project(("Example", "Other", "Example"))
        (self.scratch / "complete").touch()
        for name in ("Example", "Other"):
            ws = await self.project_socket(choose=name)
            self.assertEqual(await self.control(ws), dict(type="history", messages=[]))
            self.assertEqual((await self.control(ws))["text"], f"Create the {name} page")
            for state in ("started", "editing"):
                self.assertEqual((await self.control(ws))["state"], state)
            self.assertEqual((await self.control(ws))["text"], f"Created the {name} page")
            self.assertEqual((await self.control(ws))["state"], "completed")
            self.assertTrue((self.scratch / name / "index.html").is_file())
            await ws.send_json(dict(type="hangup"))
            await self.wait_until(lambda: self.host.codex_device is None)
            await ws.close()
        ws = await self.project_socket(choose="Example")
        self.assertEqual(await self.control(ws), dict(type="history", messages=[
            dict(role="user", text="Create the Example page"), dict(role="assistant", text="Created the Example page")]))
        await ws.send_json(dict(type="hangup"))
        await self.wait_until(lambda: self.host.codex_device is None)
        await ws.close()
        self.assertEqual(launch.await_count, 3)

    async def test_second_phone_starts_without_first_phones_project_memory(self):
        self.persistent_project(("Example",))
        devices = self.host.auth.devices
        previous = History(devices.db, next(iter(self.host.codex_projects.values())), self.pub)
        previous.bind("first-phone")
        previous.event("thread/realtime/transcript/done",
                       dict(threadId="first-phone", role="user", text="First phone only"))
        self.assertTrue(previous.messages())
        other = ec.generate_private_key(ec.SECP256R1())
        devices.remember(other.public_key().public_bytes(
            serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint))
        ws = await self.project_socket(key=other)
        self.assertEqual(await self.control(ws), dict(type="history", messages=[]))
        self.assertEqual((await self.control(ws))["text"], "Create the Example page")
        self.assertEqual((await self.control(ws))["state"], "started")
        await ws.send_json(dict(type="hangup"))
        await self.wait_until(lambda: self.host.codex_device is None)
        await ws.close()

    async def test_immediate_redial_waits_for_previous_history_commit(self):
        launch = self.persistent_project()
        (self.scratch / "complete").touch()
        ws = await self.project_socket()
        while (await self.control(ws)).get("state") != "completed":
            pass
        call = self.host.codex_call
        async def delayed_close():
            await asyncio.sleep(.25)
        with patch.object(call, "wait_for_voice_close", side_effect=delayed_close):
            await ws.send_json(dict(type="hangup"))
            await self.wait_until(lambda: call.link.finished)
            second = await self.project_socket()
        self.assertEqual(len((await self.control(second))["messages"]), 2)
        self.assertEqual(launch.await_count, 2)
        await second.send_json(dict(type="hangup"))
        await self.wait_until(lambda: self.host.codex_device is None)
        await ws.close()
        await second.close()

    async def test_rejoin_stays_on_selected_project_until_its_grant_is_revoked(self):
        launch = self.persistent_project(("Example", "Other"))
        ws = await self.project_socket(choose="Example")
        for kind in ("history", "message", "task"):
            self.assertEqual((await self.control(ws))["type"], kind)
        call = self.host.codex_call
        await ws.close()
        await self.wait_until(lambda: call.link.waiting)
        self.allow_folders(self.scratch / "Example")
        self.allow_folders(self.scratch / "Example", self.scratch / "Other")
        ws = await self.project_socket()  # Rejoin directly, without a second project menu.
        self.assertEqual((await self.control(ws))["messages"], [dict(role="user", text="Create the Example page")])
        self.assertEqual((await self.control(ws))["state"], "started")
        self.allow_folders(self.scratch / "Other")
        self.assertEqual(await self.control(ws), dict(type="error", error="project"))
        await ws.close()
        self.assertTrue((self.scratch / "interrupted").exists())
        launch.assert_awaited_once()

    async def start_long_task(self):
        ws = await self.project_socket()
        self.assertEqual(await self.control(ws), dict(type="history", messages=[]))
        self.assertEqual(await self.control(ws), dict(type="message", role="user", text="Create the Example page"))
        self.assertEqual(await self.control(ws), dict(type="task", state="started", files=0, name=""))
        return ws

    async def test_project_rejoin_completion_history_and_resume(self):
        launch = self.persistent_project()
        ws = await self.start_long_task()
        call = self.host.codex_call
        await ws.close()
        await self.wait_until(lambda: call.link.waiting)
        other = ec.generate_private_key(ec.SECP256R1())
        self.host.auth.devices.remember(other.public_key().public_bytes(
            serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint))
        _, busy = await self.connect("/codex-project", key=other)
        self.assertEqual(busy.data, 1013)
        # The turn completes while offline, before the original phone reconnects.
        (self.scratch / "complete").touch()
        await self.wait_until(lambda: call.link.last_task["state"] == "completed")
        history = dict(type="history", messages=[dict(role="user", text="Create the Example page"),
                                                dict(role="assistant", text="Created the Example page")])
        ws = await self.project_socket()
        self.assertIs(self.host.codex_call, call)
        self.assertEqual(await self.control(ws), history)
        self.assertEqual(await self.control(ws), dict(type="task", state="completed", files=1, name="index.html"))
        await ws.send_json({"type": "hangup"})
        await self.wait_until(lambda: self.host.codex_device is None)
        await ws.close()
        self.assertFalse((self.scratch / "interrupted").exists())
        for key, expected in [(other, dict(type="history", messages=[])), (self.key, history)]:
            ws = await self.project_socket("/codex-history", key=key)
            self.assertEqual(await self.control(ws), expected)
            await ws.close()
        launch.assert_awaited_once()
        # This is a new app-server process. Its mock accepts only thread/resume.
        ws = await self.project_socket()
        self.assertEqual(await self.control(ws), history)
        self.assertEqual(launch.await_count, 2)
        await ws.send_json({"type": "hangup"})
        await self.wait_until(lambda: self.host.codex_device is None)
        await ws.close()

    async def test_project_rejoin_active_turn_and_hangup(self):
        launch = self.persistent_project()
        ws = await self.start_long_task()
        call = self.host.codex_call
        await ws.close()
        await self.wait_until(lambda: call.link.waiting)
        ws = await self.project_socket()
        self.assertEqual(await self.control(ws), dict(type="history", messages=[
            dict(role="user", text="Create the Example page")]))
        self.assertEqual(await self.control(ws), dict(type="task", state="started", files=0, name=""))
        self.assertIs(self.host.codex_call, call)
        await ws.send_json({"type": "hangup"})
        await self.wait_until(lambda: self.host.codex_device is None)
        await ws.close()
        self.assertTrue((self.scratch / "interrupted").exists())
        launch.assert_awaited_once()

    async def test_rejoin_pending_project_hangup_never_restarts_task(self):
        launch = self.persistent_project()
        ws, offer = await self.connect("/codex-project", voice_resume="new")
        self.assertEqual(offer.json()["type"], "project")
        await ws.send_json({"type": "confirmProject", "history": True})
        token = (await ws.receive_json(timeout=5))["voiceResume"]
        for kind in ("history", "message", "task"):
            self.assertEqual((await self.control(ws))["type"], kind)
        call = self.host.codex_call
        await ws.close()
        await self.wait_until(lambda: call.link.waiting)
        stale, error = await self.connect("/codex-project", voice_resume="a"*64)
        self.assertEqual((error.type, error.data), (WSMsgType.CLOSE, 4004))
        await stale.close()
        ws, resumed = await self.connect("/codex-project", voice_resume=token)
        self.assertEqual(offer.json(), resumed.json())
        # The phone canceled while verifying the project, before re-enabling its microphone.
        await ws.send_json({"type": "hangup"})
        await self.wait_until(lambda: self.host.codex_device is None)
        self.assertTrue(call.link.hung_up)
        self.assertTrue((self.scratch / "interrupted").exists())
        await ws.close()
        launch.assert_awaited_once()

    async def test_project_revoke_while_disconnected_erases_history(self):
        launch = self.persistent_project()
        ws = await self.start_long_task()
        call = self.host.codex_call
        await ws.close()
        await self.wait_until(lambda: call.link.waiting)
        self.host.auth.devices.revoke_all()
        await self.wait_until(lambda: self.host.codex_device is None)
        self.assertTrue((self.scratch / "interrupted").exists())
        self.host.auth.devices.remember(self.pub)
        ws = await self.project_socket("/codex-history")
        self.assertEqual(await self.control(ws), dict(type="history", messages=[]))
        await ws.close()
        launch.assert_awaited_once()

    async def test_read_only_rejoins_only_the_same_call_and_phone(self):
        self.host.codex_enabled = True
        self.host.auth.devices.remember(self.pub)
        other = ec.generate_private_key(ec.SECP256R1())
        self.host.auth.devices.remember(other.public_key().public_bytes(
            serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint))

        async def fake(folder, *, persistent):
            self.assertFalse(persistent)
            return await asyncio.create_subprocess_exec(
                sys.executable, "-u", "-c", VOICE_PEER, cwd=folder,
                stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE)

        with patch("codex_voice.launch", new=AsyncMock(side_effect=fake)) as launch:
            ws, ready = await self.connect("/codex-voice", voice_resume="new")
            token = ready.json().get("voiceResume")
            self.assertRegex(token or "", r"^[a-f0-9]{64}$")
            call = self.host.codex_call
            await ws.close()
            await self.wait_until(lambda: call.link.waiting)
            for key, resume, mode in ((other, token, "voice"), (self.key, "0"*64, "voice"),
                                      (self.key, token, "project")):
                rejected, error = await self.connect("/codex-"+mode, key=key, voice_resume=resume)
                self.assertEqual((error.type, error.data), (WSMsgType.CLOSE, 4004))
                await rejected.close()
            ws, ready = await self.connect("/codex-voice", voice_resume=token, voice_ack=True)
            self.assertIs(self.host.codex_call, call)
            self.assertEqual(ready.json(), {"type": "ready", "voiceResume": token, "voiceAck": True})
            await ws.send_bytes(bytes(1920))
            self.assertEqual(await self.control(ws), {"type": "voiceAck"})
            await ws.send_json({"type": "hangup"})
            await self.wait_until(lambda: self.host.codex_device is None)
            await ws.close()
            stale, error = await self.connect("/codex-voice", voice_resume=token)
            self.assertEqual((error.type, error.data), (WSMsgType.CLOSE, 4004))
            await stale.close()
            launch.assert_awaited_once()

    async def test_voice_native_audio_and_revocation(self):
        import math
        import struct
        self.host.codex_enabled = True
        self.host.auth.devices.remember(self.pub)

        async def fake(folder, *, persistent):
            self.assertFalse(persistent)
            return await asyncio.create_subprocess_exec(
                sys.executable, "-u", "-c", VOICE_PEER, cwd=folder,
                stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE)

        with patch("codex_voice.launch", new=AsyncMock(side_effect=fake)):
            ws, ready = await self.connect("/codex-voice")
            self.assertEqual(ready.json(), {"type":"ready"})
            _, busy = await self.connect("/codex-voice")
            self.assertEqual(busy.data, 1013)
            # Real local WebRTC + Opus loopback. Ignore silence while buffers fill.
            frame = struct.pack("<960h", *(int(9000*math.sin(i*math.pi/30)) for i in range(960)))
            async with asyncio.timeout(4):
                while True:
                    await ws.send_bytes(frame)
                    reply = await ws.receive_bytes(timeout=2)
                    self.assertEqual(reply[:5], struct.pack(">IB", 24000, 1))
                    if max(abs(n) for n, in struct.iter_unpack("<h", reply[5:])) > 500:
                        break
            self.host.auth.devices.revoke_all()
            async with asyncio.timeout(4):
                while True:
                    response = await ws.receive()
                    if response.type != WSMsgType.BINARY:
                        break
            self.assertEqual(response.json()["error"], "disabled")
            await ws.close()
            self.assertIsNone(self.host.codex_device)
            self.screen.assert_not_called()
            self.feed.assert_not_called()


# Local peer replaces only Codex and its cloud service, never a real account.
VOICE_PEER = """
import sys, json, asyncio
from pathlib import Path
from aiortc import RTCPeerConnection, RTCConfiguration, RTCSessionDescription
async def main():
    pc = RTCPeerConnection(RTCConfiguration(iceServers=[]))
    project = sys.argv[1] if len(sys.argv)>1 else None
    thread = 'local-' + Path(project).name if project else 'local'
    if project:
        question = f'Create the {Path(project).name} page'
        answer_text = f'Created the {Path(project).name} page'
    mode = sys.argv[2] if len(sys.argv)>2 else None
    named = resumed = False
    def send(**fields): print(json.dumps(fields))
    try:
        while line := await asyncio.to_thread(sys.stdin.readline):
            req = json.loads(line)
            params = req['params']
            method = req['method']
            result = {}
            if method == 'initialize':
                assert params['capabilities']['experimentalApi']
            elif method == 'initialized':
                continue
            elif method == 'account/read':
                result = dict(account={'type':'chatgpt'})
            elif method == 'project/list':
                assert mode == 'new'
                if params.get('cursor') is None:
                    result = dict(data=[dict(id='parent', roots=[dict(path=str(Path(project).parent))])],
                                  nextCursor='page2')
                else:
                    assert params['cursor']=='page2'
                    result = dict(data=[dict(id='exact', roots=[dict(path=project)])], nextCursor=None)
            elif method in ('thread/start', 'thread/resume'):
                if project and (Path(project).parent/'upgrade').exists() and method == 'thread/start':
                    assert [t['name'] for t in params['dynamicTools']] == ['request_macpilot_upgrade']
                else:
                    assert 'dynamicTools' not in params
                if mode == 'resume':
                    assert method == 'thread/resume' and params['threadId'] == thread
                    assert params['excludeTurns'] is True and 'ephemeral' not in params
                    resumed = True
                elif mode == 'new':
                    assert method == 'thread/start' and params['ephemeral'] is False
                    assert params['projectId']=='exact' and params['threadSource']=='realtime_voice'
                    assert params['historyMode']=='paginated'
                else:
                    assert method == 'thread/start' and params['ephemeral']
                if project:
                    assert params['cwd']==project and params['sandbox']=='workspace-write'
                    assert params['runtimeWorkspaceRoots']==[project]
                    result = dict(thread={'id':thread}, cwd=project, runtimeWorkspaceRoots=[project],
                        approvalPolicy='on-request', sandbox=dict(type='workspaceWrite',writableRoots=[],
                        networkAccess=False,excludeTmpdirEnvVar=True,excludeSlashTmp=True))
                else:
                    assert params['sandbox']=='read-only'
                    result = dict(thread={'id':'local'},sandbox={'type':'readOnly'})
            elif method == 'thread/name/set':
                assert mode=='new' and params==dict(threadId=thread, name='MacPilot · ' + Path(project).name)
                named = True
            elif method == 'thread/realtime/start':
                assert mode is None or named or resumed
                assert params['outputModality']=='audio' and params['transport']['type']=='webrtc'
                assert not params['includeStartupContext']
                if resumed:
                    assert params['initialItems'] == [
                        dict(role='user', text=question), dict(role='assistant', text=answer_text)]
                else:
                    assert 'initialItems' not in params
                instructions = params.get('realtimeStartInstructions', '')
                if project:
                    assert 'explicit authorization' in instructions and 'MacPilot' in instructions
                    assert 'Never publish' in instructions and 'production' in instructions
                    assert 'signatures' in instructions and 'backups' in instructions
                else:
                    assert not instructions
                await pc.setRemoteDescription(RTCSessionDescription(params['transport']['sdp'],'offer'))
                pc.addTrack(pc.getReceivers()[0].track)
                await pc.setLocalDescription(await pc.createAnswer())
                assert params['threadId'] == thread
                send(method='thread/realtime/started',params={'threadId':thread})
                send(method='thread/realtime/sdp',params={'threadId':thread,'sdp':pc.localDescription.sdp})
                if project:
                    assert params['flushTranscriptTailOnSessionEnd'] is False
                    assert params['realtimeStartInstructions']
                    async def simulate_turn():
                        await pc.getReceivers()[0].track.recv()
                        await asyncio.sleep(.15)
                        if mode == 'new':
                            send(method='thread/realtime/transcript/done',
                                 params=dict(threadId=thread,role='user',text=question))
                        send(method='turn/started',params=dict(threadId=thread,turn=dict(id='t')))
                        if mode == 'new':
                            while not (Path(project).parent / 'complete').exists():
                                await asyncio.sleep(.02)
                        target = Path(project) / 'index.html'
                        target.write_text("example")
                        item=dict(type="fileChange", status="completed",
                                  changes=[dict(path=str(target),diff="do not send")])
                        send(method='item/completed',params=dict(threadId=thread,turnId='t',item=item))
                        items = [item]
                        if mode == 'new':
                            answer = dict(type='agentMessage',phase='final_answer',text=answer_text)
                            items.append(answer)
                            send(method='item/completed',params=dict(threadId=thread,turnId='t',item=answer))
                        send(method='turn/completed',params=dict(threadId=thread,
                            turn=dict(id='t',status='completed',items=items)))
                    if not resumed and not (Path(project).parent/'upgrade').exists():
                        asyncio.create_task(simulate_turn())
            elif method == 'turn/interrupt':
                assert mode == 'new' and params == dict(threadId=thread,turnId='t')
                (Path(project).parent / 'interrupted').touch()
                continue
            elif method == 'thread/realtime/stop':
                break
            else:
                raise AssertionError()
            send(id=req['id'],result=result)
    finally:
        await pc.close()
asyncio.run(main())
"""
