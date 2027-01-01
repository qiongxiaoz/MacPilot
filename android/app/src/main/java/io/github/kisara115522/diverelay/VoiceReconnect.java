package io.github.kisara115522.diverelay;

import java.io.IOException;
import java.net.ProtocolException;

/** Retry only within the current foreground call's Mac retention window. */
final class VoiceReconnect {
    static final long GRACE_MS = 60000;
    static final long NOTICE_MS = 1000;
    private static final int[] DELAYS = {0, 300, 650, 1250, 2500, 4000};
    private long deadline;
    private int attempts;

    static final class Heartbeat {
        private volatile long last = -1;
        void received(long now) {last=now;}
        boolean stalled(long now) {return last>=0 && now-last>=NOTICE_MS;}
        boolean expired(long now) {return last>=0 && now-last>=5000;}
    }

    static boolean transientFailure(Throwable error) {
        if (!(error instanceof IOException) || ResumeRoute.denied(error)) return false;
        for (int i=0; error!=null && i<10; i++,error=error.getCause())
            if (error instanceof ProtocolException) return false;
        return true;
    }

    static boolean recoverClose(int code, boolean reattaching) {
        return ResumeRoute.recoverClose(code,!reattaching);
    }

    long remaining(long now) { return Math.max(0, deadline - now); }
    long noticeAfter(long now) { return Math.max(0, remaining(now) - GRACE_MS + NOTICE_MS); }

    int nextDelay(long now, boolean wasLive) {
        if (wasLive) {
            deadline = now + GRACE_MS;
            attempts = 0;
        }
        if (remaining(now)<=1) return -1;
        int delay=DELAYS[Math.min(attempts++,DELAYS.length-1)];
        return (int)Math.min(delay, remaining(now)-1);
    }
}
