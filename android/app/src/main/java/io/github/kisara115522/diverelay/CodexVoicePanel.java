package io.github.kisara115522.diverelay;

import static io.github.kisara115522.diverelay.Language.tr;
import static io.github.kisara115522.diverelay.MainActivity.*;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.*;
import android.media.audiofx.AcousticEchoCanceler;
import android.os.SystemClock;
import android.text.InputType;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.*;
import okhttp3.*;
import okio.ByteString;
import org.json.JSONObject;

/** Foreground only. Audio goes to a new Codex call, never to the desktop mic. */
final class CodexVoicePanel {
    static final int MIC_PERMISSION=62;
    final ScrollView view;
    private final Activity app;
    private final MainActivity desktop;
    private Button collapse;
    private boolean permissionPending;
    private TextView status, hint, progress, historyTitle, upgradeStatus;
    private RadioButton readOnly, project;
    private Button dial, mute, viewHistory, upgrade;
    private ListView transcript;
    private final VoiceMessages messages = new VoiceMessages();
    private AlertDialog projectDialog, upgradeDialog;
    private CallSession current;
    boolean visible;
    private boolean noticeShown;
    private final Runnable recoveryNotice = new Runnable() {
        @Override public void run() {
            CallSession call=current;
            if(!visible || call==null || (call.gate.live() && !call.mediaRecovering && !call.stalled))return;
            if(!noticeShown && desktop!=null) {
                if(!call.gate.live())collapse.setText(tr("取消并返回桌面"));
                desktop.expandCodex();
            }
            noticeShown=true;
            String detail="";
            if(!call.gate.live()) {
                long remaining=call.retry.remaining(SystemClock.elapsedRealtime());
                detail=" · "+((VoiceReconnect.GRACE_MS-remaining)/1000)+"s / 60s";
                status.postDelayed(this,1000);
            }
            status.setText((!call.gate.live() ? tr("连接中断，正在重连…") :
                    call.stalled ? tr("连接中断，正在等待 Mac 响应") : tr("正在恢复语音…"))+detail);
        }
    };
    private final Runnable timeout = () -> {
        CallSession call = current;
        if (call == null || call.gate.live()) return;
        if (call.gate.restoring) retry(call);
        else if (call.gate.choosing()) end(call,tr("项目选择超时"));
        else end(call, call.gate.pending() ? tr("项目确认超时") : tr("语音连接超时"));
    };
    private final Runnable reconnect = () -> {
        CallSession call = current;
        if (visible && call != null && !call.closed && call.gate.restoring && call.socket==null)
            connect(call);
    };

    CodexVoicePanel(Activity app,MainActivity desktop) {
        this.app=app;
        this.desktop=desktop;
        Language.initialize(app);
        ScrollView scroll = new ScrollView(app);
        scroll.setFitsSystemWindows(true);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(DARK);
        LinearLayout box = new LinearLayout(app);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setPadding(dp(24),dp(32),dp(24),dp(32));
        scroll.addView(box,MATCH,WRAP);
        view=scroll;
        view.setTag("voice:panel");
        view.setClickable(true);
        if(desktop!=null){
            collapse=button(box,tr("返回桌面"),false);
            collapse.setTag("voice:collapse");
            collapse.setOnClickListener(v->desktop.leaveCodexPanel());
        }
        label(box,tr("Codex 语音通话"),26,MINT);
        RadioGroup modes = new RadioGroup(app);
        modes.setOrientation(LinearLayout.HORIZONTAL);
        modes.setBackground(background(0xff20292d));
        modes.setPadding(dp(4),dp(4),dp(4),dp(4));
        readOnly = mode(modes,tr("只读通话"),"voice:readOnly");
        project = mode(modes,tr("项目开发"),"voice:project");
        box.addView(modes,MATCH,WRAP);
        status = label(box,tr("等待接通"),19,WHITE);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        progress = label(box,"",15,MINT);
        progress.setBackground(background(0xff17252a));
        progress.setPadding(dp(12),dp(12),dp(12),dp(12));
        progress.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        dial = button(box,tr("开始通话"),true);
        dial.setTag("voice:dial");
        mute = button(box,tr("静音"),false);
        mute.setTag("voice:liveMute");
        mute.setEnabled(false);
        upgrade = button(box,tr("申请升级 MacPilot…"),false);
        upgrade.setTag("voice:upgrade");
        upgrade.setOnClickListener(v -> requestUpgrade(current));
        upgradeStatus = label(box,"",15,MINT);
        upgradeStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        clearUpgrade();
        viewHistory = button(box,tr("查看项目对话"),false);
        viewHistory.setTag("voice:history");
        viewHistory.setOnClickListener(v -> start(true));
        historyTitle = label(box,"",15,MINT);
        transcript = new ListView(app);
        transcript.setTag("voice:transcript");
        transcript.setSaveEnabled(false);
        transcript.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        transcript.setImportantForContentCapture(View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS);
        transcript.setBackground(background(0xff17252a));
        transcript.setStackFromBottom(true);
        transcript.setTranscriptMode(AbsListView.TRANSCRIPT_MODE_NORMAL);
        transcript.setAdapter(messages);
        // Keep the transcript independently scrollable inside the small-screen page.
        transcript.setOnTouchListener((v,event)->{
            if(event.getActionMasked()==MotionEvent.ACTION_DOWN)
                v.getParent().requestDisallowInterceptTouchEvent(true);
            return false;
        });
        box.addView(transcript,MATCH,dp(240));
        hint = label(box,"",15,0xffbecbd0);
        hint.setTag("voice:hint");
        modes.setOnCheckedChangeListener((group,id)->updateMode());
        modes.check(readOnly.getId());
        mute.setOnClickListener(v -> {
            if (current == null) return;
            current.muted = !current.muted;
            mute.setText(current.muted ? tr("恢复麦克风") : tr("静音"));
        });
        dial.setOnClickListener(v -> {
            if (current != null) {
                boolean hangup=current.gate.live();
                end(current,current.gate.historyOnly?tr("已取消连接"):tr("通话已结束"));
                if(hangup && desktop!=null)desktop.closeCodex();
            }
            else if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) start(false);
            else {
                permissionPending=true;
                app.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},MIC_PERMISSION);
            }
        });
    }

    private int dp(int n) { return Math.round(n * app.getResources().getDisplayMetrics().density); }

    private GradientDrawable background(int color) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(14));
        return shape;
    }

    private RadioButton mode(RadioGroup group,String text,String tag) {
        RadioButton button = new RadioButton(app);
        button.setId(View.generateViewId());
        button.setSaveEnabled(false);
        button.setTag(tag);
        button.setText(text);
        button.setTextSize(15);
        button.setButtonDrawable(null);
        button.setGravity(Gravity.CENTER);
        button.setMinHeight(dp(48));
        group.addView(button,new RadioGroup.LayoutParams(0,WRAP,1));
        return button;
    }

    private void updateMode() {
        for (RadioButton mode : new RadioButton[]{readOnly,project}) {
            mode.setTextColor(mode.isChecked()?DARK:WHITE);
            mode.setBackground(mode.isChecked()?background(MINT):null);
        }
        status.setText(tr("等待接通"));
        progress.setVisibility(View.GONE);
        clearMessages();
        viewHistory.setVisibility(project.isChecked()?View.VISIBLE:View.GONE);
        if(project.isChecked())app.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        else if(desktop==null)app.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        else CaptureSettings.apply(app.getWindow(),desktop.capture.allowed(CaptureSettings.Page.DESKTOP));
        hint.setText(project.isChecked()
            ? tr("请先在 MacPilot 设置中授权项目。授权多个项目后，可在手机上选择。确认后 Codex 可读写所选项目。语音发送至 Codex，使用已登录账号的额度。离开即挂断，已写入的文件会保留。")
                +"\n"+tr("项目通话的文字记录保存在 Mac，仅本机配对可查看，不保存录音。")
            : tr("在 Mac 设置中开启 Codex 语音。使用已登录账号的额度，语音发送至 Codex。只读临时会话，离开页面即挂断。建议使用耳机。"));
    }

    private void clearMessages() {
        messages.clear();
        transcript.setVisibility(View.GONE);
        historyTitle.setVisibility(View.GONE);
    }

    private void showMessages() {
        boolean empty = messages.isEmpty();
        historyTitle.setText(empty?tr("还没有项目对话"):tr("项目对话"));
        historyTitle.setVisibility(View.VISIBLE);
        transcript.setVisibility(empty?View.GONE:View.VISIBLE);
    }

    private Button button(LinearLayout box, String text, boolean primary) {
        Button button = new Button(app);
        button.setAllCaps(false);
        button.setText(text);
        button.setTextColor(primary?DARK:WHITE);
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33000000),
                background(primary?MINT:0xff20292d),null));
        button.setMinHeight(dp(50));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH,WRAP);
        params.topMargin = dp(10);
        box.addView(button,params);
        return button;
    }

    private TextView label(LinearLayout box, String text, int size, int color) {
        TextView view = new TextView(app);
        view.setText(text);
        view.setTextColor(color);
        view.setTextSize(size);
        view.setGravity(Gravity.CENTER);
        view.setLineSpacing(6,1);
        view.setPadding(0,dp(14),0,dp(14));
        box.addView(view,-1,-2);
        return view;
    }

    void permissionResult(int[] grants) {
        if(!permissionPending || !visible)return;
        permissionPending=false;
        if(grants.length==1 && grants[0]==PackageManager.PERMISSION_GRANTED)start(false);
        else status.setText(tr("通话需要麦克风权限"));
    }

    void stop() {
        visible=false;
        permissionPending=false;
        if(current!=null)end(current,tr("通话已结束"));
        clearMessages();
    }

    boolean connected(){return current!=null && current.gate.live();}
    boolean ongoing(){return current!=null && (current.gate.live() || current.gate.restoring);}
    boolean muted(){return current!=null && current.muted;}
    void toggleMute(){if(connected())mute.performClick();}

    private void start(boolean historyOnly) {
        if (!visible || current!=null || (historyOnly && !project.isChecked())) return;
        clearMessages();
        CallSession call = new CallSession(new VoiceCallGate(project.isChecked(),historyOnly),new VoiceReconnect());
        current=call;
        if(collapse!=null)collapse.setText(tr("取消并返回桌面"));
        project.setEnabled(false);
        readOnly.setEnabled(false);
        progress.setVisibility(View.GONE);
        dial.setText(historyOnly?tr("取消"):tr("挂断"));
        viewHistory.setVisibility(View.GONE);
        mute.setVisibility(historyOnly?View.GONE:View.VISIBLE);
        status.setText(call.gate.project?tr("正在获取项目…"):tr("正在连接 Codex…"));
        app.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        connect(call);
    }

    private void connect(CallSession call) {
        long limit = call.gate.restoring ? Math.min(35000,call.retry.remaining(SystemClock.elapsedRealtime())) : 35000;
        if (limit<=0) { end(call,tr("语音连接中断，请重新连接")); return; }
        try {
            if(call.pair==null) call.pair = new Pairing(app,null);
            if(call.gate.restoring) {
                if(!call.pair.canResume()) {end(call,tr("请重新连接 Mac"));return;}
                if(app.checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED) {
                    end(call,tr("通话需要麦克风权限"));
                    return;
                }
            }
            call.socket=MacSockets.connect(call.pair,call.gate.path(),call);
            armTimeout(limit);
        } catch(Exception ex){end(call,tr("请重新连接 Mac"));}
    }

    private void armTimeout(long millis) {
        status.removeCallbacks(timeout);
        status.postDelayed(timeout,millis);
    }

    private void retry(CallSession previous) {
        if (current!=previous) return;
        VoiceCallGate gate = previous.gate.reconnect();
        long now=SystemClock.elapsedRealtime();
        boolean first=previous.gate.live();
        int delay = previous.retry.nextDelay(now,first);
        if (gate==null || !visible || app.isFinishing() || app.isDestroyed() || delay<0) {
            end(previous,tr("语音连接中断，请重新连接"));
            return;
        }
        previous.shutdown(false);
        clearUpgrade();
        status.removeCallbacks(timeout);
        CallSession next = new CallSession(gate,previous.retry);
        next.pair=previous.pair;
        next.directory=previous.directory;
        next.task=previous.task;
        next.muted=previous.muted;
        current=next;
        mute.setEnabled(false);
        if(first){
            status.removeCallbacks(recoveryNotice);
            status.postDelayed(recoveryNotice,next.retry.noticeAfter(now));
        }
        status.postDelayed(reconnect,delay);
    }

    private void showProjectDialog(CallSession call,String title,AlertDialog.Builder builder) {
        status.setText(title);
        projectDialog = builder.setTitle(title)
            .setNegativeButton(tr("取消"),(dialog,which)->end(call,tr("已取消连接")))
            .setOnCancelListener(dialog->end(call,tr("已取消连接")))
            .create();
        projectDialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        projectDialog.show();
        armTimeout(60000);
    }

    private void chooseProject(CallSession call,String[] names) {
        if(current!=call || call.closed || !visible || app.isFinishing() || app.isDestroyed())return;
        showProjectDialog(call,tr("选择项目"),new AlertDialog.Builder(app)
            .setItems(names,(dialog,which)->{
                if(current!=call || call.closed || !visible || projectDialog!=dialog)return;
                projectDialog=null;
                if(!call.gate.select(names[which],call.socket::send)) {
                    end(call,tr("请重新连接 Mac"));
                    return;
                }
                status.setText(tr("正在获取项目…"));
                armTimeout(35000);
            }));
    }

    private void confirmProject(CallSession call,String name) {
        if(current!=call || call.closed || !visible || app.isFinishing() || app.isDestroyed())return;
        if (call.gate.restoring) {
            // offer() has checked both the project name and the same Mac-issued grant.
            if (!call.gate.confirm(call.socket::send)) retry(call);
            return;
        }
        boolean historyOnly=call.gate.historyOnly;
        showProjectDialog(call,tr("请确认开发项目"),new AlertDialog.Builder(app)
            .setMessage(name+"\n\n"+(historyOnly?tr("查看此项目的文字记录？不会打开麦克风或启动通话。"):
                tr("允许本次通话中的 Codex 读取和修改以上项目文件？")+"\n"+
                tr("项目通话的文字记录保存在 Mac，仅本机配对可查看，不保存录音。")))
            .setPositiveButton(historyOnly?tr("查看项目对话"):tr("确认并接通"),(dialog,which)->{
                if(current!=call || call.closed || !visible || projectDialog!=dialog)return;
                projectDialog=null;
                if(!call.gate.confirm(call.socket::send)) {
                    end(call,tr("请重新连接 Mac"));
                    return;
                }
                call.directory=name;
                status.setText(historyOnly?tr("正在读取项目对话…"):tr("正在连接 Codex…"));
                armTimeout(35000);
            }));
    }

    private void showProgress(CallSession call,boolean ended) {
        if (call.task == null) return;
        progress.setText((ended?tr("最后进度"):tr("任务进度"))+" · "+call.directory+"\n"+call.task);
        progress.setVisibility(View.VISIBLE);
    }

    private void clearUpgrade() {
        if(upgradeDialog!=null){upgradeDialog.dismiss();upgradeDialog=null;}
        upgrade.setVisibility(View.GONE);
        upgradeStatus.setVisibility(View.GONE);
        upgradeStatus.setText("");
    }

    private void showUpgrade(CallSession call,String text) {
        if(current!=call || call.closed || !call.gate.upgradeEnabled())return;
        upgrade.setVisibility(View.VISIBLE);
        upgrade.setEnabled(call.gate.canRequestUpgrade());
        if(text!=null) {
            upgradeStatus.setText(text);
            upgradeStatus.setVisibility(View.VISIBLE);
        }
    }

    private void requestUpgrade(CallSession call) {
        if(call==null || call.closed || !visible || upgradeDialog!=null || !call.gate.canRequestUpgrade())return;
        ScrollView scroll=new ScrollView(app);
        LinearLayout panel=new LinearLayout(app);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(22),dp(12),dp(22),dp(4));
        scroll.addView(panel);
        TextView notice=new TextView(app);
        notice.setText(tr("提交申请后，请在 Mac 上核对并确认。手机可通过已配对的无线调试或 USB 连接。升级手机会中断通话。"));
        panel.addView(notice);
        RadioGroup targets=new RadioGroup(app);
        panel.addView(targets);
        String[] labels={"Mac",tr("Android 手机"),tr("Mac 和 Android 手机")};
        String[] values={"mac","android","both"};
        for(int i=0;i<labels.length;i++){
            RadioButton target=new RadioButton(app);
            target.setId(View.generateViewId());
            target.setText(labels[i]);
            target.setTag(values[i]);
            target.setMinHeight(dp(48));
            targets.addView(target);
        }
        EditText version=new EditText(app);
        version.setHint(tr("目标版本，例如 0.6.8"));
        version.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        version.setSingleLine();
        version.setSaveEnabled(false);
        panel.addView(version);
        AlertDialog dialog=new AlertDialog.Builder(app)
            .setTitle(tr("申请升级 MacPilot"))
            .setView(scroll)
            .setNegativeButton(tr("取消"),null)
            .setPositiveButton(tr("提交申请"),null)
            .setOnDismissListener(d->{if(upgradeDialog==d)upgradeDialog=null;})
            .create();
        upgradeDialog=dialog;
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
        Button submit=dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        submit.setEnabled(false);
        targets.setOnCheckedChangeListener((group,id)->submit.setEnabled(id!=View.NO_ID));
        submit.setOnClickListener(v->{
            if(current!=call || call.closed || !visible || upgradeDialog!=dialog || !call.gate.canRequestUpgrade())return;
            RadioButton target=targets.findViewById(targets.getCheckedRadioButtonId());
            if(target==null)return;
            String value=version.getText().toString();
            if(!VoiceCallGate.validVersion(value)) {
                version.setError(tr("版本需为三段数字，每段 1 至 4 位，例如 0.6.8"));
                return;
            }
            submit.setEnabled(false);
            boolean sent=call.gate.requestUpgrade((String)target.getTag(),value,call.socket::send);
            dialog.dismiss();
            showUpgrade(call,sent?tr("升级申请已发送"):tr("升级申请未发送，请重试"));
        });
    }

    private void end(CallSession call,String reason) {
        if(current!=call)return;
        current=null;
        call.shutdown(true);
        status.removeCallbacks(recoveryNotice);
        noticeShown=false;
        status.removeCallbacks(reconnect);
        status.removeCallbacks(timeout);
        if(projectDialog!=null){projectDialog.dismiss();projectDialog=null;}
        clearUpgrade();
        if(desktop==null)app.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else {
            collapse.setText(tr("返回桌面"));
            if(visible)desktop.expandCodex();
        }
        status.setText(reason);
        showProgress(call,true);
        project.setEnabled(true);
        readOnly.setEnabled(true);
        dial.setText(tr("开始通话"));
        viewHistory.setVisibility(project.isChecked()?View.VISIBLE:View.GONE);
        mute.setVisibility(View.VISIBLE);
        mute.setEnabled(false);
        mute.setText(tr("静音"));
    }

    private final class CallSession extends WebSocketListener {
        Pairing pair;
        WebSocket socket;
        final VoiceCallGate gate;
        final VoiceReconnect retry;
        String directory,task;
        CallSession(VoiceCallGate gate,VoiceReconnect retry) {
            this.gate=gate;
            this.retry=retry;
        }
        volatile boolean closed, muted, signed;
        boolean mediaRecovering,stalled;
        final VoiceReconnect.Heartbeat heartbeat=new VoiceReconnect.Heartbeat();
        private final Runnable watchHeartbeat=new Runnable() {
            @Override public void run(){
                if(current!=CallSession.this || closed || !gate.live())return;
                long now=SystemClock.elapsedRealtime();
                if(heartbeat.expired(now)){
                    disconnected();
                    return;
                }
                boolean late=heartbeat.stalled(now);
                if(stalled!=late){
                    stalled=late;
                    status.removeCallbacks(recoveryNotice);
                    if(stalled)player.clear();
                    if(stalled || mediaRecovering)recoveryNotice.run();
                    else {noticeShown=false;status.setText(activeStatus());}
                }
                status.postDelayed(this,100);
            }
        };
        private final VoiceReplyStream player = new VoiceReplyStream(this::playbackFailed);
        void shutdown(boolean hangup) {
            closed=true;
            status.removeCallbacks(watchHeartbeat);
            if(socket!=null) {
                if(hangup && (gate.live() || (gate.restoring && signed)))
                    socket.send("{\"type\":\"hangup\"}");
                socket.close(1000,null);
            }
            gate.close();
            player.stop();
        }
        void disconnected() {
            if(closed)return;
            closed=true;
            app.runOnUiThread(()->retry(this));
        }
        String activeStatus(){
            return gate.project?tr("通话中 · 项目开发")+"\n"+directory:tr("通话中 · 只读");
        }
        private void playbackFailed(RuntimeException error) {
            if (closed) return;
            android.util.Log.w("MacPilotVoice","Playback failed: " + error.getClass().getSimpleName());
            fail(tr("回复音频播放失败"));
        }
        private volatile String failure=tr("无法接通，请检查主机版本、网络和 Codex 登录");
        void fail(String text) {
            if(closed)return;
            closed=true;
            app.runOnUiThread(()->end(this,text));
        }
        @Override public void onOpen(WebSocket ws,Response response){
            try {
                if(closed)return;
                JSONObject hello=new JSONObject(pair.hello());
                String ref=gate.resumeRef();
                if(ref!=null)hello.put("voiceResume",ref).put("voiceAck",true);
                if(!ws.send(hello.toString()))disconnected();
            }
            catch(Exception e){fail(tr("请重新连接 Mac"));}
        }
        @Override public void onMessage(WebSocket ws,String raw){
            if(closed)return;
            try {
                JSONObject m=new JSONObject(raw);
                String type=m.getString("type");
                if(type.equals("challenge")){
                    gate.challenge();
                    signed=ws.send(pair.sign(m.getString("nonce")));
                    if(!signed)disconnected();
                } else if(type.equals("projects")){
                    String[] names=gate.choices(m.getJSONArray("projects"));
                    app.runOnUiThread(()->chooseProject(this,names));
                } else if(type.equals("project")){
                    String name=gate.offer(m);
                    app.runOnUiThread(()->confirmProject(this,name));
                } else if(type.equals("ready")){
                    gate.ready(m);
                    boolean acknowledged=Boolean.TRUE.equals(m.opt("voiceAck"));
                    if(acknowledged)heartbeat.received(SystemClock.elapsedRealtime());
                    player.start();
                    app.runOnUiThread(()->{
                        if(current!=this || closed)return;
                        status.removeCallbacks(timeout);
                        status.removeCallbacks(recoveryNotice);
                        noticeShown=false;
                        status.setText(activeStatus());
                        mute.setEnabled(true);
                        if(collapse!=null)collapse.setText(tr("收起通话，查看桌面"));
                        showUpgrade(this,null);
                        new Thread(()->record(ws),"CodexVoiceInput").start();
                        if(acknowledged)status.postDelayed(watchHeartbeat,100);
                    });
                } else if(type.equals("voiceAck")){
                    if(!gate.live())throw new IllegalStateException("not live");
                    heartbeat.received(SystemClock.elapsedRealtime());
                } else if(type.equals("upgrade")){
                    String text=gate.upgradeState(m.opt("state"));
                    if(text!=null)app.runOnUiThread(()->showUpgrade(this,text));
                } else if(type.equals("history")){
                    gate.history();
                    var entries=VoiceMessages.parse(m.getJSONArray("messages"));
                    app.runOnUiThread(()->{
                        if(current!=this)return;
                        messages.replace(entries);
                        showMessages();
                        if(gate.historyOnly)end(this,tr("项目对话")+" · "+directory);
                    });
                } else if(type.equals("message")){
                    gate.requireProjectCall();
                    var entry=new VoiceMessages.Message(m);
                    app.runOnUiThread(()->{
                        if(current!=this)return;
                        messages.append(entry);
                        showMessages();
                    });
                } else if(type.equals("recovering") || type.equals("resumed")){
                    if(!gate.live())throw new IllegalStateException("not live");
                    app.runOnUiThread(()->{
                        if(current!=this || closed)return;
                        boolean recovering=type.equals("recovering");
                        if(mediaRecovering==recovering)return;
                        mediaRecovering=recovering;
                        status.removeCallbacks(recoveryNotice);
                        if(stalled)recoveryNotice.run();
                        else if(recovering)status.postDelayed(recoveryNotice,VoiceReconnect.NOTICE_MS);
                        else {noticeShown=false;status.setText(activeStatus());}
                    });
                } else if(type.equals("task")){
                    String text=gate.task(m);
                    app.runOnUiThread(()->{
                        if(current!=this)return;
                        task=text;
                        showProgress(this,false);
                    });
                } else {
                    switch(m.optString("error")){
                        case "login": failure=tr("请在 Mac 上用 ChatGPT 登录 Codex");break;
                        case "missing": failure=tr("Mac 未找到 Codex");break;
                        case "disabled": failure=tr("Mac 已锁定或语音已关闭");break;
                        case "approval": failure=gate.project?tr("额外权限请求已拒绝"):tr("只读通话不接受操作审批");break;
                        case "project": failure=tr("请在 MacPilot 设置中选择或重新授权项目文件夹");break;
                        case "timeout": failure=gate.choosing()?tr("项目选择超时"):tr("项目确认超时");break;
                        case "history": failure=tr("无法读取项目对话，请检查 Mac 上的项目授权");break;
                        case "closed": failure=tr("通话已断开");break;
                        case "policy": failure=tr("项目权限与预期不符，通话已取消");break;
                        case "unavailable": failure=tr("Codex 语音不可用，请检查账号和版本");break;
                    }
                    fail(failure);
                }
            }catch(SecurityException ex){fail(tr("项目授权已变化，请重新确认"));}
            catch(Exception ex){fail(failure);}
        }

        @SuppressLint("MissingPermission")
        private void record(WebSocket ws){
            AudioRecord mic=null;
            AcousticEchoCanceler echo=null;
            try {
                int min=AudioRecord.getMinBufferSize(24000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT);
                if(closed)return;
                if(min<=0)throw new IllegalStateException();
                mic=new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,24000,
                    AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,Math.max(7680,min));
                if(AcousticEchoCanceler.isAvailable()){
                    echo=AcousticEchoCanceler.create(mic.getAudioSessionId());
                    if(echo!=null)echo.setEnabled(true);
                }
                if(closed)return;
                mic.startRecording();
                byte[] frame=new byte[1920];
                while(!closed){
                    int count=mic.read(frame,0,frame.length,AudioRecord.READ_BLOCKING);
                    if(closed)break;
                    if(count!=frame.length)throw new IllegalStateException();
                    if(muted || heartbeat.stalled(SystemClock.elapsedRealtime()))java.util.Arrays.fill(frame,(byte)0);
                    if(ws.queueSize()<19200 && !ws.send(ByteString.of(frame))){
                        disconnected();
                        break;
                    }
                }
            }catch(Exception ex){if(!closed)fail(tr("无法启动通话麦克风"));}
            finally{if(echo!=null)echo.release();if(mic!=null)mic.release();}
        }

        @Override public void onMessage(WebSocket ws,ByteString packet){
            if(closed)return;
            try {
                if(!gate.live())throw new IllegalStateException("not ready");
                if(!heartbeat.stalled(SystemClock.elapsedRealtime()))player.enqueue(packet);
            } catch(RuntimeException error) {
                playbackFailed(error);
            }
        }
        @Override public void onClosing(WebSocket ws,int code,String reason){
            closedByMac(code);
            ws.close(1000,null);
        }
        @Override public void onClosed(WebSocket ws,int code,String reason){closedByMac(code);}
        private void closedByMac(int code){
            if (closed) return;
            if (VoiceReconnect.recoverClose(code,gate.restoring && !gate.live())) {
                disconnected();
                return;
            }
            fail(code==4003 || code==4001 ? tr("请在 Mac 开启语音并保持解锁"):
                code==4004 ? tr("语音连接中断，请重新连接"):
                code==1013 ? tr("已有通话进行中"):code==1000?tr("通话已结束"):failure);
        }
        @Override public void onFailure(WebSocket ws,Throwable error,Response response){
            if(closed)return;
            if(response==null && VoiceReconnect.transientFailure(error)
                    && (gate.live() || gate.restoring))
                disconnected();
            else fail(gate.live()?tr("通话已断开"):failure);
        }
    }
}
