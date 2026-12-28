package io.github.kisara115522.diverelay;

import android.os.SystemClock;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicReference;
import okio.ByteString;

/** Exercise the real Android output path with silent PCM. No mic or Codex connection. */
final class VoicePlaybackInstrument {
    private static ByteString packet(int hz, int channels, int bytes) {
        return ByteString.of(ByteBuffer.allocate(5 + bytes).putInt(hz).put((byte)channels).array());
    }

    private static void reject(VoiceReplyPlayer player, ByteString data) {
        try {
            player.play(data);
            throw new AssertionError("invalid audio accepted");
        } catch (IllegalArgumentException expected) { }
    }

    // Send the same amount of audio, with a gap followed by a burst to catch up.
    private static void delayedPackets(VoiceReplyStream stream, boolean webRtcBurst) {
        ByteString frame = packet(24000, 1, 960);
        stream.enqueue(packet(24000, 1, 928));
        long start = SystemClock.uptimeMillis();
        int before = 0;
        for (int i = 1; i <= 90; i++) {
            int arrival = i;
            if (i >= 40) {
                // Observed with one missing synthetic Opus packet: 260 ms gap,
                // 3 packets, 60 ms gap, then 11 packets and normal pacing.
                if (webRtcBurst) arrival = i < 43 ? 52 : Math.max(55, i + 2);
                else arrival = Math.max(52, i);
            }
            long wait = start + 20L * arrival - SystemClock.uptimeMillis();
            if (wait > 0) SystemClock.sleep(wait);
            if (i == 39) {
                if (stream.output.played() == 0) throw new AssertionError("playback never started");
                before = stream.output.underruns();
            }
            stream.enqueue(frame);
        }
        int gaps = stream.output.underruns() - before;
        if (gaps != 0 || stream.output.played() < 24000)
            throw new AssertionError("260 ms arrival gap, playback underruns=" + gaps);
    }

    private static void streaming() {
        AtomicReference<RuntimeException> failure = new AtomicReference<>();
        for (boolean webRtcBurst : new boolean[]{false, true}) {
            VoiceReplyStream stream = new VoiceReplyStream(failure::set);
            stream.start();
            try {
                delayedPackets(stream, webRtcBurst);
            } finally {
                stream.stop();
            }
            if (failure.get() != null) throw failure.get();
        }

        VoiceReplyStream stream = new VoiceReplyStream(failure::set);
        stream.start();
        try {
            ByteString brief = packet(24000, 1, 960);
            for (int i = 0; i < 6; i++) stream.enqueue(brief);
            SystemClock.sleep(800);
            long rendered = stream.output.played();
            long burst = SystemClock.uptimeMillis();
            for (int i = 0; i < 26; i++) stream.enqueue(brief);
            long elapsed = SystemClock.uptimeMillis() - burst;
            if (elapsed > 120 || rendered < 2880) throw new AssertionError("reader stalled " + elapsed + " ms, short playback " + rendered + " frames");
            SystemClock.sleep(80);
        } finally {
            stream.stop();
        }
        long deadline = SystemClock.uptimeMillis() + 1000;
        while (stream.output.played() > 0 && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(10);
        if (stream.output.played() != 0) throw new AssertionError("output not released");
        if (failure.get() != null) throw failure.get();
    }

    private static void desktopQueue() {
        VoiceReplyStream.DesktopQueue queue = new VoiceReplyStream.DesktopQueue();
        ByteString frame = ByteString.encodeUtf8("live");
        for (int i = 0; i < 100; i++) {
            queue.offer(frame, i * 20L);
            if (queue.poll(i * 20L + 18) != frame) throw new AssertionError("normal pacing lost a packet");
        }
        // A burst can contain three packets after one delayed screen frame.
        for (int i = 0; i < 100; i++) queue.offer(ByteString.of((byte)i), 2200);
        for (int i = 97; i < 100; i++) {
            ByteString next = queue.poll(2200 + (i - 97) * 20L);
            if (next == null || next.getByte(0) != i) throw new AssertionError("stale desktop backlog");
        }
        if (queue.poll(2240) != null) throw new AssertionError("extra desktop packets");
        queue.offer(ByteString.encodeUtf8("expired"), 2300);
        queue.offer(frame, 2350);
        if (queue.poll(2360) != frame) throw new AssertionError("expired reply played after a stall");
        queue.offer(frame, 2400);
        if (queue.poll(2500) != null) throw new AssertionError("old tail survived a gap");
    }

    private static void desktop() {
        AtomicReference<RuntimeException> failure = new AtomicReference<>();
        VoiceReplyStream stream = new VoiceReplyStream(failure::set, true);
        ByteString frame = ByteString.of(ByteBuffer.allocate(1928).putInt(0).putInt(17).array());
        reject(stream.output, frame.substring(0, 1927));
        reject(stream.output, ByteString.of(ByteBuffer.allocate(1928).putInt(1).putInt(17).array()));
        reject(stream.output, ByteString.of(new byte[1928]));
        // Stall the worker while overflowing the queue, then send fresh packets
        // to warm up the route even if Android took >60 ms to start the thread.
        for (int i = 0; i < 100; i++) stream.enqueue(frame);
        stream.start();
        try {
            long deadline = SystemClock.uptimeMillis() + 1500;
            while (stream.output.played() < 960 && failure.get() == null && SystemClock.uptimeMillis() < deadline) {
                stream.enqueue(frame);
                SystemClock.sleep(20);
            }
            if (failure.get() != null) throw failure.get();
            if (stream.output.played() < 960) throw new AssertionError("no desktop audio");
            long previous = stream.output.played();
            long start = SystemClock.uptimeMillis();
            for (int i = 0; i < 50; i++) {
                long due = start + 20L * i;
                if (i == 20) due += 20; // One missed send, then two packets together.
                long wait = due - SystemClock.uptimeMillis();
                if (wait > 0) SystemClock.sleep(wait);
                stream.enqueue(frame);
            }
            if (failure.get() != null) throw failure.get();
            if (stream.output.played() - previous < 36 * 960)
                throw new AssertionError("paced desktop playback stalled");
        } finally {
            stream.stop();
        }
        long deadline = SystemClock.uptimeMillis() + 1000;
        while (stream.output.played() > 0 && SystemClock.uptimeMillis() < deadline) SystemClock.sleep(10);
        if (stream.output.played() != 0) throw new AssertionError("desktop output not released");
        if (failure.get() != null) throw failure.get();
    }

    static String run() {
        desktopQueue();
        desktop();
        streaming();
        VoiceReplyPlayer player = new VoiceReplyPlayer();
        try {
            // First packet after 48 -> 24 kHz resampling can be shorter than later ones.
            for (int bytes : new int[]{928, 960, 960, 960, 960, 960, 960, 8192}) {
                if (player.play(packet(24000, 1, bytes)) != bytes) throw new AssertionError("partial playback");
            }
            reject(player, packet(24000, 1, 0));
            reject(player, packet(24000, 1, 927));
            reject(player, packet(24000, 2, 962));
            reject(player, packet(123, 1, 960));
            reject(player, packet(24000, 0, 960));
            player.release();
            if (player.play(packet(48000, 2, 3840)) != 3840) throw new AssertionError("stereo");
            if (player.play(packet(24000, 1, 960)) != 960) throw new AssertionError("rate change");
            player.stop();
            if (player.play(packet(24000, 1, 960)) != 0) throw new AssertionError("stopped");
            return "PASS desktop PCM and overload, 260 ms gap and WebRTC bursts, short reply, partial writes, format changes, invalid data and stop";
        } finally {
            player.release();
        }
    }
}
