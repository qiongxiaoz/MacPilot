package io.github.kisara115522.diverelay;

/** Link serializes transitions. The microphone thread also polls the volatile fields. */
final class TalkPress {
    private int serial;
    private volatile int current;
    private volatile boolean muted;
    private volatile boolean paused;
    private volatile int muteVersion;
    private long started, pausedAt, probeAt, captureDeadline;
    private int probe;
    private boolean accepted, duplex, duplexReady, grace, retry;
    static final int FRESH_MS=350;

    int id() { return current; }

    int begin(long now,long lastTick,boolean enabled) {
        return begin(now,lastTick,enabled,false);
    }

    int begin(long now,long lastTick,boolean enabled,boolean requestDuplex) {
        return begin(now,lastTick,enabled,requestDuplex,false);
    }

    int begin(long now,long lastTick,boolean enabled,boolean requestDuplex,boolean voiceGrace) {
        if(current!=0 || !enabled || now-lastTick>=(voiceGrace?5000:FRESH_MS))return 0;
        started=now;
        grace=voiceGrace;
        accepted=duplexReady=false;
        duplex=requestDuplex;
        current=++serial;
        if(now-lastTick>=FRESH_MS) {
            pause(lastTick);
            retry=true;
        }
        return current;
    }

    boolean duplex() { return current!=0 && duplex; }
    boolean duplex(int press) { return duplex() && press==current; }

    // The host grants the press before starting its output tap. Both acknowledgments
    // must belong to this press. A duplicate ready must not start another microphone.
    boolean startDuplex(int press) {
        if(!duplex(press) || !accepted || duplexReady)return false;
        duplexReady=true;
        return true;
    }

    boolean acceptsReply(int press) { return duplexReady && duplex(press) && !paused; }
    boolean blocksPointer() { return current!=0 && !duplexReady; }

    boolean muted() { return muted; }
    boolean paused() { return paused; }
    boolean showPause(long now) { return paused && now-pausedAt>=1000; }

    private void pause(long since) {
        if(!paused) {
            pausedAt=since;
            captureDeadline=0;
            paused=true;
            muteVersion++;
        }
    }

    void silence(long now,long lastTick) {
        if(grace && current!=0 && now-lastTick>=FRESH_MS) {
            pause(lastTick);
            probe=0;
        }
    }

    // A backlogged tick alone must never authorize fresh capture. Require the
    // host to acknowledge a pong transmitted after this pause, for this press.
    void tick(long now,long lastTick,int beacon,int ack,boolean hostPaused,int hostPress) {
        if(!grace || current==0)return;
        silence(now,lastTick);
        if(hostPaused)pause(now);
        if(!paused)return;
        if(probe==0 || now-probeAt>=FRESH_MS) {
            probe=beacon;
            probeAt=now;
        }else if(accepted && current==hostPress && !hostPaused && ack>=probe && ack<beacon) {
            paused=false;
            probe=0;
        }
    }
    int muteVersion() { return muteVersion; }
    void setMuted(boolean value) {
        if(!duplex() || value==muted)return;
        muted=value;
        captureDeadline=0;
        // An entire mute/unmute can happen during a single blocking mic read.
        // Invalidate that read and restart capture to discard buffered samples.
        if(value)muteVersion++;
    }
    boolean canSend(int press,int version) {
        return authorized(press) && (!duplex || duplexReady) && !muted && !paused && muteVersion==version;
    }

    // Silence is still a successful read. Only a stalled recorder is an error.
    void captured(long now) { captureDeadline=now+3000; }
    boolean recorderStalled(long now) {
        if(!canSend(current,muteVersion))return false;
        if(captureDeadline==0)captured(now);
        return now>=captureDeadline;
    }

    boolean hasMicRoom(long queuedBytes) {
        // Two queued 10 ms mic frames plus space for desktop acknowledgements.
        return queuedBytes <= (duplex ? 2048 : 4096);
    }

    boolean expired(long now,long lastTick) {
        return current!=0 && (now-lastTick>=(grace?5000:FRESH_MS) || (!accepted && now-started>=(grace?5000:450))
                || (duplex && !duplexReady && now-started>=12000));
    }

    boolean denied(int granted,int rejected) {
        if(current==0)return false;
        if(granted==current)accepted=true;
        return rejected==current;
    }

    boolean authorized(int press) {
        return press!=0 && current==press && accepted;
    }

    record Resume(int press,boolean duplex,boolean muted) {}

    Resume snapshot() {
        return authorized(current) ? new Resume(current,duplex,muted) : null;
    }

    boolean retryStale(int rejected) {
        if(!grace || accepted || current==0 || rejected!=current)return false;
        pause(started);
        probe=0;
        retry=true;
        return true;
    }

    boolean takeRetry() {
        boolean pending=retry;
        retry=false;
        return pending && current!=0 && !accepted;
    }

    boolean lost(boolean enabled,int hostPress) {
        // A heartbeat may have been queued before the host received "down".
        return current!=0 && (!enabled || (accepted && hostPress!=current));
    }

    int end() {
        int old=current;
        current=0;
        muted=paused=retry=false;
        captureDeadline=0;
        probe=0;
        return old;
    }
}
