import asyncio
import struct
import unittest

from mac.live import fragments, adapt, audio_packet, read_audio, sessions, EndSession


class Media(unittest.TestCase):
    def test_chunks_are_bounded_and_keep_keyframe_sequence_and_offset(self):
        data = bytes(range(256)) * 1024
        out = bytearray()
        for chunk in fragments(data, 7, True):
            self.assertLessEqual(len(chunk), 12288)
            self.assertEqual(struct.unpack('!cIBII', chunk[:14]), (b'V', 7, 1, len(out), len(data)))
            out.extend(chunk[14:])
        self.assertEqual(out, data)
        for invalid in (b'', bytes(2_000_001)):
            with self.assertRaises(ValueError):
                list(fragments(invalid, 1, True))

    def test_audio_only_accepts_fresh_ordered_frames_from_current_mic_press(self):
        pcm = bytes(640)
        pkt = audio_packet(7, 2, 1234, pcm)
        self.assertEqual(read_audio(pkt, 7, 1, 1300), (2,pcm))
        for bad in (pkt[:-1], pkt+b'0', b'V'+pkt[1:], audio_packet(6, 2, 1234, pcm),
                    audio_packet(7, 1, 1234, pcm), audio_packet(7, 2, 1020, pcm)):
            self.assertIsNone(read_audio(bad, 7, 1, 1300))
        self.assertIsNone(read_audio(pkt, 0, 1, 1300))

    def test_congestion_steps_down_and_recovers_after_stability(self):
        state = (0,0)
        for i in range(2):
            state = adapt(state, 300, .1, 0)
        self.assertEqual(state[0],2)
        for i in range(7):
            state = adapt(state, 45, 0, 0)
        self.assertEqual(state[0],2)
        self.assertEqual(adapt(state,45,0,0)[0],1)
        self.assertEqual(adapt((0,3),40,0,220000)[0],1)


class Recovery(unittest.IsolatedAsyncioTestCase):
    async def test_reconnect_is_bounded_and_explicit_stop_is_final(self):
        calls = []
        async def attempt():
            calls.append(1)
            if len(calls)<3:
                raise ConnectionError()
            raise EndSession()
        await sessions(attempt, backoff=0)
        self.assertEqual(len(calls), 3)
        async def outage():
            calls.append(1)
            raise TimeoutError()
        with self.assertRaises(ConnectionError):
            await sessions(outage, backoff=0)
        self.assertEqual(len(calls), 7)

class Watch(unittest.IsolatedAsyncioTestCase):
    async def test_authenticated_stream_stops_and_releases_capture(self):
        from unittest.mock import patch, AsyncMock
        from types import SimpleNamespace
        from mac.direct import Peer
        from mac.live import Live
        from mac.routes import Quality
        a,b = Peer(None), Peer(None)
        self.addAsyncCleanup(a.close)
        self.addAsyncCleanup(b.close)
        await a.accept(await b.answer(await a.offer()))
        await asyncio.gather(a.open(), b.open())
        released = asyncio.Event()
        class Screen:
            def __init__(self, *_):
                self.args = [None]
            async def recv(self):
                await asyncio.sleep(.02)
                return SimpleNamespace(payload=b'h264',is_keyframe=True)
            async def close(self):
                released.set()

        async def phone():
            self.assertEqual(await b.messages.get(), 'live')
            b.control.send('watch')
            self.assertEqual(await b.messages.get(), 'format 1280 720')
            self.assertEqual((await b.messages.get())[14:], b'h264')
            b.control.send('stop')

        with patch('mac.live.is_locked',return_value=False), patch('mac.live.Screen',Screen), \
                patch('mac.live.display',AsyncMock(return_value=(1,1280,720))):
            async with asyncio.timeout(4):
                live = Live(a,Quality(35,5,0))
                with self.assertRaises(EndSession):
                    await asyncio.gather(live.run(), phone())
                self.assertTrue(released.is_set())
                self.assertFalse(live.sound.press)

    async def test_locked_mac_never_launches_capture(self):
        from unittest.mock import patch
        from mac.live import display
        with patch('mac.live.is_locked',return_value=True):
            with self.assertRaises(EndSession):
                await display()


    async def test_audio_initialization_does_not_block_heartbeat_or_survive_cancel(self):
        import threading
        from types import SimpleNamespace
        from mac.live import Live, ms
        from mac.routes import Quality
        peer = SimpleNamespace(control=SimpleNamespace(send=lambda _: None), messages=asyncio.Queue())
        live = Live(peer, Quality(40, 0, 0))
        live.rendered = 1
        opened = threading.Event()
        release = threading.Event()
        def start(press):
            opened.set()
            release.wait(.7)
            live.sound.press = press
        live.sound.start = start
        await peer.messages.put('mic 1 '+str(ms()))
        began = ms()
        task = asyncio.create_task(live.control())
        try:
            await asyncio.sleep(.08)
            self.assertTrue(opened.is_set())
            self.assertLess(ms()-began,400)
        finally:
            task.cancel()
            release.set()
            await asyncio.gather(task,return_exceptions=True)
        self.assertEqual(live.sound.press,0)


    async def test_voice_distinguishes_silence_and_releases_on_stop(self):
        from mac.live import Sound, ms
        s = Sound()
        s.press=1
        tone = b'\x00\x04'*320
        out = bytearray(640)
        s.receive(audio_packet(1,1,ms(),tone))
        s.callback(tone,out,320,None,None)
        self.assertEqual(bytes(out),tone)
        self.assertEqual((s.input_active,s.output_active),(1,1))
        s.close()
        s.callback(tone,out,320,None,None)
        self.assertEqual(bytes(out),bytes(640))
        self.assertFalse(s.mic)
        self.assertEqual((s.input_active,s.output_active),(1,1))


    async def test_mouse_requires_recent_screen_and_manual_opt_in(self):
        from types import SimpleNamespace
        from unittest.mock import patch
        from mac.live import Live, ms
        from mac.routes import Quality
        live = Live(SimpleNamespace(control=SimpleNamespace(send=lambda _: None)),Quality(20,0,0))
        stamp = ms()
        tap = f'tap {stamp} 0.5 0.5 0'
        with patch('mac.live.pointer', return_value=True) as emit:
            live.accept(f'control 1 {stamp}')
            live.accept(tap)
            live.rendered=1
            live.accept(tap)
            live.accept(f'control 1 {stamp}')
            live.accept(f'tap {stamp-1000} 0.5 0.5 0')
            emit.assert_not_called()
            live.accept(tap)
            live.accept('release')
            await asyncio.sleep(.03)
            live.accept(tap)
            emit.assert_called_once_with('tap',.5,.5,0.)

    async def test_tls_carries_media_and_audio_without_mixing_controls(self):
        import ssl
        from mac.tcp import Listener
        async with Listener('127.0.0.1') as peer:
            settings=peer.settings
            ctx=ssl.create_default_context(cadata=settings['cert'])
            reader,writer=await asyncio.open_connection(settings['host'],settings['port'],
                                    ssl=ctx,server_hostname='lab.invalid')
            try:
                writer.write((settings['token']+'\n').encode())
                async with asyncio.timeout(3):
                    await peer.open()
                    chunk=next(fragments(bytes(986),7,True))
                    self.assertEqual(len(chunk),1000)
                    peer.control.send(chunk)
                    self.assertEqual(await reader.readexactly(1003), b'M'+struct.pack('!H',1000)+chunk)
                    audio=audio_packet(1,1,500,bytes(640))
                    writer.write(b'M'+struct.pack('!H',len(audio))+audio+b'Cmute\n')
                    self.assertEqual(await peer.data.get(),audio)
                    self.assertEqual(await peer.messages.get(),'mute')
            finally:
                writer.close()
                await writer.wait_closed()
