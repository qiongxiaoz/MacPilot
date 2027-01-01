package io.github.kisara115522.diverelay;

import java.net.*;
import javax.net.ssl.*;

public final class ResumeRouteTest {
    public static void main(String[] args){
        assert ResumeRoute.select(false,true,"wifi",true)==ResumeRoute.ORIGINAL;
        assert ResumeRoute.select(true,false,"cellular",true)==ResumeRoute.ORIGINAL;
        assert ResumeRoute.select(true,true,"vpn",true)==ResumeRoute.ORIGINAL;
        // Default network may disappear briefly between Wi-Fi and 5G.
        assert ResumeRoute.select(true,true,"offline",true)==ResumeRoute.WAIT_NETWORK;
        assert ResumeRoute.select(true,false,"offline",true)==ResumeRoute.ORIGINAL;
        assert ResumeRoute.select(false,true,"offline",true)==ResumeRoute.ORIGINAL;
        // The 5-second desktop deadline starts with ticks, not with discovery or O.
        assert ResumeRoute.timeout(true,false,false)==45000;
        assert ResumeRoute.timeout(true,true,false)==12000;
        assert ResumeRoute.timeout(false,false,false)==12000;
        assert ResumeRoute.timeout(true,true,true)==5000;
        assert ResumeRoute.select(true,true,"unknown",true)==ResumeRoute.ORIGINAL;
        assert ResumeRoute.select(true,true,"cellular",true)==ResumeRoute.DIRECT;
        assert ResumeRoute.select(true,true,"cellular",false)==ResumeRoute.TRY_ORIGINAL;
        // During network handover the previous Mac session may still hold its short lease.
        assert ResumeRoute.recoverClose(1013,false);
        assert !ResumeRoute.recoverClose(1013,true);
        assert ResumeRoute.recoverClose(4002,true);
        assert ResumeRoute.recoverClose(1001,true);
        assert ResumeRoute.recoverClose(1006,true);
        assert ResumeRoute.recoverClose(1011,true);
        assert ResumeRoute.recoverClose(1012,true);
        assert !ResumeRoute.recoverClose(4003,false);
        assert !ResumeRoute.recoverClose(1008,true);
        assert !ResumeRoute.recoverClose(1002,true);
        assert !ResumeRoute.recoverClose(1008,false);
        assert !ResumeRoute.recoverClose(4001,true);
        assert !ResumeRoute.recoverClose(1000,true);
        ResumeRoute wifi=ResumeRoute.select(true,true,"wifi",true);
        assert wifi==ResumeRoute.TRY_ORIGINAL;
        assert wifi.retryDirect(false,false,new ConnectException());
        assert wifi.retryDirect(false,false,new SocketTimeoutException());
        assert !wifi.retryDirect(false,true,new SocketTimeoutException());
        assert !wifi.retryDirect(true,false,new ConnectException());
        SSLHandshakeException tls=new SSLHandshakeException("untrusted");
        assert !wifi.retryDirect(false,false,tls);
        assert !wifi.retryDirect(false,false,new ConnectException().initCause(tls));
        assert !wifi.retryDirect(false,false,new SocketTimeoutException().initCause(new SecurityException()));
        assert !wifi.retryDirect(false,false,new ProtocolException());
        assert !wifi.retryDirect(false,false,new SecurityException());
        assert !ResumeRoute.ORIGINAL.retryDirect(false,false,new ConnectException());
        assert ResumeRoute.path("/stream") && ResumeRoute.path("/control")
            && ResumeRoute.path("/codex-voice") && ResumeRoute.path("/codex-project")
            && ResumeRoute.path("/codex-history") && ResumeRoute.path("/files");
        assert !ResumeRoute.path("/desktop-status") && !ResumeRoute.path("/vnc");
        System.out.println("PASS route preference, authentication boundaries, VPN and service scope");
    }
}
