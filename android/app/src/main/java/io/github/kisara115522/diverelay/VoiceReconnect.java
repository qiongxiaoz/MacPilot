package io.github.kisara115522.diverelay;

import java.io.IOException;
import java.net.ProtocolException;
import javax.net.ssl.SSLException;

/** Limit reconnects for one foreground project call. Times are elapsed-realtime ms. */
final class VoiceReconnect {
    private static final int[] DELAYS = {1000, 3000, 6000};
    private long deadline;
    private int attempts;

    static boolean transientFailure(Throwable error) {
        return error instanceof IOException && !(error instanceof ProtocolException)
                && !(error instanceof SSLException);
    }

    long remaining(long now) { return Math.max(0, deadline - now); }

    int nextDelay(long now, boolean wasLive) {
        if (deadline == 0 || (wasLive && now >= deadline)) {
            deadline = now + 60000;
            attempts = 0;
        }
        if (attempts == DELAYS.length || remaining(now) <= DELAYS[attempts]) return -1;
        return DELAYS[attempts++];
    }
}
