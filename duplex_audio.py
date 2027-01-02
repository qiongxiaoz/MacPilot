"""Return only Codex audio on an explicitly authorized desktop microphone press."""
import asyncio
import os
import struct
import time

from media import CAPTURE, HZ, VIEW_TIMEOUT


HELPER = CAPTURE.with_name("codex-audio")
PCM_BYTES = HZ // 50 * 2  # 20 ms of signed 16-bit little-endian mono
FAILURES = {2: "unsupported", 3: "codex", 4: "permission", 5: "input"}


class DuplexAudio:
    def __init__(self, host, session, pub):
        self.host, self.session, self.pub = host, session, pub
        self.installed = HELPER.is_file() and os.access(HELPER, os.X_OK)
        self.press = 0
        self.ready = False
        self.task = self.process = None

    def video_fresh(self):
        return time.monotonic() - self.session.last_ack < 1.5

    def available(self):
        host, session = self.host, self.session
        return bool(host.duplex_enabled and self.installed and session.voice.mode == "mobile"
                    and host.session is session and host.device == self.pub
                    and (self.task is None or self.press)
                    and not host.done.is_set() and not session.finished.is_set()
                    and not host.codex_links and host.codex_device is None
                    and session.video and session.video.frames and session.acked
                    and (self.video_fresh() or (self.press and session.voice.recoverable
                         and time.monotonic() - session.last_ack < VIEW_TIMEOUT))
                    and not host.check_lock() and host.auth.devices.known(self.pub))

    def live(self):
        voice = self.session.voice
        return self.press != 0 and voice.id == self.press and voice.clock() < voice.expires and self.available()

    def start(self):
        self.press = self.session.voice.id
        self.task = asyncio.create_task(self.run())

    async def spawn(self):
        return await asyncio.create_subprocess_exec(
            str(HELPER), stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.DEVNULL, limit=2 * PCM_BYTES)

    def stop(self, state="ended"):
        if not self.press:
            return
        press, self.press = self.press, 0
        self.ready = False
        self.session.voice.mute()
        # Don't cancel while spawning. The task checks the lease again as soon
        # as it owns the process and will reap even a late-starting helper.
        if self.process:
            self.process.stdin.close()
            if self.task is not asyncio.current_task():
                self.task.cancel()
        if not self.session.finished.is_set():
            self.session.send(type="duplex", press=press, state=state)
            self.session.send(type="gate", press=0)

    async def send_frames(self, header, pending):
        while self.live():
            captured, pcm = await pending.get()
            if not self.live():
                return
            if self.session.voice.paused or time.monotonic() - captured >= .060:
                continue
            # A queued video frame may briefly hold the same ordered channel.
            # Let one in-flight write drain. Pending speech remains bounded to 40 ms.
            try:
                async with asyncio.timeout(VIEW_TIMEOUT if self.session.voice.recoverable else .15):
                    await self.session.ws.send_bytes(header + pcm)
            except (OSError, RuntimeError) as error:
                # A broken socket is terminal. A write timeout alone is not
                # enough evidence to close a viewer that is still responding.
                if self.session.voice.recoverable and self.press and not isinstance(error, TimeoutError):
                    self.session.timeout()
                raise

    async def run(self):
        state = "unavailable"
        try:
            if not self.live():
                return
            proc = self.process = await self.spawn()
            if not self.live():
                return
            async with asyncio.timeout(10):
                if await proc.stdout.readexactly(6) != b"READY\n" or not self.live():
                    return
            self.session.send(type="duplex", press=self.press, state="ready")
            # Drain the gate and ready events in order before accepting the
            # microphone or putting the first binary packet on the socket.
            async with asyncio.timeout(VIEW_TIMEOUT if self.session.voice.recoverable else .35):
                await self.session.outbox.join()
            if not self.live():
                return
            self.ready = True
            header = struct.pack(">II", 0, self.press)  # video sequences start at 1
            # Keep draining the helper during short socket stalls. The pipe
            # would otherwise replay the previous reply after an interruption.
            pending = asyncio.Queue(maxsize=2)  # 40 ms plus the in-flight write
            async with asyncio.TaskGroup() as group:
                writer = group.create_task(self.send_frames(header, pending))
                try:
                    while self.live():
                        async with asyncio.timeout(3):
                            pcm = await proc.stdout.readexactly(PCM_BYTES)
                        if self.session.voice.paused:
                            continue  # Keep the tap alive but discard the silent interval.
                        if pending.full():
                            pending.get_nowait()
                        pending.put_nowait((time.monotonic(), pcm))
                finally:
                    writer.cancel()
        except* asyncio.IncompleteReadError:
            self.ready = False
            try:
                async with asyncio.timeout(.25):
                    code = await self.process.wait()
                state = FAILURES.get(code, "unavailable")
            except TimeoutError:
                pass
        except* (OSError, RuntimeError, TimeoutError):
            pass
        finally:
            # A network loss may reach this task before the viewer monitor.
            # A missing press alone stops audio without retiring the desktop.
            if self.press and self.session.viewer_timed_out():
                self.session.timeout()
            elif self.press and self.session.voice.clock() >= self.session.voice.expires:
                state = "ended"
            self.stop(state)
            try:
                if self.process:
                    await self.reap()
            finally:
                self.task = self.process = None

    async def reap(self):
        proc = self.process
        proc.stdin.close()
        # Drain stdout as the process exits. Waiting alone can deadlock when
        # the reader paused on a full pipe. Never retain residual samples.
        try:
            async with asyncio.timeout(.4):
                while await proc.stdout.read(16384):
                    pass
                await proc.wait()
        except TimeoutError:
            pass
        finally:
            if proc.returncode is None:
                try:
                    proc.kill()
                except ProcessLookupError:
                    pass
                await proc.communicate()
