import secrets
import unittest
from aiohttp.test_utils import AioHTTPTestCase

from signaling.rendezvous import service


class Rendezvous(AioHTTPTestCase):
    async def get_application(self):
        self.mac, self.phone = secrets.token_hex(32), secrets.token_hex(32)
        self.now = 0
        return service(self.mac, self.phone, clock=lambda: self.now, wait=0)

    async def send(self, op, token, rid="", data=None):
        msg = {"id": rid}
        if data is not None:
            msg["box"] = data
        return await self.client.post("/v1/" + op, headers={"Authorization": "Bearer " + token},
                                      json=msg)

    async def test_only_the_paired_opposite_role_can_fetch_each_step(self):
        rid = secrets.token_hex(20)
        join = secrets.token_hex(32)
        for bad in (self.mac, "unknown"):
            self.assertEqual((await self.send("join", bad, rid, join)).status, 403)
        self.assertEqual((await self.send("join", self.phone, rid, join)).status, 204)
        self.assertEqual((await self.send("wait/join", self.phone)).status, 403)
        self.assertEqual(await (await self.send("wait/join", self.mac)).json(),
                         {"id": rid, "box": join})
        for stage, sender, recipient in (("offer", self.mac, self.phone),
                                         ("answer", self.phone, self.mac)):
            box = secrets.token_hex(180)
            self.assertEqual((await self.send(stage, sender, rid, box)).status, 204)
            got = await self.send("wait/" + stage, recipient, rid)
            self.assertEqual(await got.json(), {"id": rid, "box": box})
            self.assertEqual(got.headers["Cache-Control"], "no-store")

    async def test_rounds_are_short_lived_ordered_and_cannot_be_replayed(self):
        rid, join = secrets.token_hex(20), secrets.token_hex(36)
        box = secrets.token_hex(120)
        self.assertEqual((await self.send("join", self.phone, rid, "audio")).status, 400)
        self.assertEqual((await self.send("offer", self.mac, rid, box)).status, 409)
        self.assertEqual((await self.send("join", self.phone, rid, join)).status, 204)
        self.assertEqual((await self.send("answer", self.phone, rid, box)).status, 409)
        self.assertEqual((await self.send("offer", self.mac, rid, box)).status, 204)
        self.assertEqual((await self.send("offer", self.mac, rid, box+"ab")).status, 409)
        self.now += 46
        self.assertEqual((await self.send("wait/offer", self.phone, rid)).status, 204)
        self.assertEqual((await self.send("join", self.phone, rid, join)).status, 409)
        other = secrets.token_hex(20)
        self.assertEqual((await self.send("join", self.phone, other, join)).status, 204)
        self.assertEqual((await self.send("answer", self.phone, rid, box)).status, 409)
        self.assertEqual((await self.send("wait/join", self.mac, other)).status, 204)


class Remembered(AioHTTPTestCase):
    async def get_application(self):
        from signaling.directory import service
        self.mac, self.phone = secrets.token_hex(32), secrets.token_hex(32)
        return service(self.mac, self.phone, wait=.1)

    async def mobile(self, stage, rid="", box=None, *, phone=None):
        from signaling.directory import authorization
        auth = authorization(self.phone if phone is None else phone, stage, rid, box)
        body = {"id": rid}
        if box:
            body["box"] = box
        return await self.client.post("/v2/" + stage, headers={"Authorization": auth}, json=body)

    async def test_additional_phone_joins_without_changing_its_wire_format(self):
        import asyncio
        from mac.online import Link, seal, unseal
        from signaling.directory import channel_tokens

        channel, key = secrets.token_hex(32), secrets.token_bytes(32)
        mac, phone = channel_tokens(self.mac, channel)
        link = Link(self.client, mac, key, channel=channel)
        waiting = asyncio.create_task(link.wait_for_phone(2))
        self.addCleanup(waiting.cancel)
        async with asyncio.timeout(2):
            while (reply := await self.mobile("discover", phone=phone)).status != 200:
                if waiting.done():
                    waiting.result()
                await asyncio.sleep(.02)
            self.assertEqual((await self.mobile("discover")).status, 204)
            online = await reply.json()
            rid = online["id"]
            self.assertEqual(unseal(key, rid, "presence", online["box"]), b"ready")
            join = seal(key, rid, "join", b"cellular")
            self.assertEqual((await self.mobile("join", rid, join, phone=phone)).status, 204)
            self.assertEqual(await waiting, (rid, "cellular"))
            await link.offline()
            self.assertNotEqual((await self.mobile("discover", phone=phone)).status, 200)

    async def test_fresh_encrypted_negotiation_and_reconnect_without_usb(self):
        import asyncio
        import json
        from mac.online import Link, seal, unseal
        from signaling.batch import pack
        from mac.lab import signal
        from types import SimpleNamespace
        from unittest.mock import patch
        from cryptography.exceptions import InvalidTag

        key = secrets.token_bytes(32)
        link = Link(self.client, self.mac, key)
        args = SimpleNamespace(live=True, stun=[], seconds=4, mbps=4, online=link)
        for network in ("wifi", "cellular"):
            waiting = asyncio.create_task(link.wait_for_phone(2))
            self.addCleanup(waiting.cancel)
            async with asyncio.timeout(1):
                while (result := await self.mobile("discover")).status == 204:
                    await asyncio.sleep(.02)
            online = await result.json()
            rid = online["id"]
            self.assertEqual(unseal(key, rid, "presence", online["box"]), b"ready")
            join = seal(key, rid, "join", network.encode())
            self.assertEqual((await self.mobile("join", rid, join)).status, 204)
            args.live_id, actual = await waiting
            self.assertEqual((args.live_id, actual), (rid, network))

            async def mobile():
                while True:
                    response = await self.mobile("wait/offer", rid)
                    if response.status == 200:
                        break
                    await asyncio.sleep(.02)
                box = (await response.json())["box"]
                for bad, stage in ((secrets.token_hex(20), "offer"), (rid, "answer")):
                    with self.assertRaises(InvalidTag):
                        unseal(key, bad, stage, box)
                with self.assertRaises(InvalidTag):
                    unseal(secrets.token_bytes(32), rid, "offer", box)
                config = json.loads(unseal(key, rid, "offer", box))
                self.assertEqual(json.loads(config["payload"])["live"], rid)
                body = pack(bytes.fromhex(config["key"]), {}, "disabled", network)
                response = await self.mobile("answer", rid, seal(key, rid, "answer", body.encode()))
                self.assertEqual(response.status, 204)

            with patch("mac.lab.adb", side_effect=AssertionError("USB")):
                async with asyncio.timeout(4):
                    result, _ = await asyncio.gather(
                        signal({}, args, None, [], "off", None, "off"), mobile())
            self.assertEqual(result["network"], network)
            self.assertEqual((await self.mobile("discover")).status, 204)

    async def test_return_to_standby_then_revoke_while_connected(self):
        import asyncio
        import tempfile
        from pathlib import Path
        from types import SimpleNamespace
        from mac.live import EndSession
        from mac.online import serve, seal
        from mac.trust import Device
        key = secrets.token_bytes(32)
        joined, released = asyncio.Queue(), asyncio.Event()

        async def attempt(args):
            joined.put_nowait(args.live_id)
            if len(rounds) == 1:
                raise EndSession()
            try:
                await asyncio.Event().wait()
            finally:
                released.set()

        args = SimpleNamespace(signal="https://host.example")
        rounds = []
        with tempfile.TemporaryDirectory() as folder:
            device = Device(Path(folder)/"paired.device", self.phone)
            device.save(key)
            host = asyncio.create_task(serve(args, attempt, self.client, self.mac, self.phone,
                                              device, locked=lambda: False))
            try:
                async with asyncio.timeout(5):
                    for i in range(2):
                        while (status := await self.mobile("discover")).status == 204:
                            if host.done():
                                host.result()
                                self.fail("host exited instead of waiting")
                            await asyncio.sleep(.05)
                        rid = (await status.json())["id"]
                        self.assertNotIn(rid, rounds)
                        rounds.append(rid)
                        box = seal(key, rid, "join", b"cellular")
                        self.assertEqual((await self.mobile("join", rid, box)).status, 204)
                        self.assertEqual(await joined.get(), rid)
                    device.forget()
                    await host
                    self.assertTrue(released.is_set())
                    self.assertEqual((await self.mobile("discover")).status, 204)
            finally:
                host.cancel()
                await asyncio.gather(host, return_exceptions=True)

    async def test_qr_contains_no_host_access_and_only_an_https_origin(self):
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from signaling.rendezvous import provision, credentials
        from mac.online import invitation
        with TemporaryDirectory() as tmp:
            path = Path(tmp) / "lab.auth"
            provision(path)
            with self.assertRaises(FileExistsError):
                provision(path)
            mac, phone = credentials(path)
            self.assertNotEqual(mac, phone)
            key = secrets.token_bytes(32)
            qr = invitation("https://signal.example.org", phone, key)
            self.assertEqual(qr.split("|"), ["lab07", "https://signal.example.org", phone, key.hex()])
            for address in ("http://site.example", "https://name@host.example", "https://host.org/?x",
                            "https://host.org:invalid", "https://host.org/other", "https://127.0.0.1"):
                with self.assertRaises(ValueError):
                    invitation(address, phone, key)
            path.chmod(0o644)
            with self.assertRaises(PermissionError):
                credentials(path)

    async def test_public_desktop_never_reads_adb_even_when_no_direct_paths_exist(self):
        from mac.lab import attempt
        from types import SimpleNamespace
        from unittest.mock import patch
        class NoDirect:
            def confirm(self):
                pass

            async def exchange(self, rid, config):
                import json
                from signaling.batch import pack
                data = json.loads(config)
                self.offers = json.loads(data["payload"])["offers"]
                return pack(bytes.fromhex(data["key"]), {}, "disabled", "cellular").encode()

        args = SimpleNamespace(online=NoDirect(), live=True, live_id=secrets.token_hex(20),
                               network="cellular", routed_wifi=False, interface=None, tcp_so=False,
                               stun=[], tcp=False, public_tcp=False, seconds=1, mbps=1)
        with patch("mac.lab.adb", side_effect=AssertionError("USB")), \
                patch("mac.lab.physical_addresses", return_value={"192.168.1.2"}):
            with self.assertRaises(ConnectionError):
                await attempt(args)
            self.assertEqual(args.online.offers, {})


class Interoperability(unittest.TestCase):
    def test_android_and_mac_can_open_each_others_envelopes(self):
        import shutil
        import subprocess
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from mac.online import invitation, seal, unseal
        if not shutil.which("javac") or not shutil.which("java"):
            self.skipTest("requires a JDK")
        root = Path(__file__).resolve().parents[1]
        rid, key = secrets.token_hex(20), secrets.token_bytes(32)
        qr = invitation("https://host.example", secrets.token_hex(32), key)
        data = "\n".join([qr, rid, seal(key, rid, "offer", b"probe")]) + "\n"
        with TemporaryDirectory() as out:
            subprocess.run(["javac", "-d", out, "-sourcepath", "android/src/main/java",
                            "tests/PairingTest.java"], check=True, cwd=root, timeout=20)
            answer = subprocess.check_output(["java", "-cp", out, "lab.macpilot.PairingTest",
                                              "interop"], text=True, input=data, timeout=15)
            self.assertEqual(unseal(key, rid, "answer", answer.strip()), b"accepted")
