package io.github.kisara115522.diverelay;

import static io.github.kisara115522.diverelay.VideoProgress.Action.*;

public final class VideoProgressTest {
    public static void main(String[] args){
        VideoProgress video=new VideoProgress();
        // Tools and the initial handshake have no rendered desktop.
        assert video.check(60000)==NONE && !video.stalled(60000);
        video.rendered(61000);
        assert !video.stalled(61999) && video.check(61999)==NONE;
        assert video.stalled(62000) && video.check(62000)==KEY;
        assert video.check(62100)==NONE;
        assert video.check(63000)==RESET;
        assert video.check(63001)==NONE;
        assert video.check(64000)==KEY;
        assert video.check(66000)==RECONNECT;
        video.rendered(66001);
        assert !video.stalled(66001) && video.check(66001)==NONE;
        assert video.check(68001)==RESET;
        video.rendered(68002);
        assert video.check(68003)==NONE;
        System.out.println("PASS video recovery depends on decoder output, not packet ACK or heartbeat");
    }
}
