package io.github.kisara115522.diverelay;

import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import java.util.ArrayDeque;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import okio.ByteString;

/** One per call. The socket reader can accept bursts while AudioTrack blocks. */
final class VoiceReplyStream {
    final VoiceReplyPlayer output;
    private final ArrayBlockingQueue<ByteString> packets;
    private final DesktopQueue desktopQueue;
    private final Thread worker = new Thread(this::run, "CodexVoiceOutput");
    private final Consumer<RuntimeException> failure;
    private long lastArrival;
    private volatile long maxGap;

    VoiceReplyStream(Consumer<RuntimeException> failure) {
        this(failure, false);
    }

    VoiceReplyStream(Consumer<RuntimeException> failure, boolean desktop) {
        this.failure = failure;
        output = new VoiceReplyPlayer(desktop);
        packets = desktop ? null : new ArrayBlockingQueue<>(32);
        desktopQueue = desktop ? new DesktopQueue() : null;
    }

    void start() { worker.start(); }

    // The desktop socket also carries screen frames and heartbeat packets.
    // Drop old replies atomically, without ever waiting for AudioTrack to write.
    static final class DesktopQueue {
        private static final int LIMIT = 3; // Three 20 ms packets cover short bursts.
        private static final int MAX_AGE_MS = LIMIT * 20;
        private final ArrayDeque<Frame> queue = new ArrayDeque<>(LIMIT);

        private static final class Frame {
            final ByteString pcm;
            final long arrival;
            Frame(ByteString pcm, long arrival) { this.pcm = pcm; this.arrival = arrival; }
        }

        synchronized void offer(ByteString packet, long now) {
            if (queue.size() == LIMIT) queue.removeFirst();
            queue.addLast(new Frame(packet, now));
            notify();
        }

        synchronized ByteString poll(long now) {
            while (!queue.isEmpty()) {
                Frame frame = queue.removeFirst();
                if (now - frame.arrival < MAX_AGE_MS) return frame.pcm;
            }
            return null;
        }

        synchronized ByteString next(int timeoutMs) throws InterruptedException {
            long deadline = SystemClock.elapsedRealtime() + timeoutMs;
            while (queue.isEmpty()) {
                long remaining = timeoutMs == 0 ? 0 : deadline - SystemClock.elapsedRealtime();
                if (timeoutMs != 0 && remaining <= 0) return null;
                wait(remaining);
            }
            return poll(SystemClock.elapsedRealtime());
        }

        synchronized void clear() { queue.clear(); }
    }

    void enqueue(ByteString packet) {
        if (output.stopped) return;
        if (packet.size() <= 5 || packet.size() > 384005) throw new IllegalArgumentException("length");
        long now = SystemClock.elapsedRealtime();
        if (lastArrival != 0) maxGap = Math.max(maxGap, now - lastArrival);
        lastArrival = now;
        if (desktopQueue != null) {
            desktopQueue.offer(packet, now);
            return;
        }
        try {
            // Apply backpressure on prolonged stalls instead of silently dropping syllables.
            if (!packets.offer(packet, 500, TimeUnit.MILLISECONDS) && !output.stopped)
                throw new IllegalStateException("playback stalled");
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            if (!output.stopped) throw new IllegalStateException("interrupted", ex);
        }
    }

    void stop() {
        output.stop();
        clear();
        worker.interrupt();
    }

    private void clear() {
        if (desktopQueue != null) desktopQueue.clear();
        else packets.clear();
    }

    private void run() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
            if (desktopQueue != null) {
                boolean burst = false;
                while (!output.stopped) {
                    ByteString frame = desktopQueue.next(burst ? output.bufferMs : 0);
                    if (frame != null) output.play(frame);
                    else if (burst) output.finishBurst();
                    burst = frame != null;
                }
                return;
            }
            while (!output.stopped) {
                output.play(packets.take());
                ByteString next;
                while (!output.stopped &&
                       (next = packets.poll(output.bufferMs, TimeUnit.MILLISECONDS)) != null)
                    output.play(next);
                output.finishBurst();
            }
        } catch (InterruptedException ex) {
            if (!output.stopped) failure.accept(new IllegalStateException("interrupted", ex));
        } catch (RuntimeException ex) {
            if (!output.stopped) failure.accept(ex);
        } finally {
            output.stop();
            clear();
            try {
                Log.i("MacPilotVoice", "Playback underruns=" + output.underruns() + " maxGapMs=" + maxGap);
            } finally {
                output.release();
            }
        }
    }
}
