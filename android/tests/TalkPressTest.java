package io.github.kisara115522.diverelay;

/** Run with assertions enabled. No microphone, clock or socket required. */
public final class TalkPressTest {
    public static void main(String[] args) {
        TalkPress talk=new TalkPress();
        assert talk.begin(500,150,true)==0;
        assert talk.begin(500,500,false)==0;
        int first=talk.begin(500,500,true);
        assert first>0 && talk.begin(520,500,true)==0;
        assert talk.blocksPointer() && !talk.startDuplex(first) && !talk.acceptsReply(first);
        assert !talk.lost(true,0);
        assert !talk.expired(949,910);
        assert talk.expired(950,910);
        assert talk.end()==first && talk.end()==0;
        int second=talk.begin(1000,995,true);
        assert second!=first && second>0;
        assert !talk.denied(first,0) && !talk.denied(0,first);
        assert !talk.lost(true,first);
        assert !talk.denied(second,0);
        assert !talk.startDuplex(second) && talk.blocksPointer();
        assert !talk.lost(true,second) && !talk.expired(1600,1500);
        assert talk.expired(1850,1500);
        assert talk.lost(true,0) && talk.lost(true,first);
        assert talk.lost(false,second);
        assert talk.end()==second;
        int third=talk.begin(2000,1990,true);
        assert talk.denied(0,third);
        assert talk.end()==third && !talk.denied(0,third);
        assert !talk.expired(3000,2000);
        System.out.println("PASS stale start, missing grant, active timeout, revocation, late replies and release");

        assert talk.begin(3000,3000,false,true)==0;
        int pending=talk.begin(3000,3000,true,true);
        assert talk.duplex(pending) && !talk.duplex(second);
        assert !talk.startDuplex(pending) && talk.blocksPointer();
        assert !talk.denied(pending,0);
        assert !talk.canSend(pending,talk.muteVersion());
        assert !talk.acceptsReply(pending) && !talk.startDuplex(second);
        assert !talk.expired(14999,14990) && talk.expired(15000,14990);
        assert talk.end()==pending && !talk.startDuplex(pending);
        int active=talk.begin(16000,15900,true,true);
        assert !talk.denied(active,0);
        assert talk.startDuplex(active) && !talk.startDuplex(active);
        assert talk.acceptsReply(active) && !talk.acceptsReply(pending);
        assert !talk.blocksPointer() && !talk.expired(46000,45900);
        int version=talk.muteVersion();
        assert talk.canSend(active,version);
        assert talk.hasMicRoom(2*972+64) && !talk.hasMicRoom(3*972);
        talk.setMuted(true);
        assert talk.muted() && !talk.canSend(active,version) && talk.acceptsReply(active);
        talk.setMuted(false);
        assert !talk.muted() && !talk.canSend(active,version);
        assert talk.canSend(active,talk.muteVersion());
        talk.setMuted(true);
        assert talk.expired(46250,45900) && talk.lost(true,pending);
        assert talk.end()==active && !talk.muted() && !talk.acceptsReply(active);
        int plain=talk.begin(47000,47000,true);
        assert talk.hasMicRoom(4096) && !talk.hasMicRoom(4097);
        talk.setMuted(true);
        assert !talk.muted() && talk.canSend(plain,talk.muteVersion());
        assert !talk.denied(plain,0) && talk.blocksPointer();
        assert !talk.acceptsReply(active) && !talk.startDuplex(plain);
        System.out.println("PASS duplex grant, startup timeout, press isolation, duplicate ready, mute races and pointer gating");
    }
}
