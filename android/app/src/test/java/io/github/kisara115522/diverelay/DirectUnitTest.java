package io.github.kisara115522.diverelay;

import org.junit.Test;
import static org.junit.Assert.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static io.github.kisara115522.diverelay.DirectChannelsTest.*;
import lab.macpilot.DirectFramesTest;
import lab.macpilot.DirectRecordTest;

/** Run the portable Java checks both standalone and through AGP's standard unit test task. */
public final class DirectUnitTest {
    @Test public void framing() throws Exception { DirectFramesTest.main(new String[0]); }
    @Test public void savedDevice() { DirectRecordTest.main(new String[0]); }
    @Test public void desktopRecovery() { DesktopRecoveryTest.main(new String[0]); }
    @Test public void liveTyping() { LiveTypingTest.main(new String[0]); }
    @Test public void videoProgress() { VideoProgressTest.main(new String[0]); }
    @Test public void voiceReconnect() { VoiceReconnectTest.main(new String[0]); }
    @Test public void talkRecovery() { TalkRecoveryTest.main(new String[0]); }
    @Test public void routing() { ResumeRouteTest.main(new String[0]); }
    @Test public void channels() throws Exception { DirectChannelsTest.main(new String[0]); }
    @Test public void login() { DirectLoginTest.main(new String[0]); }
    @Test public void loginProof() throws Exception { LoginProofTest.main(new String[0]); }
    @Test public void loginMemory() throws Exception { LoginMemoryTest.main(new String[0]); }
    @Test public void lockedStreamToLoginToHD() throws Exception {
        Fake first=new Fake();
        DirectChannels locked=new DirectChannels(first);
        Reader notice=new Reader();
        locked.open(req("/stream"),notice);
        assertEquals("O1:/stream",first.writes.poll(2,SECONDS));
        assertEquals("T1:hello",first.writes.poll(2,SECONDS));
        locked.packet('T',1,"locked".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        locked.packet('C',1,new byte[]{15,(byte)161});
        assertEquals("locked",notice.events.poll(2,SECONDS));
        assertEquals("close4001",notice.events.poll(2,SECONDS));
        assertTrue(first.stopped.await(2,SECONDS));
        assertNull(locked.open(req("/screen-login"),new Reader()));

        Fake next=new Fake();
        DirectChannels signedIn=new DirectChannels(next);
        var login=signedIn.open(req("/screen-login"),new Reader());
        assertEquals("O1:/screen-login",next.writes.poll(2,SECONDS));
        assertEquals("T1:hello",next.writes.poll(2,SECONDS));
        var hd=signedIn.open(req("/stream"),new Reader());
        assertEquals("O2:/stream",next.writes.poll(2,SECONDS));
        assertEquals("T2:hello",next.writes.poll(2,SECONDS));
        assertTrue(login.send("ack:2"));
        assertEquals("T1:ack:2",next.writes.poll(2,SECONDS));
        hd.cancel();
        assertEquals("C2:1000",next.writes.poll(2,SECONDS));
        assertEquals(1,next.stopped.getCount());
        login.cancel();
        assertTrue(next.stopped.await(2,SECONDS));
    }
}
