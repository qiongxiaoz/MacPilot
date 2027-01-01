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
        assert !talk.muted() && !talk.canSend(plain,talk.muteVersion());
        assert !talk.denied(plain,0) && talk.blocksPointer();
        assert talk.canSend(plain,talk.muteVersion());
        assert !talk.acceptsReply(active) && !talk.startDuplex(plain);
        System.out.println("PASS duplex grant, startup timeout, press isolation, duplicate ready, mute races and pointer gating");
        pausedDuringDesktopJitter();
        heldDuringJitter();
        longCall();
    }

    private static void longCall() {
        TalkPress talk=new TalkPress();
        int p=talk.begin(100,100,true,true,true);
        assert !talk.denied(p,0) && talk.startDuplex(p);
        long last=100;
        for(int tick=1;tick<=30001;tick++) {
            boolean stalled=tick%1000==0;
            long now=last+(stalled?1300:120);
            talk.silence(now,last);
            assert !talk.expired(now,last);
            talk.tick(now,last,tick,tick-1,false,p);
            assert talk.showPause(now)==stalled;
            assert talk.canSend(p,talk.muteVersion())!=stalled;
            if(!stalled)talk.captured(now);
            assert !talk.recorderStalled(now);
            last=now;
        }
        assert talk.end()==p;
        System.out.println("PASS simulated hour with 30 heartbeat stalls");
    }

    private static void heldDuringJitter() {
        TalkPress talk = new TalkPress();
        int press=talk.begin(100,100,true,false,true);
        assert !talk.canSend(press,talk.muteVersion()) && !talk.authorized(press);
        assert !talk.retryStale(press+1);
        assert talk.retryStale(press) && !talk.expired(600,100);
        assert talk.paused() && !talk.showPause(1099) && talk.showPause(1100);
        assert talk.takeRetry() && !talk.takeRetry();
        assert !talk.denied(press,0) && talk.authorized(press);
        assert !talk.retryStale(press);
        talk.tick(1600,100,18,1,false,press);
        assert talk.showPause(1600) && talk.paused() && !talk.canSend(press,talk.muteVersion());
        talk.tick(1700,1600,19,18,false,press);
        assert !talk.showPause(1700) && talk.canSend(press,talk.muteVersion());
        talk.silence(2400,1700);
        assert talk.end()==press && !talk.authorized(press);
        talk.tick(2500,1700,20,19,false,press);
        assert !talk.takeRetry() && !talk.canSend(press,talk.muteVersion());
        int pending=talk.begin(3000,3000,true,false,true);
        assert talk.retryStale(pending) && talk.expired(8000,7990);
        talk.end();
        assert !talk.takeRetry();
        System.out.println("PASS grant required, stale request retry, held microphone and release");
    }

    private static void pausedDuringDesktopJitter() {
        TalkPress talk = new TalkPress();
        int press = talk.begin(1000,980,true,true,true);
        assert !talk.denied(press,0) && talk.startDuplex(press);
        int old = talk.muteVersion();
        assert talk.canSend(press,old);
        talk.silence(1350,1000);
        assert !talk.expired(1350,1000);
        assert !talk.canSend(press,old) && !talk.acceptsReply(press);
        // Neither old queued replies nor a stale acknowledgment reopen either direction.
        talk.tick(1500,1000,8,7,false,press);
        talk.tick(1620,1500,9,7,false,press);
        assert !talk.canSend(press,talk.muteVersion()) && !talk.acceptsReply(press);
        talk.tick(1740,1620,10,9,false,press);
        assert talk.canSend(press,talk.muteVersion()) && !talk.canSend(press,old);
        assert talk.acceptsReply(press);
        talk.tick(1860,1740,11,10,true,press);
        assert !talk.canSend(press,talk.muteVersion());
        talk.setMuted(true);
        talk.tick(1980,1860,12,11,false,press);
        assert talk.muted() && talk.acceptsReply(press) && !talk.canSend(press,talk.muteVersion());
        talk.end();
        talk.tick(2100,1980,13,12,false,press);
        assert talk.id()==0 && !talk.canSend(press,talk.muteVersion());
        System.out.println("PASS paused desktop duplex, fresh pong, mute and release");
    }
}
