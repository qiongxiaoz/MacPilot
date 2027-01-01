package io.github.kisara115522.diverelay;

public final class DesktopRecoveryTest {
    public static void main(String[] args){
        DesktopRecovery retry=new DesktopRecovery();
        assert !retry.matches("key","mac","pin");
        retry.bind("key","mac","pin",false);
        assert retry.matches("key","mac","pin") && !retry.tools();
        assert !retry.matches("other","mac","pin");
        assert !retry.matches("key","other","pin");
        assert !retry.matches("key","mac","other");
        assert !retry.pending();
        assert retry.next(100,false)==200 && retry.pending();
        assert retry.untilNotice(100)==1000 && retry.untilNotice(1099)==1;
        // Fast failures do not push the notice deadline back.
        assert retry.next(300,false)==1000 && retry.untilNotice(1100)==0;
        assert retry.next(1300,false)==2000;
        assert retry.next(3300,false)==4000;
        assert retry.next(7300,false)==8000;
        for(int n=0;n<100;n++)assert retry.next(15300+n*16000,false)==16000;
        retry.online();
        assert !retry.pending();
        assert retry.next(1800000,true)==200 && retry.untilNotice(1800000)==0;
        retry.cancel();
        assert !retry.pending() && !retry.matches("key","mac","pin");
        retry.bind("key","mac","",true);
        assert retry.tools() && retry.matches("key","mac","");
        assert retry.next(5000,false)==200;
        retry.cancel();
        assert !retry.tools();
        retry.bind("key","mac","pin",false);
        retry.armVoice();
        retry.interruptedVoice(true,true,true);
        retry.next(1,false);
        retry.next(201,false);
        retry.online();
        assert retry.takeVoice(true)==DesktopRecovery.Voice.MUTED;
        assert retry.takeVoice(true)==DesktopRecovery.Voice.OFF;
        retry.armVoice();
        retry.interruptedVoice(true,true,false);
        retry.stopVoice();
        assert retry.takeVoice(true)==DesktopRecovery.Voice.OFF;
        retry.armVoice();
        retry.interruptedVoice(true,false,false);
        assert retry.takeVoice(false)==DesktopRecovery.Voice.OFF;
        assert retry.takeVoice(true)==DesktopRecovery.Voice.OFF;
        retry.armVoice();
        retry.interruptedVoice(false,true,false);
        assert retry.takeVoice(true)==DesktopRecovery.Voice.OFF;
        retry.armVoice();
        retry.interruptedVoice(true,false,true);
        assert retry.takeVoice(true)==DesktopRecovery.Voice.OFF;
        retry.armVoice();
        retry.interruptedVoice(true,false,false);
        assert retry.takeVoice(true)==DesktopRecovery.Voice.OPEN;
        retry.armVoice();
        retry.interruptedVoice(true,true,false);
        assert retry.takeVoice(true)==DesktopRecovery.Voice.DUPLEX;
        retry.armVoice();
        retry.interruptedVoice(true,true,false);
        retry.bind("new","mac","pin",false);
        assert retry.takeVoice(true)==DesktopRecovery.Voice.OFF;
        retry.bind("key","mac","pin",true);
        retry.armVoice();
        retry.interruptedVoice(true,true,false);
        assert retry.takeVoice(true)==DesktopRecovery.Voice.OFF;
        retry.bind("key","mac","pin",false);
        retry.armVoice();
        retry.stopVoice(); // Focus loss may beat the queued socket callback.
        retry.interruptedVoice(true,true,false);
        assert retry.takeVoice(true)==DesktopRecovery.Voice.OFF;
        System.out.println("PASS desktop and tools retries, bounded backoff and cancellation");
    }
}
