package io.github.kisara115522.diverelay;

import static io.github.kisara115522.diverelay.Language.tr;

import android.app.Dialog;
import android.view.*;
import android.widget.*;
import android.os.Handler;
import android.os.Looper;

/** Keeps Screen Sharing connected, read-only and idle during H.264 playback. */
final class MacLoginDialog {
    interface Events {
        void checkDesktop();
        void interrupted(boolean relocked);
        void ended(String message);
    }
    private final MainActivity app;
    private final String origin,peer;
    private final Dialog dialog;
    private final LoginCanvas canvas;
    private final TextView status, switchHD, loginHint;
    private final LinearLayout loading;
    private android.app.AlertDialog warning;
    private final DesktopPipe pipe;
    final boolean direct;
    private DirectLoginPipe login;
    private DesktopWatch watch;
    private final Events events;
    private final Handler main=new Handler(Looper.getMainLooper());
    private boolean closed,connected,checking,playing;
    // Up to 4 ordered chunks after sign-in (256 KiB total), including the
    // outstanding socket read. Each "next" acknowledges one delivered chunk.
    private boolean startedReading,reading;
    private int inFlight;
    private void pump(){
        if(!closed && startedReading && !reading && inFlight<(connected?4:1)){
            reading=true;
            if(direct){
                if(login==null)end(tr("登录组件异常"));
                else login.read();
            }else pipe.read();
        }
    }
    private final Runnable timeout=()->end(tr("登录超时。请重新检查 Mac 屏幕共享。"));

    MacLoginDialog(MainActivity app,String origin,String peer,boolean direct,Events events) {
        this.direct=direct;
        this.peer=peer;
        this.app=app;this.origin=origin;this.events=events;
        String host=direct ? java.net.URI.create(origin).getHost() : RemoteLogin.host(origin,true);
        if(host==null || !origin.equals(Pairing.saved(app))) throw new IllegalArgumentException();
        dialog=new Dialog(app,android.R.style.Theme_Material_NoActionBar){
            @Override public void cancel(){requestDisconnect();}
        };
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        var window=dialog.getWindow();
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        CaptureSettings.apply(window,!direct && app.capture.allowed(CaptureSettings.Page.LOGIN));
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        if(direct && android.os.Build.VERSION.SDK_INT>=30)window.setDecorFitsSystemWindows(false);
        LinearLayout content=app.box(true);
        content.setBackgroundColor(MainActivity.DARK);
        content.setOnApplyWindowInsetsListener((v,insets)->{
            if(android.os.Build.VERSION.SDK_INT>=30){
                // Keep the entire offline viewer, including its bottom input row, above the IME.
                int mask=WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout();
                var safe=insets.getInsets(direct ? mask|WindowInsets.Type.ime() : mask);
                v.setPadding(safe.left,safe.top,safe.right,safe.bottom);
                if(direct)return WindowInsets.CONSUMED;
            }
            return insets;
        });
        var top=app.box(false);
        int vertical=app.dp(direct ? 2 : 8);
        top.setPadding(app.dp(14),vertical,app.dp(12),vertical);
        var titles=app.box(true);
        status=app.text(tr("Mac 用户登录"),16,MainActivity.MINT,true);
        titles.addView(status);
        loginHint=app.text(host,12,MainActivity.DIM,false);
        loginHint.setMaxLines(2);
        titles.addView(loginHint);
        app.grow(top,titles);
        switchHD=app.button(direct ? tr("点亮屏幕") : tr("切回高清"),false,v->{
            if(direct)wakeDisplay();
            else canvasCheck();
        });
        switchHD.setFilterTouchesWhenObscured(true);
        switchHD.setTextColor(MainActivity.MINT);
        switchHD.setVisibility(View.GONE);
        top.addView(switchHD);
        app.gap(top,6);
        top.addView(app.button(tr("断开"),false,v->requestDisconnect()));
        content.addView(top,MainActivity.MATCH,MainActivity.WRAP);
        loading=app.box(true);
        loading.setGravity(Gravity.CENTER);
        loading.setVisibility(View.GONE);
        loading.addView(new ProgressBar(app),app.dp(36),app.dp(36));
        var label=app.text(tr("Mac 已解锁，正在恢复高清桌面…"),16,MainActivity.WHITE,true);
        label.setGravity(Gravity.CENTER);
        label.setPadding(app.dp(16),app.dp(16),app.dp(16),0);
        loading.addView(label);
        content.addView(loading,new LinearLayout.LayoutParams(-1,0,1));
        canvas=new LoginCanvas(app,this::event);
        content.addView(canvas,new LinearLayout.LayoutParams(-1,0,1));
        dialog.setContentView(content);
        dialog.setCanceledOnTouchOutside(false);
        pipe=direct ? null : new DesktopPipe(msg->main.post(()->deliver(msg)),
                ()->main.post(()->end(tr("屏幕共享连接中断，请检查 Tailscale 和 Mac 设置。"))));
    }

    private void deliver(String msg){
        if(closed)return;
        if(msg.equals("open")){
            main.removeCallbacks(timeout);main.postDelayed(timeout,120000);
        }
        if(msg.startsWith("data:")){
            reading=false;
            inFlight++;
        }
        canvas.deliver(msg);
        pump();
    }

    void open(){
        dialog.show();
        dialog.getWindow().setLayout(-1,-1);
        main.postDelayed(timeout,16000);
        try {canvas.load();} catch(Exception e) {end(tr("无法载入登录组件，可使用外部查看器。"));}
    }

    private void event(String message) {
        if(closed || direct && (checking || playing))return;
        if(direct && login!=null && (message.startsWith("remember:") ||
                message.equals("forgetMemory") || message.equals("rejectMemory"))){
            login.memoryEvent(message);
            return;
        }
        if(message.startsWith("data:")){
            if(direct){
                if(login==null)end(tr("登录组件异常"));
                else login.write(message.substring(5));
            }else pipe.write(message.substring(5));
            return;
        }
        switch(message) {
            case "ready":
                if(!origin.equals(Pairing.saved(app))){end(tr("配对已变更"));return;}
                if(watch!=null || login!=null){end(tr("请重新确认 Mac 连接。"));return;}
                try {
                    if(direct){
                        main.removeCallbacks(timeout);
                        canvas.deliver("direct-keys");
                        login=new DirectLoginPipe(app,origin,this::deliver,this::handoff,this::end,events::interrupted);
                        break;
                    }
                    watch=new DesktopWatch(app,origin,peer,canvas::deliver,()->{if(!closed)pipe.open(origin,peer);},
                        ()->end(tr("Mac 登录授权已断开，请确认主机已更新并重新连接。")));
                } catch(RuntimeException e){end(tr("请重新检查 Mac 配对和主机状态。"));}
                break;
            case "next":
                if(!startedReading)startedReading=true;
                else if(inFlight>0)inFlight--;
                else {end(tr("登录组件异常"));return;}
                pump();
                break;
            case "authenticated":
                if(direct){
                    if(login==null){end(tr("登录组件异常"));return;}
                    login.accountReady();
                    if(closed)return;
                    status.setTextSize(14);
                    status.setText(tr("如需解锁，请先点中 Mac 密码框"));
                    if(login.canWake())loginHint.setText(tr("「点亮屏幕」会点亮 Mac 本机显示器"));
                }else{
                    status.setText(tr("解锁后自动切回高清"));
                }
                connected=true;
                pump();
                if(!direct || login.canWake())switchHD.setVisibility(View.VISIBLE);
                main.removeCallbacks(timeout);
                main.postDelayed(timeout,300000);
                break;
            case "resume":
                if(!connected||checking||playing)return;
                // The viewer may request HD before macOS has finished unlocking.
                if(direct)canvas.deliver("show");
                else handoff();
                break;
            case "closed":end(tr("屏幕共享已结束"));break;
            case "viewerTimeout":end(tr("登录页加载超时，请点「检查并重连」后重试。"));break;
            case "unsupported":end(tr("Mac 屏幕共享未提供兼容的账户认证方式。请检查共享设置与 Mac 用户权限。"));break;
            case "failure":end(tr("登录未完成。请确认 Mac 账户和共享权限。"));break;
            default:end(tr("登录组件异常"));
        }
    }

    private boolean wakeAvailable(){
        return direct && !closed && connected && !checking && !playing && app.foreground &&
                login!=null && login.canWake();
    }
    private void wakeDisplay(){
        if(!wakeAvailable() || warning!=null || !login.wakeDisplay())return;
        switchHD.setEnabled(false);
        switchHD.setText(tr("正在唤醒…"));
        main.postDelayed(()->{
            if(wakeAvailable() && warning==null)canvas.deliver("show");
        },600);
        main.postDelayed(()->{
            if(!wakeAvailable())return;
            switchHD.setText(tr("点亮屏幕"));
            switchHD.setEnabled(true);
        },DirectLoginState.WAKE_INTERVAL_MS);
    }

    private void handoff(){
        if(closed || checking || playing)return;
        // The authenticated Mac lock change can beat noVNC's connected event.
        // Retain the native keepalive only, never an interactive login window.
        checking=true;
        hideWarning();
        if(direct){
            connected=true;
            main.removeCallbacksAndMessages(null);
            switchHD.setVisibility(View.GONE);
            loginHint.setVisibility(View.GONE);
            loading.setVisibility(View.VISIBLE);
            disposeCanvas();
            main.postDelayed(timeout,50000);
        }
        switchHD.setEnabled(false);
        status.setText(tr("正在检查 Mac 桌面…"));
        status.setOnClickListener(null);
        status.setClickable(false);
        events.checkDesktop();
    }

    private void canvasCheck(){
        if(connected && !playing && !checking && !closed)canvas.deliver("check");
    }

    private void hideWarning(){
        if(warning!=null){warning.dismiss();warning=null;}
    }

    void requestDisconnect(){
        if(closed || warning!=null)return;
        if(!connected){end(tr("已取消登录"));return;}
        var builder=new android.app.AlertDialog.Builder(app)
            .setTitle(tr("断开后 Mac 可能重新锁屏"))
            .setMessage(playing ? tr("当前高清画面需要保留屏幕共享连接。断开将同时结束观看。") :
                tr("登录完成后将自动切回高清并保留共享连接。如需继续观看，请保留连接。"))
            .setNegativeButton(tr("断开会话"),(d,i)->end(tr("已断开，Mac 可能已重新锁屏。")))
            .setOnDismissListener(d->warning=null);
        if(direct || playing || checking)builder.setPositiveButton(tr("保持连接"),null);
        else builder.setPositiveButton(tr("切回高清"),(d,i)->canvasCheck()).setNeutralButton(tr("继续登录"),null);
        warning=builder.show();
    }

    boolean matches(String host,String address){return !direct && origin.equals(host) && peer.equals(address);}
    boolean directPlaying(){return direct && playing && !closed;}
    void background(){end(tr("已取消登录"));}
    boolean checking(){return checking && !closed;}
    void firstFrame(){
        if(!checking())return;
        checking=false;
        playing=true;
        hideWarning();
        main.removeCallbacks(timeout);
        if(!direct)canvas.deliver("hide");
        dialog.hide();
        app.toast(tr("已切回高清。断开或切到后台可能使 Mac 重新锁屏。"));
    }

    void showAgain(String message){
        if(!checking())return;
        checking=false;
        app.explain(status,message,"sharing");
        switchHD.setEnabled(true);
        canvas.deliver("show");
    }

    private void end(String text){
        if(closed)return;
        close();
        events.ended(text);
    }
    void close(){
        if(closed)return;
        closed=true;
        hideWarning();
        main.removeCallbacksAndMessages(null);
        if(watch!=null)watch.close();
        if(pipe!=null)pipe.close();
        if(login!=null)login.close();
        disposeCanvas();
        dialog.dismiss();
    }
    private void disposeCanvas(){
        if(direct && canvas.isAttachedToWindow()){
            var ime=app.getSystemService(android.view.inputmethod.InputMethodManager.class);
            if(ime!=null)ime.hideSoftInputFromWindow(canvas.getWindowToken(),0);
            canvas.clearFocus();
        }
        ViewParent parent=canvas.getParent();
        if(parent instanceof ViewGroup)((ViewGroup)parent).removeView(canvas);
        canvas.dispose();
    }
}
