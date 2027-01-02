package io.github.kisara115522.diverelay;

/** Playback progress after the first displayed frame. ACKs only release the sender's window. */
final class VideoProgress {
    enum Action { NONE, KEY, RESET, RECONNECT }
    private long last=-1, nextKey;
    private boolean reset;

    synchronized void rendered(long now){
        last=now;
        nextKey=now+1000;
        reset=false;
    }

    synchronized boolean stalled(long now){
        return last>=0 && now-last>=1000;
    }

    synchronized Action check(long now){
        if(!stalled(now))return Action.NONE;
        if(now-last>=5000)return Action.RECONNECT;
        if(!reset && now-last>=2000){
            reset=true;
            nextKey=now+1000;
            return Action.RESET;
        }
        if(now<nextKey)return Action.NONE;
        nextKey=now+1000;
        return Action.KEY;
    }
}
