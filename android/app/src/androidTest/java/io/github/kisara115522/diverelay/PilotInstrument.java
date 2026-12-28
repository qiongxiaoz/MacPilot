package io.github.kisara115522.diverelay;

import android.app.Instrumentation;
import android.view.View;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.TextView;
import static io.github.kisara115522.diverelay.Language.tr;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.concurrent.FutureTask;

final class PilotInstrument {
    private static void check(boolean ok, String label) {
        if (!ok) throw new AssertionError(label);
    }

    private static void press(View root,String label) {
        pressLiteral(root,tr(label));
    }

    private static void pressLiteral(View root,String label) {
        ArrayList<View> matches = new ArrayList<>();
        root.findViewsWithText(matches, label, View.FIND_VIEWS_WITH_TEXT);
        for (View v : matches) {
            if (v instanceof TextView && label.contentEquals(((TextView)v).getText()) && v.performClick()) return;
        }
        throw new AssertionError("no button "+label);
    }

    static void verify(Instrumentation test, MainActivity host) throws Exception {
        for (boolean running : new boolean[]{false,true}) {
            FutureTask<Void> scenario = new FutureTask<>(() -> {
                ArrayList<String> requests = new ArrayList<>();
                PilotPanel panel = new PilotPanel(host, (action,id) -> { requests.add(id); return requests.size(); },false);
                panel.show(()->{});
                View decor = panel.dialog.getWindow().getDecorView();
                ListView list = decor.findViewWithTag("pilot:list");
                View toggle = decor.findViewWithTag("pilot:toggle");
                EditText search = decor.findViewWithTag("pilot:query");
                check(requests.size()==1 && requests.get(0)==null,"status request");
                JSONObject result = new JSONObject("{seq:1,host:'Test Mac',cpu:17,memory:54,disk:31,battery:77,"
                    + "apps:[{id:'a',name:'Editor'},{id:'b',name:'浏览器',running:true}]}");
                panel.receive(result);
                check(list.getCount()==2,"app count");
                toggle.performClick();
                check(list.getCount()==1,"running filter");
                if (!running) toggle.performClick();
                search.setText(running ? "浏览" : "EDIT");
                check(list.getCount()==1,"search");
                list.performItemClick(list.getAdapter().getView(0,null,list),0,0);
                check(requests.get(1).equals(running ? "b" : "a"),"wrong application");
                panel.receive(new JSONObject("{seq:1,opened:true}"));
                check(panel.dialog.isShowing(),"accepted stale response");
                panel.receive(new JSONObject("{seq:2,opened:true}"));
                check(!panel.dialog.isShowing(),"did not return to desktop");
                return null;
            });
            test.runOnMainSync(scenario);
            scenario.get();
            test.waitForIdleSync();
        }
        FutureTask<Void> tools = new FutureTask<>(() -> {
            ArrayList<String> sent = new ArrayList<>();
            PilotPanel panel = new PilotPanel(host,(action,value)->{
                sent.add(action+"="+value);
                return sent.size();
            },true);
            panel.show(()->{});
            try {
                View root=panel.dialog.getWindow().getDecorView();
                root.findViewWithTag("pilot:PROCESSES").performClick();
                panel.receive(new JSONObject("{seq:1,apps:[]}"));
                check(sent.get(1).equals("processes=null"),"refresh after switching");
                panel.receive(new JSONObject("{seq:2,processes:[{pid:7,name:'A',cpu:2,rss:34},{pid:8,name:'B',cpu:3,rss:12}]}"));
                ListView rows=root.findViewWithTag("pilot:list");
                check(rows.getCount()==2,"process count");
                JSONObject top=(JSONObject)rows.getItemAtPosition(0);
                root.findViewWithTag("pilot:toggle").performClick();
                check(rows.getItemAtPosition(0)!=top,"sort CPU / memory");
                ((EditText)root.findViewWithTag("pilot:query")).setText("7");
                check(rows.getCount()==1,"PID filter");
                root.findViewWithTag("pilot:CLIP").performClick();
                press(root,"读取 Mac");
                check(sent.get(2).equals("readClip=null"),"manual read");
                panel.receive(new JSONObject("{seq:3,text:'中文🙂'}"));
                EditText text=root.findViewWithTag("pilot:clip");
                check("中文🙂".contentEquals(text.getText()),"clipboard round trip");
                text.append("!");
                press(root,"写入 Mac");
                check(sent.get(3).equals("writeClip=中文🙂!"),"edited clipboard");
                panel.receive(new JSONObject("{seq:4,ok:true}"));
                root.findViewWithTag("pilot:QUICK").performClick();
                check(sent.get(4).equals("shortcuts=null"),"shortcut discovery");
                panel.receive(new JSONObject("{seq:5,shortcuts:[{name:'Work',id:'x'}]}"));
                press(root,"静音");
                check(sent.get(5).equals("mute=null"),"mute");
                panel.receive(new JSONObject("{seq:6,ok:true}"));
                root.findViewWithTag("pilot:VOICE").performClick();
                EditText input=root.findViewWithTag("pilot:command");
                View run=root.findViewWithTag("pilot:execute");
                input.setText("音量调到百分之三十");
                run.performClick();
                check(sent.get(6).equals("volume=30"),"spoken number");
                panel.receive(new JSONObject("{seq:7,ok:true}"));
                input.setText("打开微信");
                run.performClick();
                check(sent.get(7).equals("status=null"),"resolve fresh catalog");
                input.setText("打开终端");
                run.performClick();
                panel.receive(new JSONObject("{seq:8,apps:[{id:'wx',name:'WeChat'},{id:'term',name:'Terminal'}]}"));
                check(sent.get(8).equals("open=wx"),"preserved pending command");
                panel.receive(new JSONObject("{seq:9,opened:true}"));
                check(panel.dialog.isShowing(),"standalone panel closed");
                input.setText(LocalCommands.fromSpeech("打开 口袋是"));
                run.performClick();
                check(sent.get(9).equals("status=null"),"refresh catalog for Codex");
                panel.receive(new JSONObject("{seq:10,apps:[{id:'other',name:'ChatGPT Helper'},{id:'chat',name:'ChatGPT'}]}"));
                check(sent.get(10).equals("open=chat"),"resolve spoken Codex to the Mac app handle");
                panel.receive(new JSONObject("{seq:11,opened:true}"));
                TextView note=root.findViewWithTag("pilot:note");
                check(note.getText().toString().contains("ChatGPT"),"show the actual Mac app name");
                // Speech examples stay in Mandarin in every display language.
                pressLiteral(root,"打开代码工具");
                run.performClick();
                panel.receive(new JSONObject("{seq:12,apps:[{id:'chat2',name:'ChatGPT',active:true}]}"));
                check(sent.get(12).equals("open=chat2"),"use the latest app handle for the Chinese command");
                panel.receive(new JSONObject("{seq:13,opened:true}"));
                check(String.format(tr("「%s」已在 Mac 前台。"),"ChatGPT").contentEquals(note.getText()),"already active app");
                root.findViewWithTag("pilot:CLIP").performClick();
                text=root.findViewWithTag("pilot:clip");
                check("中文🙂!".contentEquals(text.getText()),"lost draft");
            } finally {
                panel.dismiss();
            }
            return null;
        });
        test.runOnMainSync(tools);
        tools.get();
        test.waitForIdleSync();
    }
}
