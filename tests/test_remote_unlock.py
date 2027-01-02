"""Only the approved device can present a fresh biometric proof to a locked host."""
import asyncio
import base64
from contextlib import redirect_stdout
import hashlib
import io
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, Mock, patch

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

import desktop
from direct_host import DirectHost
from relay import Host
from signaling.rendezvous import provision


def new_key():
    return ec.generate_private_key(ec.SECP256R1())


def encoded(key):
    return key.public_key().public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)


def sign(key, message):
    return base64.b64encode(key.sign(message.encode("ascii"), ec.ECDSA(hashes.SHA256()))).decode()


class Phone:
    def __init__(self, key, login):
        self.key, self.login = key, login
        self.closed = False
        self.sent = []
        self.inputs = asyncio.Queue()
        self.quality = SimpleNamespace(rate=lambda mbps: mbps)

    async def receive_json(self, timeout):
        if not self.sent:
            return dict(type="resume", publicKey=base64.b64encode(encoded(self.key)).decode(),
                        loginKey=base64.b64encode(encoded(self.login)).decode())
        question = self.sent[-1]
        if question["type"] == "challenge":
            return dict(type="proof", signature=sign(self.key, "DiveRelay/v1|"+question["nonce"]))
        return await asyncio.wait_for(self.inputs.get(), timeout)

    async def send_json(self, message):
        self.sent.append(message)

    async def close(self, *, code=1000, **kw):
        self.closed = True
        self.code = code


class RemoteUnlock(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.locked = False
        options = SimpleNamespace(state_dir=folder, display=1, audio="off", width=1280, mbps=4, lan="auto")
        self.host = Host("https://example.test", options, lambda: self.locked)
        self.devices = self.host.auth.devices
        self.addCleanup(self.devices.db.close)
        self.key, self.bio = new_key(), new_key()
        self.pub = encoded(self.key)
        self.fp = self.devices.fingerprint(self.pub)
        self.digest = hashlib.sha256(encoded(self.bio)).hexdigest()
        self.devices.remember(self.pub)
        provision(folder/"directory.auth")
        self.enterContext(patch("aiohttp.ClientSession.post", side_effect=ConnectionError))
        self.direct = self.host.direct = DirectHost(self.host, lambda *a, **kw: None, folder)
        self.addAsyncCleanup(self.direct.stop)
        await self.direct.configure("https://example.test")
        self.assertTrue(await self.direct.grant(self.pub))
        self.enterContext(patch("relay.SocketSession.stream", new_callable=AsyncMock))
        self.enterContext(redirect_stdout(io.StringIO()))

    async def admin(self, cmd):
        data = io.StringIO()
        with redirect_stdout(data):
            await desktop.change_grant(self.host, cmd)
        return json.loads(data.getvalue().splitlines()[-1])

    async def register(self, *, key=None, trusted=True, direct=None):
        ws = Phone(self.key, key or self.bio)
        await self.host.serve_socket(ws, "/stream", trusted=trusted, direct_pub=direct)
        return ws

    async def approve(self):
        await self.register()
        event = await self.admin(f"login-grant {self.fp} {self.digest}")
        self.assertFalse(event["failed"])
        self.assertEqual(event["loginGranted"], [self.fp])
        self.assertEqual(event["loginKeys"], {self.fp:self.digest})

    async def test_login_requires_a_trusted_resume_and_exact_local_approval(self):
        await self.register(trusted=False)
        await self.register(direct=self.pub)
        cmd = f"login-grant {self.fp} {self.digest}"
        self.assertTrue((await self.admin(cmd))["failed"])
        self.assertIn(self.pub, self.direct.granted())
        await self.register()
        self.assertTrue((await self.admin(cmd[:-1]))["failed"])
        await self.approve()
        self.assertEqual((await self.admin("login-revoke "+self.fp))["loginGranted"], [])
        self.assertIn(self.pub, self.direct.granted())

    async def test_replacement_or_revoke_never_restores_old_login_permission(self):
        await self.approve()
        await self.register()
        self.assertEqual(self.devices.login_key(self.pub), encoded(self.bio))
        await self.register(key=new_key())
        self.assertIsNone(self.devices.login_key(self.pub))
        stale = await self.admin(f"login-grant {self.fp} {self.digest}")
        self.assertTrue(stale["failed"])
        await self.approve()
        await self.direct.revoke(self.pub)
        self.assertIsNone(self.devices.login_key(self.pub))
        await self.direct.grant(self.pub)
        self.assertIsNone(self.devices.login_key(self.pub))
        self.devices.revoke(self.fp)
        self.devices.remember(self.pub)
        self.assertIsNone(self.devices.login_key(self.pub, approved=False))

    async def test_only_full_lan_hosts_may_grant_or_offer_login(self):
        await self.approve()
        with patch("mac_session.login_locked", return_value=True):
            for flag, value in (("lan", None), ("direct_user", "owner"), ("tools_only", True)):
                with patch.object(self.host.args, flag, value, create=True):
                    self.assertFalse(await self.direct.change_login(self.pub, self.digest))
                    self.locked = True
                    self.assertIsNone(self.direct.login_key(self.pub))
                    self.locked = False
        self.assertTrue(await self.direct.change_login(self.pub, None))

    async def test_replacing_missing_discovery_record_requires_new_grant(self):
        await self.approve()
        self.direct.path(self.pub, self.direct.records[self.pub]).unlink()
        await self.direct.reconcile()
        self.assertTrue(await self.direct.grant(self.pub))
        self.assertIsNone(self.devices.login_key(self.pub))

    async def test_screen_login_never_enrolls_or_challenges_on_a_regular_socket(self):
        ws = Phone(self.key, self.bio)
        await self.host.serve_socket(ws, "/screen-login", trusted=True)
        self.assertEqual(ws.code, 1008)
        self.assertEqual(ws.sent, [])

    async def test_locked_discovery_only_for_approved_phone_and_only_login_hint(self):
        self.enterContext(patch("mac_session.sharing_enabled",return_value=True))
        self.enterContext(patch("mac_session.login_locked",return_value=True))
        other = encoded(new_key())
        self.devices.remember(other)
        self.assertTrue(await self.direct.grant(other))
        await self.approve()
        self.locked = True
        self.assertTrue(self.direct.phones[self.pub].available())
        self.assertFalse(self.direct.phones[self.pub].allowed())
        self.assertFalse(self.direct.phones[other].available())
        self.assertFalse(self.direct.profile(self.pub))
        ws = await self.register(direct=self.pub)
        self.assertEqual(ws.code, 4001)
        self.assertTrue(ws.sent[-1]["directLogin"])
        self.assertIsNone(self.host.session)
        for path in ("/control", "/files", "/codex-voice", "/codex-history","/codex-project","/desktop-status"):
            ws = Phone(self.key, self.bio)
            await self.host.serve_socket(ws, path, direct_pub=self.pub)
            self.assertEqual(ws.code,1008)
        with patch("mac_session.login_locked",return_value=False):
            self.assertFalse(self.direct.phones[self.pub].available())
        await self.admin("login-revoke "+self.fp)
        self.assertFalse(self.direct.phones[self.pub].available())

    async def locked_phone(self):
        await self.approve()
        self.enterContext(patch("mac_session.sharing_enabled",return_value=True))
        self.enterContext(patch("mac_session.login_locked",side_effect=lambda: self.locked))
        self.enterContext(patch("mac_session.display_layout",return_value=[]))
        self.locked = True
        self.host.check_lock(force=True)
        self.direct.active = self.direct.phones[self.pub]
        self.reader = asyncio.StreamReader()
        self.writer = SimpleNamespace(close=Mock(), write=Mock(),
                                      drain=AsyncMock(),wait_closed=AsyncMock())
        self.system = self.enterContext(patch("screen_login.asyncio.open_connection",
                                             new=AsyncMock(return_value=(self.reader,self.writer))))

    async def connect_login(self):
        ws = Phone(self.key,self.bio)
        ws.send_bytes = AsyncMock()
        ws.receive = ws.inputs.get
        task = asyncio.create_task(self.host.serve_socket(ws,"/screen-login",direct_pub=self.pub))
        async def cleanup():
            task.cancel()
            await asyncio.gather(task,return_exceptions=True)
        self.addAsyncCleanup(cleanup)
        async with asyncio.timeout(1):
            while len(ws.sent)<2 and not task.done():
                await asyncio.sleep(.005)
        self.assertEqual(ws.sent[-1]["type"], "unlockChallenge")
        return ws,task

    def proof(self, ws, key):
        nonce = ws.sent[-1]["nonce"]
        return dict(type="unlockProof",signature=sign(key,"MacPilot/login/v1|"+nonce))

    async def test_rejects_ordinary_key_replay_and_cancel_before_system_contact(self):
        await self.locked_phone()
        ws, task = await self.connect_login()
        replay = self.proof(ws,self.bio)
        ws.inputs.put_nowait(self.proof(ws,self.key))
        await asyncio.wait_for(task,1)
        self.assertEqual(ws.code,1008)
        for reply in (replay, {}, dict(type="cancel")):
            ws,task = await self.connect_login()
            ws.inputs.put_nowait(reply)
            await asyncio.wait_for(task,1)
            self.assertEqual(ws.code,1008)
        self.system.assert_not_called()

    async def exchange(self):
        await self.locked_phone()
        ws,task = await self.connect_login()
        ws.inputs.put_nowait(self.proof(ws, self.bio))
        await self.next_status(ws,task,1)
        self.system.assert_awaited_once_with("127.0.0.1",5900)
        return ws,task

    async def next_status(self,ws,task,seq):
        async with asyncio.timeout(2):
            while ws.sent[-1].get("sequence",0)<seq and not task.done():
                await asyncio.sleep(.005)
        if task.done():
            await task
        self.assertEqual(ws.sent[-1]["sequence"],seq)
        self.assertEqual(ws.sent[-1]["locked"], self.locked)
        self.queue(ws, "ack:"+str(seq))

    def queue(self,ws,data):
        from aiohttp import WSMsgType, WSMessage
        kind = WSMsgType.TEXT if isinstance(data, str) else WSMsgType.BINARY
        ws.inputs.put_nowait(WSMessage(kind,data,""))

    async def test_locked_screen_sharing_stops_forwarding_on_handoff_then_expires_on_relock(self):
        ws,task = await self.exchange()
        self.reader.feed_data(b"RFB 003.889\n")
        self.queue(ws,"next")
        async with asyncio.timeout(1):
            while not ws.send_bytes.await_count:
                await asyncio.sleep(.005)
        self.queue(ws,b"RFB 003.008\n")
        self.queue(ws,bytes([30]))
        async with asyncio.timeout(1):
            while self.writer.write.call_count<2:
                await asyncio.sleep(.005)
        self.locked = False
        await self.next_status(ws,task,2)
        self.assertFalse(self.writer.close.called)
        self.locked = True
        await asyncio.wait_for(task,2)
        self.writer.close.assert_called_once()
        self.assertIsNone(self.host.screen_login)
        self.assertEqual(ws.code, 4001)
        self.assertEqual(self.writer.write.call_count, 2)

    async def test_non_apple_authentication_rejected(self):
        ws,task = await self.exchange()
        self.queue(ws,b"RFB 003.008\n")
        self.queue(ws,bytes([1]))
        await asyncio.wait_for(task,1)
        self.writer.close.assert_called_once()
        self.writer.write.assert_called_once_with(b"RFB 003.008\n")

    async def test_hd_keepalive_loss_is_distinct_from_login_rejection(self):
        # Freeze only the login clock. The actual lock monitor and the loop still run.
        now = 100.
        self.enterContext(patch("screen_login.time", SimpleNamespace(monotonic=lambda: now)))
        ws, task = await self.exchange()
        self.locked = False
        async with asyncio.timeout(1):
            while not self.host.screen_login.handed_off:
                await asyncio.sleep(.01)
        now += .5
        await self.next_status(ws, task, 2)
        await asyncio.sleep(.05)
        now += 4.2
        await asyncio.wait({task}, timeout=.3)
        self.assertFalse(task.done())
        now += 1.
        await asyncio.wait_for(task, 1)
        self.assertEqual(ws.code, 4002)
        self.writer.close.assert_called_once()
        self.writer.write.assert_not_called()

    async def test_unlock_waits_for_the_native_notification_without_login_input(self):
        ws, task = await self.exchange()
        self.host.lock_signal = True
        self.locked = False  # WindowServer changes before Swift delivers screen-unlock.
        self.assertTrue(self.direct.active.available())
        self.queue(ws, b"RFB 003.008\n")
        await asyncio.sleep(.24)
        self.assertFalse(task.done())
        self.assertEqual(ws.sent[-1]["sequence"], 1)
        self.writer.write.assert_not_called()
        self.host.lock_signal = False
        await self.next_status(ws, task, 2)
        self.writer.close.assert_not_called()
        self.assertTrue(self.host.screen_login.handed_off)

    async def test_unconfirmed_unlock_never_enables_a_new_login_or_desktop(self):
        await self.locked_phone()
        self.host.lock_signal = True
        self.locked = False
        self.assertFalse(self.direct.active.available())
        ws = await self.register(direct=self.pub)
        self.assertEqual(ws.code, 1008)
        self.assertIsNone(self.host.session)
        self.system.assert_not_called()

    async def test_wake_is_explicit_rate_limited_and_disabled_after_handoff(self):
        ws, task = await self.exchange()
        wake = self.enterContext(patch("screen_login.asyncio.create_subprocess_exec"))
        wake.return_value.wait = AsyncMock(return_value=0)
        self.assertTrue(ws.sent[-1].get("wakeDisplay"))
        self.queue(ws, "wake-display")
        self.queue(ws, b"RFB 003.008\n\x1e")
        async with asyncio.timeout(1):
            while not self.writer.write.called:
                await asyncio.sleep(.005)
        wake.assert_not_called()
        self.queue(ws, "wake-display")
        self.queue(ws, "wake-display")
        async with asyncio.timeout(1):
            while not wake.await_count:
                await asyncio.sleep(.005)
        self.locked = False
        await self.next_status(ws, task, 2)
        self.queue(ws, "wake-display")
        await asyncio.sleep(.05)
        self.assertFalse(task.done())
        self.assertEqual(wake.await_count, 1)
        self.assertEqual(wake.await_args.args, ("/usr/bin/caffeinate", "-u", "-t", "5"))

    async def test_no_reuse_if_console_relocks_before_notification(self):
        ws, task = await self.exchange()
        self.host.lock_signal = True
        self.locked = False
        self.assertTrue(self.direct.active.available())
        self.locked = True
        self.queue(ws, b"RFB 003.008\n")
        await asyncio.wait_for(task, 1)
        self.writer.write.assert_not_called()
        self.writer.close.assert_called_once()

    async def test_revoke_ends_session_without_revoking_desktop(self):
        ws,task = await self.exchange()
        await self.admin("login-revoke "+self.fp)
        await asyncio.wait_for(task,1)
        self.writer.close.assert_called_once()
        self.assertEqual(ws.code, 1008)
        self.assertIn(self.pub,self.direct.granted())
        self.assertTrue(self.devices.known(self.pub))

    async def test_revocation_permanently_cancels_pending_proof(self):
        await self.locked_phone()
        ws, task = await self.connect_login()
        reply = self.proof(ws, self.bio)
        self.assertTrue(await self.direct.change_login(self.pub, None))
        # A subsequent approval cannot revive the in-flight attempt.
        self.devices.set_login(self.pub, self.digest)
        ws.inputs.put_nowait(reply)
        await asyncio.wait_for(task, 1)
        self.system.assert_not_called()
