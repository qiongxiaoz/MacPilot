"""Lab 0.7 directory tests exercise only HTTP and synthetic credentials."""
import asyncio
import hmac
import secrets
import time

from aiohttp.test_utils import AioHTTPTestCase

from signaling import directory
from signaling.directory import authorization, service


class Endpoint(AioHTTPTestCase):
    wait = 0

    async def get_application(self):
        self.mac, self.phone = secrets.token_hex(32), secrets.token_hex(32)
        self.now = 0
        self.rid = secrets.token_hex(20)
        return service(self.mac, self.phone, wait=self.wait, clock=lambda: self.now)

    async def send(self, role, stage, box=None, *, rid=None, auth=None, channel=None):
        if rid is None:
            rid = "" if stage == "discover" else self.rid
        if auth is None:
            auth = authorization(role, stage, rid, box)
        msg = {"id": rid}
        if box is not None:
            msg["box"] = box
        headers = {"Authorization": auth}
        if channel is not None:
            headers["X-MacPilot-Channel"] = channel
        return await self.client.post("/v2/" + stage, json=msg, headers=headers)


class Directory(Endpoint):
    async def test_another_phone_cannot_spend_a_nonce_on_my_behalf(self):
        channel, box = secrets.token_hex(32), secrets.token_hex(33)
        mac, phone = directory.channel_tokens(self.mac, channel)
        self.assertEqual((await self.send(mac, "presence", box, channel=channel)).status, 204)
        stamp, nonce = int(time.time()), secrets.token_hex(16)
        message = f"lab07:discover:::{stamp}:{nonce}".encode("ascii")
        for token, expected in ((self.phone, 204), (phone, 200)):
            digest = hmac.digest(bytes.fromhex(token), message, "sha256").hex()
            auth = f"Lab07 {stamp}:{nonce}:{digest}"
            self.assertEqual((await self.send(token, "discover", auth=auth)).status, expected)
            self.assertEqual((await self.send(token, "discover", auth=auth)).status, 403)

    async def test_channel_limit_counts_active_mac_leases_only(self):
        box = secrets.token_hex(33)
        channels = [secrets.token_hex(32) for _ in range(9)]
        for channel in channels:
            mac, phone = directory.channel_tokens(self.mac, channel)
            self.assertEqual((await self.send(mac, "wait/join", channel=channel)).status, 409)
            self.assertEqual((await self.send(phone, "discover")).status, 403)
        for channel in channels[:-1]:
            mac, _ = directory.channel_tokens(self.mac, channel)
            self.assertEqual((await self.send(mac, "presence", box, channel=channel)).status, 204)
        mac, _ = directory.channel_tokens(self.mac, channels[-1])
        self.assertEqual((await self.send(mac, "presence", box, channel=channels[-1])).status, 429)
        self.assertEqual((await self.send(self.mac, "presence", box)).status, 204)
        self.assertEqual((await self.send(self.phone, "discover")).status, 200)
        self.now += 21
        self.assertEqual((await self.send(mac, "presence", box, channel=channels[-1])).status, 204)

    async def test_channel_header_cannot_change_the_authenticated_role_or_destination(self):
        box, channel, other = secrets.token_hex(33), secrets.token_hex(32), secrets.token_hex(32)
        mac, phone = directory.channel_tokens(self.mac, channel)
        for token, destination in ((mac, None), (mac, other), (phone, channel),
                                   (self.mac, channel), (self.mac, ""), (self.mac, "bad")):
            self.assertEqual((await self.send(token, "presence", box, channel=destination)).status, 403)
        headers = [("Authorization", authorization(mac, "presence", self.rid, box)),
                   ("X-MacPilot-Channel", channel), ("X-MacPilot-Channel", other)]
        invalid = await self.client.post("/v2/presence", json={"id": self.rid, "box": box}, headers=headers)
        self.assertEqual(invalid.status, 403)
        self.assertEqual((await self.send(phone, "discover")).status, 403)
        self.assertEqual((await self.send(self.phone, "discover")).status, 204)
        self.assertEqual((await self.send(mac, "presence", box, channel=channel)).status, 204)
        for token in (self.phone, phone, mac):
            self.assertEqual((await self.send(token, "discover", channel=channel)).status, 403)
        self.assertEqual((await self.send(phone, "offline", channel=channel)).status, 403)
        self.assertEqual((await self.send(phone, "discover")).status, 200)

    async def test_additional_channels_expire_without_reopening_old_invitations(self):
        box, channel = secrets.token_hex(33), secrets.token_hex(32)
        mac, phone = directory.channel_tokens(self.mac, channel)
        auth = authorization(mac, "presence", self.rid, box)
        self.assertEqual((await self.send(mac, "presence", box, auth=auth, channel=channel)).status, 204)
        self.now += 21
        self.assertEqual((await self.send(phone, "discover")).status, 403)
        self.assertEqual((await self.send(mac, "presence", box, auth=auth, channel=channel)).status, 403)
        self.assertEqual((await self.send(mac, "presence", box, channel=channel)).status, 409)
        self.rid = secrets.token_hex(20)
        self.assertEqual((await self.send(mac, "presence", box, channel=channel)).status, 204)
        self.assertEqual((await self.send(mac, "offline", channel=channel)).status, 204)
        self.assertEqual((await self.send(phone, "discover")).status, 403)
        self.assertEqual((await self.send(mac, "presence", box, channel=channel)).status, 409)

    async def test_old_and_new_phones_use_unchanged_requests_in_isolated_rooms(self):
        channel = secrets.token_hex(32)
        mac, phone = directory.channel_tokens(self.mac, channel)
        first, second = secrets.token_hex(33), secrets.token_hex(33)
        # Even identical request IDs must not share a lease or an offer.
        self.assertEqual((await self.send(self.mac, "presence", first)).status, 204)
        self.assertEqual((await self.send(mac, "presence", second, channel=channel)).status, 204)
        for token, box in ((self.phone, first), (phone, second)):
            reply = await self.send(token, "discover")
            self.assertEqual(await reply.json(), {"id": self.rid, "box": box})
        join, offer = secrets.token_hex(36), secrets.token_hex(80)
        self.assertEqual((await self.send(phone, "join", join)).status, 204)
        self.assertEqual((await self.send(self.mac, "wait/join")).status, 204)
        self.assertEqual((await self.send(mac, "offer", offer, channel=channel)).status, 204)
        self.assertEqual((await self.send(self.phone, "wait/offer")).status, 204)
        self.assertEqual((await (await self.send(phone, "wait/offer")).json())["box"], offer)
        self.assertEqual((await self.send(self.mac, "offline")).status, 204)
        self.assertEqual((await self.send(phone, "answer", secrets.token_hex(80))).status, 204)

    async def test_signed_presence_and_discovery_are_role_bound(self):
        box = secrets.token_hex(33)
        self.assertEqual((await self.send(self.phone, "discover")).status, 204)
        self.assertEqual((await self.send(self.phone, "presence", box)).status, 403)
        self.assertEqual((await self.send(self.mac, "presence", box, auth="")).status, 403)
        stamp, nonce = int(time.time()), secrets.token_hex(16)
        message = f"lab07:presence:{self.rid}:{box}:{stamp}:{nonce}".encode("ascii")
        digest = hmac.digest(bytes.fromhex(self.mac), message, "sha256").hex()
        auth = f"Lab07 {stamp}:{nonce}:{digest}"
        self.assertEqual((await self.send(self.mac, "presence", box, auth=auth)).status, 204)
        self.assertEqual((await self.send(self.mac, "discover")).status, 403)
        reply = await self.send(self.phone, "discover")
        self.assertEqual(reply.headers["Cache-Control"], "no-store")
        self.assertEqual(await reply.json(), {"id": self.rid, "box": box})

    async def test_replay_expired_and_tampered_requests_are_rejected(self):
        box = secrets.token_hex(33)
        stamp, nonce = int(time.time()) - 125, secrets.token_hex(16)
        data = f"lab07:presence:{self.rid}:{box}:{stamp}:{nonce}".encode("ascii")
        digest = hmac.digest(bytes.fromhex(self.mac), data, "sha256").hex()
        bad = (f"Lab07 {stamp}:{nonce}:{digest}",
               authorization(self.mac, "presence", self.rid, secrets.token_hex(33)),
               authorization(self.mac, "presence", secrets.token_hex(20), box),
               authorization(self.mac, "offer", self.rid, box))
        for auth in bad:
            self.assertEqual((await self.send(self.mac, "presence", box, auth=auth)).status, 403)
        auth = authorization(self.mac, "presence", self.rid, box)
        self.assertEqual((await self.send(self.mac, "presence", box, auth=auth)).status, 204)
        self.assertEqual((await self.send(self.mac, "presence", box, auth=auth)).status, 403)
        self.assertEqual((await self.send(self.mac, "presence", box)).status, 204)

    async def test_only_single_unambiguous_signaling_documents_are_accepted(self):
        for op in ("relay", "media", "turn", "file", "audio"):
            self.assertEqual((await self.send(self.phone, op, "ab"*100)).status, 404)
        self.assertEqual((await self.client.get("/v2/discover")).status, 405)
        self.assertEqual((await self.client.post("/v1/join")).status, 404)
        for stage, box in (("presence", "z"*66), ("join", "00"*34),
                           ("answer", "ab"*49181), ("offer", "ab"*63)):
            self.assertEqual((await self.send(self.mac, stage, box)).status, 400)
        auth = authorization(self.phone, "discover", "")
        for body in ('{"id":"", "media":"ab"}', '{"id":"ignored", "id":""}'):
            result = await self.client.post("/v2/discover", data=body, headers={
                "Content-Type":"application/json", "Authorization": auth})
            self.assertEqual(result.status, 400)
        self.assertEqual((await self.send(self.phone, "discover", auth=auth)).status, 204)

    async def test_lease_renewal_expiry_replacement_and_offline(self):
        box, changed = secrets.token_hex(33), secrets.token_hex(33)
        self.assertEqual((await self.send(self.mac, "presence", box)).status, 204)
        self.now += 19
        self.assertEqual((await self.send(self.mac, "presence", changed)).status, 409)
        self.assertEqual((await self.send(self.mac, "presence", box)).status, 204)
        self.now += 18
        self.assertEqual((await self.send(self.phone, "discover")).status, 200)
        self.now += 3
        self.assertEqual((await self.send(self.phone, "discover")).status, 204)
        self.assertEqual((await self.send(self.mac, "presence", box)).status, 409)
        previous = self.rid
        self.rid = secrets.token_hex(20)
        self.assertEqual((await self.send(self.mac, "presence", box)).status, 204)
        self.assertEqual((await self.send(self.mac, "offline", rid=previous)).status, 409)
        self.assertEqual((await self.send(self.phone, "discover")).status, 200)
        previous = self.rid
        self.rid = secrets.token_hex(20)
        self.assertEqual((await self.send(self.mac, "presence", changed)).status, 204)
        self.assertEqual((await self.send(self.mac, "presence", box, rid=previous)).status, 409)
        self.assertEqual((await self.send(self.phone, "offline")).status, 403)
        self.assertEqual((await self.send(self.mac, "offline")).status, 204)
        self.assertEqual((await self.send(self.mac, "offline")).status, 204)
        self.assertEqual((await self.send(self.phone, "discover")).status, 204)

    async def test_more_than_four_ordered_rounds_with_no_lease_extension_after_join(self):
        for i, size in enumerate((430, 64, 72, 438, 64, 72)):
            self.rid = secrets.token_hex(20)
            present = secrets.token_hex(215 if size > 72 else 33)
            self.assertEqual((await self.send(self.mac, "presence", present)).status, 204)
            self.assertEqual((await self.send(self.mac, "wait/join")).status, 204)
            self.assertEqual((await self.send(self.mac, "offer", secrets.token_hex(100))).status, 409)
            for stage, sender, recipient, data in (
                    ("join", self.phone, self.mac, secrets.token_hex(size // 2)),
                    ("offer", self.mac, self.phone, secrets.token_hex(100)),
                    ("answer", self.phone, self.mac, secrets.token_hex(100))):
                self.assertEqual((await self.send(recipient, stage, data)).status, 403)
                for _ in range(2):
                    self.assertEqual((await self.send(sender, stage, data)).status, 204)
                self.assertEqual((await self.send(sender, stage, secrets.token_hex(len(data)//2))).status, 409)
                self.assertEqual((await self.send(self.phone, "discover")).status, 204)
                reply = await self.send(recipient, "wait/" + stage)
                self.assertEqual(await reply.json(), {"id": self.rid, "box": data})
            if i == 0:
                self.now += 44
                self.assertEqual((await self.send(self.mac, "wait/answer")).status, 200)
                self.assertEqual((await self.send(self.mac, "presence", present)).status, 204)
                self.now += 2
                self.assertEqual((await self.send(self.mac, "wait/answer")).status, 409)


class Polling(Endpoint):
    wait = 6

    async def test_wait_notified_on_write_and_cancelled_on_replacement(self):
        async with asyncio.timeout(2):
            box = secrets.token_hex(33)
            self.assertEqual((await self.send(self.mac, "presence", box)).status, 204)
            pending = asyncio.create_task(self.send(self.mac, "wait/join"))
            await asyncio.sleep(.05)
            self.assertFalse(pending.done())
            self.assertEqual((await self.send(self.mac, "wait/join")).status, 429)
            data = secrets.token_hex(32)
            self.assertEqual((await self.send(self.phone, "join", data)).status, 204)
            self.assertEqual(await (await pending).json(), {"id": self.rid, "box": data})
            pending = asyncio.create_task(self.send(self.phone, "wait/offer"))
            await asyncio.sleep(.05)
            self.assertFalse(pending.done())
            other = secrets.token_hex(20)
            self.assertEqual((await self.send(self.mac, "presence", box, rid=other)).status, 204)
            self.assertEqual((await pending).status, 409)
