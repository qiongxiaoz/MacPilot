package io.github.kisara115522.diverelay;

/** One foreground login. Only an authenticated locked status opens the viewer. */
final class DirectLoginState {
    private enum Phase { DISCOVERY, PAIR, CHALLENGE, PROMPT, PROOF, VIEWER, HD, CLOSED }
    enum Event { OPEN, STATUS, HANDOFF }
    private Phase phase=Phase.DISCOVERY;
    private long sequence;
    private boolean reading,retried;
    static final long WAKE_INTERVAL_MS=5500;
    private boolean wakeOffered,authenticated;
    private boolean memoryStarted;
    private byte[] pendingMemory;
    private long nextWake;

    private void require(boolean ok){
        if(!ok){close();throw new SecurityException();}
    }
    boolean retryDiscovery(Throwable error){
        // The last /stream may have just retired the physical pipe. Permit
        // one new discovery, never a second resume, challenge or sign-in.
        if(phase!=Phase.DISCOVERY || retried || !(error instanceof java.io.IOException)
                || error instanceof java.net.ProtocolException
                || error instanceof java.net.NoRouteToHostException || ResumeRoute.denied(error))return false;
        retried=true;
        return true;
    }
    void opened(){
        require(phase==Phase.DISCOVERY);
        phase=Phase.PAIR;
    }
    void challenge(String nonce){
        require(phase==Phase.PAIR && nonce.matches("[a-f0-9]{64}"));
        phase=Phase.CHALLENGE;
    }
    void unlockChallenge(String nonce){
        require(phase==Phase.CHALLENGE && nonce.matches("[a-f0-9]{64}"));
        phase=Phase.PROMPT;
    }
    void proof(){
        require(phase==Phase.PROMPT);
        phase=Phase.PROOF;
    }
    Event status(long next,boolean locked,boolean wakeDisplay){
        require(next==sequence+1 && (phase==Phase.PROOF || interactive() || phase==Phase.HD));
        sequence=next;
        if(phase==Phase.PROOF){
            require(locked);
            wakeOffered=wakeDisplay;
            phase=Phase.VIEWER;
            return Event.OPEN;
        }
        if(phase==Phase.HD)require(!locked);
        if(interactive() && !locked){
            pendingMemory=null;
            phase=Phase.HD;
            return Event.HANDOFF;
        }
        return Event.STATUS;
    }
    boolean interactive(){return phase==Phase.VIEWER;}
    // After handoff we may re-check /stream. Never retry a login or reuse a proof.
    boolean recoverDesktop(int closeCode){
        return phase==Phase.HD && ResumeRoute.recoverClose(closeCode,true);
    }
    boolean relocked(int closeCode){return phase==Phase.HD && closeCode==4001;}
    // The phone has signed a fresh challenge and the paired Mac has accepted
    // the proof for this locked session. Never unlock the vault on discovery.
    void beginMemory(){
        require(interactive() && !authenticated && !memoryStarted);
        memoryStarted=true;
    }
    void stageMemory(byte[] sealed){
        require(interactive() && memoryStarted && !authenticated && pendingMemory==null
                && sealed!=null && (sealed.length==256 || sealed.length==0));
        pendingMemory=sealed; // empty means forget on a successful manual sign-in
    }
    byte[] accountReady(){
        require(interactive() && !authenticated);
        authenticated=true;
        byte[] accepted=pendingMemory;
        pendingMemory=null;
        return accepted;
    }
    boolean canWake(){return interactive() && wakeOffered && authenticated;}
    boolean wake(long now){
        if(!canWake() || now<nextWake)return false;
        nextWake=now+WAKE_INTERVAL_MS;
        return true;
    }
    void read(){
        require(interactive() && !reading);
        reading=true;
    }
    void received(int size){
        require(interactive() && reading && size>0 && size<=65536);
        reading=false;
    }
    void close(){pendingMemory=null;phase=Phase.CLOSED;}
}
