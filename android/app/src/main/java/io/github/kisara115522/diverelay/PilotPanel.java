package io.github.kisara115522.diverelay;

import static io.github.kisara115522.diverelay.Language.tr;
import static io.github.kisara115522.diverelay.MainActivity.*;

import android.Manifest;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.pm.PackageManager;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.*;
import java.nio.charset.StandardCharsets;
import java.text.Collator;
import java.util.ArrayList;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/** Shared by the desktop overlay and the independent, media-free connection. */
final class PilotPanel {
    interface Sender { int send(String action, String value); }
    private enum Page { APPS, PROCESSES, CLIP, QUICK, VOICE }
    private final MainActivity a;
    private final Sender sender;
    private final boolean standalone;
    final Dialog dialog;
    private final LocalVoice voice;
    private AlertDialog confirm;
    private final LinearLayout content;
    private final TextView title, note;
    private final TextView[] tabs = new TextView[Page.values().length];
    private final TextView[] values = new TextView[4];
    private final Rows adapter = new Rows();
    private final ArrayList<JSONObject> shown = new ArrayList<>();
    private JSONArray apps = new JSONArray(), processes = new JSONArray();
    private Page page = Page.APPS;
    private EditText query, clip, command;
    private TextView toggle, speak;
    private LinearLayout shortcuts;
    private boolean runningOnly, byMemory;
    private String draft = "", phrase = "", shortcutName = "";
    private String voiceOpenMessage = "";
    private int pending, generation, requestedGeneration;
    private String action = "";
    private long sentAt;
    private int latency;
    private final Runnable poll = this::refresh;
    private final Runnable timeout = () -> {
        pending = 0;
        if(requestedGeneration!=generation) refresh();
        else fail("timeout");
    };

    PilotPanel(MainActivity activity, Sender sender, boolean standalone) {
        a = activity;
        this.sender = sender;
        this.standalone = standalone;
        voice = new LocalVoice(a,this::heard,this::voiceStatus);
        dialog = new Dialog(a, android.R.style.Theme_Material_NoActionBar);
        CaptureSettings.apply(dialog.getWindow(), a.capture.allowed(CaptureSettings.Page.DESKTOP));
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        LinearLayout body = a.box(true);
        body.setBackgroundColor(DARK);
        body.setFitsSystemWindows(true);
        LinearLayout header = a.box(false);
        title = a.text("MacPilot",19,WHITE,true);
        title.setSingleLine();
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        a.grow(header,title);
        header.addView(a.button(standalone ? tr("断开") : tr("返回桌面"),false,v -> dismiss()));
        inset(body, header, 12);
        LinearLayout nav = a.box(false);
        String[] labels = {tr("应用"),tr("进程"),tr("剪贴板"),tr("快捷"),tr("语音")};
        for(Page target:Page.values()){
            int i = target.ordinal();
            TextView tab = a.button(labels[i],false,v -> select(target));
            tab.setTag("pilot:"+target.name());
            tab.setPadding(a.dp(2),0,a.dp(2),0);
            nav.addView(tab,new LinearLayout.LayoutParams(0,a.dp(44),1));
            tabs[i] = tab;
        }
        nav.setBackground(a.bg(0xff152124,14));
        inset(body,nav,12);
        note = a.text("",13,DIM,false);
        note.setTag("pilot:note");
        note.setGravity(Gravity.CENTER_VERTICAL);
        note.setMinHeight(a.dp(40));
        inset(body,note,0);
        content = a.box(true);
        content.setPadding(a.dp(16),0,a.dp(16),a.dp(6));
        body.addView(content,new LinearLayout.LayoutParams(MATCH,0,1));
        dialog.setContentView(body);
        header.setFocusableInTouchMode(true);
        header.requestFocus();
    }

    private void inset(LinearLayout body, View child, int top) {
        var params = a.lp(MATCH,WRAP,top);
        params.leftMargin=params.rightMargin=a.dp(16);
        body.addView(child,params);
    }

    void show(Runnable closed) {
        dialog.setOnDismissListener(d -> {
            pauseVoice();
            if(confirm!=null) confirm.dismiss();
            a.ui.removeCallbacks(poll);
            a.ui.removeCallbacks(timeout);
            closed.run();
        });
        dialog.show();
        select(Page.APPS);
    }

    void pauseVoice(){ voice.close(); }
    void dismiss(){ dialog.dismiss(); }

    private void select(Page target) {
        pauseVoice();
        if(page==Page.CLIP && clip!=null)draft=clip.getText().toString();
        if(page==Page.VOICE && command!=null)phrase=command.getText().toString();
        a.ui.removeCallbacks(poll);
        generation++;
        page=target;
        shortcutName="";
        for(TextView tab:tabs){
            boolean on=tab==tabs[target.ordinal()];
            tab.setSelected(on);
            tab.setTextColor(on ? DARK : DIM);
            tab.setBackground(a.bg(on ? MINT : 0,13));
        }
        ListView previous=content.findViewWithTag("pilot:list");
        if(previous!=null)previous.setAdapter(null);
        content.removeAllViews();
        shown.clear();
        message("");
        if(target==Page.APPS || target==Page.PROCESSES) {
            listPage();
        } else {
            ScrollView scroll = new ScrollView(a);
            LinearLayout panel=a.box(true);
            panel.setPadding(0,0,0,a.dp(18));
            scroll.addView(panel,MATCH,WRAP);
            content.addView(scroll,MATCH,MATCH);
            switch(target){
                case CLIP -> clipboardPage(panel);
                case QUICK -> quickPage(panel);
                case VOICE -> voicePage(panel);
                default -> throw new AssertionError();
            }
        }
        refresh();
    }

    private void refresh(){
        if(!dialog.isShowing() || pending!=0)return;
        switch(page){
            case APPS -> request("status",null);
            case PROCESSES -> request("processes",null);
            case QUICK -> request("shortcuts",null);
            default -> { }
        }
    }

    private void message(String text){
        note.setTextColor(DIM);
        note.setText(text);
    }

    private void request(String next,String value) {
        if(!dialog.isShowing())return;
        if(pending!=0){ a.toast(tr("请等待上一项操作完成。"));return; }
        a.ui.removeCallbacks(poll);
        sentAt=Link.now();
        requestedGeneration=generation;
        action=next;
        pending=sender.send(next,value);
        if(pending==0){fail("offline");return;}
        if(!next.equals("status") && !next.equals("processes") || note.length()==0)
            message(tr("正在请求 Mac…"));
        a.ui.postDelayed(timeout,next.equals("shortcut") ? 27000 : 8500);
    }

    private void fail(String code) {
        String error=switch(code) {
            case "disabled" -> switch(action){
                case "processes","quit" -> tr("请在 MacPilot 设置中允许查看进程与退出应用。");
                case "readClip","writeClip" -> tr("请在 MacPilot 设置中开启剪贴板传输。");
                case "volume","mute","unmute","shortcuts","shortcut" -> tr("请在 MacPilot 设置中开启音量和自定快捷指令。");
                default -> tr("请在 Mac 主机设置中允许已配对手机查看状态、启动和切换应用。");
            };
            case "size" -> tr("数据过大，剪贴板最多支持 16 KiB 文本。");
            case "noText" -> tr("剪贴板没有可用的纯文本。");
            case "open" -> tr("无法打开应用，请检查 Mac 桌面。");
            case "volume" -> tr("当前 Mac 输出设备不支持此音量操作。");
            case "shortcuts" -> tr("请在 Mac 快捷指令中建立 MacPilot 文件夹后刷新。");
            case "shortcut" -> tr("快捷指令未完成，请在 Mac 上检查。");
            case "quit" -> tr("应用已退出或无法正常退出。");
            case "timeout" -> tr("操作超时，请在 Mac 上检查结果。");
            case "busy" -> tr("Mac 正忙，请稍后再试。");
            case "offline" -> tr("连接尚未就绪，请稍后重试。");
            default -> tr("操作未完成，请检查 Mac 主机。");
        };
        if(code.equals("disabled")){
            if(action.equals("status") || action.equals("open")){
                apps=new JSONArray();
                for(TextView v:values)if(v!=null)v.setText("—");
                title.setText("MacPilot");
            }
            if(page==Page.PROCESSES) processes=new JSONArray();
            if(page==Page.QUICK)shortcuts.removeAllViews();
            if(page==Page.APPS || page==Page.PROCESSES) render();
        }
        shortcutName="";
        note.setText(error);
        note.setTextColor(0xffffae93);
        if(page==Page.APPS || page==Page.PROCESSES)a.ui.postDelayed(poll,3500);
    }

    void receive(JSONObject result) {
        if(!dialog.isShowing() || pending==0 || pending!=result.optInt("seq"))return;
        a.ui.removeCallbacks(timeout);
        pending=0;
        if(requestedGeneration!=generation){refresh();return;}
        if(result.has("error")){fail(result.optString("error"));return;}
        switch(action){
            case "status" -> {
                JSONArray next = result.optJSONArray("apps");
                if(next==null){fail("invalid");return;}
                apps=next;
                title.setText(result.optString("host","Mac"));
                latency=(int)(Link.now()-sentAt);
                if(page==Page.VOICE){ resolveApp();return; }
                String[] keys={"cpu","memory","disk","battery"};
                for(int i=0;i<keys.length;i++){
                    int value=result.optInt(keys[i],-1);
                    values[i].setText(value<0 ? "—" : value+"%");
                }
                render();
                a.ui.postDelayed(poll,3000);
            }
            case "processes" -> {
                processes=result.optJSONArray("processes");
                if(processes==null){processes=new JSONArray();fail("invalid");return;}
                render();
                a.ui.postDelayed(poll,4000);
            }
            case "shortcuts" -> showShortcuts(result.optJSONArray("shortcuts"));
            case "readClip" -> {
                if(!result.has("text")){fail("invalid");return;}
                clip.setText(result.optString("text"));
                message(tr("已从 Mac 读取，点「复制到手机」即可粘贴。"));
            }
            case "open" -> {
                if(!result.optBoolean("opened")){fail("open");return;}
                if(!standalone){dismiss();return;}
                message(page==Page.VOICE ? voiceOpenMessage : tr("已在 Mac 打开。"));
                if(page==Page.APPS)a.ui.postDelayed(poll,750);
            }
            default -> {
                if(!result.optBoolean("ok")){fail("invalid");return;}
                message(switch(action){
                    case "writeClip" -> tr("已写入 Mac 剪贴板。");
                    case "quit" -> tr("已请求正常退出，请在 Mac 确认未保存的内容。");
                    case "shortcut" -> tr("快捷指令已完成。");
                    default -> tr("音量设置已更新。");
                });
                if(page==Page.PROCESSES)a.ui.postDelayed(poll,1600);
            }
        }
    }

    private EditText field(String hint,String tag,boolean multiline) {
        EditText input=new EditText(a);
        input.setTag("pilot:"+tag);
        input.setHint(hint);
        input.setHintTextColor(DIM);
        input.setTextColor(WHITE);
        input.setTextSize(15);
        input.setBackground(a.bg(0xff192327,14));
        input.setSingleLine(!multiline);
        input.setPadding(a.dp(12),a.dp(10),a.dp(12),a.dp(10));
        if(multiline)input.setGravity(Gravity.TOP|Gravity.START);
        return input;
    }

    private void pair(LinearLayout parent,TextView first,TextView second) {
        LinearLayout row=a.box(false);
        a.grow(row,first);a.gap(row,8);a.grow(row,second);
        parent.addView(row,a.lp(MATCH,WRAP,10));
    }

    private void listPage(){
        if(page==Page.APPS){
            LinearLayout metrics=a.box(false);
            metrics.setBackground(a.bg(0xff152124,18));
            String[] labels={"CPU",tr("内存"),tr("磁盘"),tr("电量")};
            for(int i=0;i<labels.length;i++){
                LinearLayout cell=a.box(true);
                cell.setGravity(Gravity.CENTER);
                cell.setPadding(0,a.dp(10),0,a.dp(10));
                values[i]=a.text("—",19,MINT,true);
                cell.addView(values[i]);
                cell.addView(a.text(labels[i],12,DIM,false),a.lp(WRAP,WRAP,4));
                a.grow(metrics,cell);
            }
            content.addView(metrics,a.lp(MATCH,WRAP,0));
        }
        LinearLayout controls=a.box(false);
        query=field(page==Page.APPS ? tr("搜索应用") : tr("搜索进程名或 PID"),"query",false);
        controls.addView(query,new LinearLayout.LayoutParams(0,a.dp(46),1));
        a.gap(controls,8);
        toggle=a.button("",false,v->{
            if(page==Page.APPS)runningOnly=!runningOnly;
            else byMemory=!byMemory;
            render();
        });
        toggle.setTag("pilot:toggle");
        controls.addView(toggle);
        content.addView(controls,a.lp(MATCH,WRAP,page==Page.APPS ? 10 : 0));
        ListView list=new ListView(a);
        list.setTag("pilot:list");
        list.setDividerHeight(0);
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent,row,index,id)->{
            JSONObject item=shown.get(index);
            if(page==Page.PROCESSES) {
                if(!item.optBoolean("canQuit")){a.toast(tr("此进程仅供查看。"));return;}
                confirm(tr("请求正常退出"),item.optString("name"),"quit",item.optString("id"));
            } else if(item.optBoolean("active") && !standalone) dismiss();
            else request("open",item.optString("id"));
        });
        content.addView(list,new LinearLayout.LayoutParams(MATCH,0,1));
        query.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int start,int count,int after){}
            public void onTextChanged(CharSequence s,int start,int before,int count){}
            public void afterTextChanged(Editable text){render();list.setSelection(0);}
        });
        render();
        message(tr("正在读取设备状态…"));
    }

    private void render(){
        String needle=query.getText().toString().trim().toLowerCase(Locale.ROOT);
        boolean proc=page==Page.PROCESSES;
        toggle.setText(proc ? (byMemory ? tr("按内存排序") : tr("按 CPU 排序"))
                            : (runningOnly ? tr("显示全部") : tr("只看运行中")));
        JSONArray items=proc ? processes : apps;
        shown.clear();
        int running=0;
        for(int i=0;i<items.length();i++){
            JSONObject item=items.optJSONObject(i);
            if(item==null)continue;
            if(item.optBoolean("running"))running++;
            else if(!proc && runningOnly)continue;
            if(item.optString("name").toLowerCase(Locale.ROOT).contains(needle)
                || proc && item.optString("pid").contains(needle))shown.add(item);
        }
        Collator names=Collator.getInstance();
        shown.sort((left,right)->{
            String key=byMemory ? "rss" : "cpu";
            int diff=proc ? Double.compare(right.optDouble(key,0),left.optDouble(key,0))
                          : Boolean.compare(right.optBoolean("running"),left.optBoolean("running"));
            return diff!=0 ? diff : names.compare(left.optString("name"),right.optString("name"));
        });
        adapter.notifyDataSetChanged();
        if(proc)message(String.format(Locale.ROOT,tr("%d 个进程 · 点应用可请求正常退出"),shown.size()));
        else message(shown.isEmpty() ? tr("没有匹配的应用") :
                String.format(Locale.ROOT,tr("%d 个运行中 · 共 %d 个应用"),running,apps.length())+"  ·  "+latency+" ms");
    }

    private final class Rows extends BaseAdapter {
        public int getCount(){return shown.size();}
        public JSONObject getItem(int i){return shown.get(i);}
        public long getItemId(int i){return i;}
        public View getView(int index, View recycled, ViewGroup parent){
            LinearLayout row=(LinearLayout)recycled;
            if(row==null){
                row=a.box(false);
                row.setMinimumHeight(a.dp(60));
                TextView badge=a.text("",16,MINT,true);
                badge.setGravity(Gravity.CENTER);
                badge.setBackground(a.bg(0xff193a35,12));
                row.addView(badge,a.dp(38),a.dp(38));
                a.gap(row,12);
                LinearLayout labels=a.box(true);
                TextView name=a.text("",16,WHITE,true);
                name.setSingleLine();
                name.setEllipsize(android.text.TextUtils.TruncateAt.END);
                labels.addView(name,MATCH,WRAP);
                labels.addView(a.text("",12,DIM,false),a.lp(MATCH,WRAP,4));
                a.grow(row,labels);
                row.addView(a.text("",14,DIM,true));
            }
            JSONObject item=getItem(index);
            String name=item.optString("name");
            ((TextView)row.getChildAt(0)).setText(name.isEmpty() ? "?" : name.substring(0,name.offsetByCodePoints(0,1)));
            LinearLayout labels=(LinearLayout)row.getChildAt(2);
            ((TextView)labels.getChildAt(0)).setText(name);
            TextView detail=(TextView)labels.getChildAt(1);
            TextView button=(TextView)row.getChildAt(3);
            boolean proc=page==Page.PROCESSES;
            detail.setVisibility(proc ? View.VISIBLE : View.GONE);
            if(proc){
                detail.setText(String.format(Locale.ROOT,"PID %d   ·   %.1f%%   ·   %.1f MiB",
                    item.optInt("pid"),item.optDouble("cpu",0),item.optLong("rss")/1048576.0));
                button.setText(item.optBoolean("canQuit") ? tr("退出") : "");
                button.setTextColor(0xffffae93);
            }else{
                button.setText(item.optBoolean("active") ? tr("前台") : item.optBoolean("running") ? tr("切换") : tr("打开"));
                button.setTextColor(item.optBoolean("running") ? MINT : DIM);
            }
            return row;
        }
    }

    private void confirm(String label,String name,String op,String id) {
        if(confirm!=null || !dialog.isShowing())return;
        a.ui.removeCallbacks(poll);
        int owner=generation;
        confirm=new AlertDialog.Builder(a).setTitle(label).setMessage(name)
            .setPositiveButton(tr("确认"),(d,i)->{
                if(owner==generation && a.foreground)request(op,id);
            }).setNegativeButton(tr("取消"),null).create();
        CaptureSettings.apply(confirm.getWindow(),false);
        confirm.setOnDismissListener(d->{
            confirm=null;
            if(dialog.isShowing() && owner==generation && page==Page.PROCESSES && pending==0)
                a.ui.postDelayed(poll,1500);
        });
        confirm.show();
    }

    private String clipText(){
        String text=clip.getText().toString();
        if(text.isEmpty()){message(tr("请先输入或读取文本。"));return null;}
        if(text.getBytes(StandardCharsets.UTF_8).length>16384){fail("size");return null;}
        return text;
    }

    private void clipboardPage(LinearLayout panel){
        message(tr("手动传输纯文本，最多 16 KiB。"));
        ClipboardManager board=a.getSystemService(ClipboardManager.class);
        clip=field(tr("输入文本或从设备读取"),"clip",true);
        clip.setText(draft);
        panel.addView(clip,MATCH,a.dp(164));
        pair(panel,a.button(tr("读取手机"),false,v->{
            ClipData data=board.getPrimaryClip();
            CharSequence text=data!=null && data.getItemCount()>0 ? data.getItemAt(0).getText() : null;
            if(text==null || text.length()==0){fail("noText");return;}
            if(text.toString().getBytes(StandardCharsets.UTF_8).length>16384){fail("size");return;}
            clip.setText(text.toString());
            message(tr("已读取手机文本，可编辑后发送。"));
        }),a.button(tr("读取 Mac"),false,v->request("readClip",null)));
        pair(panel,a.button(tr("复制到手机"),false,v->{
            String text=clipText();
            if(text!=null){
                board.setPrimaryClip(ClipData.newPlainText("MacPilot",text));
                message(tr("已复制到手机。"));
            }
        }),a.button(tr("写入 Mac"),true,v->{
            String text=clipText();
            if(text!=null)request("writeClip",text);
        }));
    }

    private void quickPage(LinearLayout panel){
        panel.addView(a.text(tr("Mac 音量"),17,WHITE,true));
        pair(panel,a.button(tr("静音"),false,v->request("mute",null)),
                a.button(tr("取消静音"),false,v->request("unmute",null)));
        LinearLayout volume=a.box(false);
        SeekBar slider=new SeekBar(a);
        slider.setMax(100);
        slider.setProgress(30);
        TextView set=a.button(tr("设为 ")+"30%",false,v->request("volume",String.valueOf(slider.getProgress())));
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onProgressChanged(SeekBar s,int n,boolean user){set.setText(tr("设为 ")+n+"%");}
            public void onStartTrackingTouch(SeekBar s){}
            public void onStopTrackingTouch(SeekBar s){}
        });
        a.grow(volume,slider);
        volume.addView(set,a.dp(110),a.dp(46));
        panel.addView(volume,a.lp(MATCH,WRAP,10));
        LinearLayout row=a.box(false);
        a.grow(row,a.text(tr("快捷指令"),17,WHITE,true));
        row.addView(a.button(tr("刷新"),false,v->refresh()));
        panel.addView(row,a.lp(MATCH,WRAP,20));
        panel.addView(a.text(tr("来自 Mac「快捷指令」中的 MacPilot 文件夹。"),13,DIM,false),a.lp(MATCH,WRAP,8));
        shortcuts=a.box(true);
        panel.addView(shortcuts,MATCH,WRAP);
    }

    private void showShortcuts(JSONArray items) {
        if(items==null){fail("shortcuts");return;}
        if(page==Page.VOICE){
            String target=shortcutName;
            shortcutName="";
            String id=null;
            for(int i=0;i<items.length();i++){
                JSONObject item=items.optJSONObject(i);
                if(item!=null && target.equalsIgnoreCase(item.optString("name"))){
                    if(id!=null){id=null;break;}
                    id=item.optString("id");
                }
            }
            if(id==null){message(tr("未找到唯一匹配的快捷指令。"));return;}
            message(target);
            confirm(tr("运行快捷指令"),target,"shortcut",id);
            return;
        }
        shortcuts.removeAllViews();
        message(items.length()==0 ? tr("还没有可用的快捷指令。") : tr("点选快捷指令，确认后在 Mac 上执行。"));
        for(int i=0;i<items.length();i++){
            JSONObject item=items.optJSONObject(i);
            if(item==null)continue;
            String label=item.optString("name");
            TextView button=a.button(label,false,v->confirm(tr("运行快捷指令"),label,"shortcut",item.optString("id")));
            button.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
            shortcuts.addView(button,a.lp(MATCH,WRAP,8));
        }
    }

    private void voiceStatus(String text) {
        if(page!=Page.VOICE || !dialog.isShowing())return;
        message(text);
        speak.setText(voice.active() ? tr("取消识别") : tr("说一句指令"));
    }

    private void voicePage(LinearLayout panel){
        message(tr("中文指令只在手机本地识别。"));
        command=field(tr("例如，打开微信"),"command",false);
        command.setText(phrase);
        panel.addView(command,MATCH,a.dp(52));
        TextView run=a.button(tr("执行文字指令"),false,v->{
            voice.cancel();
            heard(command.getText().toString());
        });
        run.setTag("pilot:execute");
        speak=a.button(tr("说一句指令"),true,v->{
            if(voice.active()){voice.cancel();return;}
            if(pending!=0){a.toast(tr("请等待上一项操作完成。"));return;}
            if(a.checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){
                a.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},61);
            }else voice.start();
        });
        speak.setTag("pilot:speak");
        pair(panel,speak,run);
        panel.addView(a.text(tr("点示例填入，再点执行"),14,DIM,false),a.lp(MATCH,WRAP,22));
        for(String sample:new String[]{"打开微信","打开代码工具","查看正在运行的应用","查看进程","音量调到百分之三十","运行快捷指令 工作模式"}){
            TextView example=a.button(sample,false,v->{voice.cancel();command.setText(sample);command.setSelection(sample.length());});
            example.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
            panel.addView(example,a.lp(MATCH,WRAP,8));
        }
    }

    private void heard(String input) {
        if(page!=Page.VOICE || !dialog.isShowing())return;
        if(pending!=0){a.toast(tr("请等待上一项操作完成。"));return;}
        command.setText(input);
        phrase=input;
        String op=LocalCommands.parse(input,null);
        if(op.startsWith("shortcut:")){
            shortcutName=op.substring(9);
            request("shortcuts",null);
        }else if(op.startsWith("volume:"))request("volume",op.substring(7));
        else switch(op){
            case "running","status" -> {runningOnly=op.equals("running");select(Page.APPS);}
            case "processes" -> select(Page.PROCESSES);
            case "clipboard" -> select(Page.CLIP);
            case "mute","unmute" -> request(op,null);
            default -> request("status",null);
        }
    }

    private void resolveApp(){
        ArrayList<String> names=new ArrayList<>();
        for(int i=0;i<apps.length();i++)names.add(apps.optJSONObject(i).optString("name"));
        String op=LocalCommands.parse(phrase,names);
        if(!op.startsWith("open:")){message(tr("未匹配到指令或应用，请检查名称。"));return;}
        int index=names.indexOf(op.substring(5));
        if(index<0)return;
        JSONObject target=apps.optJSONObject(index);
        voiceOpenMessage=String.format(target.optBoolean("active") ?
                tr("「%s」已在 Mac 前台。") : tr("Mac 已接受打开「%s」的请求。"), names.get(index));
        request("open",target.optString("id"));
    }
}
