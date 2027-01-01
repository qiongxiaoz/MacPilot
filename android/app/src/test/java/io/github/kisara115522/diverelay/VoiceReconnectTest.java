package io.github.kisara115522.diverelay;

import java.io.IOException;
import java.net.ProtocolException;
import java.net.SocketTimeoutException;
import javax.net.ssl.SSLHandshakeException;

public final class VoiceReconnectTest {
    public static void main(String[] args) {
        shortDipIsSilentAndLongLossUsesEntireHostGrace();
        onlyTransientLossIsRetryable();
        VoiceReconnect.Heartbeat heartbeat=new VoiceReconnect.Heartbeat();
        assert !heartbeat.stalled(50000); // older host without acknowledgement support
        heartbeat.received(51000);
        assert !heartbeat.stalled(51999);
        assert heartbeat.stalled(52000);
        assert !heartbeat.expired(55999);
        heartbeat.received(55999);
        assert !heartbeat.stalled(56000);
        assert heartbeat.expired(60999);
        System.out.println("PASS voice recovery, no duplicate dial, bounded wait and authentication failures");
    }

    private static void shortDipIsSilentAndLongLossUsesEntireHostGrace() {
        VoiceReconnect policy=new VoiceReconnect();
        assert policy.nextDelay(100,true)==0;
        assert policy.noticeAfter(100)==1000;
        assert policy.noticeAfter(1099)==1;
        assert policy.noticeAfter(1100)==0;
        for(long now=1100;now<59000;now+=4000) {
            int delay=policy.nextDelay(now,false);
            assert delay>0 && delay<=4000;
            assert now+delay<60100;
        }
        assert policy.remaining(60100)==0;
        assert policy.nextDelay(60100,false)==-1;
        // Only another successfully established call starts a fresh recovery period.
        assert policy.nextDelay(62000,true)==0;
        assert policy.remaining(62000)==60000;
        assert policy.noticeAfter(62000)==1000;
    }

    private static void onlyTransientLossIsRetryable() {
        assert VoiceReconnect.transientFailure(new SocketTimeoutException());
        assert !VoiceReconnect.transientFailure(new IOException(new SSLHandshakeException("trust")));
        assert !VoiceReconnect.transientFailure(new IOException(new ProtocolException()));
        assert !VoiceReconnect.transientFailure(new IOException(new SecurityException()));
        assert VoiceReconnect.recoverClose(4002,false);
        assert VoiceReconnect.recoverClose(1012,false);
        assert VoiceReconnect.recoverClose(1013,true);
        for(int code:new int[]{1000,1008,4001,4003,4004}) {
            assert !VoiceReconnect.recoverClose(code,true);
            assert !VoiceReconnect.recoverClose(code,false);
        }
        assert !VoiceReconnect.recoverClose(1013,false);
    }
}
