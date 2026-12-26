package io.github.kisara115522.diverelay;

import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import okio.ByteString;

/** One per call. The socket reader can accept bursts while AudioTrack blocks. */
final class VoiceReplyStream {
    final VoiceReplyPlayer output = new VoiceReplyPlayer();
    private final ArrayBlockingQueue<ByteString> packets = new ArrayBlockingQueue<>(32);
    private final Thread worker = new Thread(this::run, "CodexVoiceOutput");
    private final Consumer<RuntimeException> failure;
    private long lastArrival;
    private volatile long maxGap;

    VoiceReplyStream(Consumer<RuntimeException> failure) {
        this.failure = failure;
    }

    void start() { worker.start(); }

    void enqueue(ByteString packet) {
        if (output.stopped) return;
        if (packet.size() <= 5 || packet.size() > 384005) throw new IllegalArgumentException("length");
        long now = SystemClock.elapsedRealtime();
        if (lastArrival != 0) maxGap = Math.max(maxGap, now - lastArrival);
        lastArrival = now;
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
        packets.clear();
        worker.interrupt();
    }

    private void run() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
            while (!output.stopped) {
                output.play(packets.take());
                ByteString next;
                while (!output.stopped &&
                       (next = packets.poll(VoiceReplyPlayer.BUFFER_MS, TimeUnit.MILLISECONDS)) != null)
                    output.play(next);
                output.finishBurst();
            }
        } catch (InterruptedException ex) {
            if (!output.stopped) failure.accept(new IllegalStateException("interrupted", ex));
        } catch (RuntimeException ex) {
            if (!output.stopped) failure.accept(ex);
        } finally {
            output.stop();
            packets.clear();
            try {
                Log.i("MacPilotVoice", "Playback underruns=" + output.underruns() + " maxGapMs=" + maxGap);
            } finally {
                output.release();
            }
        }
    }
}
