package lab.macpilot;

import android.Manifest;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.SystemClock;
import android.view.*;
import android.widget.*;
import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.*;

final class Viewer {
    private final Lab app;
    private final SurfaceView screen;
    private final FrameLayout canvas;
    private final TextView status, prompt;
    private final Button join, mic, control;
    private final BlockingQueue<String> actions=new ArrayBlockingQueue<>(48);
    private volatile boolean watching, controlling, micRequested;
    private volatile long stamp, lastPing;
    private int width, height;
    private float startX,startY,lastY;
    private long down;
    private boolean scrolling;
    private int press;
    private Duplex audio;
    private volatile boolean consent;
    private final int pad;

    Viewer(Lab activity) {
        app=activity;
        pad=(int)(12*app.getResources().getDisplayMetrics().density);
        LinearLayout root=new LinearLayout(app);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff0c1821);
        root.setPadding(pad,0,pad,0);
        status=text(14,0xff86ead3);
        status.setPadding(0,pad/2,0,pad/2);
        status.setSingleLine();
        root.addView(status,new LinearLayout.LayoutParams(-1,-2));
        canvas=new FrameLayout(app);
        canvas.setBackgroundColor(Color.BLACK);
        root.addView(canvas,new LinearLayout.LayoutParams(-1,0,1));
        screen=new SurfaceView(app);
        canvas.addView(screen,new FrameLayout.LayoutParams(-1,-1,Gravity.CENTER));
        screen.setOnTouchListener(this::touch);
        canvas.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->resize());
        prompt=text(18,0xffd5e7ee);
        prompt.setPadding(pad,pad,pad,pad);
        canvas.addView(prompt,new FrameLayout.LayoutParams(-1,-1));
        LinearLayout bar=new LinearLayout(app);
        bar.setPadding(0,pad/2,0,pad/2);
        root.addView(bar);
        join=button(bar,"连接 Mac");
        control=button(bar,"操控");
        mic=button(bar,"双向语音");
        Button stop=button(bar,"结束");
        join.setOnClickListener(v->begin());
        stop.setOnClickListener(v->app.stopViewer());
        control.setOnClickListener(v->{
            if(!watching) return;
            if(controlling) {
                controlling=false;
                control.setText("操控");
                actions.offer("release");
            } else actions.offer("control 1 "+stamp);
        });
        mic.setOnClickListener(v->{
            if(micRequested) disableMic();
            else if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)
                app.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO},51);
            else enableMic();
        });
        status.setText("MACPILOT    /    P2P LAB  0.7");
        prompt.setText("Mac 实时桌面\n\n仅与这台 Mac 加密直连\n不会录制画面或通话\n\n连接后可单独开启操控和双向语音");
        control.setVisibility(View.GONE);
        mic.setVisibility(View.GONE);
        control.setEnabled(false);
        mic.setEnabled(false);
        app.setContentView(root);
    }

    void begin() {
        if (consent || app.isFinishing()) return;
        consent=true;
        join.setVisibility(View.GONE);
        control.setVisibility(View.VISIBLE);
        mic.setVisibility(View.VISIBLE);
        note("正在建立加密直连…");
        app.connect();
    }

    boolean requested() { return consent; }

    void disconnected(String error,boolean canRetry) {
        app.runOnUiThread(()->{
            if (app.isFinishing() || consent) return;
            control.setVisibility(View.GONE);
            mic.setVisibility(View.GONE);
            if (canRetry) {
                join.setText("重新连接");
                join.setVisibility(View.VISIBLE);
            }
            note(error==null ? "连接已结束" : error);
        });
    }

    private TextView text(int size,int color) {
        TextView v=new TextView(app);
        v.setTextSize(size);
        v.setTextColor(color);
        v.setGravity(Gravity.CENTER);
        return v;
    }

    private Button button(LinearLayout bar,String title) {
        Button button=new Button(app);
        button.setText(title);
        button.setTextSize(14);
        button.setAllCaps(false);
        bar.addView(button,new LinearLayout.LayoutParams(0,-2,1));
        return button;
    }

    void note(String message) {
        app.runOnUiThread(()->{
            if(watching) return;
            status.setText("P2P LAB  0.7   ·   仅直连");
            prompt.setText(message);
            prompt.setVisibility(View.VISIBLE);
        });
    }

    private void resize() {
        if(width<=0 || height<=0 || canvas.getWidth()==0) return;
        float scale=Math.min(canvas.getWidth()/(float)width,canvas.getHeight()/(float)height);
        screen.setLayoutParams(new FrameLayout.LayoutParams(
                Math.round(width*scale),Math.round(height*scale),Gravity.CENTER));
    }

    private boolean touch(View v, MotionEvent event) {
        if(!watching || !controlling || event.getPointerCount()!=1 || !fresh()) return false;
        float x=event.getX(),y=event.getY();
        float nx=x/v.getWidth(),ny=y/v.getHeight();
        switch(event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                startX=x;startY=lastY=y;scrolling=false;down=event.getEventTime();break;
            case MotionEvent.ACTION_MOVE:
                if(Math.hypot(x-startX,y-startY)>pad) scrolling=true;
                if(scrolling && Math.abs(y-lastY)>=3) {
                    int delta=Math.max(-160,Math.min(160,Math.round((y-lastY)*height/v.getHeight())));
                    actions.offer("scroll "+stamp+" "+nx+" "+ny+" "+delta);
                    lastY=y;
                }
                break;
            case MotionEvent.ACTION_UP:
                if(!scrolling && Math.hypot(x-startX,y-startY)<=pad && event.getEventTime()-down<550)
                    actions.offer("tap "+stamp+" "+nx+" "+ny+" 0");
                break;
            case MotionEvent.ACTION_CANCEL: scrolling=true;break;
        }
        return true;
    }

    private boolean fresh() { return SystemClock.elapsedRealtime()-lastPing<500; }

    void enableMic() {
        if(!watching || micRequested || !fresh()) return;
        micRequested=true;
        mic.setText("取消语音");
        actions.offer("mic "+(++press)+" "+stamp);
    }

    void disableMic() {
        micRequested=false;
        actions.offer("mute");
        app.runOnUiThread(()->mic.setText("双向语音"));
    }

    void stop() {
        consent=false;
        controlling=micRequested=false;
    }

    private void alert(String message) {
        app.runOnUiThread(()->Toast.makeText(app,message,Toast.LENGTH_LONG).show());
    }

    private void closeAudio() {
        if(audio!=null) audio.close();
        audio=null;
    }

    private void message(Path path, VideoSink video, String msg) throws Exception {
        if (msg.startsWith("ping ")) {
            long t=Long.parseLong(msg.substring(5));
            if(t<=stamp) return;
            stamp=t;
            lastPing=SystemClock.elapsedRealtime();
            if(audio!=null) audio.stamp=t;
            path.send("pong "+t+" "+video.rendered+" "+video.lastSeq+" "+
                (audio==null ? "0 0" : audio.played+" "+audio.lastPlayed),false);
        } else if(msg.startsWith("format ")) {
            String[] parts=msg.split(" ");
            int w=Integer.parseInt(parts[1]),h=Integer.parseInt(parts[2]);
            video.format(w,h);
            app.runOnUiThread(()->{width=w;height=h;resize();});
        } else if(msg.equals("control-ok")) {
            controlling=true;
            app.runOnUiThread(()->control.setText("退出操控"));
        } else if(msg.equals("control-error")) {
            controlling=false;
            app.runOnUiThread(()->control.setText("操控"));
            alert("请检查 Mac 辅助功能权限");
        } else if(msg.equals("mic-ok "+press) && micRequested && audio==null && consent) {
            try {
                audio=new Duplex(app,path,press);
                audio.stamp=stamp;
                audio.start();
                app.runOnUiThread(()->mic.setText("停止语音"));
            } catch(RuntimeException e) {
                closeAudio();disableMic();alert("手机音频设备不可用");
            }
        } else if(msg.equals("mic-error")) {
            closeAudio();disableMic();alert("语音已停止，请检查两端麦克风和网络");
        } else if(msg.equals("end-live")) {
            stop();
        } else if(msg.equals("closed") || msg.equals("retry")) throw new IOException();
    }

    void watch(Path path, String route) throws Exception {
        long now=SystemClock.elapsedRealtime();
        int old=0;
        long tick=now;
        stamp=0;
        lastPing=now;
        actions.clear();
        path.streaming=true;
        long lastKey=0;
        boolean hostEnded=false;
        try (VideoSink video=new VideoSink(screen.getHolder().getSurface())) {
            if(!consent || !screen.getHolder().getSurface().isValid()) throw new IOException();
            path.send("watch",false);
            while(consent) {
                now=SystemClock.elapsedRealtime();
                if (now-lastPing>3300) throw new IOException("heartbeat");
                if(now-tick>=900) {
                    app.network();
                    int current=video.rendered;
                    int fps=(int)((current-old)*1000/(now-tick));
                    if(current>0) {
                        watching=true;
                        String label=route+"   ·   "+fps+" fps   ·   "+(audio!=null?"通话中":"仅直连");
                        app.runOnUiThread(()->{
                            status.setText(label);
                            prompt.setVisibility(View.GONE);
                            control.setEnabled(true);
                            mic.setEnabled(true);
                        });
                    }
                    old=current;tick=now;
                }
                if(!fresh() && (micRequested || controlling)) {
                    controlling=false;disableMic();
                    actions.offer("release");
                    app.runOnUiThread(()->control.setText("操控"));
                }
                if(audio!=null && (!micRequested || audio.failed)) {
                    if(audio.failed) {disableMic();alert("语音设备已断开");}
                    closeAudio();
                }
                String command;
                while(consent && (command=actions.poll())!=null) path.send(command,false);
                Object event=path.inbox.poll(6,TimeUnit.MILLISECONDS);
                if (!consent) break;
                if(event instanceof String s) {
                    if (s.equals("end-live")) hostEnded=true;
                    message(path,video,s);
                }
                else if(event instanceof byte[] packet && packet.length>0) {
                    if (packet[0]=='V') {
                        if(!video.accept(packet) && now-lastKey>150) {
                            path.send("key",false);
                            lastKey=now;
                        }
                    } else if(packet[0]=='A' && audio!=null) audio.receive(packet,stamp);
                }
                video.drain();
            }
        } finally {
            path.streaming=false;
            watching=micRequested=controlling=false;
            boolean awaitStop=!consent && !hostEnded;
            if (!hostEnded) {
                try { path.send(awaitStop?"stop":"retry",false); }
                catch (Exception ignored) { awaitStop=false; }
            }
            closeAudio();
            actions.clear();
            app.runOnUiThread(()->{
                control.setEnabled(false);mic.setEnabled(false);
                control.setText("操控");mic.setText("双向语音");
            });
            // Give the ordered channel time to deliver a local stop before disposal.
            if (awaitStop) {
                long until=SystemClock.elapsedRealtime()+350;
                while (SystemClock.elapsedRealtime()<until) {
                    Object event=path.inbox.poll(25,TimeUnit.MILLISECONDS);
                    if ("end-live".equals(event) || "closed".equals(event)) break;
                }
            }
        }
    }
}
