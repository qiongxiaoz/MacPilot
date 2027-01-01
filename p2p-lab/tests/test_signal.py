import secrets
import unittest
from aiohttp.test_utils import AioHTTPTestCase

from signaling.service import exchange, proof


class Signal(AioHTTPTestCase):
    async def get_application(self):
        self.key = secrets.token_bytes(32)
        self.offer = "test offer"
        self.app, self.answer = exchange(self.key, self.offer)
        return self.app

    async def test_unpaired_cannot_collect_offer(self):
        bad = await self.client.get("/offer", headers={"Authorization": "wrong"})
        self.assertEqual(bad.status, 403)
        ok = await self.client.get("/offer", headers={"Authorization": proof(self.key, "get")})
        self.assertEqual(await ok.text(), self.offer)

    async def test_only_single_signed_data_channel_answer(self):
        async def post(body):
            return await self.client.post("/answer", data=body, headers={
                "Authorization": proof(self.key, "answer:" + body)})
        from signaling.protocol import description
        sdp = description("answer", "test", "a" * 24, ":".join(["AA"] * 32),
                          ["1 1 udp 123456 192.0.2.1 5050 typ host"])
        for data in ["audio", sdp.replace("typ host", "typ relay"), sdp + "a=payload:foo\r\n"]:
            self.assertEqual((await post(data)).status, 400)
        self.assertEqual((await post(sdp)).status, 204)
        self.assertEqual(await self.answer, sdp)
        self.assertEqual((await post(sdp)).status, 409)

    async def test_turn_cannot_be_configured(self):
        from mac.direct import Peer
        with self.assertRaises(ValueError):
            Peer("turn:relay.example:3478")

    async def test_rejects_vpn_and_loopback(self):
        from signaling.protocol import description
        for addr in ("100.64.0.10", "fd7a:115c:a1e0::1", "127.0.0.1", "::1"):
            with self.assertRaises(ValueError):
                description("answer", "test", "x"*24, ":".join(["BB"]*32),
                            [f"1 1 udp 100 {addr} 5000 typ host"])

    async def test_usb_file_authenticates_before_accepting_any_sdp(self):
        from signaling.service import parse_reply
        with self.assertRaises(PermissionError):
            parse_reply(self.key, '{"answer":"hello","proof":"wrong"}')
        with self.assertRaises(ValueError):
            parse_reply(self.key, '{"payload":"audio"}')
