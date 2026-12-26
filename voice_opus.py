"""Loss-tolerant Opus receive path for one paired call, using PyAV's libopus."""
import asyncio
import ctypes as c
from fractions import Fraction
from pathlib import Path

import aiortc
from aiortc import sdp
import av

RATE = 24000
MAX_SAMPLES = RATE * 120 // 1000  # longest legal Opus packet
REORDER = 3  # wait for three later sequence numbers before declaring a loss
_BUFFER = "_RTCRtpReceiver__jitter_buffer"


class Decoder:
    """Decode directly to mono. Keep the same decoder state for FEC and PLC."""
    def __init__(self):
        lib = c.CDLL(str(Path(av.__file__).parent / ".dylibs/libopus.0.dylib"))
        lib.opus_decoder_get_size.argtypes = [c.c_int]
        lib.opus_decoder_init.argtypes = [c.c_void_p, c.c_int, c.c_int]
        lib.opus_decode.argtypes = [c.c_void_p, c.c_char_p, c.c_int, c.POINTER(c.c_int16),
                                    c.c_int, c.c_int]
        self.lib = lib
        self.state = c.create_string_buffer(lib.opus_decoder_get_size(1))
        self.pcm = (c.c_int16 * MAX_SAMPLES)()
        self.reset()

    def reset(self):
        if self.lib.opus_decoder_init(self.state, RATE, 1) != 0:
            raise OSError("Opus decoder initialization failed")

    def decode(self, data, samples=MAX_SAMPLES, fec=False):
        if not 0 < samples <= MAX_SAMPLES:
            raise ValueError("invalid Opus duration")
        count = self.lib.opus_decode(self.state, data, len(data) if data else 0,
                                     self.pcm, samples, int(fec))
        return c.string_at(self.pcm, count * 2) if count > 0 else b""


class OpusReplies:
    """One RTP packet is one Opus frame group. A gap must not drop its predecessor."""
    def __init__(self, decoder):
        self.decoder = decoder
        self.pending = {}
        self.ssrc = self.seq = self.expected_ts = None
        self.pts = 0
        self.deadline = None

    def attach(self, receiver, answer):
        # aiortc 1.18 has no public encoded-audio hook. Adapt only this receiver
        # after SDP negotiation, leaving transport, RTCP and other codecs intact.
        original = getattr(receiver, _BUFFER, None)
        frames = getattr(receiver.track, "_queue", None)
        if original is None or not isinstance(frames, asyncio.Queue):
            return
        self.types = {codec.payloadType for codec in opus_codecs(sdp.SessionDescription.parse(answer))}
        if self.types:
            self.original, self.frames = original, frames
            setattr(receiver, _BUFFER, self)

    def add(self, packet, retransmitted=False):
        if packet.payload_type not in self.types:
            self._clear_pending()
            self.ssrc = None
            return self.original.add(packet, retransmitted=retransmitted)
        seq = packet.sequence_number
        if self.ssrc != packet.ssrc:
            self.ssrc, self.seq, self.expected_ts = packet.ssrc, seq, None
            self._clear_pending()
            self.decoder.reset()
        if (seq - self.seq) % 65536 >= 32768:
            return False, []  # late or duplicate
        self.pending[seq] = packet
        self._drain()
        return False, []  # already decoded, do not decode a second time

    def _clear_pending(self):
        self.pending.clear()
        if self.deadline is not None:
            self.deadline.cancel()
            self.deadline = None

    def _drain(self, expired=False):
        while self.pending:
            if self.seq not in self.pending:
                if not expired and max((n - self.seq) % 65536 for n in self.pending) < REORDER:
                    # The last word must not wait for the next turn to arrive.
                    if self.deadline is None:
                        self.deadline = asyncio.get_running_loop().call_later(.060, self._drain, True)
                    return
                self.seq = min(self.pending, key=lambda n: (n - self.seq) % 65536)
                lost = True
            else:
                lost = False
            current = self.pending.pop(self.seq)
            self.seq = (self.seq + 1) % 65536
            self._decode(current, lost)
        self._clear_pending()

    def _decode(self, packet, lost):
        if not packet.payload and packet.padding_size:
            return
        # Opus RTP timestamps always use a 48 kHz clock, even at 24 kHz output.
        if self.expected_ts is not None:
            ticks = (packet.timestamp - self.expected_ts) % (1 << 32)
            if ticks and (ticks % 120 or ticks > 48000 // 4):
                self.decoder.reset()  # discontinuity, never expand an arbitrary gap
            elif ticks:
                gap = ticks // 2
                if lost and gap <= MAX_SAMPLES:
                    # Recover the last missing packet from the next one's FEC.
                    # libopus conceals it when the sender did not include FEC.
                    self._emit(self.decoder.decode(packet.payload, gap, fec=True)
                               or bytes(gap * 2))
                else:
                    # Silence suppression (continuous sequence) or long outage.
                    self._emit(bytes(gap * 2))
        pcm = self.decoder.decode(packet.payload) if packet.payload else b""
        if not pcm:
            pcm = self.decoder.decode(None, RATE // 50) or bytes(RATE // 25)
        self._emit(pcm)
        samples = len(pcm) // 2
        self.expected_ts = (packet.timestamp + samples * 2) % (1 << 32)

    def _emit(self, pcm):
        frame = av.AudioFrame(format="s16", layout="mono", samples=len(pcm) // 2)
        frame.planes[0].update(pcm)
        frame.pts, frame.sample_rate, frame.time_base = self.pts, RATE, Fraction(1, RATE)
        self.pts += frame.samples
        # A stalled phone must not accumulate an unbounded backlog of old speech.
        if self.frames.qsize() < 50:
            self.frames.put_nowait(frame)


def opus_codecs(description):
    return [codec for media in description.media
            if media.kind == "audio" for codec in media.rtp.codecs
            if codec.mimeType.lower() == "audio/opus" and codec.clockRate == 48000]


def prepare(receiver, offer):
    # Retain the ordinary aiortc pipeline on other platforms / library versions.
    if aiortc.__version__ != "1.18.0" or not hasattr(receiver, _BUFFER):
        return offer, None
    try:
        decoder = Decoder()
    except (OSError, AttributeError):
        return offer, None
    description = sdp.SessionDescription.parse(offer)
    for codec in opus_codecs(description):
        codec.parameters["useinbandfec"] = 1
    return str(description), OpusReplies(decoder)
