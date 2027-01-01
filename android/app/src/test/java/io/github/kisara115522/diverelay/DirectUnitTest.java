package io.github.kisara115522.diverelay;

import org.junit.Test;
import lab.macpilot.DirectFramesTest;
import lab.macpilot.DirectRecordTest;

/** Run the portable Java checks both standalone and through AGP's standard unit test task. */
public final class DirectUnitTest {
    @Test public void framing() throws Exception { DirectFramesTest.main(new String[0]); }
    @Test public void savedDevice() { DirectRecordTest.main(new String[0]); }
    @Test public void desktopRecovery() { DesktopRecoveryTest.main(new String[0]); }
    @Test public void voiceReconnect() { VoiceReconnectTest.main(new String[0]); }
    @Test public void talkRecovery() { TalkRecoveryTest.main(new String[0]); }
    @Test public void routing() { ResumeRouteTest.main(new String[0]); }
    @Test public void channels() throws Exception { DirectChannelsTest.main(new String[0]); }
}
