"""Codex WebRTC media. 24 kHz mono PCM16 on the paired Android connection."""
import asyncio
from fractions import Fraction
import struct

from aiortc import AudioStreamTrack, RTCConfiguration, RTCPeerConnection, RTCSessionDescription
from av import AudioFrame, AudioResampler
import voice_opus

RATE = 24000
SAMPLES = RATE // 50
BLOCK = 4 * SAMPLES  # two 20 ms frames, two bytes per sample


class PhoneMic(AudioStreamTrack):
    def __init__(self):
        super().__init__()
        self.frames = asyncio.Queue(maxsize=10)
        self.samples = 0
        self.deadline = None

    def push(self, block):
        if len(block) != BLOCK:
            raise ValueError("Invalid audio block")
        for part in (block[:BLOCK//2], block[BLOCK//2:]):
            if self.frames.full():
                self.frames.get_nowait()
            self.frames.put_nowait(part)

    async def recv(self):
        loop = asyncio.get_running_loop()
        now = loop.time()
        if self.deadline is None or now - self.deadline > .1:
            self.deadline = now
        await asyncio.sleep(max(0, self.deadline - now))
        self.deadline += .02
        frame = AudioFrame(format="s16", layout="mono", samples=SAMPLES)
        frame.planes[0].update(bytes(SAMPLES*2) if self.frames.empty() else self.frames.get_nowait())
        frame.pts = self.samples
        frame.sample_rate = RATE
        frame.time_base = Fraction(1, RATE)
        self.samples += SAMPLES
        return frame


class VoicePeer:
    def __init__(self):
        self.pc = RTCPeerConnection(RTCConfiguration(iceServers=[]))
        self.mic = PhoneMic()
        self.replies = None
        self.pc.addTrack(self.mic)
        self.pc.createDataChannel("oai-events")
        self.changed = asyncio.Event()
        self.pc.on("connectionstatechange", self.changed.set)

    async def offer(self):
        await self.pc.setLocalDescription(await self.pc.createOffer())
        offer, self.replies = voice_opus.prepare(self.pc.getReceivers()[0], self.pc.localDescription.sdp)
        return offer

    async def answer(self, sdp):
        await self.pc.setRemoteDescription(RTCSessionDescription(sdp=sdp, type="answer"))
        if self.replies:
            self.replies.attach(self.pc.getReceivers()[0], sdp)

    async def connect(self):
        while self.pc.connectionState not in ("connected", "closed", "failed"):
            self.changed.clear()
            await self.changed.wait()
        if self.pc.connectionState != "connected":
            raise ConnectionError("WebRTC disconnected")

    async def playback(self, ws):
        receiver = self.pc.getReceivers()[0]
        source = resampler = None
        header = struct.pack(">IB", RATE, 1)
        while True:
            frame = await receiver.track.recv()
            shape = (frame.sample_rate, frame.format.name, frame.layout.name)
            if source != shape:
                source = shape
                resampler = AudioResampler(format="s16", layout="mono", rate=RATE)
            for mono in resampler.resample(frame):
                pcm = bytes(mono.planes[0])[:mono.samples * 2]
                if pcm:
                    await asyncio.wait_for(ws.send_bytes(header + pcm), 2)
