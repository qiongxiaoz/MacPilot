package io.github.kisara115522.diverelay;

import okio.ByteString;

public final class TalkRecoveryTest {
    public static void main(String[] args) {
        onlyGrantedPressCanBeRememberedAndReconnectNeedsANewGrant();
        pausedAtHostRejectsLateAckAndDiscardsQueuedAudio();
        recorderTimeoutIgnoresIntentionalPauses();
        explicitPressDuringJitterWaitsForFreshTick();
        System.out.println("PASS fresh grant after reconnect, mute persistence and queued desktop audio");
    }

    private static void explicitPressDuringJitterWaitsForFreshTick() {
        TalkPress talk=new TalkPress();
        assert talk.begin(5100,100,true,true,true)==0;
        int p=talk.begin(600,100,true,true,true);
        assert p!=0 && talk.paused() && !talk.authorized(p);
        talk.end();
        assert !talk.takeRetry();
        p=talk.begin(700,100,true,true,true);
        talk.tick(810,100,50,20,false,0);
        assert talk.takeRetry() && !talk.takeRetry();
        assert !talk.denied(p,0) && talk.startDuplex(p);
        assert !talk.canSend(p,talk.muteVersion());
        talk.tick(930,810,51,50,false,p);
        assert talk.canSend(p,talk.muteVersion());
    }

    private static void recorderTimeoutIgnoresIntentionalPauses() {
        TalkPress talk=new TalkPress();
        int p=talk.begin(100,100,true,true,true);
        assert !talk.denied(p,0);
        assert !talk.recorderStalled(4100);
        assert talk.startDuplex(p);
        assert !talk.recorderStalled(4200);
        talk.captured(4300);
        assert !talk.recorderStalled(7299);
        talk.setMuted(true);
        assert !talk.recorderStalled(12000);
        talk.setMuted(false);
        assert !talk.recorderStalled(12100);
        talk.silence(12500,12100);
        assert !talk.recorderStalled(16000);
        talk.tick(16100,12100,11,10,false,p);
        talk.tick(16200,16100,12,11,false,p);
        assert !talk.recorderStalled(16200);
        assert talk.recorderStalled(19200);
        talk.end();
        assert !talk.recorderStalled(23000);
    }

    private static void onlyGrantedPressCanBeRememberedAndReconnectNeedsANewGrant() {
        TalkPress old=new TalkPress();
        int p=old.begin(10,10,true,true,true);
        assert old.snapshot()==null;
        assert !old.denied(p,0);
        assert old.startDuplex(p);
        old.setMuted(true);
        old.silence(5010,10);
        TalkPress.Resume saved=old.snapshot();
        old.end();
        assert old.snapshot()==null;
        assert p==saved.press();
        assert saved.duplex();
        assert saved.muted();

        TalkPress next=new TalkPress();
        int resumed=next.begin(5050,5050,true,saved.duplex(),true);
        next.setMuted(saved.muted());
        assert !next.startDuplex(resumed);
        assert !next.denied(resumed,0);
        assert next.startDuplex(resumed);
        assert !next.canSend(resumed,next.muteVersion());
        assert next.acceptsReply(resumed);
    }

    private static void pausedAtHostRejectsLateAckAndDiscardsQueuedAudio() {
        TalkPress talk=new TalkPress();
        int p=talk.begin(100,100,true,true,true);
        assert !talk.denied(p,0);
        assert talk.startDuplex(p);
        VoiceReplyStream.DesktopQueue queue=new VoiceReplyStream.DesktopQueue();
        queue.offer(ByteString.encodeUtf8("old"),190);
        talk.tick(200,100,2,1,true,p);
        assert talk.paused();
        queue.clear();
        assert queue.poll(210)==null;
        talk.tick(400,200,3,1,true,p);
        talk.tick(550,400,4,2,false,p);
        assert talk.paused();
        talk.tick(650,550,5,4,false,p);
        assert !talk.paused();
        assert talk.acceptsReply(p);
    }
}
