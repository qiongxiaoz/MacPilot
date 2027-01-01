"""Formal direct sessions must pass the same authentication as LAN."""
import asyncio
import base64
import hashlib
import json
from pathlib import Path
import secrets
import struct
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import AsyncMock, patch

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

from relay import Host
from direct_host import DirectHost, DirectoryLink
from direct_stream import Multiplexer, FrameReader, encode
from mac.routes import Quality
from mac.trust import Device
from signaling.rendezvous import credentials, provision


class DirectTests(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.folder = Path(self.temp.name)
        self.key = ec.generate_private_key(ec.SECP256R1())
        self.pub = self.key.public_key().public_bytes(serialization.Encoding.X962,
                                                      serialization.PublicFormat.UncompressedPoint)
        self.host = Host("https://test", SimpleNamespace(state_dir=None), lambda: False)
        self.devices = self.host.auth.devices
        self.addCleanup(self.devices.db.close)
        self.devices.remember(self.pub)
        self.peer = SimpleNamespace(messages=asyncio.Queue(),
            control=SimpleNamespace(bufferedAmount=0,send=self.output))
        self.out = asyncio.Queue()
        self.mux = Multiplexer(self.host,self.pub,self.peer,Quality(20,5,0))

    def output(self, data):
        self.out.put_nowait(data)

    async def read(self):
        while True:
            msg = await asyncio.wait_for(self.out.get(), 1)
            if msg == "macpilot/1":
                self.peer.messages.put_nowait("macpilot-ready/1")
                continue
            key, stream, size = struct.unpack("!cII", msg[:9])
            if key == b"P":
                self.peer.messages.put_nowait(b"Q"+msg[1:])
                continue
            self.assertEqual(len(msg), 9+size)
            return key, msg[9:]

    async def start(self, kind="resume", path=b"/control", **extra):
        task = asyncio.create_task(self.mux.run())
        async def stop():
            task.cancel()
            await asyncio.gather(task,return_exceptions=True)
        self.addAsyncCleanup(stop)
        self.assertEqual(await asyncio.wait_for(self.out.get(),1),"macpilot/1")
        self.peer.messages.put_nowait("macpilot-ready/1")
        self.send(b"O",path)
        self.send(b"T",json.dumps(dict(type=kind,publicKey=base64.b64encode(self.pub).decode(),
                                       token=self.host.auth.token, **extra)).encode())
        return task

    def send(self, kind, data):
        for frame in encode(kind, 1, data):
            self.peer.messages.put_nowait(frame)

    async def test_enrollment_never_challenged(self):
        await self.start("enroll")
        self.assertEqual(await self.read(), (b"C",struct.pack("!H",1008)))
        self.assertTrue(self.host.auth.token)

    async def test_resume_bound_to_device_and_rechecked(self):
        self.mux.pub = b"other"
        await self.start()
        self.assertEqual((await self.read())[0], b"C")

    async def prove(self):
        challenge = json.loads((await self.read())[1])
        sig = self.key.sign(("DiveRelay/v1|"+challenge["nonce"]).encode(),ec.ECDSA(hashes.SHA256()))
        self.send(b"T", json.dumps(dict(type="proof",signature=base64.b64encode(sig).decode())).encode())
        self.assertEqual(json.loads((await self.read())[1]), {"type":"ready"})
        self.assertEqual(self.host.device,self.pub)

    async def test_direct_proof_same_tools_protocol_no_credentials(self):
        await self.start()
        await self.prove()
        self.send(b"C",struct.pack("!H",1000))

    async def test_formal_video_framing_and_cleanup_on_transport_loss(self):
        from media import Packet
        frames = asyncio.Queue()
        payload = b"synthetic" * 9000
        video = SimpleNamespace(frames=1, recv=frames.get, close=AsyncMock())
        self.host.args = SimpleNamespace(display=0, width=1920, mbps=12, audio="off")
        self.mux.quality = Quality(160, 30, 0)
        with patch("relay.Screen", return_value=video) as screen:
            task = await self.start(path=b"/stream")
            await self.prove()
            screen.assert_called_once_with(0, 960, 2)
            frames.put_nowait(Packet(payload, 1200, True))
            reader = FrameReader()
            async with asyncio.timeout(2):
                while True:
                    chunk = await self.out.get()
                    if chunk.startswith(b"P"):
                        self.peer.messages.put_nowait(b"Q" + chunk[1:])
                        continue
                    message = reader.feed(chunk)
                    if message and message[0] == b"B":
                        break
            self.assertEqual(message, (b"B", 1, struct.pack(">IIB",1,1200,1) + payload))
            self.send(b"T", b"ack:1")
            self.peer.messages.put_nowait(None)
            with self.assertRaises(ValueError):
                await task
            video.close.assert_awaited_once()
            self.assertIsNone(self.host.session)
            self.assertIsNone(self.host.device)

    async def test_direct_rejects_system_login(self):
        task = await self.start(path=b"/desktop-status")
        with self.assertRaises(ValueError):
            await task
        self.assertIsNone(self.host.session)

    async def test_direct_login_mux_requires_both_proofs_before_contacting_screen_sharing(self):
        self.host.args.lan = "auto"
        self.host.args.display = 1
        self.enterContext(patch("aiohttp.ClientSession.post", side_effect=ConnectionError))
        self.enterContext(patch("mac_session.sharing_enabled", return_value=True))
        self.enterContext(patch("mac_session.login_locked", return_value=True))
        self.enterContext(patch("mac_session.display_layout", return_value=[]))
        provision(self.folder/"directory.auth")
        direct = self.host.direct = DirectHost(self.host, lambda *a, **kw: None, self.folder)
        self.addAsyncCleanup(direct.stop)
        await direct.configure("https://example.test")
        self.assertTrue(await direct.grant(self.pub))
        bio = ec.generate_private_key(ec.SECP256R1())
        point = bio.public_key().public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)
        self.assertTrue(self.devices.offer_login_key(self.pub, point))
        self.assertTrue(await direct.change_login(self.pub, hashlib.sha256(point).hexdigest()))
        self.host.lock_signal = True
        direct.active = direct.phones[self.pub]
        writer = AsyncMock()
        writer.close = lambda: None
        connect = self.enterContext(patch("screen_login.asyncio.open_connection",
                                         return_value=(asyncio.StreamReader(), writer)))
        await self.start(path=b"/screen-login")
        for key, question, answer, context in (
                (self.key, "challenge", "proof", "DiveRelay/v1|"),
                (bio, "unlockChallenge", "unlockProof", "MacPilot/login/v1|")):
            msg = json.loads((await self.read())[1])
            self.assertEqual(msg["type"], question)
            connect.assert_not_called()
            sig = key.sign((context+msg["nonce"]).encode(), ec.ECDSA(hashes.SHA256()))
            self.send(b"T", json.dumps(dict(type=answer, signature=base64.b64encode(sig).decode())).encode())
        status = json.loads((await self.read())[1])
        self.assertTrue(status["locked"])
        self.assertEqual(status["sequence"], 1)
        connect.assert_awaited_once_with("127.0.0.1", 5900)
        self.send(b"T", b"ack:1")
        self.send(b"C", struct.pack("!H", 1000))

    async def mock_voice(self):
        async def run(call, folder):
            await call.link.ready(call.ws)
            call.live.set()
            await asyncio.Future()
        self.host.codex_enabled = True
        self.direct = DirectHost(self.host,lambda *a,**kw: None,self.folder)
        self.addAsyncCleanup(self.direct.stop)
        self.enterContext(patch("aiohttp.ClientSession.post",side_effect=ConnectionError))
        provision(self.folder/"directory.auth")
        await self.direct.configure("https://example.test")
        self.assertTrue(await self.direct.grant(self.pub))
        self.enterContext(patch("codex_voice.Conversation.run",run))
        self.enterContext(patch("codex_voice.Conversation.stop",new=AsyncMock()))
        self.enterContext(patch("voice_rtc.VoicePeer",return_value=SimpleNamespace(pc=SimpleNamespace(close=AsyncMock()))))
        return self.enterContext(patch("codex_voice.launch",new=AsyncMock()))

    async def voice(self, token):
        self.mux = Multiplexer(self.host,self.pub,self.peer,Quality(20,5,0),retain_voice=self.direct.retain_voice)
        task = await self.start(path=b"/codex-voice",voiceResume=token)
        challenge = json.loads((await self.read())[1])
        sig = self.key.sign(("DiveRelay/v1|"+challenge["nonce"]).encode(),ec.ECDSA(hashes.SHA256()))
        self.send(b"T", json.dumps(dict(type="proof",signature=base64.b64encode(sig).decode())).encode())
        kind,data = await self.read()
        return task, json.loads(data)["voiceResume"] if kind == b"T" else int.from_bytes(data,"big")

    async def lost_voice(self):
        task, token = await self.voice("new")
        call = self.host.codex_call
        await asyncio.wait_for(call.live.wait(),1)
        self.peer.messages.put_nowait(None)
        with self.assertRaises(ValueError):
            await asyncio.wait_for(task,1)
        async with asyncio.timeout(1):
            while not call.link.waiting:
                self.assertIs(self.host.codex_call,call)
                await asyncio.sleep(.01)
        return call,token

    async def test_direct_voice_retains_only_its_authenticated_call(self):
        launch = await self.mock_voice()
        call, token = await self.lost_voice()
        _, ready = await self.voice(token)
        self.assertEqual(ready,token)
        self.assertIs(self.host.codex_call,call)
        self.send(b"T",b'{"type":"hangup"}')
        await asyncio.wait_for(call.released.wait(),1)
        self.assertTrue(call.link.hung_up)
        self.assertIsNone(self.host.codex_call)
        launch.assert_awaited_once()

    async def test_direct_voice_disable_releases_retained_call(self):
        await self.mock_voice()
        call, _ = await self.lost_voice()
        await self.direct.stop()
        await asyncio.wait_for(call.released.wait(),1)
        self.assertIsNone(self.host.codex_call)

    async def test_direct_voice_revocation_releases_retained_call(self):
        await self.mock_voice()
        call, _ = await self.lost_voice()
        self.devices.revoke_all()
        await asyncio.wait_for(call.released.wait(),1)
        self.assertIsNone(self.host.codex_call)

    async def test_retained_voice_depends_only_on_its_original_grant(self):
        await self.mock_voice()
        other = secrets.token_bytes(65)
        self.devices.remember(other)
        self.assertTrue(await self.direct.grant(other))
        call, _ = await self.lost_voice()
        self.assertTrue(await self.direct.revoke(other))
        self.assertFalse(call.released.is_set())
        self.assertTrue(await self.direct.revoke(self.pub))
        self.assertTrue(await self.direct.grant(self.pub))
        await asyncio.wait_for(call.released.wait(),1)
        self.assertTrue(self.devices.known(self.pub))
        self.assertIsNone(self.host.codex_call)

    async def test_direct_voice_expired_reference_does_not_redial(self):
        launch = await self.mock_voice()
        with patch("voice_link.PhoneLink.GRACE",.08):
            call, token = await self.lost_voice()
            await asyncio.wait_for(call.released.wait(),1)
        _, code = await self.voice(token)
        self.assertEqual(code,4004)
        launch.assert_awaited_once()

    async def test_voice_ack_requires_negotiation_and_valid_audio_even_when_muted(self):
        from aiohttp import WSMessage, WSMsgType
        from voice_link import PhoneLink
        for enabled in (False, True):
            ws = SimpleNamespace(voice_resume="new",voice_ack=enabled,send_json=AsyncMock())
            silence = WSMessage(WSMsgType.BINARY,bytes(1920),"")
            ws.receive = AsyncMock(side_effect=[silence,silence,
                WSMessage(WSMsgType.TEXT,'{"type":"hangup"}',"")])
            call = SimpleNamespace(live=asyncio.Event(),media=asyncio.Event())
            call.live.set()
            link = PhoneLink(ws,None,None)
            await link.ready(ws)
            await link.microphone(call)
            messages = [item.args[0] for item in ws.send_json.await_args_list]
            self.assertEqual(messages[0].get("voiceAck",False),enabled)
            self.assertEqual(messages[1:],[{"type":"voiceAck"}] if enabled else [])

    async def test_direct_voice_grace_starts_at_disconnect_not_next_audio_read(self):
        from voice_link import CallError, PhoneLink
        socket = SimpleNamespace(closed=True, voice_resume="new")
        link = PhoneLink(socket,None,None)
        link.GRACE = .02
        await link.disconnect(socket)
        await asyncio.sleep(.04)
        with self.assertRaisesRegex(CallError,"closed"):
            await asyncio.wait_for(link.rejoin(SimpleNamespace(send_json=AsyncMock()),lambda:None),.1)

    async def test_direct_voice_drops_buffered_audio_preserves_hangup(self):
        from aiohttp import WSMsgType
        from direct_stream import DirectSocket
        ws = DirectSocket(self.mux,1,"/codex-project")
        ws.incoming(b"B",bytes(1920))
        ws.incoming(b"T",b'{"type":"requestUpgrade"}')
        ws.incoming(b"T",b'{"type":"hangup"}')
        ws.lose_voice()
        self.assertEqual(await ws.receive_json(), {"type":"hangup"})
        self.assertEqual((await ws.receive()).type, WSMsgType.CLOSED)
        self.assertEqual(ws.pending,0)

    async def test_direct_voice_recoverable_when_media_write_observes_loss_first(self):
        await self.mock_voice()
        task, _ = await self.voice("new")
        call = self.host.codex_call
        await asyncio.wait_for(call.live.wait(),1)
        self.peer.control.readyState = "closed"
        await call.link.send_bytes(b"old reply")
        self.assertTrue(call.link.waiting)
        self.assertFalse(call.link.finished)
        task.cancel()
        await asyncio.gather(task,return_exceptions=True)
        await self.direct.stop()
        await asyncio.wait_for(call.released.wait(),1)

    async def test_offline_profile_and_revocation(self):
        with patch.object(DirectoryLink, "wait_for_phone", new=AsyncMock(side_effect=ConnectionError)):
            provision(self.folder/"directory.auth")
            _, old_phone = credentials(self.folder/"directory.auth")
            key = secrets.token_bytes(32)
            Device(self.folder/(hashlib.sha256(self.pub).hexdigest()+".device"), old_phone).save(key)
            host = DirectHost(self.host,lambda *a,**kw: None,self.folder)
            self.addAsyncCleanup(host.stop)
            self.assertIsNone(host.profile(self.pub))
            await host.configure("https://example.test")
            profile = host.profile(self.pub)
            self.assertEqual(profile, f"device07|https://example.test|{old_phone}|{key.hex()}")
            other = secrets.token_bytes(65)
            self.devices.remember(other)
            self.assertEqual(host.profile(other), "")
            await host.stop()
            await host.configure("https://example.test")
            self.assertEqual(host.profile(self.pub), profile)
            await host.configure("")
            self.assertEqual(host.profile(self.pub), "")
            await host.configure("https://example.test")
            self.assertEqual(host.profile(self.pub), profile)
            self.devices.revoke(self.devices.fingerprint(self.pub))
            await host.reconcile()
            self.assertIsNone(host.profile(self.pub))
            self.assertEqual(host.profile(other), "")

    async def test_two_grants_survive_restart_without_sharing_tokens_or_keys(self):
        self.enterContext(patch("aiohttp.ClientSession.post", side_effect=ConnectionError))
        provision(self.folder/"directory.auth")
        mac, old_phone = credentials(self.folder/"directory.auth")
        key = secrets.token_bytes(32)
        Device(self.folder/(hashlib.sha256(self.pub).hexdigest()+".device"), old_phone).save(key)
        other = secrets.token_bytes(65)
        host = DirectHost(self.host,lambda *a,**kw: None,self.folder)
        self.addAsyncCleanup(host.stop)
        await host.configure("https://example.test")
        self.assertFalse(await host.grant(other))
        self.devices.remember(other)
        self.assertEqual(host.profile(other), "")
        self.assertTrue(await host.grant(other))
        self.assertEqual(host.granted(), {self.pub, other})
        self.assertEqual(host.remaining(), 7)
        old, new = host.profile(self.pub), host.profile(other)
        self.assertEqual(old, f"device07|https://example.test|{old_phone}|{key.hex()}")
        self.assertTrue(new.startswith("device07|https://example.test|"))
        self.assertNotIn(new.split("|")[2], (mac, old_phone))
        self.assertNotEqual(new.split("|")[3], key.hex())
        await host.stop()
        restored = DirectHost(self.host, lambda *a,**kw: None,self.folder)
        self.addAsyncCleanup(restored.stop)
        await restored.configure("https://example.test")
        self.assertEqual(restored.profile(self.pub),old)
        self.assertEqual(restored.profile(other),new)

    async def test_revocation_works_when_disabled_and_regrant_rotates_access(self):
        self.enterContext(patch("aiohttp.ClientSession.post", side_effect=ConnectionError))
        provision(self.folder/"directory.auth")
        other = secrets.token_bytes(65)
        self.devices.remember(other)
        host = DirectHost(self.host, lambda *a,**kw: None,self.folder)
        self.addAsyncCleanup(host.stop)
        await host.configure("https://example.test")
        for pub in (self.pub, other):
            self.assertTrue(await host.grant(pub))
        one, two = host.profile(self.pub), host.profile(other)
        await host.configure("")
        self.assertEqual(host.granted(), {self.pub, other})
        self.assertTrue(await host.revoke(other))
        self.assertTrue(self.devices.known(other))
        self.assertFalse(await host.grant(other))
        await host.configure("https://example.test")
        self.assertEqual(host.granted(), {self.pub})
        self.assertEqual(host.profile(self.pub), one)
        self.assertEqual(host.profile(other), "")
        self.assertTrue(await host.grant(other))
        new = host.profile(other)
        self.assertNotEqual(new.split("|")[2],two.split("|")[2])
        self.assertNotEqual(new.split("|")[3],two.split("|")[3])
        self.devices.revoke(self.devices.fingerprint(self.pub))
        await host.reconcile()
        self.assertEqual(host.granted(), {other})
        self.assertIsNone(host.profile(self.pub))
        self.assertEqual(host.profile(other),new)

    async def test_bad_record_does_not_disable_a_different_phone(self):
        self.enterContext(patch("aiohttp.ClientSession.post", side_effect=ConnectionError))
        provision(self.folder/"directory.auth")
        host = DirectHost(self.host, lambda *a,**kw: None,self.folder)
        self.addAsyncCleanup(host.stop)
        await host.configure("https://example.test")
        self.assertTrue(await host.grant(self.pub))
        saved = host.profile(self.pub)
        await host.stop()
        other = secrets.token_bytes(65)
        self.devices.remember(other)
        # Simulate a legacy record bound to a different directory.
        Device(self.folder/(hashlib.sha256(other).hexdigest()+".device"),
               secrets.token_hex(32)).save(secrets.token_bytes(32))
        await host.configure("https://example.test")
        self.assertEqual(host.profile(self.pub), saved)
        self.assertFalse(host.profile(other))
        self.assertTrue(await host.revoke(other))
        self.assertEqual(host.profile(self.pub), saved)

    async def test_grants_are_explicit_bounded_and_do_not_evict(self):
        self.enterContext(patch("aiohttp.ClientSession.post", side_effect=ConnectionError))
        provision(self.folder/"directory.auth")
        host = DirectHost(self.host,lambda *a,**kw: None,self.folder)
        self.addAsyncCleanup(host.stop)
        await host.configure("https://example.test")
        self.host.lock_signal = True
        self.assertFalse(await host.grant(self.pub))
        self.host.lock_signal = False
        phones = [secrets.token_bytes(65) for _ in range(8)]
        for pub in phones:
            self.devices.remember(pub)
            self.assertTrue(await host.grant(pub))
        self.assertEqual(host.remaining(),0)
        self.assertFalse(await host.grant(self.pub))
        self.assertEqual(host.granted(),set(phones))
        self.assertTrue(await host.revoke(phones[0]))
        self.assertTrue(await host.grant(self.pub))

    async def test_simultaneous_joins_reserve_one_transport_until_revocation(self):
        import aiohttp
        from aiohttp.test_utils import TestServer
        from mac.enrollment import seal
        from signaling.directory import authorization, service

        # Use the real directory and Android wire format on loopback. Only the
        # physical network / ICE step is replaced with a held-open transport.
        provision(self.folder/"directory.auth")
        server = TestServer(service(*credentials(self.folder/"directory.auth")))
        await server.start_server()
        self.addAsyncCleanup(server.close)
        session = aiohttp.ClientSession
        local = server.make_url("/")
        client = session(base_url=local)
        self.addAsyncCleanup(client.close)
        self.enterContext(patch("aiohttp.ClientSession",
                                lambda *,base_url,**kw:session(base_url=local,**kw)))
        self.enterContext(patch("direct_host.wifi_interface",return_value="test"))
        open_paths = asyncio.Queue()
        closed = asyncio.Event()

        async def transport(args):
            open_paths.put_nowait(args.live_id)
            try:
                await asyncio.Future()
            finally:
                closed.set()

        self.enterContext(patch("direct_host.attempt",transport))
        host = DirectHost(self.host,lambda *a,**kw: None,self.folder)
        self.addAsyncCleanup(host.stop)
        other = secrets.token_bytes(65)
        self.devices.remember(other)
        await host.configure("https://example.test")
        for pub in (self.pub, other):
            self.assertTrue(await host.grant(pub))

        async def discover(pub):
            _,_,token,key = host.profile(pub).split("|")
            while True:
                headers = {"Authorization": authorization(token, "discover", "")}
                async with client.post("/v2/discover", headers=headers, json={"id":""}) as reply:
                    if reply.status == 200:
                        rid = (await reply.json())["id"]
                        box = seal(bytes.fromhex(key), rid, "join", b"cellular")
                        return rid,box,authorization(token,"join",rid,box)
                await asyncio.sleep(.01)

        async def join(info):
            rid, box, auth = info
            async with client.post("/v2/join",headers={"Authorization":auth},
                                   json={"id":rid,"box":box}) as reply:
                self.assertEqual(reply.status,204)

        async with asyncio.timeout(4):
            first, second = await asyncio.gather(discover(self.pub), discover(other))
            await asyncio.gather(join(first), join(second))
            winner = await open_paths.get()
            with self.assertRaises(TimeoutError):
                await asyncio.wait_for(open_paths.get(),.2)
            active, waiting = (self.pub,other) if winner==first[0] else (other,self.pub)
            self.assertTrue(await host.revoke(active))
            self.assertTrue(closed.is_set())
            invite = await discover(waiting)
            await join(invite)
            self.assertEqual(await open_paths.get(),invite[0])

    def test_chunk_bounds(self):
        frames=list(encode(b"B",1,b"x"*130000))
        reader=FrameReader()
        for part in frames[:-1]:
            self.assertIsNone(reader.feed(part))
        self.assertEqual(reader.feed(frames[-1]), (b"B",1,b"x"*130000))
        for invalid in (b"",struct.pack("!cII", b"T",1,131073)+b"a",
                        struct.pack("!cII",b"O",1,1)+b"ab"):
            with self.assertRaises(ValueError):
                reader.feed(invalid)
        reader.feed(frames[0])
        with self.assertRaises(ValueError):
            reader.feed(b"T"+frames[1][1:])
