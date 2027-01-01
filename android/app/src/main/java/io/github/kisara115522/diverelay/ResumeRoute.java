package io.github.kisara115522.diverelay;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

enum ResumeRoute {
    ORIGINAL, TRY_ORIGINAL, DIRECT, WAIT_NETWORK;

    static long timeout(boolean direct,boolean opened,boolean heartbeat){
        if(heartbeat)return 5000;
        return direct && !opened ? 45000 : 12000;
    }

    static boolean recoverClose(int code,boolean ready){
        // Heartbeat timeout, peer leaving, internal error, restart or short-lived slot contention.
        // Clean shutdown, authentication and lock responses are terminal.
        return code==4002 || code==1001 || code==1006 || code==1011 || code==1012
                || (code==1013 && !ready);
    }

    static ResumeRoute select(boolean resume,boolean provisioned,String network,boolean privateOrigin){
        if(!resume || !provisioned)return ORIGINAL;
        if("offline".equals(network))return WAIT_NETWORK;
        if("cellular".equals(network))return privateOrigin ? DIRECT : TRY_ORIGINAL;
        return "wifi".equals(network) ? TRY_ORIGINAL : ORIGINAL;
    }

    static ResumeRoute login(boolean resume,boolean provisioned,String network){
        return resume && provisioned && ("wifi".equals(network) || "cellular".equals(network))
                ? DIRECT : WAIT_NETWORK;
    }

    static boolean denied(Throwable cause){
        for(int i=0;cause!=null && i<10;i++,cause=cause.getCause()){
            if(cause instanceof javax.net.ssl.SSLException || cause instanceof SecurityException ||
                    cause instanceof java.security.GeneralSecurityException)return true;
        }
        return false;
    }

    boolean retryDirect(boolean opened,boolean receivedHttp,Throwable cause){
        // Only a reachability failure before any peer response may change transport.
        return this==TRY_ORIGINAL && !opened && !receivedHttp && !denied(cause) &&
                (cause instanceof ConnectException || cause instanceof NoRouteToHostException ||
                 cause instanceof UnknownHostException || cause instanceof SocketTimeoutException);
    }

    static boolean path(String path){
        return "/stream".equals(path) || "/control".equals(path) || "/codex-voice".equals(path)
                || "/codex-project".equals(path) || "/codex-history".equals(path) || "/files".equals(path);
    }
}
