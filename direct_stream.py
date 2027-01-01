"""MacPilot/1. Carry existing application messages on one authenticated direct path."""
import asyncio
import json
import struct
import time

from aiohttp import WSMessage, WSMsgType


HEADER = struct.Struct("!cII")
FRAME = 12288
PATHS = {"/stream", "/control", "/codex-voice", "/codex-project", "/codex-history", "/files", "/screen-login"}


def encode(kind, stream, data):
    if not 0 < len(data) <= 10_000_000:
        raise ValueError("invalid message size")
    header = HEADER.pack(kind, stream, len(data))
    for pos in range(0, len(data), FRAME - HEADER.size):
        yield header + data[pos:pos+FRAME-HEADER.size]


class FrameReader:
    def __init__(self):
        self.partial = {}

    def feed(self, frame):
        if not isinstance(frame, bytes) or not HEADER.size < len(frame) <= FRAME:
            raise ValueError("invalid frame")
        kind, stream, size = HEADER.unpack_from(frame)
        if not (kind == b"Q" and stream == 0 and size == 1):
            if (not 0 < stream <= 0x7fffffff or not 0 < size <= 131072
                    or kind not in (b"T", b"B", b"O", b"C")
                    or (kind == b"C" and size != 2) or (kind == b"O" and size > 64)):
                raise ValueError("invalid stream")
        old, total, buf = self.partial.get(stream, (kind, size, bytearray()))
        buf.extend(frame[HEADER.size:])
        if kind != old or total != size or len(buf) > size:
            raise ValueError("invalid fragment")
        if len(buf) == size:
            self.partial.pop(stream, None)
            return kind, stream, bytes(buf)
        self.partial[stream] = kind, size, buf
        if len(self.partial) > 8:
            raise ValueError("too many partial streams")


class DirectSocket:
    """Subset of aiohttp WebSocketResponse used by the formal host handlers."""
    def __init__(self, mux, stream, path):
        self.mux, self.stream, self.path = mux, stream, path
        self.closed = False
        self.lock = asyncio.Lock()
        self.queue = asyncio.Queue(96)
        self.pending = 0
        self.quality = mux.quality

    async def write(self, kind, data):
        async with self.lock:
            if self.closed:
                raise ConnectionError("closed stream")
            await self.mux.send(kind, self.stream, data, bulk=self.path == "/files")

    async def send_str(self, text):
        await self.write(b"T", text.encode())

    async def send_json(self, obj, *, dumps=json.dumps):
        await self.send_str(dumps(obj))

    async def send_bytes(self, data):
        await self.write(b"B", bytes(data))

    def incoming(self, kind, data):
        if self.closed:
            return
        if kind == b"C":
            self.closed = True
            msg = WSMessage(WSMsgType.CLOSE, int.from_bytes(data, "big"), "")
        elif kind == b"T":
            msg = WSMessage(WSMsgType.TEXT, data.decode(), "")
        else:
            msg = WSMessage(WSMsgType.BINARY, data, "")
        self.pending += len(data)
        if self.queue.full() or self.pending > 512*1024:
            raise ConnectionError("slow receiver")
        self.queue.put_nowait((len(data), msg))

    async def receive(self, timeout=None):
        if self.closed and self.queue.empty():
            return WSMessage(WSMsgType.CLOSED, None, "")
        async with asyncio.timeout(timeout):
            length, msg = await self.queue.get()
        self.pending -= length
        return msg

    def lose_voice(self):
        # Drop buffered audio and commands from the dead path. A hangup already
        # delivered by this authenticated phone must still end its own call.
        self.closed = True
        terminal = WSMessage(WSMsgType.CLOSED, None, "")
        while not self.queue.empty():
            _, msg = self.queue.get_nowait()
            if msg.type == WSMsgType.TEXT:
                try:
                    if json.loads(msg.data) == {"type": "hangup"}:
                        terminal = msg
                except (ValueError, RecursionError):
                    pass
        self.pending = 0
        self.queue.put_nowait((0, terminal))

    async def receive_json(self, timeout=None):
        msg = await self.receive(timeout)
        if msg.type != WSMsgType.TEXT:
            raise ValueError("expected text")
        return json.loads(msg.data)

    def __aiter__(self):
        return self

    async def __anext__(self):
        msg = await self.receive()
        if msg.type in (WSMsgType.CLOSED, WSMsgType.CLOSE):
            raise StopAsyncIteration
        return msg

    async def close(self, *, code=1000, message=b""):
        if self.closed:
            return
        self.closed = True
        async with self.lock:
            await self.mux.send(b"C", self.stream, struct.pack("!H", code))


class Multiplexer:
    def __init__(self, host, pub, peer, quality, *, retain_voice=None):
        self.host, self.pub, self.peer, self.quality = host, pub, peer, quality
        self.streams = {}
        self.last = 0
        self.running = True
        self.sent = self.received = 0
        self.rtt = []
        self.pings = {}
        self.retain_voice = retain_voice

    async def send(self, kind, stream, data, *, bulk=False):
        if not self.running:
            raise ConnectionError("pipe retired")
        channel = self.peer.control
        for packet in encode(kind, stream, data):
            async with asyncio.timeout(3):
                while channel.bufferedAmount > (16384 if bulk else 98304):
                    await asyncio.sleep(.005)
                # RTCDataChannel.send raises InvalidStateError while the peer is
                # closing, sometimes before the multiplexer's next heartbeat.
                if not self.running or getattr(channel,"readyState","open") != "open":
                    raise ConnectionError("pipe retired")
                channel.send(packet)
                self.sent += len(packet)
                # Give input and duplex speech a chance between file fragments.
                await asyncio.sleep(.012 if bulk else 0)

    async def serve(self, ws):
        try:
            await self.host.serve_socket(ws, ws.path, direct_pub=self.pub)
        finally:
            await ws.close(code=1011)

    async def run(self):
        self.peer.control.send("macpilot/1")
        inbox = self.peer.messages
        if await asyncio.wait_for(inbox.get(), 4) != "macpilot-ready/1":
            raise ConnectionError("invalid protocol")
        reader = FrameReader()
        start = last_reply = time.monotonic()
        next_ping = start
        sequence = 0
        try:
            while True:
                for stream, (_, task) in list(self.streams.items()):
                    if task.done():
                        del self.streams[stream]
                        task.result()
                now = time.monotonic()
                if not self.streams and (self.last or now-start > 5):
                    return
                if now-last_reply > 4.5:
                    raise ConnectionError("lost peer")
                if now >= next_ping:
                    sequence = (sequence + 1) % 256
                    token = bytes([sequence])
                    self.pings[token] = now
                    await self.send(b"P", 0, token)
                    next_ping = now + .8
                try:
                    packet = await asyncio.wait_for(inbox.get(), .1)
                except TimeoutError:
                    continue
                msg = reader.feed(packet)
                self.received += len(packet)
                if msg is None:
                    continue
                kind, stream, data = msg
                if kind == b"Q":
                    if data in self.pings:
                        last_reply = time.monotonic()
                        self.rtt.append((last_reply-self.pings.pop(data))*1000)
                        self.rtt = self.rtt[-120:]
                elif kind == b"O":
                    path = data.decode("ascii")
                    if path not in PATHS or stream <= self.last or len(self.streams) >= 8:
                        raise ValueError("invalid open")
                    self.last = stream
                    ws = DirectSocket(self, stream, path)
                    self.streams[stream] = ws, asyncio.create_task(self.serve(ws))
                elif stream in self.streams:
                    self.streams[stream][0].incoming(kind, data)
                elif stream > self.last:
                    raise ValueError("unopened stream")
        finally:
            self.running = False
            tasks = []
            for ws, task in self.streams.values():
                if (self.retain_voice and not task.done() and ws.path in ("/codex-project", "/codex-voice")
                        and self.retain_voice(ws,task)):
                    ws.lose_voice()
                    continue
                ws.closed = True
                task.cancel()
                tasks.append(task)
            await asyncio.gather(*tasks, return_exceptions=True)
            self.streams.clear()
            self.peer = None
