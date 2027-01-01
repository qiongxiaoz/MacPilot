"""Foreground-only media over the selected authenticated Lab path."""
import asyncio
import collections
import contextlib
import ctypes as ct
from pathlib import Path
import statistics
import struct
import sys
import time

from aiortc.exceptions import InvalidStateError

ROOT = Path(__file__).resolve().parents[2]
sys.path.append(str(ROOT))
from mac_session import is_locked
from media import Screen

CAPTURE = Path("/Applications/MacPilot.app/Contents/Helpers/capture")
VIDEO = struct.Struct("!cIBII")
AUDIO = struct.Struct("!cIIQ")
TIERS = ((1280, 4), (960, 2), (640, 2))


def ms():
    return time.monotonic_ns() // 1_000_000


def fragments(data, seq, key):
    if not 0 < len(data) <= 2_000_000:
        raise ValueError('video size')
    size = 12288 - VIDEO.size
    for offset in range(0, len(data), size):
        yield VIDEO.pack(b'V', seq, key, offset, len(data)) + data[offset:offset+size]


def audio_packet(press, seq, stamp, pcm):
    if len(pcm) != 640:
        raise ValueError('audio size')
    return AUDIO.pack(b'A', press, seq, stamp) + pcm


def read_audio(pkt, press, previous, now):
    if not press or len(pkt) != AUDIO.size + 640:
        return None
    kind, handle, seq, stamp = AUDIO.unpack_from(pkt)
    if kind == b'A' and handle == press and seq > previous and 0 <= now - stamp <= 260:
        return seq, pkt[AUDIO.size:]


def adapt(state, delay, loss, queued):
    level, stable = state
    if delay > 180 or loss >= .1 or queued > 128000:
        return min(len(TIERS)-1, level+1), 0
    stable = stable + 1 if delay < 100 and loss < .03 and queued < 32000 else 0
    if stable >= 8:
        return max(0, level-1), 0
    return level, stable


class EndSession(Exception):
    """Local lock, stop or revoked consent must never trigger automatic reconnection."""


async def sessions(attempt, backoff=1):
    for i in range(4):
        try:
            return await attempt()
        except EndSession:
            return
        except (OSError, InvalidStateError):
            if i == 3:
                raise ConnectionError("reconnect exhausted") from None
            print("Reconnecting", i+1, flush=True)
            await asyncio.sleep((i+1)*backoff)

class Sound:
    """20 ms mono PCM blocks, bounded independently in each direction."""
    def __init__(self):
        self.stream = None
        self.buffer = collections.deque(maxlen=3)
        self.mic = collections.deque(maxlen=3)
        self.press = self.previous = self.seq = self.sent = self.received = 0
        self.input_active = self.output_active = 0
        self.last = self.played = 0

    def callback(self, source, out, frames, timing, status):
        now = ms()
        out[:] = bytes(len(out))
        if self.press and frames == 320:
            block = bytes(source)
            if max(map(abs, memoryview(block).cast('h'))) > 128:
                self.input_active += 1
            self.mic.append((now, block))
            if self.buffer:
                received, pcm = self.buffer.popleft()
                if now - received < 100:
                    if max(map(abs, memoryview(pcm).cast('h'))) > 128:
                        self.output_active += 1
                    out[:] = pcm
                    self.played += 1

    def start(self, press):
        import sounddevice as sd
        self.close()
        for kind in ('input','output'):
            name = sd.query_devices(kind=kind)['name'].lower()
            if any(x in name for x in ('skydive','blackhole','loopback','virtual')):
                raise RuntimeError("physical audio devices required")
        self.stream = sd.RawStream(samplerate=16000, blocksize=320, dtype="int16",
                                   channels=1, latency="low", callback=self.callback)
        self.stream.start()
        self.previous = self.seq = 0
        self.press, self.last = press, ms()

    def receive(self, packet):
        now = ms()
        item = read_audio(packet, self.press, self.previous, now)
        if item:
            self.previous, pcm = item
            self.buffer.append((now,pcm))
            self.received += 1
            self.last = now

    def close(self):
        self.press = 0
        if self.stream:
            with contextlib.suppress(Exception):
                self.stream.abort()
                self.stream.close()
            self.stream = None
        self.mic.clear()
        self.buffer.clear()


class Point(ct.Structure):
    _fields_ = [('x',ct.c_double),('y',ct.c_double)]


class Rect(ct.Structure):
    _fields_ = [('origin', Point), ('size', Point)]


def pointer(kind, x, y, delta):
    if kind not in ('tap','scroll') or not (0 <= x <= 1 and 0 <= y <= 1 and abs(delta)<=160):
        return False
    cg = ct.CDLL('/System/Library/Frameworks/CoreGraphics.framework/CoreGraphics')
    if not cg.CGPreflightPostEventAccess() or is_locked():
        return False
    cg.CGDisplayBounds.restype = Rect
    rect = cg.CGDisplayBounds(cg.CGMainDisplayID())
    p = Point(rect.origin.x + x*(rect.size.x-1), rect.origin.y + y*(rect.size.y-1))
    cg.CGEventCreateMouseEvent.restype = ct.c_void_p
    cg.CGEventCreateMouseEvent.argtypes = [ct.c_void_p, ct.c_uint32, Point, ct.c_uint32]
    cg.CGEventCreateScrollWheelEvent.restype = ct.c_void_p
    cg.CGEventCreateScrollWheelEvent.argtypes = [ct.c_void_p, ct.c_uint32, ct.c_uint32]
    cf = ct.CDLL('/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation')
    for event in ((5,1,2) if kind == 'tap' else (5,22)):
        ref = (cg.CGEventCreateScrollWheelEvent(None,0,1,ct.c_int32(int(delta)))
               if event == 22 else cg.CGEventCreateMouseEvent(None,event,p,0))
        if not ref:
            return False
        cg.CGEventPost(0, ct.c_void_p(ref))
        cf.CFRelease(ct.c_void_p(ref))
    return True


async def display():
    if is_locked() or not CAPTURE.is_file():
        raise EndSession()
    proc = await asyncio.create_subprocess_exec(str(CAPTURE), '--list', stdout=asyncio.subprocess.PIPE,
                                                stderr=asyncio.subprocess.DEVNULL)
    try:
        data, _ = await asyncio.wait_for(proc.communicate(), 8)
        for line in data.decode().splitlines():
            if line.endswith(' main'):
                screen, size, _ = line.split()
                w,h = map(int,size.split('x'))
                return int(screen), w, h
        raise EndSession()
    finally:
        if proc.returncode is None:
            proc.kill()
            await proc.wait()


class Live:
    def __init__(self, peer, quality):
        self.peer = peer
        self.ctrl = peer.control
        self.state = (0 if quality.rate(4)==4 else 1, 0)
        self.sound = Sound()
        self.last = self.tick = self.last_frame = ms()
        self.frames = self.sent = self.rendered = self.seq = self.mobile_played = 0
        self.acked = 0
        self.history = {}
        self.audio_history = {}
        self.pings = set()
        self.rtts = []
        self.video_delays = []
        self.audio_delays = []
        self.controlling = False
        self.screen = None
        self.opening = None
        self.last_action = 0
        self.highest = 0

    def accept(self, msg):
        fields = msg.split()
        if not fields:
            return
        cmd, *args = fields
        now = ms()
        if cmd == 'stop':
            raise EndSession()
        if cmd == 'retry':
            raise ConnectionError()
        if cmd == 'key' and self.screen:
            self.screen.command('key')
        if cmd == 'pong' and len(args)==5:
            stamp, frames, seq, played, audio_seq = map(int,args)
            if stamp not in self.pings:
                return
            self.pings.remove(stamp)
            self.rtts.append(now-stamp)
            self.last = now
            self.mobile_played = played
            if frames > self.rendered and 0 < seq <= self.seq:
                self.rendered = frames
                self.last_frame = now
                if seq in self.history:
                    self.video_delays.append(now-self.history.pop(seq))
            if audio_seq in self.audio_history:
                self.audio_delays.append(now-self.audio_history.pop(audio_seq))
        if cmd == 'mute':
            print("Mic off requested", flush=True)
            if self.opening:
                if self.opening.done():
                    self.opening = None
                else:
                    self.opening.cancel()
            else:
                self.sound.close()
        if cmd == 'release':
            self.controlling = False
        if not self.rendered or now-self.last_frame > 1000 or now-self.last > 650:
            return
        if cmd in ('mic','control') and len(args)==2:
            press, stamp = map(int,args)
            if not 0 <= now-stamp < 450 or not 0 < press <= 0x7fffffff:
                return
            if cmd == 'control':
                self.controlling = True
                self.ctrl.send('control-ok')
            elif press > self.highest:
                self.highest = press
                if self.opening is not None and self.opening.done():
                    self.opening = None
                if self.opening is None and not self.sound.press:
                    self.opening = asyncio.create_task(self.open_mic(press))
                else:
                    self.ctrl.send('mic-error')
        if cmd in ('tap','scroll') and self.controlling and len(args)==4:
            stamp, x,y,dy = map(float,args)
            if 0 <= now-stamp < 450 and now-self.last_action >= 12:
                self.last_action = now
                if not pointer(cmd,x,y,dy):
                    self.ctrl.send('control-error')
                    self.controlling = False

    async def open_mic(self, press):
        # CoreAudio startup can exceed a heartbeat interval on a cold device.
        job = asyncio.create_task(asyncio.to_thread(self.sound.start, press))
        try:
            await asyncio.shield(job)
            if ms()-self.last > 650 or ms()-self.last_frame > 1500 or is_locked():
                raise RuntimeError('viewer no longer ready')
            self.audio_history.clear()
            self.ctrl.send('mic-ok '+str(press))
            print('Audio opened', flush=True)
        except asyncio.CancelledError:
            await asyncio.gather(job, return_exceptions=True)
            self.sound.close()
            raise
        except Exception as exc:
            print("Audio startup failed", type(exc).__name__, flush=True)
            self.sound.close()
            with contextlib.suppress(Exception):
                self.ctrl.send('mic-error')
        finally:
            self.opening = None

    async def control(self):
        try:
            while True:
                self.accept(await self.peer.messages.get())
        finally:
            if self.opening:
                self.opening.cancel()
                await asyncio.gather(self.opening, return_exceptions=True)
            self.sound.close()

    async def audio(self):
        audio = self.sound
        while True:
            while not self.peer.data.empty():
                item = self.peer.data.get_nowait()
                if isinstance(item, bytes) and audio.press:
                    audio.receive(item)
            if audio.press and not self.opening:
                if ms()-audio.last > 1800 or ms()-self.last > 800 or ms()-self.last_frame > 2000:
                    print("Audio timeout ms", ms()-audio.last, ms()-self.last, ms()-self.last_frame, flush=True)
                    audio.close()
                    self.ctrl.send('mic-error')
                elif audio.mic:
                    now,pcm = audio.mic.popleft()
                    if ms()-now < 80 and self.peer.probe.bufferedAmount < 32000:
                        audio.seq += 1
                        self.peer.probe.send(audio_packet(audio.press,audio.seq,now,pcm))
                        audio.sent += 1
                        self.audio_history[audio.seq] = now
                        self.audio_history.pop(audio.seq-100,None)
            await asyncio.sleep(.005)

    async def monitor(self):
        while True:
            now = ms()
            if is_locked():
                raise EndSession()
            if now-self.last > 3000 or now-self.last_frame > 9500:
                raise ConnectionError('live heartbeat timeout')
            if now-self.last > 650:
                self.controlling = False
            self.pings = {s for s in self.pings if now-s < 1800}
            self.pings.add(now)
            self.peer.probe.send('ping '+str(now))
            self.acked += 1
            if now-self.tick >= 2000:
                delay = round(statistics.median(self.rtts)) if self.rtts else 2000
                loss = max(0, 1-len(self.rtts)/self.acked)
                queued = self.ctrl.bufferedAmount
                self.state = adapt(self.state, delay, loss, queued)
                self.stats(delay, loss, queued)
                self.rtts.clear()
                self.video_delays.clear()
                self.audio_delays.clear()
                self.acked = 0
                self.tick = now
            await asyncio.sleep(.10)

    def stats(self, delay, loss, queued):
        def median(items):
            return round(statistics.median(items)) if items else None
        print('Live', dict(rtt_ms=delay, missing_pct=round(loss*100,1), backlog=queued,
              frames=self.frames, rendered=self.rendered, video_ack_ms=median(self.video_delays),
              video_KB=self.sent//1000, mic=bool(self.sound.press), mac_audio_tx=self.sound.sent,
              mac_audio_rx=self.sound.received, mac_played=self.sound.played,
              voice_from_mac=self.sound.input_active, voice_from_phone=self.sound.output_active,
              phone_played=self.mobile_played, audio_ack_ms=median(self.audio_delays)),flush=True)

    async def video(self):
        main, w,h = await display()
        while True:
            level = self.state[0]
            width, rate = TIERS[level]
            self.screen = Screen(main, width, rate)
            self.screen.args[0] = str(CAPTURE)
            self.ctrl.send(f'format {width} {width*h//w//2*2}')
            print('Video width', width, flush=True)
            need_key = True
            try:
                while self.state[0] == level:
                    packet = await self.screen.recv()
                    if self.ctrl.bufferedAmount > 145000 or len(packet.payload)>2_000_000:
                        if not need_key:
                            self.screen.command('key')
                        need_key = True
                        continue
                    if need_key and not packet.is_keyframe:
                        if self.ctrl.bufferedAmount < 32000:
                            self.screen.command('key')
                        continue
                    need_key = False
                    self.seq += 1
                    self.history[self.seq] = ms()
                    self.history.pop(self.seq-240, None)
                    for chunk in fragments(packet.payload, self.seq, packet.is_keyframe):
                        self.ctrl.send(chunk)
                        await asyncio.sleep(0)
                    self.frames += 1
                    self.sent += len(packet.payload)
            finally:
                await self.screen.close()
                self.screen = None

    async def run(self):
        self.ctrl.send('live')
        reply = await asyncio.wait_for(self.peer.messages.get(), 6)
        if reply == 'stop':
            raise EndSession()
        if reply != 'watch':
            raise ConnectionError('no viewer')
        tasks = [asyncio.create_task(job()) for job in
                 (self.control, self.monitor, self.audio, self.video)]
        try:
            done, _ = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
            for t in done:
                t.result()
        except EndSession:
            with contextlib.suppress(Exception):
                self.ctrl.send('end-live')
            print('Desktop stopped', flush=True)
            raise
        except (InvalidStateError, RuntimeError, ValueError, OSError) as e:
            print('Live interrupted', type(e).__name__, flush=True)
            with contextlib.suppress(Exception):
                self.ctrl.send('retry')
            raise ConnectionError('reselect') from e
        finally:
            for t in tasks:
                t.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
            self.sound.close()
