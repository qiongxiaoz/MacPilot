package io.github.kisara115522.diverelay;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import okio.ByteString;

/** PCM sink owned by a single playback thread. */
final class VoiceReplyPlayer {
    // A single delayed WebRTC packet can hold up ~260 ms of decoded audio.
    static final int BUFFER_MS = 320;
    private volatile AudioTrack track;
    private long framesWritten, burstStart;
    private final short[] samples = new short[2048];
    volatile boolean stopped;

    int underruns() {
        AudioTrack current = track;
        return current == null ? 0 : current.getUnderrunCount();
    }

    long played() {
        AudioTrack current = track;
        return current == null ? 0 : Integer.toUnsignedLong(current.getPlaybackHeadPosition());
    }

    int play(ByteString packet) {
        if (stopped) return 0;
        if (packet.size() <= 5 || packet.size() > 384005) throw new IllegalArgumentException("length");
        ByteBuffer b = packet.asByteBuffer();
        int hz = b.getInt(), channels = b.get();
        if ((hz != 16000 && hz != 24000 && hz != 44100 && hz != 48000) ||
            (channels != 1 && channels != 2) || b.remaining() % (channels * 2) != 0)
            throw new IllegalArgumentException("format");
        if (track == null || track.getSampleRate() != hz || track.getChannelCount() != channels) {
            release();
            int mask = channels == 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
            int minimum = AudioTrack.getMinBufferSize(hz, mask, AudioFormat.ENCODING_PCM_16BIT);
            if (minimum <= 0) throw new IllegalStateException("buffer " + minimum);
            track = new AudioTrack.Builder().setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(hz).setChannelMask(mask)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(Math.max(hz * BUFFER_MS / 1000 * channels * Short.BYTES, minimum)).build();
            framesWritten = burstStart = 0;
            if (stopped) return 0;
            track.play();
        }
        // Okio supplies a read-only heap buffer. AudioTrack.write(ByteBuffer, ...)
        // may call array() on it. Decode only the little-endian PCM after the header.
        ShortBuffer pcm = b.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        int total = 0;
        while (!stopped && pcm.hasRemaining()) {
            int count = Math.min(samples.length, pcm.remaining());
            pcm.get(samples, 0, count);
            total += write(count);
        }
        framesWritten += total / channels;
        return total * Short.BYTES;
    }

    private int write(int count) {
        int offset = 0;
        while (!stopped && offset < count) {
            int n = track.write(samples, offset, count - offset, AudioTrack.WRITE_BLOCKING);
            if (n <= 0) throw new IllegalStateException("write " + n);
            offset += n;
        }
        return offset;
    }

    // After a full buffer's worth of inactivity, a short reply may still be
    // waiting for the native start threshold. Pad just the missing frames once.
    void finishBurst() {
        if (track == null || stopped) return;
        long position = played();
        long pending = framesWritten - position;
        int capacity = track.getBufferSizeInFrames();
        boolean waiting = position <= burstStart && pending > 0 && pending < capacity;
        burstStart = framesWritten;
        if (!waiting) return;
        int channels = track.getChannelCount();
        int remaining = (capacity - (int) pending) * channels;
        java.util.Arrays.fill(samples, (short) 0);
        while (!stopped && remaining > 0) {
            int n = write(Math.min(remaining, samples.length));
            framesWritten += n / channels;
            remaining -= n;
        }
        burstStart = framesWritten;
    }

    // A Java interrupt alone cannot wake a native blocking write. Serialize
    // pause with release, but never hold this lock while writing audio.
    synchronized void stop() {
        stopped = true;
        if (track != null && track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
            try { track.pause(); }
            catch (IllegalStateException ignored) { /* Output route already gone. */ }
        }
    }

    synchronized void release() {
        if (track == null) return;
        AudioTrack current = track;
        track = null;
        try {
            if (stopped && current.getState() == AudioTrack.STATE_INITIALIZED) current.flush();
        } finally {
            current.release();
        }
    }
}
