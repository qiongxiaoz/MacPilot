package io.github.kisara115522.diverelay;

import static io.github.kisara115522.diverelay.Language.tr;

import android.Manifest;
import android.content.Intent;
import android.provider.MediaStore;
import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.*;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning;
import java.util.Locale;

public final class MainActivity extends Activity {
    static final int MINT=0xff83f1c6, DARK=0xff0b1113, WHITE=0xfff2f8fa, DIM=0xff99afb6;
    static final int MATCH=-1, WRAP=-2;
    final Handler ui=new Handler(Looper.getMainLooper());
    CaptureSettings capture;
    FrameLayout root;
    LinearLayout home,top,bottom,actions;
    ScrollView landing;
    TextView connectButton;
    boolean connecting,homeKnown,homeLocked;
    SurfaceView surface;
    FrameLayout offline;
    TextView reconnectButton,returnHome,connectionIssue;
    TextView help,status,details,talk,rotate,modeText,operate,autoRotate,leave,fit,fill,voiceMode;
    View topShade,bottomShade;
    boolean liveMic,compactControls;
    private boolean duplexMode,duplexReady,duplexMuted;
    private boolean duplexFocusPaused;
    private long rotationUntil;
    private final Runnable focusTimeout=()->{if(duplexFocusPaused)release();};
    private LinearLayout duplexBar;
    private TextView duplexStatus,duplexMute;
    android.app.AlertDialog voicePicker;
    private boolean fillDesktop;
    private VideoLayout videoImage;
    private boolean cropGesture;
    private boolean showMenu;
    boolean controlling;
    private boolean directTouch=true;
    private TextView touchMode,keyboard;
    final DesktopTextInput desktopText=new DesktopTextInput(this);
    private boolean controlHintShown;
    private PilotPanel pilot;
    private CodexVoicePanel codex;
    private LinearLayout callBar;
    private TextView callMute,desktopTools,voiceSide,desktopCall;
    private boolean voiceOnLeft;
    private PointerOverlay pointer;
    private android.window.OnBackInvokedCallback controlBack;
    private final SpaceSwipe spaceSwipe=new SpaceSwipe();
    void cancelPointer(){
        spaceSwipe.cancel();
        if(pointer!=null)pointer.cancel();
    }
    private void removePointer(){
        desktopText.close();
        spaceSwipe.cancel();
        if(pointer==null)return;
        if(controlling)setControl(false);
        pointer.cancel();
        root.removeView(pointer);
        pointer=null;
    }
    Link link;
    MacLoginDialog desktop;
    String verifiedOrigin,verifiedPeer;
    boolean directLogin;
    long lockedAt;
    int width=16,height=10;
    boolean chrome=true,live,floating;
    int heldPress;
    int screenId;
    boolean foreground;
    private boolean audioPaused,backgroundPause;
    private TextView stalled,voiceAfterRetry;
    private final DesktopRecovery recovery=new DesktopRecovery();
    final RemoteLogin.ReturnCheck loginReturn=new RemoteLogin.ReturnCheck();
    boolean lockNotice;
    boolean loginRequested;
    boolean checkOnce;
    Boolean screenSharing,tailnet;
    private boolean samePair(){
        var saved=Pairing.prefs(this);
        return recovery.matches(saved.getString("alias",""),Pairing.saved(this),saved.getString("pin",""));
    }

    private final Runnable retry=()->{
        if(!foreground || live || connecting || link!=null || !recovery.pending())return;
        if(!samePair() || lockNotice || (desktop!=null && !desktop.directPlaying())){
            leavePlayer(tr("已取消重连"));
            return;
        }
        if(recovery.tools())connectTools(null);
        else connect(null);
    };
    private final Runnable retryNotice=this::showRetry;

    private void clearRetryTimers(){
        ui.removeCallbacks(retry);
        ui.removeCallbacks(retryNotice);
        if(retryHint!=null)retryHint.setVisibility(View.GONE);
        clearStall();
    }
    void cancelRetry(){
        backgroundPause=false;
        recovery.cancel();
        clearRetryTimers();
    }
    private void recovered(){
        backgroundPause=false;
        recovery.online();
        clearRetryTimers();
    }
    private void scheduleRetry(boolean alreadyNotified){
        ui.removeCallbacks(retry);
        ui.removeCallbacks(retryNotice);
        long now=Link.now(),delay=recovery.next(now,alreadyNotified);
        if(!foreground)return;
        if(recovery.untilNotice(now)==0)showRetry();
        else ui.postDelayed(retryNotice,recovery.untilNotice(now));
        ui.postDelayed(retry,delay);
    }
    private void showRetry(){
        if(!foreground || !recovery.pending())return;
        String progress=tr("正在重连…")+" ("+recovery.attempt()+")";
        if(offline!=null){
            if(offline.getVisibility()!=View.VISIBLE && codex!=null && codex.view.isShown())
                toast(tr("连接已断开")+" · "+progress);
            offline.setVisibility(View.VISIBLE);
            connectionIssue.setText(progress);
            reconnectButton.setVisibility(View.GONE);
            returnHome.setText(tr("取消自动重连"));
            updateRetryVoice();
        }else{
            dismissPilot();
            help.setText(tr("连接已断开")+" · "+progress);
            retryHint.setText(tr("取消自动重连"));
            retryHint.setVisibility(View.VISIBLE);
        }
    }
    private void updateRetryVoice(){
        if(offline==null || voiceAfterRetry==null)return;
        boolean enabled=recovery.voice()!=DesktopRecovery.Voice.OFF;
        voiceAfterRetry.setVisibility(enabled?View.VISIBLE:View.GONE);
        if(enabled)voiceAfterRetry.setText((recovery.voice()==DesktopRecovery.Voice.MUTED?
                tr("恢复连接后保持静音"):tr("恢复连接后继续语音"))+" · "+tr("取消"));
    }
    private void clearStall(){
        if(stalled==null)return;
        if(stalled.getParent() instanceof ViewGroup parent)parent.removeView(stalled);
        stalled=null;
    }
    private void showStall(boolean videoOnly){
        clearStall();
        if(!foreground || link==null || recovery.pending())return;
        cancelPointer();
        // The keyboard dialog is a narrow bottom sheet. Keep the notice on the desktop above it.
        android.app.Dialog dialog=pilot!=null ? pilot.dialog : null;
        ViewGroup host=dialog==null ? root : dialog.findViewById(android.R.id.content);
        if(host==null)return;
        String notice=videoOnly?tr("画面暂停，正在恢复"):tr("连接中断，正在等待 Mac 响应");
        stalled=button(notice+" · "+tr("断开"),false,v->{
            dismissPilot();
            disconnect(tr("已断开"));
        });
        stalled.setBackground(bg(0xf5131b1e,16));
        var layout=new FrameLayout.LayoutParams(WRAP,WRAP,Gravity.TOP|Gravity.CENTER_HORIZONTAL);
        layout.topMargin=dp(58);
        host.addView(stalled,layout);
        stalled.announceForAccessibility(stalled.getText());
    }
    double x=.5,y=.5,z=1;
    long lastView;
    String audio="off";
    final Runnable hide=()->{if(live&&link!=null&&(wide() || heldPress!=0)&&(heldPress==0||liveMic))bars(false);};
    final Runnable finalView=()->{if(link!=null){lastView=Link.now();link.view(x,y,z);}};

    int dp(int v){return Math.round(v*getResources().getDisplayMetrics().density);}
    boolean wide(){return root.getWidth()>root.getHeight();}
    GradientDrawable bg(int color,int r) {
        GradientDrawable d=new GradientDrawable();
        d.setColor(color);d.setCornerRadius(dp(r));return d;
    }
    LinearLayout box(boolean column) {
        LinearLayout l=new LinearLayout(this);
        l.setGravity(Gravity.CENTER_VERTICAL);
        l.setOrientation(column?LinearLayout.VERTICAL:LinearLayout.HORIZONTAL);
        return l;
    }
    TextView text(String label,int sp,int color,boolean bold) {
        TextView v=new TextView(this);
        v.setText(label);v.setTextColor(color);v.setTextSize(sp);
        v.setTypeface(Typeface.create(bold?"sans-serif-medium":"sans-serif",Typeface.NORMAL));
        v.setIncludeFontPadding(false);
        return v;
    }
    TextView button(String label,boolean main,View.OnClickListener action) {
        TextView b=text(label,main?16:14,main?DARK:WHITE,true);
        b.setGravity(Gravity.CENTER);
        b.setMaxLines(1);
        b.setAutoSizeTextTypeUniformWithConfiguration(11,main?16:14,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        var ripple=new android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(main?0x33112a22:0x22ffffff),bg(main?MINT:0xee20292d,16),null);
        b.setBackground(ripple);
        b.setPadding(dp(14),dp(10),dp(14),dp(10));
        b.setMinHeight(dp(main?54:44));
        b.setOnClickListener(action);
        b.setFocusable(true);
        return b;
    }
    LinearLayout.LayoutParams lp(int w,int h,int top) {
        var p=new LinearLayout.LayoutParams(w,h);p.topMargin=dp(top);return p;
    }
    void gap(LinearLayout l,int size) {l.addView(new Space(this),dp(size),1);}
    void grow(LinearLayout l,View v) {l.addView(v,new LinearLayout.LayoutParams(0,WRAP,1));}
    android.app.Dialog guideWindow;
    private View playerIssue;
    private TextView retryHint;
    void openGuide(String topic){
        if(isDestroyed() || isFinishing() || guideWindow!=null)return;
        if(!live && offline==null)cancelRetry();
        cancelPointer();
        release();
        clearIssue();
        if(retryHint!=null)retryHint.setVisibility(View.GONE);
        try {new SetupGuide(this).open(topic);}
        catch(Exception ex){
            guideWindow=null;
            new android.app.AlertDialog.Builder(this)
                .setMessage(tr("指南加载失败，请使用在线图文教程。"))
                .setPositiveButton(tr("在线图文教程"),(dialog,i)->onlineGuide())
                .setNegativeButton(tr("关闭"),null).show();
        }
    }
    void onlineGuide(){
        String page=Language.english()?"GETTING_STARTED.en.md":"GETTING_STARTED.md";
        String url="https://github.com/kisara115522/Skydive-Mobile/blob/main/"+page;
        try{startActivity(new Intent(Intent.ACTION_VIEW,android.net.Uri.parse(url)));}
        catch(android.content.ActivityNotFoundException e){toast(tr("请在浏览器打开 ")+url);}
    }
    void toast(String msg){Toast.makeText(this,msg,Toast.LENGTH_SHORT).show();}
    void explain(TextView view,String message,String fallback){
        String topic=Language.guideTopic(message,fallback);
        view.setText(message+"\n"+tr("查看图文教程")+"  ›");
        view.setTextColor(MINT);
        view.setMinHeight(dp(44));
        view.setOnClickListener(v->openGuide(topic));
        view.setFocusable(true);
    }
    void clearIssue(){
        if(playerIssue!=null){
            root.removeView(playerIssue);
            playerIssue=null;
        }
    }
    void problem(String message,String topic){
        if(offline!=null){explain(connectionIssue,message,topic);return;}
        if(!live){explain(help,message,topic);return;}
        clearIssue();
        var tip=text("",14,MINT,true);
        LinearLayout banner=box(false);
        playerIssue=banner;
        banner.setBackground(bg(0xf0112227,16));
        tip.setGravity(Gravity.CENTER_VERTICAL);
        tip.setPadding(dp(14),dp(9),0,dp(9));
        grow(banner,tip);
        TextView dismiss=button("×",false,v->clearIssue());
        dismiss.setPadding(0,0,0,0);
        dismiss.setBackgroundColor(Color.TRANSPARENT);
        dismiss.setContentDescription(tr("关闭"));
        banner.addView(dismiss,dp(48),dp(48));
        explain(tip,message,topic);
        int room=Math.max(dp(160),root.getWidth()-dp(48));
        var layout=new FrameLayout.LayoutParams(Math.min(room,dp(430)),WRAP,Gravity.TOP|Gravity.CENTER_HORIZONTAL);
        layout.topMargin=top.getTop()+dp(51);
        root.addView(banner,layout);
        tip.announceForAccessibility(tip.getText());
        banner.postDelayed(()->{if(playerIssue==banner)clearIssue();},10000);
    }
    void homeInfo(String message){
        String topic=Language.guideTopic(message,null);
        if(topic!=null){explain(help,message,topic);return;}
        help.setOnClickListener(null);
        help.setClickable(false);
        help.setFocusable(false);
        help.setTextColor(DIM);
        help.setText(message.isEmpty()?tr("麦克风默认关闭，可切换按键语音和实时语音"):message);
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        capture=new CaptureSettings(this);
        Language.initialize(this);
        getWindow().setNavigationBarColor(DARK);
        root=new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            if(live && (r-l!=or-ol || b-t!=ob-ot)){
                layoutVideo();
            }
        });
        setContentView(root);
        showHome("");
    }
    void immersive(boolean enabled) {
        if(Build.VERSION.SDK_INT>=30) {
            WindowInsetsController c=getWindow().getInsetsController();
            if(c==null)return;
            c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            if(enabled)c.hide(WindowInsets.Type.systemBars());else c.show(WindowInsets.Type.systemBars());
        } else {
            root.setSystemUiVisibility(enabled?View.SYSTEM_UI_FLAG_HIDE_NAVIGATION|
                View.SYSTEM_UI_FLAG_FULLSCREEN|View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY:0);
        }
    }
    void showHome(String error) {
        if(voicePicker!=null)voicePicker.dismiss();
        closeCodex();
        removePointer();
        ++screenId;
        loginRequested=false;live=false;heldPress=0;controlling=false;audio="off";width=16;height=10;
        fillDesktop=false;
        voiceOnLeft=false;
        ui.removeCallbacks(hide);ui.removeCallbacks(finalView);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
        immersive(false);
        boolean known=!Pairing.saved(this).isEmpty();
        boolean reuse=offline==null && connecting && homeKnown==known && !homeLocked && !lockNotice;
        offline=null;
        connecting=false;
        clearIssue();
        if(surface!=null){root.removeView(surface);surface=null;}
        root.setOnTouchListener(null);
        CaptureSettings.apply(getWindow(),!known || capture.allowed(CaptureSettings.Page.HOME));
        if(reuse) {
            setConnecting(false);
            homeInfo(error);
            return;
        }
        root.removeAllViews();
        root.setBackgroundColor(DARK);
        homeKnown=known;
        homeLocked=lockNotice;
        landing=new ScrollView(this);
        landing.setFillViewport(true);
        landing.setBackgroundColor(DARK);
        root.addView(landing,MATCH,MATCH);
        home=box(true);
        home.setGravity(Gravity.CENTER_HORIZONTAL);
        home.setPadding(dp(26),dp(40),dp(26),dp(28));
        landing.addView(home,MATCH,WRAP);
        LinearLayout brand=box(false);
        ImageView mark=new ImageView(this);
        mark.setImageResource(R.drawable.icon);
        brand.addView(mark,dp(34),dp(34));gap(brand,10);
        brand.addView(text("MacPilot",19,WHITE,true));home.addView(brand,lp(WRAP,WRAP,12));
        home.addView(new Space(this),new LinearLayout.LayoutParams(1,dp(10),1));
        if(lockNotice && known) {
            ImageView lock=new ImageView(this);
            lock.setImageResource(R.drawable.lock);
            home.addView(lock,lp(dp(112),dp(112),0));
        } else home.addView(new DevicesView(this),lp(MATCH,dp(170),0));
        TextView title=text(known?(lockNotice?tr("Mac 已锁定"):tr("你的 Mac")):tr("连接你的 Mac"),30,WHITE,true);
        home.addView(title,lp(WRAP,WRAP,10));
        TextView line=text(known?java.net.URI.create(Pairing.saved(this)).getHost():tr("扫描 Mac 上的二维码，只需配对一次"),15,known?MINT:DIM,false);
        line.setGravity(Gravity.CENTER);
        home.addView(line,lp(MATCH,WRAP,10));
        if(lockNotice && known) {
            String guidance=Boolean.FALSE.equals(screenSharing) ?
                tr("未检测到系统屏幕共享。请先在 Mac 上开启，仅允许自己的账户。") :
                screenSharing==null ? tr("请点「检查并重连」，重新获取 Mac 状态。") :
                directLogin && verifiedOrigin!=null ? (LoginVault.hasSaved(this) ?
                    tr("验证指纹后将使用本机保存的登录信息。") : tr("先验证手机指纹，再登录 Mac。默认不保存账号和密码。")) :
                !directLogin && !Boolean.TRUE.equals(tailnet) ? tr("请在 Mac 上为这部手机开启公网直连和锁屏登录，再点「检查并重连」。") :
                verifiedOrigin==null ? tr("登录会话已结束。请点「检查并重连」确认 Mac 当前状态。") :
                verifiedPeer==null || verifiedPeer.isEmpty() ? tr("请更新 Mac 主机并确认 Tailscale 已连接，再点「检查并重连」。") :
                tr("画面与语音已暂停。登录正在运行 Skydive 的 Mac 用户后，可切回高清。");
            TextView state=text(guidance,15,WHITE,false);
            state.setGravity(Gravity.CENTER);
            if(!canSignIn())explain(state,guidance,"sharing");
            home.addView(state,lp(MATCH,WRAP,18));
        }
        home.addView(new Space(this),new LinearLayout.LayoutParams(1,dp(22),1.3f));
        actions=box(true);
        int panelWidth=Math.min(dp(390),getResources().getDisplayMetrics().widthPixels-dp(56));
        home.addView(actions,lp(Math.max(dp(200),panelWidth),WRAP,0));
        if(known) {
            boolean canLaunch=canSignIn();
            if(canLaunch)actions.addView(button(tr("在 App 内登录 Mac"),true,v->confirmLogin()),lp(MATCH,dp(56),0));
            connectButton=button(lockNotice?tr("检查并重连"):tr("连接 Mac"),!canLaunch,v->{
                if(connecting || recovery.pending()){cancelConnect();return;}
                cancelRetry();checkOnce=lockNotice;connect(null);
            });
            actions.addView(connectButton,lp(MATCH,dp(56),canLaunch?12:0));
            LinearLayout tools=box(false);
            grow(tools,button(tr("工具面板"),false,v->connectTools(null)));
            gap(tools,10);
            grow(tools,button(tr("文件收发"),false,v->{
                cancelRetry();
                startActivity(new Intent(this,FileShareActivity.class));
            }));
            actions.addView(tools,lp(MATCH,dp(52),12));
            actions.addView(button(tr("Codex 语音通话"),false,v->{
                cancelRetry();
                startActivity(new Intent(this,CodexVoiceActivity.class));
            }),lp(MATCH,dp(52),12));
            LinearLayout row=box(false);
            grow(row,button(canLaunch && !directLogin && hasViewer()?tr("其他查看器"):lockNotice?tr("登录设置"):tr("远程登录"),false,v->{
                if(lockNotice)loginGuide();else requestLogin();
            }));gap(row,10);
            grow(row,button(tr("管理配对"),false,v->manage()));
            actions.addView(row,lp(MATCH,dp(52),12));
        } else {
            connectButton=button(tr("扫描配对码"),true,v->{if(connecting)cancelConnect();else scan();});
            actions.addView(connectButton,lp(MATCH,dp(56),0));
            LinearLayout row=box(false);
            grow(row,button(tr("从相册识别"),false,v->pickImage()));gap(row,10);
            grow(row,button(tr("粘贴链接"),false,v->pasteLink()));
            actions.addView(row,lp(MATCH,dp(52),12));
            TextView manual=button(tr("手动输入配对链接"),false,v->manualLink());
            manual.setTextSize(14);
            manual.setTextColor(MINT);
            manual.setBackgroundColor(Color.TRANSPARENT);
            actions.addView(manual,lp(MATCH,dp(44),6));
        }
        help=text(error.isEmpty()?(lockNotice?tr("解锁后再连接 · 麦克风保持关闭"):tr("麦克风默认关闭，可切换按键语音和实时语音")):error,13,error.isEmpty()?DIM:0xffffad98,false);
        help.setGravity(Gravity.CENTER);
        help.setMinHeight(dp(42));
        home.addView(help,lp(MATCH,WRAP,10));
        if(!error.isEmpty())homeInfo(error);
        retryHint=button(tr("取消自动重连"),false,v->cancelConnect());
        retryHint.setVisibility(View.GONE);
        home.addView(retryHint,lp(MATCH,WRAP,4));
        TextView language=button(Language.english()?"Language · EN":"语言 · 中文",false,v->chooseLanguage());
        language.setTextSize(13);
        language.setTextColor(MINT);
        language.setBackgroundColor(Color.TRANSPARENT);
        TextView screenshots=button(tr("截屏与录屏"),false,v->{
            if(live || connecting || desktop!=null)return;
            cancelRetry();
            capture.open(this);
        });
        screenshots.setTextSize(13);
        screenshots.setTextColor(MINT);
        screenshots.setBackgroundColor(Color.TRANSPARENT);
        LinearLayout settings=box(false);
        settings.addView(language,lp(WRAP,dp(46),0));
        gap(settings,12);
        settings.addView(screenshots,lp(WRAP,dp(46),0));
        home.addView(settings,lp(WRAP,WRAP,0));
        actions.addView(button(tr("图文教程"),false,v->{
            openGuide(null);
        }),lp(MATCH,dp(46),12));
    }

    void chooseLanguage(){
        if(live || connecting || desktop!=null)return;
        cancelRetry();
        String[] values={"system","zh","en"};
        int current=java.util.Arrays.asList(values).indexOf(Language.selection(this));
        new android.app.AlertDialog.Builder(this).setTitle(tr("选择语言"))
            .setSingleChoiceItems(new String[]{tr("跟随系统"),"简体中文","English"},current,(dialog,index)->{
                dialog.dismiss();
                if(live || connecting || desktop!=null)return;
                Language.select(this,values[index]);
                showHome("");
            }).setNegativeButton(tr("取消"),null).show();
    }

    void setConnecting(boolean pending){
        connectButton.setText(pending?tr("取消连接"):homeKnown?(homeLocked?tr("检查并重连"):tr("连接 Mac")):tr("扫描配对码"));
        for(int i=0;i<actions.getChildCount();i++){
            View child=actions.getChildAt(i);
            if(child==connectButton)continue;
            child.setEnabled(!pending);
            child.setAlpha(pending ? .5f : 1f);
            if(child instanceof LinearLayout row) {
                for(int j=0;j<row.getChildCount();j++)row.getChildAt(j).setEnabled(!pending);
            }
        }
        if(retryHint!=null)retryHint.setVisibility(View.GONE);
        help.setOnClickListener(null);
        help.setClickable(false);
        if(pending){help.setText(tr("正在连接 Mac 并载入桌面…"));help.setTextColor(MINT);}
    }

    void cancelConnect(){
        dismissPilot();
        cancelRetry();
        if(link!=null){link.fail(tr("已取消连接"));link=null;}
        showHome(tr("已取消连接"));
    }

    void requestLogin(){
        if(!foreground || live || link!=null || connecting || desktop!=null)return;
        cancelRetry();
        if(Pairing.saved(this).isEmpty()){loginGuide();return;}
        checkOnce=true;loginRequested=true;connect(null);
        if(connecting)help.setText(tr("正在检查 Mac，已解锁时直接进入桌面…"));
        else loginRequested=false;
    }

    boolean canSignIn(){
        return foreground && lockNotice && Boolean.TRUE.equals(screenSharing)
            && verifiedOrigin!=null && verifiedOrigin.equals(Pairing.saved(this)) && Link.now()-lockedAt<120000
            && (directLogin || Boolean.TRUE.equals(tailnet) && verifiedPeer!=null && !verifiedPeer.isEmpty()
                && RemoteLogin.host(verifiedOrigin,true)!=null);
    }
    void confirmLogin(){
        cancelRetry();
        if(!canSignIn()){requestLogin();return;}
        String origin=verifiedOrigin;
        boolean direct=directLogin;
        // With a saved account, BiometricPrompt itself confirms the target Mac.
        if(direct && LoginVault.hasSaved(this)){startLogin(origin,true);return;}
        new android.app.AlertDialog.Builder(this)
            .setTitle(tr("连接 Mac 屏幕共享"))
            .setMessage(direct ? java.net.URI.create(origin).getHost()+tr("\n\n请确认这是你配对的 Mac。指纹验证后通过加密直连登录。默认不保存账号和密码。解锁后自动恢复高清，断开或切到后台可能使 Mac 重新锁屏。") :
                RemoteLogin.host(origin,true)+tr("\n\n请确认这是你自己的 Mac。登录组件通过 Tailscale 直连此主机，仅本次使用密码。解锁后自动切回高清。断开或切到后台可能使 Mac 重新锁屏。"))
            .setPositiveButton(tr("继续"),(d,i)->startLogin(origin,direct))
            .setNegativeButton(tr("取消"),null).show();
    }
    private void startLogin(String origin,boolean direct){
        if(!canSignIn() || !origin.equals(verifiedOrigin) || direct!=directLogin || desktop!=null || connecting || link!=null){
            problem(tr("状态已变化，请重新检查 Mac"),"login");return;
        }
        try{
            desktop=new MacLoginDialog(this,origin,verifiedPeer,direct,new MacLoginDialog.Events(){
                public void checkDesktop(){
                    if(!foreground || !origin.equals(Pairing.saved(MainActivity.this))) {
                        endLogin();return;
                    }
                    cancelRetry();checkOnce=true;
                    connect(null);
                }
                public void interrupted(boolean relocked){
                    // Only the authenticated, read-only keepalive can reach here.
                    // Never recreate a login dialog or send credentials on a retry.
                    if(desktop==null)return;
                    if(relocked){
                        // The keepalive can report a new lock before the video channel.
                        lockNotice=true;
                        checkOnce=loginRequested=false;
                        screenSharing=tailnet=null;
                        leavePlayer("");
                        return;
                    }
                    if(!foreground || !samePair() || !(desktop.directPlaying() || desktop.checking())){
                        endLogin();
                        ended(tr("已取消重连"));
                        return;
                    }
                    android.util.Log.i("MacPilotLink","retry=login_keepalive_lost");
                    endLogin();
                    checkOnce=lockNotice=loginRequested=false;
                    if(link!=null)link.retryTransport(tr("连接超时，请确认 Mac 在线"));
                    // If the video error won the race it already scheduled a retry.
                }
                public void ended(String reason){
                    desktop=null;verifiedOrigin=verifiedPeer=null;cancelRetry();
                    if(link!=null)link.fail(reason);
                    else showHome(reason);
                }
            });
            desktop.open();
        }catch(RuntimeException e){endLogin();problem(tr("登录组件不可用，请更新 Android System WebView 或使用其他查看器。"),"login");}
    }
    void endLogin(){
        if(desktop!=null){desktop.close();desktop=null;verifiedOrigin=verifiedPeer=null;}
    }

    void loginGuide() {
        cancelRetry();
        String saved=Pairing.saved(this);
        String host=RemoteLogin.host(saved,tailnet);
        boolean available=host!=null && Boolean.TRUE.equals(screenSharing) && hasViewer();
        String info=tr("在 Mac 打开「系统设置 → 通用 → 共享 → 屏幕共享」，仅允许自己的账号。")
            +tr("\n\n请先检查 Mac 状态。锁屏时使用内置登录，已解锁时直接进入桌面。");
        if(host==null)info+=tr("\n\n先用同一 Wi-Fi 连接一次，再在 Mac 上单独授权这部手机的公网直连和锁屏登录。");
        else info+="\n\n"+host+"  ·  5900";
        android.app.AlertDialog.Builder guide=new android.app.AlertDialog.Builder(this)
            .setTitle(available?tr("使用远程桌面登录"):tr("远程登录准备")).setMessage(info)
            .setNegativeButton(tr("关闭"),null);
        if(host!=null)guide.setNeutralButton(tr("复制地址"),(d,i)->{
            getSystemService(android.content.ClipboardManager.class)
                .setPrimaryClip(android.content.ClipData.newPlainText("Mac",host));
        });
        if(available)guide.setPositiveButton(tr("选择应用"),(d,i)->openViewer(saved));
        else if(!saved.isEmpty())guide.setPositiveButton(canSignIn()?tr("在 App 内登录"):tr("检查并重连"),(d,i)->{
            if(canSignIn())confirmLogin();else requestLogin();
        });
        guide.show();
    }
    private static final String[] VIEWERS={"com.gaurav.avnc","com.iiordanov.freebVNC","com.iiordanov.bVNC"};
    boolean hasViewer(){
        for(String name:VIEWERS)if(getPackageManager().getLaunchIntentForPackage(name)!=null)return true;
        return false;
    }
    void openViewer(String origin){
        String destination=RemoteLogin.viewerAddress(origin,tailnet);
        if(destination==null || !origin.equals(Pairing.saved(this)))return;
        String[] packages=VIEWERS;
        var names=new java.util.ArrayList<String>();
        var targets=new java.util.ArrayList<Intent>();
        for(String name:packages){
            Intent view=new Intent(Intent.ACTION_VIEW,android.net.Uri.parse(destination)).setPackage(name);
            if(view.resolveActivity(getPackageManager())==null)
                view=getPackageManager().getLaunchIntentForPackage(name);
            if(view==null)continue;
            targets.add(view);
            names.add((name.equals(packages[0])?"AVNC":name.equals(packages[1])?"bVNC":"bVNC Pro")+
                      (view.getData()==null?tr(" · 手动选择 Mac"):""));
        }
        if(targets.isEmpty()){
            new android.app.AlertDialog.Builder(this).setTitle(tr("未找到兼容的查看器"))
                .setMessage(tr("可自行安装支持 Mac 用户认证的可信远程桌面应用。已有其他应用时，复制地址后手动连接。"))
                .setPositiveButton(tr("复制 Mac 地址"),(d,i)->getSystemService(android.content.ClipboardManager.class)
                    .setPrimaryClip(android.content.ClipData.newPlainText("Mac",RemoteLogin.host(origin,tailnet))))
                .setNeutralButton(tr("查看图文教程"),(d,i)->openGuide("login"))
                .setNegativeButton(tr("关闭"),null).show();
            return;
        }
        new android.app.AlertDialog.Builder(this).setTitle(tr("选择受信任的查看器"))
            .setItems(names.toArray(new String[0]),(d,i)->{
                if(!origin.equals(Pairing.saved(this)))return;
                loginReturn.opening(origin);
                try {startActivity(targets.get(i));}
                catch(android.content.ActivityNotFoundException|SecurityException ex){
                    loginReturn.cancel();problem(tr("无法打开查看器，请复制地址手动连接"),"login");
                }
            }).setNegativeButton(tr("取消"),null).show();
    }

    void manage(){
        cancelRetry();
        endLogin();
        var items=new java.util.ArrayList<>(java.util.Arrays.asList(tr("扫描新配对码"),tr("从相册识别"),tr("粘贴新配对链接"),tr("忘记此 Mac"),tr("手动输入配对链接")));
        if(LoginVault.hasSaved(this))items.add(tr("清除已存登录信息"));
        new android.app.AlertDialog.Builder(this).setTitle(tr("管理配对"))
            .setItems(items.toArray(new String[0]),(d,i)->{
                if(i==0)scan();
                if(i==1)pickImage();
                if(i==2)pasteLink();
                if(i==4)manualLink();
                if(i==5)new android.app.AlertDialog.Builder(this)
                    .setTitle(tr("清除已存登录信息"))
                    .setMessage(tr("从这部手机删除 Mac 账号和密码，保留配对和授权。"))
                    .setPositiveButton(tr("清除"),(dialog,k)->showHome(LoginVault.clear(this) ?
                            tr("已清除本机登录信息") : tr("清除失败，请重试。")))
                    .setNegativeButton(tr("取消"),null).show();
                if(i==3)new android.app.AlertDialog.Builder(this)
                    .setMessage(tr("忘记后，需要在电脑旁重新扫码。"))
                    .setPositiveButton(tr("忘记"),(dialog,k)->{Pairing.forget(this);loginReturn.cancel();lockNotice=false;screenSharing=null;tailnet=null;showHome(tr("已忘记 Mac"));})
                    .setNegativeButton(tr("取消"),null).show();
            }).show();
    }
    void manualLink(){
        if(connecting || live)return;
        EditText link=new EditText(this);
        link.setHint("https://…/#…");
        link.setSingleLine();
        link.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        link.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        link.setSaveEnabled(false);
        link.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(2048)});
        new android.app.AlertDialog.Builder(this)
            .setTitle(tr("手动输入配对链接"))
            .setMessage(tr("在 Mac 上选择「添加手机 → 复制配对链接」。请输入包含地址与一次性配对码的完整链接。"))
            .setView(link)
            .setPositiveButton(tr("确认 Mac 地址"),(dialog,i)->confirmHost(link.getText().toString()))
            .setNegativeButton(tr("取消"),null).show();
    }
    void pasteLink(){
        var clip=getSystemService(android.content.ClipboardManager.class).getPrimaryClip();
        CharSequence value=clip!=null && clip.getItemCount()>0 ? clip.getItemAt(0).getText():null;
        if(value==null || value.length()>2048){explain(help,tr("请先复制 Mac 上的配对链接"),"pair");return;}
        confirmHost(value.toString());
    }
    void confirmHost(String raw){
        if(isFinishing() || isDestroyed() || connecting || live)return;
        try{
            if(LanRefresh.handle(this,raw,()->connect(null)))return;
            String address=new Pairing(this,raw).origin;
            new android.app.AlertDialog.Builder(this).setTitle(tr("确认 Mac 地址"))
                .setMessage(address+"\n"+(homeKnown?tr("连接成功后将替换已配对的 Mac。"):tr("请核对地址与本机生成的配对信息。")))
                .setPositiveButton(tr("连接桌面"),(d,i)->connect(raw))
                .setNeutralButton(tr("仅连接工具"),(d,i)->connectTools(raw))
                .setNegativeButton(tr("取消"),null).show();
        }catch(RuntimeException e){explain(help,tr("请使用 Mac 主机生成的完整配对链接"),"pair");}
    }

    private static final int PICK_IMAGE=128;
    void pickImage() {
        Intent choose=new Intent(Build.VERSION.SDK_INT>=33 ? MediaStore.ACTION_PICK_IMAGES : Intent.ACTION_OPEN_DOCUMENT);
        choose.setType("image/*");
        if(choose.resolveActivity(getPackageManager())==null) {
            choose=new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*");
        }
        try {startActivityForResult(choose,PICK_IMAGE);}
        catch(android.content.ActivityNotFoundException ex){explain(help,tr("未找到照片选择器，请粘贴链接。"),"pair");}
    }
    @Override protected void onActivityResult(int code,int result,Intent data) {
        super.onActivityResult(code,result,data);
        if(code!=PICK_IMAGE || result!=RESULT_OK || data==null || live)return;
        int generation=screenId;
        homeInfo(tr("正在本机识别…"));
        new Thread(()->{
            try {
                String text=Gallery.read(getContentResolver(),data.getData());
                ui.post(()->{
                    if(isFinishing() || isDestroyed() || generation!=screenId)return;
                    homeInfo("");
                    confirmHost(text);
                });
            } catch (Exception ex) {
                ui.post(()->{if(generation==screenId)explain(help,tr("请选一张只含一个清晰配对码的图片"),"pair");});
            }
        },"Local QR").start();
    }

    void scan() {
        GmsBarcodeScanning.getClient(this).startScan()
            .addOnSuccessListener(code->{if(code.getRawValue()!=null)confirmHost(code.getRawValue());})
            .addOnFailureListener(e->{
                if(isFinishing() || isDestroyed() || connecting || live)return;
                new android.app.AlertDialog.Builder(this).setTitle(tr("扫码服务不可用"))
                    .setItems(new String[]{tr("从相册识别"),tr("粘贴链接"),tr("查看图文教程")},(dialog,index)->{
                        if(index==0)pickImage();
                        else if(index==1)pasteLink();
                        else openGuide("pair");
                    }).setNegativeButton(tr("取消"),null).show();
            });
    }
    @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] results){
        super.onRequestPermissionsResult(code,permissions,results);
        if(code==CodexVoicePanel.MIC_PERMISSION){
            if(codex!=null)codex.permissionResult(results);
            return;
        }
        if(code==61){
            toast(results.length>0 && results[0]==PackageManager.PERMISSION_GRANTED ?
                 tr("麦克风已就绪，请再次操作语音按钮") : tr("麦克风未授权，可以输入文字指令。"));
            return;
        }
        if(code!=60 || !live || isFinishing() || isDestroyed())return;
        if(results.length>0 && results[0]==PackageManager.PERMISSION_GRANTED){
            toast(tr("麦克风已就绪，请再次操作语音按钮"));return;
        }
        new android.app.AlertDialog.Builder(this).setTitle(tr("开启手机麦克风"))
            .setMessage(tr("在「权限 → 麦克风」中选择「仅在使用中允许」。返回播放器后，使用语音按钮开启麦克风。"))
            .setPositiveButton(tr("打开本机设置"),(d,i)->SetupGuide.openSettings(this))
            .setNeutralButton(tr("查看图文教程"),(d,i)->openGuide("sound"))
            .setNegativeButton(tr("继续观看"),null).show();
    }
    void connectTools(String raw) {
        if(link!=null || live || connecting || desktop!=null || isFinishing() || isDestroyed())return;
        connecting=true;
        try {
            Pairing pair=new Pairing(this,raw);
            if(recovery.pending() && (!recovery.tools() || !recovery.matches(pair.alias,pair.origin,pair.pin))){
                cancelConnect();
                return;
            }
            if(!recovery.pending()){
                recovery.bind(pair.alias,pair.origin,pair.pin,true);
                setConnecting(true);
                help.setText(tr("正在连接工具…"));
            }
            link=new Link(pair,null,new Listener(++screenId));
        } catch(RuntimeException invalid) {
            cancelRetry();
            showHome(tr("请重新配对这台 Mac"));
        }
    }

    // Keep the existing surface, decoder, and paired desktop link mounted.
    private void openCodex(){
        if(offline!=null && codex!=null){expandCodex();return;}
        if(!live || !foreground || link==null || !link.hasFrame() || pilot!=null)return;
        release();
        cancelPointer();
        if(controlling)setControl(false);
        if(codex==null){
            codex=new CodexVoicePanel(this,this);
            codex.visible=true;
            callBar=box(false);
            callBar.setTag("voice:bar");
            callBar.setGravity(Gravity.CENTER);
            // Gaps between the call buttons must not click through to the desktop.
            callBar.setClickable(true);
            callBar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            TextView expand=button("Codex",true,v->openCodex());
            expand.setTag("voice:expand");
            expand.setContentDescription(tr("展开 Codex 通话"));
            expand.setOnLongClickListener(v->{
                if(!floating)return false;
                swapVoiceSide();
                return true;
            });
            callMute=button(tr("静音"),false,v->{
                if(codex==null)return;
                codex.toggleMute();
                updateCallMute();
            });
            callMute.setTag("voice:mute");
            TextView hangup=button(tr("挂断"),false,v->closeCodex());
            hangup.setTextColor(0xffffa39b);
            hangup.setTag("voice:hangup");
            for(TextView item:new TextView[]{expand,callMute,hangup}){
                item.setPadding(dp(5),0,dp(5),0);
                callBar.addView(item,new LinearLayout.LayoutParams(0,MATCH,1));
            }
            root.addView(callBar,new FrameLayout.LayoutParams(WRAP,dp(48),Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL));
            root.addView(codex.view,MATCH,MATCH);
            voiceMode.setEnabled(false);
            desktopTools.setEnabled(false);
            layoutVideo();
        }
        expandCodex();
    }
    private void updateCallMute(){
        callMute.setText(codex.muted()?tr("恢复麦克风"):tr("静音"));
    }
    void expandCodex(){
        if(codex==null)return;
        cancelPointer();
        ui.removeCallbacks(hide);
        callBar.setVisibility(View.GONE);
        codex.view.setVisibility(View.VISIBLE);
        codex.view.bringToFront();
        codex.view.scrollTo(0,0);
    }
    void leaveCodexPanel(){
        if(codex==null)return;
        if(!codex.connected()){closeCodex();return;}
        codex.view.setVisibility(View.GONE);
        updateCallMute();
        callBar.setVisibility(View.VISIBLE);
        callBar.bringToFront();
        if(live)bars(!wide(),false);
    }
    void closeCodex(){
        if(codex==null)return;
        codex.stop();
        root.removeView(codex.view);
        root.removeView(callBar);
        codex=null;callBar=null;callMute=null;
        desktopTools.setEnabled(true);
        voiceMode.setEnabled(true);
        CaptureSettings.apply(getWindow(),capture.allowed(CaptureSettings.Page.DESKTOP));
        if(live){layoutVideo();bars(true,false);}
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    private void dismissPilot(){
        PilotPanel old=pilot;
        pilot=null;
        if(old!=null)old.dismiss();
    }
    private void openPilot(boolean toolsOnly){
        Link current=link;
        if(current==null || pilot!=null || codex!=null)return;
        release();
        ui.removeCallbacks(hide);
        PilotPanel panel=new PilotPanel(this,(action,value)->link==current ? current.pilot(action,value) : 0,toolsOnly);
        pilot=panel;
        panel.show(()->{
            if(pilot!=panel)return;
            pilot=null;
            if(toolsOnly && recovery.pending()){cancelConnect();return;}
            if(link!=current)return;
            if(toolsOnly){cancelRetry();current.fail("");}
            else if(live)bars(true);
        });
    }

    void connect(String raw) {
        if(link!=null || live || connecting || isFinishing() || isDestroyed())return;
        if(raw!=null && raw.isBlank()){explain(help,tr("请先粘贴 Mac 生成的配对链接"),"pair");return;}
        final Pairing pair;
        try{pair=new Pairing(this,raw);}catch(RuntimeException e){
            if(offline!=null || recovery.pending())leavePlayer(tr("请重新配对这台 Mac"));
            else explain(help,tr("无效的配对链接"),"pair");
            return;
        }
        ui.removeCallbacks(retry);
        if(raw!=null)checkOnce=false;
        if(recovery.pending() && (recovery.tools() || !recovery.matches(pair.alias,pair.origin,pair.pin))){
            cancelConnect();
            return;
        }
        if(!recovery.pending())recovery.bind(pair.alias,pair.origin,pair.pin,false);
        connecting=true;
        int generation=++screenId;
        if(offline!=null){
            reconnectButton.setEnabled(false);
            reconnectButton.setText(tr("正在重连…"));
            connectionIssue.setOnClickListener(null);
            connectionIssue.setClickable(false);
            if(!recovery.pending())connectionIssue.setText(tr("正在等待 Mac 画面"));
            try {link=new Link(pair,surface.getHolder().getSurface(),new Listener(generation));}
            catch(RuntimeException e){cancelRetry();showOffline(tr("请确认主机在线后重试"),false);}
            return;
        }
        CaptureSettings.apply(getWindow(),capture.allowed(CaptureSettings.Page.DESKTOP)
            && (!homeKnown || capture.allowed(CaptureSettings.Page.HOME)));
        if(!recovery.pending())setConnecting(true);
        // Decode behind the opaque home screen. Keep it mounted across retries.
        surface=new SurfaceView(this);
        SurfaceView target=surface;
        root.addView(surface,0,new FrameLayout.LayoutParams(MATCH,MATCH,Gravity.CENTER));
        surface.getHolder().addCallback(new SurfaceHolder.Callback(){
            public void surfaceCreated(SurfaceHolder holder){
                if(screenId!=generation || link!=null) return;
                try {link=new Link(pair,holder.getSurface(),new Listener(generation));}
                catch(RuntimeException e){ui.post(()->{if(screenId==generation){cancelRetry();endLogin();showHome(tr("无法连接，请检查配对信息。"));}});}
            }
            public void surfaceChanged(SurfaceHolder h,int fmt,int w,int hgt){}
            public void surfaceDestroyed(SurfaceHolder h){
                if(surface==target && link!=null)link.fail(tr("已暂停，返回后会自动重连。"));
            }
        });
    }

    void showPlayer(){
        removePointer();
        videoImage=null;
        pointer=new PointerOverlay(this);
        pointer.setDirect(directTouch);
        root.addView(pointer,MATCH,MATCH);
        connecting=false;
        live=true;
        // An ongoing project call keeps its stricter screen-capture policy.
        if(codex==null)CaptureSettings.apply(getWindow(),capture.allowed(CaptureSettings.Page.DESKTOP));
        if(offline!=null){
            root.removeView(offline);
            offline=null;
        }else{
            root.removeView(landing);
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        }
        root.setBackgroundColor(Color.BLACK);
        immersive(true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        ui.removeCallbacks(focusTimeout);
        audioPaused=liveMic=duplexMode=duplexReady=duplexMuted=duplexFocusPaused=false;
        rotationUntil=0;
        showMenu=false;
        topShade=new View(this);
        bottomShade=new View(this);
        topShade.setBackground(PlayerChrome.scrim(true));
        bottomShade.setBackground(PlayerChrome.scrim(false));
        root.addView(topShade,new FrameLayout.LayoutParams(MATCH,dp(118),Gravity.TOP));
        root.addView(bottomShade,new FrameLayout.LayoutParams(MATCH,dp(146),Gravity.BOTTOM));
        top=box(false);
        status=text(tr("连接中…"),14,MINT,true);
        status.setOnClickListener(v->{
            Link current=link;
            if(current==null || !current.canControl())return;
            release();
            ui.removeCallbacks(hide);
            new android.app.AlertDialog.Builder(this).setTitle("Skydive")
                .setItems(new String[]{tr("打开 Skydive"),tr("开始监听"),tr("结束监听")},(dialog,index)->{
                    if(current==link)current.skydive(new String[]{"open","listen","end"}[index]);
                }).setOnDismissListener(d->{if(live)bars(true);}).show();
        });
        TextView apps=button(tr("工具"),false,v->{
            if(link!=null && link.hasFrame())openPilot(false);
        });
        desktopTools=apps;
        apps.setPadding(dp(6),0,dp(6),0);
        top.addView(apps,dp(52),dp(44));
        gap(top,4);
        TextView voice=button("Codex",false,v->openCodex());
        desktopCall=voice;
        voice.setTag("desktop:codex");
        voice.setContentDescription(tr("Codex 语音通话"));
        voice.setPadding(dp(4),0,dp(4),0);
        voice.setTextColor(MINT);
        top.addView(voice,dp(58),dp(44));
        gap(top,6);
        top.addView(status,new LinearLayout.LayoutParams(0,dp(44),1));
        rotate=button(tr("横屏"),false,v->{
            rotationUntil=Link.now()+1000;
            setRequestedOrientation(wide()?ActivityInfo.SCREEN_ORIENTATION_PORTRAIT:ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            bars(true);
        });
        rotate.setOnLongClickListener(v->{setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);toast(tr("已跟随系统旋转"));return true;});
        autoRotate=button(tr("自动"),false,v->{
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            bars(true);
        });
        top.addView(autoRotate);gap(top,8);
        top.addView(rotate);gap(top,8);
        leave=button(tr("断开"),false,v->requestDisconnect());
        top.addView(leave);
        root.addView(top,new FrameLayout.LayoutParams(MATCH,WRAP,Gravity.TOP));
        bottom=box(false);
        LinearLayout meta=box(true);
        modeText=text(tr("等待画面"),13,WHITE,true);details=text("H.264",11,DIM,false);
        modeText.setSingleLine(true);details.setSingleLine(true);
        meta.addView(modeText);meta.addView(details,lp(MATCH,WRAP,3));
        PlayerChrome.panel(meta);
        grow(bottom,meta);
        gap(bottom,8);
        fit=button(tr("全景"),false,v->selectView(false));
        bottom.addView(fit);
        fill=button(tr("铺满"),false,v->selectView(true));
        fill.setTag("desktop:fill");
        var fillParams=new LinearLayout.LayoutParams(WRAP,WRAP);
        fillParams.setMarginStart(dp(6));
        bottom.addView(fill,fillParams);
        voiceSide=button(tr("换边"),false,v->swapVoiceSide());
        voiceSide.setTag("desktop:voiceSide");
        bottom.addView(voiceSide,new LinearLayout.LayoutParams(fillParams));
        root.addView(bottom,new FrameLayout.LayoutParams(WRAP,WRAP,Gravity.BOTTOM|Gravity.START));
        voiceMode=button(tr("按键"),false,v->chooseVoiceMode());
        root.addView(voiceMode,new FrameLayout.LayoutParams(WRAP,dp(46),Gravity.BOTTOM|Gravity.END));
        talk=button(tr("按住说话"),true,v->{
            if(!liveMic)return;
            if(heldPress==0)startVoice();else release();
        });
        talk.setEnabled(false);
        talk.setOnTouchListener((v,e)->{
            if(liveMic)return false; // require a complete tap to open the live mic
            switch(e.getActionMasked()){
                case MotionEvent.ACTION_DOWN: startVoice(); break;
                case MotionEvent.ACTION_UP: case MotionEvent.ACTION_CANCEL: case MotionEvent.ACTION_POINTER_DOWN:
                    release();break;
            }
            return true;
        });
        floating=wide();
        root.addView(talk,new FrameLayout.LayoutParams(dp(184),dp(56),Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL));
        addDuplexBar();
        x=y=.5;z=1;chrome=true;
        operate=button(tr("操控"),false,v->{
            if(!controlling && (link==null || !link.canClick())){
                problem(tr("鼠标控制未启用。请在 Mac 主机设置中允许已配对手机操控鼠标。"),"mouse");
                return;
            }
            if(!controlling && !link.canPoint()){
                problem(tr("虚拟鼠标需要更新 Mac 主机"),"mouse");
                return;
            }
            if(!duplexActive())release();
            setControl(!controlling);
            bars(!controlling);
        });
        var o=new FrameLayout.LayoutParams(WRAP,dp(46),Gravity.BOTTOM|Gravity.END);
        root.addView(operate,o);
        touchMode=button("",false,v->{
            desktopText.cancelProbe();
            directTouch=!directTouch;
            pointer.setDirect(directTouch);
            styleTouchMode();
            toast(touchHint());
        });
        touchMode.setTag("desktop:touchMode");
        styleTouchMode();
        keyboard=button(tr("远程键盘"),false,v->desktopText.manual());
        keyboard.setTag("desktop:keyboard");
        PlayerChrome.button(keyboard,"",false);
        for(TextView button:new TextView[]{touchMode,keyboard}){
            button.setVisibility(View.GONE);
            root.addView(button,new FrameLayout.LayoutParams(WRAP,dp(46)));
        }
        gestures();
        layoutVideo();
        bars(!floating,false);
        if(codex!=null){
            desktopTools.setEnabled(false);
            voiceMode.setEnabled(false);
            callBar.bringToFront();
            codex.view.bringToFront();
        }
    }

    final class Listener implements Link.UI {
        final int generation;
        Listener(int id){generation=id;}
        void post(Runnable action){ui.post(()->{if(generation==screenId)action.run();});}
        public void locked(Boolean sharing,Boolean privateNetwork,String verified,String peer,boolean direct){post(()->{
            dismissPilot();
            boolean requested=loginRequested;
            loginRequested=false;
            if(desktop!=null && (direct || desktop.direct))endLogin();
            directLogin=direct;
            verifiedPeer=peer;
            cancelRetry();link=null;
            lockNotice=true;screenSharing=sharing;tailnet=privateNetwork;
            lockedAt=Link.now();verifiedOrigin=verified;
            checkOnce=false;
            if (desktop!=null && (!desktop.checking() || !canSignIn() || !desktop.matches(verified,peer)))endLogin();
            showHome("");
            if(desktop!=null)desktop.showAgain(tr("Mac 仍处于锁屏状态，请在当前桌面完成登录。"));
            else if(requested && canSignIn())confirmLogin();
        });}
        public void toolsReady(){post(()->{
            if(!connecting || link==null)return;
            if(!foreground){link.fail("");return;}
            if(!samePair()){cancelConnect();return;}
            dismissPilot();
            recovered();
            connecting=false;lockNotice=false;
            openPilot(true);
        });}
        public void firstFrame(){post(()->{
            if(!connecting || link==null || !link.hasFrame() || !foreground)return;
            loginRequested=false;lockNotice=false;checkOnce=false;screenSharing=null;tailnet=null;
            if(!samePair()){cancelConnect();return;}
            recovered();
            showPlayer();
            if(desktop!=null) desktop.firstFrame();
        });}
        public void size(int w,int h){
            post(()->{width=w;height=h;layoutVideo();});
        }
        public void paused(boolean paused,boolean videoOnly){post(()->{
            if(paused)showStall(videoOnly);else clearStall();
        });}
        public void audioPaused(int press,boolean paused){post(()->{
            if(!live || heldPress!=press || press==0)return;
            audioPaused=paused;
            styleTalk();
        });}
        public void finish(String reason,boolean rejected){post(()->{
            Link lost=link;
            link=null;
            boolean notified=stalled!=null;
            clearStall();
            if(rejected){
                cancelRetry();verifiedOrigin=null;lockNotice=false;
            }
            if(desktop!=null && desktop.checking() && desktop.direct && !rejected
                    && foreground && samePair() && lost!=null && lost.mayRecover()){
                // Network loss between the authenticated unlock and the first HD frame.
                endLogin();
                checkOnce=lockNotice=loginRequested=false;
            }
            if(desktop!=null && desktop.checking()){
                dismissPilot();
                cancelRetry();endLogin();
                verifiedOrigin=verifiedPeer=null;
                showHome(tr("已关闭登录会话。")+reason);
                return;
            }
            boolean paired=!rejected && !lockNotice && !checkOnce && samePair();
            boolean interrupted=paired && foreground && (live || offline!=null);
            // A healthy sharing socket prevents macOS from re-locking while
            // /stream is replaced. It is never used to authorize the new stream.
            boolean retryable=paired && (desktop==null || desktop.directPlaying())
                    && lost!=null && (backgroundPause || lost.mayRecover());
            backgroundPause=false;
            if(desktop!=null && !retryable)endLogin();
            if(retryable){
                if(live && heldPress!=0){
                    boolean granted=foreground && hasWindowFocus() && !duplexFocusPaused && liveMic
                            && lost.mayResumeMic(heldPress)
                            && duplexMode==lost.resumeMicDuplex(heldPress);
                    recovery.interruptedVoice(granted,duplexMode,duplexMuted || (granted && lost.resumeMuted(heldPress)));
                }
                if(pilot!=null){
                    if(recovery.tools() && foreground)pilot.pauseVoice();
                    else dismissPilot();
                }
                if(interrupted)showOffline(reason,true);
                else {
                    ++screenId;
                    if(live || offline!=null)showHome("");
                    else if(surface!=null){root.removeView(surface);surface=null;}
                    connecting=false;
                    if(!recovery.pending())setConnecting(true);
                }
                scheduleRetry(notified);
                return;
            }
            dismissPilot();
            cancelRetry();
            if(interrupted)showOffline(reason,false);
            else showHome(reason);
        });}
        public void rect(double cx,double cy,double zoom){post(()->{
            // A reply to an earlier pinch must not overwrite the queued final zoom.
            if(!ui.hasCallbacks(finalView) && Link.now()-lastView>60){x=cx;y=cy;z=zoom;}
        });}
        public void desktopText(Link.TextReply reply){
            post(()->desktopText.response(reply));
        }
        public void pilot(org.json.JSONObject result){
            post(()->{if(pilot!=null)pilot.receive(result);});
        }
        public void skyMessage(String message,boolean ok){
            post(()->{if(ok)toast(message);else problem(message,"chatgpt");});
        }
        public void audioError(int id){post(()->{
            if(heldPress!=id)return;
            release();
            problem(tr("语音已暂停，请检查连接和麦克风权限。"),"sound");
        });}
        public void duplexState(int press,String state){post(()->{
            if(!duplexActive() || heldPress!=press)return;
            if("ready".equals(state)){
                duplexReady=true;
                styleTalk();
                return;
            }
            release();
            String reason;
            switch(state){
                case "unsupported": reason=tr("双向语音需要 macOS 14.2 或更高版本。");break;
                case "codex": reason=tr("请在 Mac 上打开 Codex 桌面端和语音界面后重试。");break;
                case "permission": reason=tr("无法接收 Codex 声音。请检查 Mac 的系统音频录制权限后重试。");break;
                case "input": reason=tr("请将 Mac 声音输入切换到 Skydive Mobile Mic 后重试。");break;
                case "ended": reason=tr("双向语音已停止。请在 Mac 上检查 Codex 通话。");break;
                default: reason=duplexHelp();
            }
            problem(reason,"sound");
        });}
        public void status(String mode,int fps,int level,boolean active) {
            post(()->{
                boolean changed=!mode.equals(audio);
                audio=mode;
                if(!live)return;
                boolean enabled=!mode.equals("off");
                if(controlling && (link==null || !link.pointerAuthorized()))setControl(false);
                desktopText.refresh();
                boolean hasMenu=link!=null && link.canControl();
                status.setText(hasMenu ? "Skydive" : mode.equals("meter")?tr("仅测音"):enabled?tr("已连接"):tr("仅观看"));
                status.setEnabled(hasMenu);
                if(hasMenu!=showMenu){showMenu=hasMenu;PlayerChrome.button(status,"menu",hasMenu);}
                String input=tr("电平  ")+Math.max(0,Math.min(100,(int)(level*100L/32768)))+"%";
                modeText.setText(active?input:width+" × "+height);
                String route=link==null?"":link.route();
                details.setText((route.isEmpty()?"":route+" · ")+String.format(Locale.ROOT,"%d fps  ·  %.1f×",fps,z));
                if(changed || enabled!=talk.isEnabled()){
                    if(!enabled || mode.equals("meter")){release();liveMic=duplexMode=false;}
                    layoutVideo();
                }
                if(heldPress!=0 && mode.equals("meter"))talk.setText(input);
                resumeVoice();
            });
        }
    }
    // Keep the last video frame, but invalidate all gestures, text and mic actions.
    // During the grace period no card is shown and the old controls cannot send.
    private void showOffline(String reason,boolean retrying){
        if(voicePicker!=null)voicePicker.dismiss();
        // Codex calls use a separate logical channel and manage their own reconnects.
        if(!retrying || codex==null || !codex.ongoing())closeCodex();
        removePointer();
        ++screenId;
        ui.removeCallbacks(focusTimeout);
        audioPaused=liveMic=duplexMode=duplexReady=duplexMuted=duplexFocusPaused=false;
        live=connecting=controlling=false;
        heldPress=0;
        audio="off";
        ui.removeCallbacks(hide);ui.removeCallbacks(finalView);
        if(codex==null)getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        clearIssue();
        if(offline==null){
            root.setOnTouchListener(null);
            for(View v:new View[]{top,bottom,operate,talk,voiceMode,duplexBar,topShade,bottomShade,touchMode,keyboard})root.removeView(v);
            offline=new FrameLayout(this);
            offline.setBackgroundColor(0x85000000);
            offline.setClickable(true);
            var card=box(true);
            card.setGravity(Gravity.CENTER_HORIZONTAL);
            card.setBackground(bg(0xf5131b1e,20));
            card.setPadding(dp(18),dp(20),dp(18),dp(12));
            card.addView(text(tr("连接已断开"),20,WHITE,true));
            connectionIssue=text("",13,DIM,false);
            connectionIssue.setGravity(Gravity.CENTER);
            card.addView(connectionIssue,lp(MATCH,WRAP,10));
            reconnectButton=button(tr("重新连接"),true,v->{if(!connecting && offline!=null)connect(null);});
            returnHome=button(tr("返回首页"),false,v->leavePlayer(tr("已返回首页")));
            card.addView(reconnectButton,lp(MATCH,WRAP,18));
            voiceAfterRetry=button("",false,v->{recovery.stopVoice();updateRetryVoice();});
            voiceAfterRetry.setVisibility(View.GONE);
            card.addView(voiceAfterRetry,lp(MATCH,WRAP,8));
            card.addView(returnHome,lp(MATCH,WRAP,8));
            offline.addView(card,new FrameLayout.LayoutParams(Math.min(dp(320),
                Math.min(root.getWidth(),root.getHeight())-dp(24)),WRAP,Gravity.CENTER));
            root.addView(offline,MATCH,MATCH);
        }
        if(retrying){
            if(codex!=null){
                callBar.bringToFront();
                codex.view.bringToFront();
            }
            if(!recovery.pending())offline.setVisibility(View.INVISIBLE);
            connectionIssue.setOnClickListener(null);
            connectionIssue.setClickable(false);
            return;
        }
        offline.setVisibility(View.VISIBLE);
        explain(connectionIssue,reason,"offline");
        voiceAfterRetry.setVisibility(View.GONE);
        returnHome.setText(tr("返回首页"));
        reconnectButton.setVisibility(View.VISIBLE);
        reconnectButton.setEnabled(true);
        reconnectButton.setText(tr("重新连接"));
    }
    void leavePlayer(String reason){
        dismissPilot();
        cancelRetry();endLogin();
        if(link!=null){link.fail(reason);link=null;}
        showHome(reason);
    }
    private void resumeVoice(){
        if(recovery.voice()==DesktopRecovery.Voice.OFF || link==null || !link.videoConfirmed())return;
        // Wait until the Mac has seen the new decoder's first frame acknowledgement.
        // Re-check local consent and host capabilities; never request a permission on recovery.
        DesktopRecovery.Voice voice=recovery.takeVoice(samePair() && foreground && hasWindowFocus()
                && live && link!=null && link.hasFrame() && !audio.equals("off") && !audio.equals("meter")
                && heldPress==0 && pilot==null && codex==null && (desktop==null || desktop.directPlaying())
                && voicePicker==null
                && !desktopText.open() && !controlling && !duplexFocusPaused
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED);
        if(voice==DesktopRecovery.Voice.OFF)return;
        boolean duplex=voice!=DesktopRecovery.Voice.OPEN;
        if(duplex && !link.canDuplex())return;
        boolean muted=voice==DesktopRecovery.Voice.MUTED;
        int press=link.down(duplex,muted);
        if(press==0){problem(tr("语音已暂停，请检查连接和麦克风权限。"),"sound");return;}
        heldPress=press;
        recovery.armVoice();
        liveMic=true;duplexMode=duplex;duplexMuted=muted;
        updateVoiceMode();styleTalk();bars(false,false);
    }
    void startVoice(){
        recovery.stopVoice();
        if(desktopText.open())return;
        desktopText.close();
        cancelPointer();
        clearIssue();
        if(codex!=null || heldPress!=0 || !live || !foreground || !hasWindowFocus() || link==null || !link.hasFrame()
                || audio.equals("off") || (liveMic && audio.equals("meter")))return;
        if(duplexMode && !link.canDuplex()){problem(duplexHelp(),"sound");return;}
        if(liveMic && !duplexMode && controlling)setControl(false);
        if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED){
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},60);
            return; // A permission grant never starts the microphone.
        }
        heldPress=link.down(duplexMode);
        if(heldPress==0){problem(tr("连接尚未就绪。请等待桌面画面载入后启动语音。"),"sound");return;}
        if(liveMic)recovery.armVoice();
        ui.removeCallbacks(hide);
        styleTalk();
        bars(false,false);
    }
    void release() {
        recovery.stopVoice();
        updateRetryVoice();
        audioPaused=false;
        if(link!=null)link.release();
        ui.removeCallbacks(focusTimeout);
        duplexReady=duplexMuted=duplexFocusPaused=false;
        if(heldPress!=0){heldPress=0;styleTalk();if(!floating && live)bars(true);}
    }
    private boolean duplexActive(){return duplexMode && heldPress!=0;}
    boolean voiceBlocksInput(){return heldPress!=0 && !duplexReady;}
    private String duplexHelp(){
        return tr("请在 MacPilot 主机选择「手机麦克风」，允许双向语音，等桌面画面正常后重试。");
    }
    private void addDuplexBar(){
        duplexBar=box(false);
        duplexBar.setTag("duplex:bar");
        duplexBar.setGravity(Gravity.CENTER);
        duplexBar.setClickable(true);
        duplexBar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        duplexBar.setVisibility(View.GONE);
        duplexStatus=button("",true,v->{if(floating)swapVoiceSide();});
        duplexStatus.setTag("duplex:state");
        duplexMute=button("",false,v->{
            if(!duplexActive() || !duplexReady || duplexFocusPaused || link==null)return;
            duplexMuted=!duplexMuted;
            link.setDuplexMuted(duplexMuted);
            styleTalk();
        });
        duplexMute.setTag("duplex:mute");
        TextView stop=button(tr("停止"),false,v->{
            release();
            toast(tr("已停止转发。请在 Codex 窗口挂断通话。"));
        });
        stop.setTag("duplex:stop");
        stop.setTextColor(0xffffa39b);
        stop.setContentDescription(tr("停止双向语音转发"));
        for(TextView item:new TextView[]{duplexStatus,duplexMute,stop}){
            item.setPadding(dp(4),0,dp(4),0);
            duplexBar.addView(item,new LinearLayout.LayoutParams(0,MATCH,1));
        }
        root.addView(duplexBar,new FrameLayout.LayoutParams(WRAP,dp(48),Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL));
    }
    private void chooseVoiceMode(){
        if(codex!=null || !live || link==null || voicePicker!=null)return;
        release();
        int generation=screenId;
        voicePicker=new android.app.AlertDialog.Builder(this).setTitle(tr("语音模式"))
            .setSingleChoiceItems(new String[]{tr("按键语音"),tr("实时语音"),tr("双向语音 · Codex")},
                duplexMode?2:liveMic?1:0,(dialog,index)->{
                    dialog.dismiss();
                    if(generation==screenId)selectVoiceMode(index);
                }).setNegativeButton(tr("取消"),null)
                .setOnDismissListener(dialog->{if(voicePicker==dialog)voicePicker=null;}).show();
    }
    void selectVoiceMode(int index){
        if(codex!=null || !live || link==null)return;
        release();
        if(index==2 && !link.canDuplex()){problem(duplexHelp(),"sound");return;}
        if(index!=0 && (audio.equals("meter") || audio.equals("off"))){
            problem(tr("实时语音需要在 Mac 启用「手机麦克风」模式。"),"sound");
            return;
        }
        duplexMode=index==2;
        liveMic=index!=0;
        if(controlling && !duplexMode)setControl(false);
        updateVoiceMode();styleTalk();bars(true);
        talk.announceForAccessibility(voiceModeLabel());
        if(duplexMode)toast(tr("点麦克风开始转发，在 Mac 的 Codex 窗口通话。停止转发后声音会回到 Mac。"));
    }
    void tool(TextView view,String label,String kind,boolean selected,boolean iconOnly){
        view.setText(iconOnly?"":label);
        view.setContentDescription(label);
        view.setTooltipText(label);
        PlayerChrome.button(view,kind,selected);
    }
    private String voiceModeLabel(){
        return duplexMode?tr("双向语音"):liveMic?tr("实时语音"):tr("按键语音");
    }
    void updateVoiceMode(){
        String label=voiceModeLabel();
        tool(voiceMode,label,"mode",liveMic,compactControls);
        voiceMode.setContentDescription(tr("语音模式")+" · "+label);
    }
    void styleTalk(){
        keyboard.setVisibility(textAllowed()?View.VISIBLE:View.GONE);
        boolean sending=heldPress!=0,enabled=!audio.equals("off");
        desktopCall.setEnabled(!duplexActive());
        desktopCall.setAlpha(duplexActive()?.45f:1f);
        voiceMode.setEnabled(codex==null && !duplexActive());
        talk.setEnabled(enabled);
        talk.setVisibility(enabled && codex==null && !duplexActive() ? View.VISIBLE:View.GONE);
        duplexBar.setVisibility(duplexActive()?View.VISIBLE:View.GONE);
        if(duplexActive()){
            duplexStatus.setText(audioPaused?tr("语音已暂停"):!duplexReady?tr("连接中…"):duplexMuted?tr("已静音"):tr("双向"));
            duplexStatus.setClickable(floating);
            duplexStatus.setContentDescription(duplexStatus.getText()+(floating?" · "+tr("换边"):""));
            duplexMute.setEnabled(duplexReady);
            duplexMute.setText(duplexMuted?tr("开麦"):tr("静音"));
        }
        String label=duplexMode?tr("开启双向语音"):liveMic ? (sending?tr("语音传输中 · 静音"):tr("开启麦克风")) :
            sending?tr("松开停止"):audio.equals("meter")?tr("按住测音"):tr("按住说话");
        if(sending && audioPaused)label=tr("语音已暂停")+" · "+tr("停止");
        boolean iconOnly=floating && !sending;
        talk.setText(iconOnly?"":label);
        talk.setContentDescription(label);
        if(floating){
            var pill=(FrameLayout.LayoutParams)talk.getLayoutParams();
            pill.width=dp(iconOnly?48:164);
            talk.setLayoutParams(pill);
        }
        PlayerChrome.voice(talk,liveMic,sending,floating);
    }
    boolean textAllowed(){
        return live && controlling && foreground && link!=null && heldPress==0 && codex==null &&
            pilot==null && (desktop==null || desktop.directPlaying()) && voicePicker==null;
    }
    boolean desktopClick(Link current,double x,double y){
        if(current!=link || !current.pointer("click",x,y))return false;
        desktopText.afterClick();
        return true;
    }
    private void styleTouchMode(){
        tool(touchMode,directTouch?tr("直触"):tr("触控板"),"",false,false);
        touchMode.setContentDescription(directTouch?tr("直触，点按切换到触控板"):tr("触控板，点按切换到直触"));
    }
    private String touchHint(){
        return directTouch?tr("单指上下滑动可滚动页面，长按可拖动，双指可缩放或平移。"):
            tr("单指移动指针，轻触单击，长按拖拽。双指缩放或平移。");
    }
    void setControl(boolean enabled){
        desktopText.close();
        cancelPointer();
        controlling=enabled;
        if(Build.VERSION.SDK_INT>=33){
            if(enabled && controlBack==null){
                controlBack=this::exitControl;
                getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,controlBack);
            }else if(!enabled && controlBack!=null){
                getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(controlBack);
                controlBack=null;
            }
        }
        if(pointer!=null)pointer.setVisibility(enabled?View.VISIBLE:View.GONE);
        if(enabled && !controlHintShown){
            controlHintShown=true;
            toast(touchHint());
        }
        touchMode.setVisibility(enabled?View.VISIBLE:View.GONE);
        layoutVideo();
        operate.setVisibility(chrome || controlling ? View.VISIBLE:View.GONE);
    }
    private void exitControl(){
        if(!live || !controlling)return;
        setControl(false);
        bars(true);
    }
    void bars(boolean visible){bars(visible,true);}
    void bars(boolean visible,boolean animate){
        chrome=visible;
        operate.setVisibility(visible || controlling ? View.VISIBLE:View.GONE);
        ui.removeCallbacks(hide);
        for(View bar:new View[]{top,bottom,voiceMode,topShade,bottomShade}){
            bar.animate().cancel();
            if(!animate){
                bar.setAlpha(visible?1:0);
                bar.setVisibility(visible?View.VISIBLE:View.GONE);
                continue;
            }
            if(visible)bar.setVisibility(View.VISIBLE);
            bar.animate().alpha(visible?1:0).setDuration(145)
                .withEndAction(()->{if(!visible)bar.setVisibility(View.GONE);}).start();
        }
        if(visible && (heldPress==0 || liveMic) && (wide() || heldPress!=0))ui.postDelayed(hide,2700);
    }
    void requestDisconnect(){
        if(desktop!=null)desktop.requestDisconnect();
        else disconnect(tr("已结束串流。请在 Mac 确认 Skydive 已停止。"));
    }
    void disconnect(String reason){cancelRetry();endLogin();if(link!=null)link.fail(reason);}
    private void swapVoiceSide(){
        if(!live || !floating)return;
        cancelPointer();
        voiceOnLeft=!voiceOnLeft;
        layoutVideo();
        if(chrome)bars(true);
    }
    private void selectView(boolean fill){
        cancelPointer();
        fillDesktop=fill;
        videoImage=null;
        // Local cropping keeps the remote zoom at 1 so Space swipes still work.
        if(z!=1)setView(.5,.5,1);
        layoutVideo();
        bars(true);
    }
    void panCrop(int dx,int dy){
        if(videoImage==null || !floating || !fillDesktop || z!=1)return;
        VideoLayout next=videoImage.panBy(dx,dy);
        if(next!=videoImage)placeVideo(next);
    }
    private void placeVideo(VideoLayout image){
        videoImage=image;
        var video=(FrameLayout.LayoutParams)surface.getLayoutParams();
        video.gravity=Gravity.TOP|Gravity.LEFT;
        video.width=image.width;
        video.height=image.height;
        video.leftMargin=image.left;
        video.topMargin=image.top;
        surface.setLayoutParams(video);
        if(pointer!=null)pointer.setVideoLayout(image);
    }
    void layoutVideo(){
        if(!live || root.getWidth()==0 || root.getHeight()==0 || surface==null || width<1 || height<1)return;
        boolean rotated=floating!=wide();
        floating=wide();
        if(rotated && !duplexActive())release();
        WindowInsets insets=root.getRootWindowInsets();
        int safeBottom=0,safeTop=0,side=dp(floating?24:14),leftEdge=dp(12),rightEdge=dp(12);
        if(insets!=null && Build.VERSION.SDK_INT>=30){
            Insets safe=insets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
            safeBottom=safe.bottom; safeTop=safe.top; side=Math.max(side,Math.max(safe.left,safe.right)+dp(8));
            // Place the floating controls near the edge even if the hidden navigation bar is wide.
            Insets keepClear=insets.getInsets(WindowInsets.Type.displayCutout()|WindowInsets.Type.mandatorySystemGestures());
            leftEdge=Math.max(leftEdge,keepClear.left+dp(8));
            rightEdge=Math.max(rightEdge,keepClear.right+dp(8));
        }else if(insets!=null){
            safeBottom=insets.getStableInsetBottom();
            safeTop=insets.getStableInsetTop();
            leftEdge=Math.max(leftEdge,insets.getStableInsetLeft()+dp(8));
            rightEdge=Math.max(rightEdge,insets.getStableInsetRight()+dp(8));
        }
        int voiceEdge=voiceOnLeft?leftEdge:rightEdge;
        int edge=Math.max(dp(16),safeBottom+dp(8));
        int room=root.getWidth()-2*side;
        int pillHeight=dp(floating?48:56);
        int reserve=floating || (codex==null && audio.equals("off"))?0:edge+pillHeight+dp(5);
        boolean crop=floating && fillDesktop;
        VideoLayout image=crop?VideoLayout.fill(root.getWidth(),root.getHeight(),width,height)
            :VideoLayout.fit(root.getWidth(),root.getHeight(),width,height,reserve);
        // Updating voice controls does not move a panned desktop.
        placeVideo(crop && videoImage!=null && image.sameSize(videoImage)?videoImage:image);
        int toolsY=floating?edge:edge+pillHeight+dp(12);
        compactControls=room<dp(floating?620:512);
        var t=(FrameLayout.LayoutParams)top.getLayoutParams();
        t.setMargins(side,Math.max(dp(12),safeTop+dp(6)),side,0);
        top.setLayoutParams(t);
        topShade.getLayoutParams().height=t.topMargin+dp(92);
        bottomShade.getLayoutParams().height=toolsY+dp(104);
        PlayerChrome.button(status,"menu",showMenu);
        boolean shortTop=room<dp(560);
        autoRotate.setVisibility(room<dp(370)?View.GONE:View.VISIBLE);
        tool(autoRotate,tr("自动"),"auto",false,shortTop);
        tool(rotate,floating?tr("竖屏"):tr("横屏"),"rotate",false,shortTop);
        tool(leave,tr("断开"),"disconnect",false,shortTop);
        fit.setSelected(floating && !crop);
        fill.setSelected(crop);
        fill.setVisibility(floating?View.VISIBLE:View.GONE);
        tool(fit,tr("全景"),floating?"view":"fit",fit.isSelected(),!floating && compactControls);
        tool(fill,tr("铺满"),"view",crop,false);
        boolean canSwap=floating && (codex!=null || !audio.equals("off"));
        voiceSide.setVisibility(canSwap?View.VISIBLE:View.GONE);
        PlayerChrome.button(voiceSide,"view",false);
        String swapLabel=voiceOnLeft?tr("将语音控件移到右侧"):tr("将语音控件移到左侧");
        voiceSide.setContentDescription(swapLabel);
        voiceSide.setTooltipText(swapLabel);
        updateVoiceMode();styleTalk();
        var pill=(FrameLayout.LayoutParams)talk.getLayoutParams();
        int dock=voiceOnLeft?Gravity.LEFT:Gravity.RIGHT;
        pill.gravity=floating?Gravity.CENTER_VERTICAL|dock:Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL;
        if(!floating)pill.width=Math.min(room,dp(184));
        pill.height=pillHeight;
        pill.leftMargin=floating && voiceOnLeft?voiceEdge:0;
        pill.rightMargin=floating && !voiceOnLeft?voiceEdge:0;
        pill.bottomMargin=floating?0:edge;
        talk.setLayoutParams(pill);
        if(callBar!=null)layoutCallBar(callBar,room,voiceEdge,edge,t.topMargin+dp(52),dock);
        layoutCallBar(duplexBar,room,voiceEdge,edge,t.topMargin+dp(52),dock);
        var mode=(FrameLayout.LayoutParams)voiceMode.getLayoutParams();
        mode.width=compactControls?dp(46):dp(126);
        mode.setMarginEnd(side);mode.bottomMargin=toolsY;
        voiceMode.setLayoutParams(mode);
        int controlWidth=compactControls?dp(46):dp(120);
        // Keep the exit target stationary when the keyboard option disappears during a call.
        int opposite=voiceOnLeft?Gravity.RIGHT:Gravity.LEFT;
        int middle=(root.getHeight()-dp(46))/2;
        int gap=dp(floating?54:28);
        for(TextView item:new TextView[]{touchMode,keyboard}){
            var itemParams=new FrameLayout.LayoutParams(WRAP,dp(46),Gravity.TOP|opposite);
            if(voiceOnLeft)itemParams.rightMargin=rightEdge;else itemParams.leftMargin=leftEdge;
            itemParams.topMargin=Math.max(0,middle+(item==touchMode?-gap:gap));
            item.setLayoutParams(itemParams);
        }
        if(floating && controlling){
            // Leave the desktop corners free. Follow the voice dock on its opposite edge.
            boolean iconOnly=room<dp(380);
            var exit=new FrameLayout.LayoutParams(iconOnly?dp(48):WRAP,dp(48),Gravity.CENTER_VERTICAL|opposite);
            if(voiceOnLeft)exit.rightMargin=rightEdge;else exit.leftMargin=leftEdge;
            operate.setLayoutParams(exit);
            tool(operate,tr("退出操控"),iconOnly?"pointer":"",true,iconOnly);
        }else{
            var control=new FrameLayout.LayoutParams(controlWidth,dp(46),Gravity.BOTTOM|Gravity.END);
            control.setMarginEnd(side+mode.width+dp(8));control.bottomMargin=toolsY;
            operate.setLayoutParams(control);
            tool(operate,controlling?tr("退出操控"):tr("操控"),"pointer",controlling,compactControls);
        }
        var panel=(FrameLayout.LayoutParams)bottom.getLayoutParams();
        int panelWidth=floating?(canSwap?344:282):(compactControls?176:216);
        panel.width=Math.min(dp(panelWidth),room-mode.width-controlWidth-dp(20));
        panel.setMarginStart(side);
        panel.bottomMargin=toolsY;
        bottom.setLayoutParams(panel);
        if(rotated)bars(!floating,false);
    }
    private void layoutCallBar(LinearLayout callBar,int room,int side,int edge,int topLimit,int dock){
        // Keep all three actions reachable even on short landscape windows.
        int available=root.getHeight()-topLimit-edge-dp(54);
        boolean stack=floating && available>=dp(152);
        callBar.setOrientation(stack?LinearLayout.VERTICAL:LinearLayout.HORIZONTAL);
        for(int i=0;i<callBar.getChildCount();i++){
            var item=new LinearLayout.LayoutParams(stack?MATCH:0,stack?0:MATCH,1);
            if(stack && i>0)item.topMargin=dp(4);
            callBar.getChildAt(i).setLayoutParams(item);
        }
        int w=Math.min(room,dp(stack?76:258)), h=dp(stack?152:48);
        var params=new FrameLayout.LayoutParams(w,h,floating?Gravity.TOP|dock:Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        if(floating){
            if(voiceOnLeft)params.leftMargin=side;else params.rightMargin=side;
            params.topMargin=Math.max(0,topLimit+(available-h)/2);
        }else params.bottomMargin=edge;
        callBar.setLayoutParams(params);
    }
    @Override public void onConfigurationChanged(android.content.res.Configuration c){
        if(live && floating!=(c.orientation==android.content.res.Configuration.ORIENTATION_LANDSCAPE))
            rotationUntil=Link.now()+1000;
        super.onConfigurationChanged(c);
        if(live) {cancelPointer();if(!duplexActive())release();root.post(()->{if(live)layoutVideo();});}
    }
    void setView(double cx,double cy,double scale) {
        spaceSwipe.cancel();
        if(link==null)return;
        z=Math.max(1,Math.min(scale,4));
        double edge=.5/z;
        x=Math.max(edge,Math.min(1-edge,cx));y=Math.max(edge,Math.min(1-edge,cy));
        long now=Link.now();ui.removeCallbacks(finalView);
        if (now-lastView>=105) {lastView=now;link.view(x,y,z);}
        else ui.postDelayed(finalView,115);
    }
    private void handleSpaceSwipe(MotionEvent e) {
        if(controlling || voiceBlocksInput() || z!=1 || surface==null || link==null || !link.currentFrame()
                || !foreground || !hasWindowFocus() || e.getPointerCount()!=1) {
            spaceSwipe.cancel();
            return;
        }
        float px=e.getX(),py=e.getY();
        switch(e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                spaceSwipe.cancel();
                if(px>=surface.getLeft() && px<surface.getRight() &&
                        py>=surface.getTop() && py<surface.getBottom())
                    spaceSwipe.start(px,py,e.getEventTime(),Math.min(root.getWidth(),surface.getWidth()),
                        getResources().getDisplayMetrics().density);
            }
            case MotionEvent.ACTION_MOVE -> spaceSwipe.move(py);
            case MotionEvent.ACTION_UP -> {
                SpaceSwipe.Target target=spaceSwipe.finish(px,py,e.getEventTime());
                if(target==null)return;
                String error=link.switchSpace(target);
                if(error!=null)toast(error);
                else root.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            }
            default -> spaceSwipe.cancel();
        }
    }

    void gestures(){
        int generation=screenId;
        var zoom=new ScaleGestureDetector(this,new ScaleGestureDetector.SimpleOnScaleGestureListener(){
            @Override public boolean onScale(ScaleGestureDetector d) {
                double dz=Math.max(1,Math.min(4,z*d.getScaleFactor()));
                double dx=(d.getFocusX()-surface.getLeft()-surface.getWidth()/2.)/surface.getWidth();
                double dy=(d.getFocusY()-surface.getTop()-surface.getHeight()/2.)/surface.getHeight();
                setView(x+dx*(1/z-1/dz),y+dy*(1/z-1/dz),dz);
                return true;
            }
        });
        zoom.setQuickScaleEnabled(false);
        var g=new GestureDetector(this,new GestureDetector.SimpleOnGestureListener(){
            public boolean onDown(MotionEvent e){return true;}
            public boolean onSingleTapConfirmed(MotionEvent e){
                if(!live || generation!=screenId || (heldPress!=0 && !liveMic))return true;
                if(!controlling)bars(!chrome);
                return true;
            }
            public boolean onDoubleTap(MotionEvent e) {
                if(controlling || !live || generation!=screenId || surface==null ||
                        e.getX()<surface.getLeft() || e.getX()>=surface.getRight() ||
                        e.getY()<surface.getTop() || e.getY()>=surface.getBottom())return true;
                if(z>1.05)setView(.5,.5,1);
                else setView(.5+(e.getX()-surface.getLeft()-surface.getWidth()/2.)/surface.getWidth(),
                     .5+(e.getY()-surface.getTop()-surface.getHeight()/2.)/surface.getHeight(),2);
                return true;
            }
            public boolean onScroll(MotionEvent a,MotionEvent b,float dx,float dy){
                if(!zoom.isInProgress() && z>1) setView(x+dx/(surface.getWidth()*z),y+dy/(surface.getHeight()*z),z);
                return true;
            }
        });
        root.setOnTouchListener((v,e)->{
            if(!live || generation!=screenId)return false;
            handleSpaceSwipe(e);
            int action=e.getActionMasked();
            if(action==MotionEvent.ACTION_DOWN){
                desktopText.cancelProbe();
                cropGesture=false;
            }
            if(!controlling && !cropGesture && action==MotionEvent.ACTION_POINTER_DOWN && floating && fillDesktop){
                // Fill uses the same pinch threshold at every aspect ratio, even when nothing is cropped.
                cropGesture=true;
                MotionEvent cancel=MotionEvent.obtain(e);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                zoom.onTouchEvent(cancel);
                g.onTouchEvent(cancel);
                cancel.recycle();
            }
            if((controlling || cropGesture) && pointer!=null)pointer.touch(e);
            else {zoom.onTouchEvent(e);g.onTouchEvent(e);}
            return true;
        });
    }
    @Override public void onWindowFocusChanged(boolean focus){
        super.onWindowFocusChanged(focus);
        if(!focus){
            recovery.stopVoice();
            updateRetryVoice();
            if(!desktopText.open())desktopText.close();
            cancelPointer();
            // Android can drop focus during rotation. Cut the microphone immediately,
            // preserving a short lease only for the same foreground desktop.
            if(duplexActive() && foreground && link!=null && Link.now()<rotationUntil){
                duplexFocusPaused=true;
                link.setDuplexMuted(true);
                ui.postDelayed(focusTimeout,1000);
            }else release();
        }else if(live){
            immersive(true);
            if(duplexFocusPaused && foreground && duplexActive() && link!=null){
                ui.removeCallbacks(focusTimeout);
                duplexFocusPaused=false;
                link.setDuplexMuted(duplexMuted);
                recovery.armVoice();
            }
        }
    }
    @Override protected void onPause(){
        if(pilot!=null)pilot.pauseVoice();
        spaceSwipe.cancel();
        foreground=false;release();
        if(desktop!=null && desktop.direct && !desktop.directPlaying())desktop.background();
        if(live && controlling)setControl(false);
        super.onPause();
    }
    @Override protected void onResume(){
        super.onResume();foreground=true;
        if(connecting && link!=null && link.hasFrame())new Listener(screenId).firstFrame();
        if(loginReturn.consume(Pairing.saved(this)) && !live && !connecting) {
            cancelRetry();checkOnce=true;connect(null);
        } else if(recovery.pending() && !live) {
            ui.removeCallbacks(retryNotice);
            ui.postDelayed(retryNotice,recovery.untilNotice(Link.now()));
            if(!connecting && !ui.hasCallbacks(retry))ui.post(retry);
        }
    }
    @Override protected void onStop(){
        desktopText.close();
        closeCodex();
        dismissPilot();
        foreground=false;loginReturn.background();verifiedOrigin=verifiedPeer=null;
        clearRetryTimers();
        if(desktop!=null || recovery.tools()){cancelRetry();endLogin();}
        if(offline!=null)leavePlayer(tr("已暂停连接"));
        else if(link!=null){
            backgroundPause=samePair() && !lockNotice && !checkOnce;
            link.fail(tr("已暂停，返回后会自动重连。"));
        } else if(connecting){cancelRetry();showHome(tr("已暂停连接"));}
        super.onStop();
    }
    @Override protected void onDestroy(){closeCodex();if(pilot!=null)pilot.dismiss();removePointer();endLogin();screenId++;disconnect(tr("已断开"));super.onDestroy();}
    @Override public void onBackPressed(){
        if(controlling)exitControl();
        else if(codex!=null){
            if(codex.view.isShown())leaveCodexPanel();
            else openCodex();
        }else if(offline!=null)leavePlayer(tr("已返回首页"));
        else if(live)requestDisconnect();
        else if(connecting || recovery.pending())cancelConnect();
        else super.onBackPressed();
    }
}
