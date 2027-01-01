package io.github.kisara115522.diverelay;

import static io.github.kisara115522.diverelay.Language.tr;

import android.app.Instrumentation;
import android.content.Intent;
import android.view.View;
import android.widget.ListView;
import android.widget.RadioButton;
import android.widget.TextView;
import java.util.concurrent.FutureTask;
import org.json.JSONArray;
import org.json.JSONObject;

/** Offline only. Exercise mode selection and the same handshake the call uses before recording. */
final class VoiceProjectInstrument {
    private static final String RESUME="a".repeat(64);
    private static JSONObject resumable() throws Exception {
        return new JSONObject().put("type","ready").put("voiceResume",RESUME);
    }
    private static void check(boolean ok,String reason) {
        if (!ok) throw new AssertionError(reason);
    }

    private interface Attempt { void run() throws Exception; }
    private static void reject(Attempt attempt) throws Exception {
        try {
            attempt.run();
            throw new AssertionError("invalid message accepted");
        } catch (IllegalStateException | IllegalArgumentException | SecurityException expected) { }
    }

    static void verify(Instrumentation test) throws Exception {
        Intent intent = new Intent(test.getTargetContext(),CodexVoiceActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        CodexVoiceActivity page = (CodexVoiceActivity)test.startActivitySync(intent);
        try {
            FutureTask<Void> selection = new FutureTask<>(()->{
                View root = page.getWindow().getDecorView();
                RadioButton read = root.findViewWithTag("voice:readOnly");
                RadioButton project = root.findViewWithTag("voice:project");
                TextView hint = root.findViewWithTag("voice:hint");
                View history = root.findViewWithTag("voice:history");
                View upgrade = root.findViewWithTag("voice:upgrade");
                ListView transcript = root.findViewWithTag("voice:transcript");
                String initial = hint.getText().toString();
                check(read.isChecked() && !project.isChecked(),"read-only default");
                check(history.getVisibility()==View.GONE,"visible in read-only");
                check(upgrade.getVisibility()==View.GONE,"upgrade visible in read-only");
                project.performClick();
                check(!read.isChecked() && project.isChecked(),"project selection");
                check(!initial.contentEquals(hint.getText()),"missing project warning");
                check(history.getVisibility()==View.VISIBLE && !transcript.isSaveEnabled(),"history mode");
                check(upgrade.getVisibility()==View.GONE,"upgrade before live consent");
                VoiceMessages messages=(VoiceMessages)transcript.getAdapter();
                verifyMessages(messages);
                read.performClick();
                check(read.isChecked() && initial.contentEquals(hint.getText()),"back to read-only");
                check(messages.isEmpty() && history.getVisibility()==View.GONE,"history must be cleared");
                return null;
            });
            test.runOnMainSync(selection);
            selection.get();
            verifyProtocol();
        } finally {
            test.runOnMainSync(page::finish);
        }
    }

    // JVM entry point with Android's org.json ahead of the SDK stubs. No device required.
    public static void main(String[] args) throws Exception {
        verifyProtocol();
    }

    private static void verifyProtocol() throws Exception {
        handshake();
        projectSelection();
        upgradeRequests();
        retries();
    }

    private static void upgradeRequests() throws Exception {
        JSONObject offer = new JSONObject().put("name","Project").put("grant","demo");
        JSONObject ready = resumable().put("localUpgrade",true);
        java.util.function.Predicate<String> forbidden = message -> { throw new AssertionError("unexpected request"); };
        VoiceCallGate read = new VoiceCallGate(false);
        read.challenge();
        read.ready(ready);
        check(!read.upgradeEnabled() && !read.requestUpgrade("mac","0.6.8",forbidden),"upgrade in read-only");
        VoiceCallGate history = new VoiceCallGate(true,true);
        history.challenge();
        history.offer(offer);
        history.confirm(text->true);
        reject(()->history.ready(ready));
        history.history();
        check(!history.requestUpgrade("android","0.6.8",forbidden),"upgrade in history");
        for (Object capability : new Object[]{null,false,"true",1,true}) {
            VoiceCallGate gate = new VoiceCallGate(true);
            gate.challenge();
            gate.offer(offer);
            check(!gate.requestUpgrade("mac","0.6.8",forbidden),"upgrade before confirmation");
            gate.confirm(text->true);
            check(!gate.requestUpgrade("mac","0.6.8",forbidden),"upgrade before ready");
            gate.ready(resumable().put("localUpgrade",capability));
            if (!Boolean.TRUE.equals(capability)) {
                check(!gate.upgradeEnabled() && !gate.requestUpgrade("mac","0.6.8",forbidden),"untrusted capability");
                check(gate.upgradeState("pending")==null && gate.live(),"unavailable feature interrupted call");
                continue;
            }
            for(String target:new String[]{null,"","MAC","ios","mac;echo","../mac","android\""})
                check(!gate.requestUpgrade(target,"0.6.8",forbidden),"invalid target");
            for(String version:new String[]{null,"","1.2","1.2.3.4","-1.2.3","１.２.３","1.2.3 ","1.2.3\n",
                    "1.2.3;echo","1.2.3/../../","10000.0.0","1.20000.0","1.2.30000"})
                check(!gate.requestUpgrade("mac",version,forbidden),"invalid version");
            check(!gate.requestUpgrade("mac","0.6.8",text->false) && gate.canRequestUpgrade(),"failed send locked call");
            for(String target:new String[]{"mac","android","both"}) {
                String expected="{\"type\":\"requestUpgrade\",\"target\":\""+target+"\",\"version\":\"0.6.8\"}";
                check(gate.requestUpgrade(target,"0.6.8",expected::equals),"request contents");
                check(!gate.requestUpgrade(target,"0.6.8",forbidden),"duplicate request");
                check(gate.upgradeState("pending")!=null && !gate.canRequestUpgrade(),"pending unlocked request");
                check(gate.upgradeState("unknown")==null && !gate.canRequestUpgrade(),"unexpected status");
                String terminal=target.equals("mac")?"declined":target.equals("android")?"failed":"partial";
                check(gate.upgradeState(terminal)!=null && gate.canRequestUpgrade() && gate.live(),"terminal state");
            }
            check(gate.requestUpgrade("both","1234.5678.9012",text->true),"valid four-digit segments");
            for(boolean enabled : new boolean[]{true,false}) {
                VoiceCallGate retry=gate.reconnect();
                retry.challenge();
                retry.offer(offer);
                retry.confirm(text->true);
                retry.ready(enabled ? ready : resumable());
                check(retry.upgradeEnabled()==enabled && !retry.canRequestUpgrade(),"stale capability or duplicate request");
                if(enabled)check(retry.upgradeState("completed")!=null && retry.canRequestUpgrade(),"replayed result");
            }
            gate.close();
            check(!gate.requestUpgrade("mac","0.6.8",forbidden),"upgrade after call ended");
        }
    }

    private static void projectSelection() throws Exception {
        JSONObject first=new JSONObject().put("name","甲").put("grant","first");
        JSONObject second=new JSONObject().put("name","乙").put("grant","second");
        JSONArray list=new JSONArray().put(first).put(second);
        String selection="{\"type\":\"selectProject\",\"grant\":\"second\"}";
        VoiceCallGate read=new VoiceCallGate(false);
        read.challenge();
        reject(()->read.choices(list));
        for(boolean historyOnly : new boolean[]{false,true}) {
            VoiceCallGate gate=new VoiceCallGate(true,historyOnly);
            reject(()->gate.choices(list));
            gate.challenge();
            check(java.util.Arrays.equals(gate.choices(list),new String[]{"甲","乙"}),"wrong project labels");
            check(gate.choosing() && !gate.pending(),"project implicitly selected");
            reject(()->gate.choices(list));
            reject(()->gate.offer(first));
            reject(gate::ready);
            reject(gate::history);
            check(!gate.confirm(text->true),"confirmation before choice");
            check(!gate.select("unknown",text->true),"unknown choice accepted");
            check(!gate.select("乙",text->false) && gate.choosing(),"failed send advanced selection");
            check(gate.select("乙",selection::equals),"choice must only send the selected grant");
            check(!gate.select("甲",text->true),"multiple choices sent");
            reject(()->gate.choices(list));
            check(!gate.confirm(text->true),"confirmed before project was offered");
            check(gate.offer(second).equals("乙") && gate.pending(),"selection skipped confirmation");
            reject(gate::ready);
            reject(gate::history);
            check(gate.confirm(text->text.equals("{\"type\":\"confirmProject\",\"history\":true}")),"confirmation");
            if(historyOnly) {
                gate.history();
                reject(gate::ready);
                check(gate.reconnect()==null,"history opened call");
            } else {
                gate.ready(resumable());
                VoiceCallGate retry=gate.reconnect();
                retry.challenge();
                reject(()->retry.choices(list));
                check(retry.offer(second).equals("乙") && retry.confirm(text->true),"cannot restore original project");
                retry.ready(resumable());
                VoiceCallGate changed=gate.reconnect();
                changed.challenge();
                reject(()->changed.offer(first));
                check(changed.reconnect()==null,"reconnected to a different project");
            }
        }
        for(JSONObject mismatch : new JSONObject[]{first,
                new JSONObject().put("name","乙").put("grant","first"),
                new JSONObject().put("name","甲").put("grant","second")}) {
            VoiceCallGate gate=new VoiceCallGate(true);
            gate.challenge();
            gate.choices(list);
            check(gate.select("乙",selection::equals),"selection");
            reject(()->gate.offer(mismatch));
            check(!gate.confirm(text->true) && gate.reconnect()==null,"project substitution");
        }
        JSONArray tooMany=new JSONArray();
        for(int i=0;i<65;i++)tooMany.put(new JSONObject().put("name","project"+i).put("grant","token"+i));
        for(JSONArray invalid : new JSONArray[]{new JSONArray(),new JSONArray().put(first),tooMany,
                new JSONArray().put(first).put("invalid"),
                new JSONArray().put(first).put(new JSONObject().put("name","乙")),
                new JSONArray().put(first).put(new JSONObject().put("name","a/b").put("grant","second")),
                new JSONArray().put(first).put(new JSONObject().put("name","甲").put("grant","second")),
                new JSONArray().put(first).put(new JSONObject().put("name","乙").put("grant","first"))}) {
            VoiceCallGate gate=new VoiceCallGate(true);
            gate.challenge();
            reject(()->gate.choices(invalid));
            check(!gate.select("甲",text->true),"incomplete list retained");
        }
        VoiceCallGate canceled=new VoiceCallGate(true);
        canceled.challenge();
        canceled.choices(list);
        canceled.close();
        check(!canceled.select("乙",text->true),"selected after cancel");
        reject(()->canceled.offer(second));
    }

    private static void handshake() throws Exception {
        JSONObject directory = new JSONObject().put("name","Demo 项目").put("grant","sample-grant");
        JSONObject task = new JSONObject().put("state","editing").put("files",2).put("name","Main.java");
        VoiceCallGate read = new VoiceCallGate(false);
        check(read.path().equals("/codex-voice"),"read-only path");
        read.challenge();
        reject(()->read.offer(directory));
        read.ready();
        reject(()->read.task(task));
        reject(read::history);
        check(read.reconnect()==null,"legacy read-only must not start another call");
        read.close();
        VoiceCallGate temporary = new VoiceCallGate(false);
        temporary.challenge();
        temporary.ready(resumable());
        VoiceCallGate restored=temporary.reconnect();
        check(restored!=null && !restored.project && restored.restoring && restored.resumeRef().equals(RESUME),
                "read-only must keep its call binding");
        restored.challenge();
        reject(()->restored.ready(resumable().put("voiceResume","f"+RESUME.substring(1))));
        check(restored.reconnect()==null,"new call substituted on retry");
        VoiceCallGate same=temporary.reconnect();
        same.challenge();
        same.ready(resumable());
        check(same.live() && !same.upgradeEnabled(),"restored read-only capability");
        same.close();
        check(same.reconnect()==null,"manual hangup resumed");

        VoiceCallGate gate = new VoiceCallGate(true);
        check(gate.path().equals("/codex-project"),"project path");
        reject(gate::ready);
        reject(()->gate.offer(directory));
        gate.challenge();
        reject(gate::ready);
        for(String label : new String[]{"","..","a/b","a\\b","a\nb","a\u202Eb"})
            reject(()->gate.offer(new JSONObject().put("name",label)));
        check(gate.offer(directory).equals("Demo 项目") && gate.pending(),"project confirmation missing");
        reject(()->gate.offer(directory));
        reject(gate::ready);
        reject(()->gate.task(task));
        check(!gate.confirm(text->false),"send failure granted consent");
        reject(gate::ready);
        check(gate.confirm(text->text.equals("{\"type\":\"confirmProject\",\"history\":true}")),"wrong confirmation");
        check(!gate.confirm(text->true),"duplicate consent");
        check(gate.reconnect()==null,"reconnect before ready");
        reject(gate::history);
        gate.ready(resumable());
        gate.history();
        check(gate.live(),"no live call");
        reject(gate::ready);
        for (String state : new String[]{"started","editing","completed","failed","interrupted","blocked"}) {
            String display = gate.task(task.put("state",state));
            check(display.contains(tr("涉及文件")+" 2") && display.endsWith("Main.java"),"progress");
        }
        reject(()->gate.task(task.put("name","a/b")));
        check(gate.task(task.put("state","completed").put("files",0).put("name",""))
                .equals(tr("任务已结束")),"missing file reports must not claim zero edits");
        VoiceCallGate retry = gate.reconnect();
        retry.challenge();
        check(retry.restoring && retry.offer(directory).equals("Demo 项目"),"restore matching project");
        check(retry.confirm(text->text.equals("{\"type\":\"confirmProject\",\"history\":true}")),"grant leakage");
        retry.ready(resumable());
        retry.requireProjectCall();
        reject(retry::ready);
        for(JSONObject changed : new JSONObject[]{
                new JSONObject().put("name","Demo 项目"),
                new JSONObject().put("name","Other").put("grant","sample-grant"),
                new JSONObject().put("name","Demo 项目").put("grant","replacement")}) {
            VoiceCallGate attempt=gate.reconnect();
            attempt.challenge();
            reject(()->attempt.offer(changed));
            check(attempt.reconnect()==null && !attempt.confirm(text->true),"changed grant reused");
        }
        gate.close();
        check(!gate.live(),"closed call still live");
        check(gate.reconnect()==null,"closed call reconnected");
        reject(gate::ready);
        VoiceCallGate canceled = new VoiceCallGate(true);
        canceled.challenge();
        canceled.offer(directory);
        canceled.close();
        check(!canceled.confirm(text->true),"approved canceled call");
        reject(canceled::ready);
        VoiceCallGate history=new VoiceCallGate(true,true);
        check(history.path().equals("/codex-history"),"history path");
        history.challenge();
        history.offer(directory);
        reject(history::history);
        check(history.confirm(text->text.equals("{\"type\":\"confirmProject\",\"history\":true}")),"history confirmation");
        reject(history::ready);
        history.history();
        check(!history.live() && history.reconnect()==null,"history opened media");
        reject(history::history);
        reject(history::requireProjectCall);
    }

    private static void verifyMessages(VoiceMessages messages) throws Exception {
        JSONArray history=new JSONArray();
        for(int i=0;i<70;i++)history.put(new JSONObject().put("role","assistant").put("text","item "+i));
        messages.replace(VoiceMessages.parse(history));
        check(messages.getCount()==60 && messages.getItem(0).text.equals("item 10"),"history limit");
        String longText="a".repeat(3999)+"🎤"+"b";
        messages.append(new VoiceMessages.Message(new JSONObject().put("role","user").put("text",longText)));
        check(messages.getCount()==60 && messages.getItem(0).text.equals("item 11"),"append limit");
        check(messages.getItem(59).user && messages.getItem(59).text.equals("a".repeat(3999)+"🎤"),"split Unicode");
        reject(()->new VoiceMessages.Message(new JSONObject().put("role","system").put("text","invalid")));
        messages.replace(VoiceMessages.parse(new JSONArray().put(history.get(3))));
        check(messages.getCount()==1 && messages.getItem(0).text.equals("item 3"),"replace history");
        messages.clear();
        check(messages.isEmpty(),"old history visible while choosing another project");
        messages.replace(VoiceMessages.parse(new JSONArray().put(new JSONObject().put("role","user").put("text","乙"))));
        check(messages.getCount()==1 && messages.getItem(0).text.equals("乙"),"project histories mixed");
    }

    private static void retries() {
        VoiceReconnect retry=new VoiceReconnect();
        check(retry.nextDelay(1,true)==0 && retry.nextDelay(2000,false)>0
                && retry.nextDelay(6000,false)>0 && retry.nextDelay(15000,false)>0,"retry window");
        check(retry.remaining(60001)==0 && retry.nextDelay(70000,false)==-1,"expired retry");
        check(VoiceReconnect.transientFailure(new java.net.SocketTimeoutException()),"temporary disconnect");
        check(!VoiceReconnect.transientFailure(new javax.net.ssl.SSLPeerUnverifiedException("certificate"))
                && !VoiceReconnect.transientFailure(new java.net.ProtocolException()),"unsafe retry");
    }
}
