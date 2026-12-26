"""Exercise the negotiated WebRTC receiver with synthetic loss, no account or mic."""
import asyncio
from fractions import Fraction
import math
import struct
import sys
from unittest import skipUnless
from unittest import IsolatedAsyncioTestCase

from aiortc import RTCConfiguration, RTCPeerConnection, RTCSessionDescription
from aiortc.codecs.base import EncoderConfig
from aiortc.codecs.opus import OpusEncoder
from aiortc.rtp import RtpPacket
from av import AudioFrame

from voice_rtc import VoicePeer


@skipUnless(sys.platform == "darwin", "the bundled Opus decoder is a macOS dylib")
class ReplyLossTest(IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.peer = VoicePeer()
        self.addAsyncCleanup(self.peer.pc.close)
        remote = RTCPeerConnection(RTCConfiguration(iceServers=[]))
        self.addAsyncCleanup(remote.close)
        remote.addTransceiver("audio")
        self.offer = await self.peer.offer()
        await remote.setRemoteDescription(RTCSessionDescription(self.offer, "offer"))
        await remote.setLocalDescription(await remote.createAnswer())
        await self.peer.answer(remote.localDescription.sdp)
        await asyncio.wait_for(self.peer.connect(), 3)
        self.rx = self.peer.pc.getReceivers()[0]
        self.sizes = []
        self.levels = []
        self.sender = asyncio.create_task(self.peer.playback(self))

    async def asyncTearDown(self):
        self.sender.cancel()
        try:
            await self.sender
        except asyncio.CancelledError:
            pass

    async def send_bytes(self, data):
        self.assertEqual(data[:5], struct.pack(">IB", 24000, 1))
        self.sizes.append((len(data) - 5) // 2)
        self.levels.append(max(abs(v) for v, in struct.iter_unpack("<h", data[5:])))

    async def deliver(self, index, timestamp=None, payload=b"\xf8\xff\xfe", padding=0):
        # Cross both sequence and timestamp wraparound in the same stream.
        ts = index * 960 if timestamp is None else timestamp
        packet = RtpPacket(sequence_number=(65520 + index) % 65536,
                           timestamp=(2**32 - 9600 + ts) % 2**32,
                           payload_type=96, ssrc=42, payload=payload)
        packet.padding_size = padding
        await self.rx._handle_rtp_packet(packet, arrival_time_ms=index * 20)
        if index % 10 == 0:
            await asyncio.sleep(.004)

    async def test_regular_loss_keeps_audio_timeline(self):
        for i in range(600):
            if i % 10 != 5:
                await self.deliver(i)
        await asyncio.sleep(.15)
        self.assertEqual(sum(self.sizes), 600 * 480)
        self.assertIn("useinbandfec=1", self.offer)

    async def test_duplicates_reordering_and_consecutive_loss(self):
        for index in [0, 2, 1, 1, 3, 6, 7, 8, 5, 9]:
            await self.deliver(index)
        await asyncio.sleep(.05)
        self.assertEqual(sum(self.sizes), 10 * 480)

    async def test_last_packets_released_when_sender_goes_quiet(self):
        for index in [0, 2, 3]:
            await self.deliver(index)
        await asyncio.sleep(.12)
        self.assertEqual(sum(self.sizes), 4 * 480)

    async def test_rtp_padding_does_not_extend_a_reply(self):
        await self.deliver(0)
        await self.deliver(1, timestamp=0, payload=b"", padding=80)
        await self.deliver(2, timestamp=960)
        await asyncio.sleep(.05)
        self.assertEqual(sum(self.sizes), 2 * 480)

    async def test_silence_and_timestamp_reset_do_not_expand_unboundedly(self):
        await self.deliver(0)
        await self.deliver(1, timestamp=960 * 11)
        await self.deliver(2, timestamp=960 * 10000)
        await self.deliver(3, timestamp=960 * 10001)
        await asyncio.sleep(.05)
        self.assertEqual(sum(self.sizes), 14 * 480)

    async def test_missing_speech_is_concealed_not_replaced_by_silence(self):
        encoder = OpusEncoder()
        config = EncoderConfig(max_payload_size=1200)
        for i in range(30):
            frame = AudioFrame(format="s16", layout="mono", samples=960)
            frame.sample_rate, frame.time_base, frame.pts = 48000, Fraction(1, 48000), i * 960
            frame.planes[0].update(struct.pack("<960h", *(
                int(9000 * math.sin(math.pi * (j + frame.pts) / 120)) for j in range(960))))
            payloads, _ = encoder.encode(frame, config=config)
            if i != 20:
                await self.deliver(i, payload=payloads[0])
        await asyncio.sleep(.05)
        self.assertEqual(self.sizes, [480] * 30)
        self.assertTrue(all(level > 500 for level in self.levels[19:22]), self.levels)
