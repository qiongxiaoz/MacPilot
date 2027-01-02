import asyncio
import struct
import unittest
from unittest.mock import patch

from mac.direct import Peer
from signaling.protocol import compact


class Direct(unittest.IsolatedAsyncioTestCase):
    def formal_peer(self):
        with patch("mac.direct.physical_addresses", return_value={"test.invalid"}):
            peer = Peer(None)
        self.addAsyncCleanup(peer.close)
        peer.formal = True
        return peer

    async def test_ordered_burst_after_retransmission_preserves_heartbeat_and_release(self):
        peer = self.formal_peer()
        # One late SCTP chunk can release many ordered messages in the same event-loop turn.
        burst = [struct.pack("!cIIIII", b"B", 1, 972, 1, seq, 1) + bytes(960)
                 for seq in range(33)]
        burst.insert(16, struct.pack("!cIIB", b"Q", 0, 1, 1))
        release = b'{"type":"up","press":1}'
        burst.append(struct.pack("!cII", b"T", 1, len(release)) + release)
        for message in burst:
            peer.control.emit("message", message)
        self.assertEqual(peer.messages.qsize(), len(burst))
        self.assertEqual([peer.messages.get_nowait() for _ in burst], burst)
        self.assertTrue(peer.messages.empty())

    async def test_sustained_overload_ends_stream_before_stale_inputs_can_run(self):
        peer = self.formal_peer()
        action = b'{"type":"pointer","action":"down","beacon":1}'
        frame = struct.pack("!cII", b"T", 1, len(action)) + action
        for _ in range(150):
            peer.control.emit("message", frame)
        self.assertIn(peer.control.readyState, ("closing", "closed"))
        self.assertIsNone(peer.messages.get_nowait())
        self.assertTrue(peer.messages.empty())

    async def test_short_bursts_do_not_raise_the_byte_budget_for_large_fragments(self):
        peer = self.formal_peer()
        chunk = struct.pack("!cII", b"B", 1, 12279) + bytes(12279)
        for _ in range(32):
            peer.control.emit("message", chunk)
        for _ in range(32):
            self.assertEqual(peer.messages.get_nowait(), chunk)
        for _ in range(32):
            peer.control.emit("message", chunk)
        self.assertEqual(peer.messages.qsize(), 32)
        peer.control.emit("message", chunk)
        self.assertEqual(peer.messages.qsize(), 1)
        self.assertIsNone(peer.messages.get_nowait())
        self.assertTrue(peer.messages.empty())

    async def test_long_upload_drains_bounded_queue_before_final_receipt(self):
        from types import SimpleNamespace
        from mac.measure import measure

        commands = asyncio.Queue()
        peer = SimpleNamespace(data=asyncio.Queue(2048), messages=asyncio.Queue(),
                               selected=lambda: None,
                               probe=SimpleNamespace(send=lambda _: None, bufferedAmount=0),
                               control=SimpleNamespace(send=commands.put_nowait))

        async def phone():
            self.assertEqual(await commands.get(), "end")
            await peer.messages.put("count 1")
            self.assertEqual(await commands.get(), "upload")
            for _ in range(3000):
                await peer.data.put(bytes(1000))
            await peer.messages.put("sent 3000")

        async with asyncio.timeout(4):
            report, _ = await asyncio.gather(measure(peer, 1, 1), phone())
        self.assertEqual(report["up_loss_pct"], 0)

    async def test_data_flows_without_server(self):
        a, b = Peer(None), Peer(None)
        try:
            offer = await a.offer()
            answer = await b.answer(offer)
            self.assertEqual(compact(answer, "answer"), answer)
            await a.accept(answer)
            left, right = await asyncio.gather(a.open(), b.open())
            self.assertEqual(left["protocol"], "udp")
            self.assertEqual(right["remote"], "host")
            a.probe.send("test")
            self.assertEqual(await asyncio.wait_for(b.data.get(), 2), "test")
            b.control.send("ok")
            self.assertEqual(await asyncio.wait_for(a.messages.get(), 2), "ok")
        finally:
            await asyncio.gather(a.close(), b.close())

    async def test_measures_delivery_not_queued_data(self):
        from mac.measure import measure
        a, b = Peer(None), Peer(None)
        try:
            await a.accept(await b.answer(await a.offer()))
            await asyncio.gather(a.open(), b.open())

            async def phone():
                count = 0
                while b.messages.empty():
                    try:
                        msg = await asyncio.wait_for(b.data.get(), .05)
                    except TimeoutError:
                        continue
                    if isinstance(msg, bytes):
                        count += 1
                    else:
                        b.probe.send(msg)
                self.assertEqual(await b.messages.get(), "end")
                b.control.send(f'count {count}')
                self.assertEqual(await b.messages.get(), "upload")
                for _ in range(8):
                    b.probe.send(bytes(1000))
                b.control.send("sent 10")
            result, _ = await asyncio.gather(measure(a, 1, 1), phone())
            self.assertGreater(result["down_mbps"], 0)
            self.assertEqual(result["up_loss_pct"], 20)
            self.assertTrue(result["samples"])
        finally:
            await asyncio.gather(a.close(), b.close())

    async def test_explicit_wifi_isolation_rejects_tunnel_interface(self):
        with self.assertRaises(ValueError):
            Peer(None, interface="utun0")

    async def test_distinguishes_no_common_public_family(self):
        from mac.lab import public_families
        from signaling.protocol import description
        v6 = description("answer", "test", "a"*24, ":".join(["AA"]*32),
                         ["1 1 udp 22 2606:4700:4700::1111 5050 typ host",
                          "2 1 udp 25 192.0.2.9 5050 typ srflx"])
        self.assertEqual(public_families(v6), {6})

    async def test_direct_quality_probe_uses_real_echoes(self):
        from mac.routes import sample
        a, b = Peer(None), Peer(None)
        try:
            await a.accept(await b.answer(await a.offer()))
            await asyncio.gather(a.open(), b.open())
            async def echo():
                for _ in range(5):
                    b.probe.send(await b.data.get())
            quality, _ = await asyncio.gather(sample(a), echo())
            self.assertGreater(quality.median, 0)
            self.assertEqual(quality.loss, 0)
        finally:
            await asyncio.gather(a.close(), b.close())

    async def test_load_drops_while_echoes_are_missing(self):
        from mac.measure import measure
        a, b = Peer(None), Peer(None)
        try:
            await a.accept(await b.answer(await a.offer()))
            await asyncio.gather(a.open(), b.open())

            async def drop_echoes():
                await b.messages.get()
                b.control.send("count 1")
                self.assertEqual(await b.messages.get(), "upload 2")
                b.probe.send(bytes(1000))
                b.control.send("sent 1")
            report, _ = await asyncio.gather(measure(a, 1, 4), drop_echoes())
            self.assertEqual(report["final_mbps"], 2)
        finally:
            await asyncio.gather(a.close(), b.close())
