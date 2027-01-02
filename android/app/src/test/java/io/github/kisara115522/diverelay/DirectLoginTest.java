package io.github.kisara115522.diverelay;

import static io.github.kisara115522.diverelay.DirectLoginState.Event.*;

/** No password or screen bytes are needed to exercise the unlock gate. */
public final class DirectLoginTest {
    private static final String NONCE="af".repeat(32);
    private static void reject(Runnable action) {
        try {action.run();throw new AssertionError("unexpected login transition");}
        catch(SecurityException expected) { }
    }
    private static DirectLoginState signed(){
        DirectLoginState gate=new DirectLoginState();
        gate.opened();
        gate.challenge(NONCE);
        gate.unlockChallenge("bc".repeat(32));
        gate.proof();
        return gate;
    }
    public static void main(String[] args) {
        var hd=signed();
        assert !hd.relocked(4001);
        assert !hd.recoverDesktop(4002);
        hd.status(1,true,false);
        assert !hd.recoverDesktop(1006);
        assert hd.status(2,false,false)==HANDOFF;
        assert hd.recoverDesktop(4002) && hd.recoverDesktop(1006);
        assert hd.relocked(4001) && !hd.relocked(1008);
        assert !hd.retryDiscovery(new java.net.SocketTimeoutException());
        for (int terminal : new int[]{1000,1002,1008,4001}) assert !hd.recoverDesktop(terminal);
        hd.close();
        assert !hd.recoverDesktop(4002);
        // The ordinary websocket factory must never send login traffic over a LAN fallback.
        assert !ResumeRoute.path("/screen-login");
        assert ResumeRoute.login(true,true,"cellular")==ResumeRoute.DIRECT;
        assert ResumeRoute.login(true,true,"wifi")==ResumeRoute.DIRECT;
        assert ResumeRoute.login(true,true,"unknown")==ResumeRoute.WAIT_NETWORK;
        assert ResumeRoute.login(true,true,"offline")==ResumeRoute.WAIT_NETWORK;
        assert ResumeRoute.login(true,false,"wifi")==ResumeRoute.WAIT_NETWORK;
        assert ResumeRoute.login(false,true,"cellular")==ResumeRoute.WAIT_NETWORK;
        // The old transport may still be retiring when the user taps Continue.
        var retry=new DirectLoginState();
        assert retry.retryDiscovery(new java.io.IOException("no lease"));
        assert !retry.retryDiscovery(new java.net.SocketTimeoutException());
        var opening=new DirectLoginState();
        opening.opened();
        assert !opening.retryDiscovery(new java.io.IOException());
        assert !signed().retryDiscovery(new java.io.IOException());
        retry=new DirectLoginState();
        assert !retry.retryDiscovery(new javax.net.ssl.SSLException("certificate rejected"));
        assert !retry.retryDiscovery(new java.net.ProtocolException());
        assert !retry.retryDiscovery(new java.io.IOException(new SecurityException()));
        assert !retry.retryDiscovery(new java.net.NoRouteToHostException());
        retry.close();
        assert !retry.retryDiscovery(new java.io.IOException());
        DirectLoginState gate=new DirectLoginState();
        assert !gate.interactive();
        // A wake needs both an explicit first-status capability and the
        // offline viewer's completed account authentication.
        var legacy=signed();
        legacy.status(1,true,false);
        legacy.accountReady();
        legacy.status(2,true,true);
        assert !legacy.canWake() && !legacy.wake(10000);
        var waking=signed();
        assert !waking.wake(10000);
        waking.status(1,true,true);
        assert !waking.canWake() && !waking.wake(10000);
        waking.accountReady();
        assert waking.canWake() && waking.wake(10000);
        waking.status(2,true,false);
        assert !waking.wake(10001) && !waking.wake(14999);
        assert waking.wake(16000);
        assert waking.status(3,false,false)==HANDOFF;
        assert !waking.canWake() && !waking.wake(22000);
        var cancelled=signed();
        cancelled.status(1,true,true);
        cancelled.accountReady();
        cancelled.close();
        assert !cancelled.canWake() && !cancelled.wake(22000);
        reject(()->new DirectLoginState().status(1,true,false));
        reject(()->new DirectLoginState().unlockChallenge(NONCE));
        reject(()->new DirectLoginState().challenge(NONCE));
        var malformed=new DirectLoginState();
        malformed.opened();
        reject(()->malformed.challenge("short"));
        gate.opened();
        gate.challenge(NONCE);
        gate.unlockChallenge(NONCE);
        assert !gate.interactive();
        gate.close();
        reject(gate::proof);
        assert !gate.interactive();
        reject(signed()::proof);
        reject(()->signed().status(1,false,false));
        reject(()->signed().read());
        DirectLoginState login=signed();
        assert login.status(1,true,false)==OPEN && login.interactive();
        login.read();
        login.received(65536);
        assert login.status(2,true,false)==STATUS;
        login.read();
        assert login.status(3,false,false)==HANDOFF && !login.interactive();
        assert login.status(4,false,false)==STATUS;
        reject(()->login.status(5,true,false));
        assert !login.interactive();
        DirectLoginState replay=signed();
        assert replay.status(1,true,false)==OPEN;
        reject(()->replay.status(1,true,false));
        assert !replay.interactive();
        DirectLoginState data=signed();
        assert data.status(1,true,false)==OPEN;
        reject(()->data.received(1));
        DirectLoginState large=signed();
        assert large.status(1,true,false)==OPEN;
        large.read();
        reject(()->large.received(65537));
        System.out.println("PASS one-shot login proof, cancellation, replay, HD handoff and locked viewer flow control");
    }
}
