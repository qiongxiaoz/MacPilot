package io.github.kisara115522.diverelay;

/** Link serializes transitions. The microphone thread also polls the volatile fields. */
final class TalkPress {
    private int serial;
    private volatile int current;
    private volatile boolean muted;
    private volatile int muteVersion;
    private long started;
    private boolean accepted, duplex, duplexReady;

    int id() { return current; }

    int begin(long now,long lastTick,boolean enabled) {
        return begin(now,lastTick,enabled,false);
    }

    int begin(long now,long lastTick,boolean enabled,boolean requestDuplex) {
        if(current!=0 || !enabled || now-lastTick>=350)return 0;
        started=now;
        accepted=duplexReady=false;
        duplex=requestDuplex;
        current=++serial;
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

    boolean acceptsReply(int press) { return duplexReady && duplex(press); }
    boolean blocksPointer() { return current!=0 && !duplexReady; }

    boolean muted() { return muted; }
    int muteVersion() { return muteVersion; }
    void setMuted(boolean value) {
        if(!duplex() || value==muted)return;
        muted=value;
        // An entire mute/unmute can happen during a single blocking mic read.
        // Invalidate that read and restart capture to discard buffered samples.
        if(value)muteVersion++;
    }
    boolean canSend(int press,int version) {
        return press!=0 && current==press && (!duplex || duplexReady) && !muted && muteVersion==version;
    }

    boolean hasMicRoom(long queuedBytes) {
        // Two queued 10 ms mic frames plus space for desktop acknowledgements.
        return queuedBytes <= (duplex ? 2048 : 4096);
    }

    boolean expired(long now,long lastTick) {
        return current!=0 && (now-lastTick>=350 || (!accepted && now-started>=450)
                || (duplex && !duplexReady && now-started>=12000));
    }

    boolean denied(int granted,int rejected) {
        if(current==0)return false;
        if(granted==current)accepted=true;
        return rejected==current;
    }

    boolean lost(boolean enabled,int hostPress) {
        // A heartbeat may have been queued before the host received "down".
        return current!=0 && (!enabled || (accepted && hostPress!=current));
    }

    int end() {
        int old=current;
        current=0;
        muted=false;
        return old;
    }
}
