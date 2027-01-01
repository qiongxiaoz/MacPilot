package lab.macpilot;

import org.webrtc.*;
import java.util.concurrent.*;

class Negotiation implements PeerConnection.Observer {
    private final java.util.Set<String> candidates = new CopyOnWriteArraySet<>();
    private final CountDownLatch gathered = new CountDownLatch(1);
    static class Op implements SdpObserver {
        final CompletableFuture<SessionDescription> done = new CompletableFuture<>();
        public void onCreateSuccess(SessionDescription d) { done.complete(d); }
        public void onSetSuccess() { done.complete(null); }
        public void onCreateFailure(String s) { done.completeExceptionally(new IllegalStateException()); }
        public void onSetFailure(String s) { onCreateFailure(s); }
        SessionDescription waitFor() throws Exception { return done.get(4,TimeUnit.SECONDS); }
    }
    String answer(PeerConnection pc, String offer, String route) throws Exception {
        Op remote = new Op(), create = new Op(), local = new Op();
        pc.setRemoteDescription(remote,new SessionDescription(SessionDescription.Type.OFFER,offer));
        remote.waitFor();
        pc.createAnswer(create,new MediaConstraints());
        pc.setLocalDescription(local,create.waitFor());
        local.waitFor();
        gathered.await(4,TimeUnit.SECONDS);
        StringBuilder raw = new StringBuilder(pc.getLocalDescription().description);
        for (String candidate : candidates) {
            if (raw.indexOf(candidate) < 0) raw.append("a=").append(candidate).append("\r\n");
        }
        return Signal.compact(raw.toString(),route);
    }
    public void onIceGatheringChange(PeerConnection.IceGatheringState s) {
        if (s==PeerConnection.IceGatheringState.COMPLETE) gathered.countDown();
    }
    public void onSignalingChange(PeerConnection.SignalingState s) {}
    public void onIceConnectionChange(PeerConnection.IceConnectionState s) {}
    public void onIceConnectionReceivingChange(boolean r) {}
    public void onIceCandidate(IceCandidate c) { candidates.add(c.sdp); }
    public void onIceCandidatesRemoved(IceCandidate[] c) {}
    public void onAddStream(MediaStream s) {}
    public void onRemoveStream(MediaStream s) {}
    public void onDataChannel(DataChannel c) {}
    public void onRenegotiationNeeded() {}
}
