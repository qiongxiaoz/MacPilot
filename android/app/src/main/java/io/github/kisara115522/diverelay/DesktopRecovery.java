package io.github.kisara115522.diverelay;

/** Main-thread state for one paired desktop or standalone tools session. */
final class DesktopRecovery {
    private String alias,origin,pin;
    private boolean tools;
    private int attempt;
    private long notifyAt;

    void bind(String alias,String origin,String pin,boolean tools){
        cancel();
        if(alias==null || alias.isEmpty() || origin==null || origin.isEmpty() || pin==null)return;
        this.alias=alias;
        this.origin=origin;
        this.pin=pin;
        this.tools=tools;
    }

    boolean matches(String alias,String origin,String pin){
        return this.alias!=null && this.alias.equals(alias) && this.origin.equals(origin) && this.pin.equals(pin);
    }

    boolean tools(){return tools;}
    boolean pending(){return attempt!=0;}
    int attempt(){return attempt;}

    long next(long now,boolean alreadyNotified){
        if(!pending())notifyAt=now+(alreadyNotified ? 0 : 1000);
        long delay=attempt==0 ? 200 : 1000L<<Math.min(4,attempt-1);
        if(attempt<Integer.MAX_VALUE)attempt++;
        return delay;
    }

    long untilNotice(long now){return Math.max(0,notifyAt-now);}

    void online(){attempt=0;}

    // A one-shot request only. Never persist the authorization or remember a push-to-talk press.
    enum Voice { OFF, OPEN, DUPLEX, MUTED }
    private Voice voice=Voice.OFF;
    private boolean armed;

    void armVoice(){armed=alias!=null && !tools;}

    void interruptedVoice(boolean granted,boolean duplex,boolean muted){
        if(!armed || !granted || (!duplex && muted))voice=Voice.OFF;
        else if(!duplex)voice=Voice.OPEN;
        else voice=muted ? Voice.MUTED : Voice.DUPLEX;
        armed=false;
    }

    Voice voice(){return voice;}
    void stopVoice(){voice=Voice.OFF;armed=false;}

    Voice takeVoice(boolean allowed){
        Voice result=voice;
        stopVoice();
        return allowed ? result : Voice.OFF;
    }

    void cancel(){
        stopVoice();
        online();
        alias=origin=pin=null;
        tools=false;
    }
}
