package io.github.kisara115522.diverelay;

import static io.github.kisara115522.diverelay.Language.tr;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.os.SystemClock;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.*;
import okio.ByteString;
import org.json.JSONObject;

final class Link extends WebSocketListener implements Decoder.Listener {
    interface UI {
        void size(int w,int h);
        void firstFrame();
        void toolsReady();
        void status(String mode,int fps,int level,boolean active);
        void finish(String msg,boolean rejected);
        void locked(Boolean sharing,Boolean tailnet,String verified,String peer,boolean direct);
        void rect(double x,double y,double zoom);
        void audioError(int press);
        default void paused(boolean paused,boolean videoOnly) {}
        default void audioPaused(int press,boolean paused) {}
        default void duplexState(int press,String state) {}
        default void desktopText(TextReply reply) {}
        void pilot(JSONObject result);
        void skyMessage(String message,boolean ok);
    }

    static final OkHttpClient HTTP = new OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(7,TimeUnit.SECONDS).build();
    private final UI ui;
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor();
    private final AtomicInteger frames=new AtomicInteger();
    private final VideoProgress video=new VideoProgress();
    private final Decoder decoder;
    private volatile WebSocket socket;
    private volatile int beacon;
    private final TalkPress talk=new TalkPress();
    private static final ByteString AUDIO_MARKER=ByteString.of(new byte[4]);
    private volatile boolean duplexEnabled;
    private volatile boolean textEnabled,liveTyping;
    private int textSeq;
    private VoiceReplyStream desktopOutput;
    private volatile boolean closed;
    private volatile String mode="off";
    private volatile long last=now();
    private long fpsTime=now(),lastKey=0;
    private volatile long first=now();
    private int fps;
    private final Pairing pairing;
    private boolean challenged,ready,tls,opened;
    private volatile boolean recover;
    private boolean voiceGrace,networkNotice,videoNotice,audioNotice;
    private volatile boolean videoPaused;
    private volatile boolean videoReady;
    boolean videoConfirmed(){return videoReady && currentFrame();}
    private TalkPress.Resume resumeMic;
    boolean mayRecover(){return recover;}
    synchronized boolean mayResumeMic(int press){return resumeMic!=null && resumeMic.press()==press;}
    synchronized boolean resumeMuted(int press){return mayResumeMic(press) && resumeMic.muted();}
    synchronized boolean resumeMicDuplex(int press){return mayResumeMic(press) && resumeMic.duplex();}
    String route(){return socket instanceof MacSockets s ? s.label() : "";}
    private volatile boolean control,clicks,pointerEnabled,scrollEnabled;
    boolean hasFrame(){return first==0 && !closed;}
    boolean currentFrame(){return hasFrame() && !videoPaused && !video.stalled(now()) && now()-last<1000;}
    // Keep an existing editor through a short stall, but gate every delivery on fresh video.
    boolean pointerAuthorized(){return clicks && pointerEnabled && hasFrame();}
    boolean canClick(){return clicks && currentFrame();}
    boolean canPoint(){return canClick() && pointerEnabled;}
    boolean canScroll(){return canPoint() && scrollEnabled;}
    boolean canDuplex(){return hasFrame() && decoder!=null && duplexEnabled;}
    boolean canType(){return pointerAuthorized() && decoder!=null && textEnabled && talk.id()==0;}

    record TextReply(int id,boolean ok,String token,boolean live,boolean window,boolean hint){}
    boolean liveTyping(){return liveTyping;}
    int focusText(boolean auto){return desktopText("focus",auto,null,null);}
    int editText(String action,String token,String text){return desktopText(action,false,token,text);}
    private synchronized int desktopText(String action,boolean auto,String token,String text){
        if(closed || beacon==0 || textSeq==Integer.MAX_VALUE)return 0;
        if(!"end".equals(action) && (!canType() || !currentFrame() || dragging || now()-last>300 ||
                now()-viewChanged<330 || socket.queueSize()>4096))return 0;
        try {
            JSONObject msg=new JSONObject().put("type","desktopText").put("id",++textSeq)
                .put("beacon",beacon).put("action",action);
            if("focus".equals(action)){
                msg.put("auto",auto).put("general",true);
                if(liveTyping){
                    msg.put("live",true);
                    if(auto)msg.put("visual",true);
                }
            }else{
                msg.put("token",token);
                if(text!=null)msg.put("text",text);
            }
            return socket.send(msg.toString())?textSeq:0;
        } catch(org.json.JSONException invalid){return 0;}
    }
    private boolean spaceSupport, spacesEnabled;
    private long lastSpace = -1000;

    // A null result means it was queued. The host rechecks authorization at delivery.
    synchronized String switchSpace(SpaceSwipe.Target target) {
        long time=now();
        if(!currentFrame() || decoder==null || beacon==0 || talk.blocksPointer() || dragging
                || time-last>300 || time-viewChanged<330 || time-lastSpace<550 || socket.queueSize()>4096)
            return tr("请等画面稳定后再滑动。");
        if(!spaceSupport)return tr("切换桌面需要将 Mac 主机更新到 0.6.3 或更高版本。");
        if(!spacesEnabled)return tr("请在 Mac 主机设置中允许切换桌面，并授权辅助功能。");
        String direction=target==SpaceSwipe.Target.RIGHT ? "right" : "left";
        if(!socket.send("{\"type\":\"space\",\"direction\":\""+direction+"\",\"beacon\":"+beacon+"}"))
            return tr("请等画面稳定后再滑动。");
        lastSpace=time;
        return null;
    }

    private boolean dragging;
    private double dragX,dragY;
    private long viewChanged=-1000;

    private void cancelDrag(){
        if(!dragging)return;
        dragging=false;
        sendPointer("cancel",dragX,dragY,0);
    }
    private boolean sendPointer(String action,double x,double y,double dy){
        String delta=dy==0?"":",\"dy\":"+dy;
        return socket.send("{\"type\":\"pointer\",\"action\":\""+action+"\",\"x\":"+x+",\"y\":"+y+delta+",\"beacon\":"+beacon+"}");
    }
    boolean pointer(String action,double x,double y){return pointer(action,x,y,0);}
    synchronized boolean pointer(String action,double x,double y,double dy){
        if("scroll".equals(action)){
            if(!canScroll() || !Double.isFinite(dy) || dy==0 || Math.abs(dy)>.25)return false;
        }else if(dy!=0)return false;
        boolean cancel="cancel".equals(action);
        if(cancel || !canPoint() || talk.blocksPointer() || now()-last>300 || now()-viewChanged<330
                || !(x>=0 && x<=1 && y>=0 && y<=1) || socket.queueSize()>4096){
            cancelDrag();
            return false;
        }
        // A refused or interrupted press cannot be revived by a delayed drag.
        if(("drag".equals(action) || "up".equals(action))!=dragging)return false;
        if(!sendPointer(action,x,y,dy)){
            cancelDrag();
            return false;
        }
        dragging="down".equals(action) || "drag".equals(action);
        dragX=x;dragY=y;
        return true;
    }
    private int pilotSeq;
    private volatile boolean toolReady;
    int pilot(String action, String value) {
        if (closed || (!currentFrame() && !toolReady) || beacon == 0 || now() - last > 1400) return 0;
        try {
            JSONObject msg = new JSONObject().put("type","pilot").put("seq",++pilotSeq)
                    .put("beacon",beacon).put("action",action);
            if (value != null) msg.put(action.equals("open") ? "app" : "value", value);
            return socket.send(msg.toString()) ? pilotSeq : 0;
        } catch (org.json.JSONException invalid) { return 0; }
    }

    private volatile long busyUntil=0;
    boolean canControl() { return control && currentFrame(); }
    void skydive(String action) {
        if(!canControl() || now()-last>300 || now()<busyUntil) {
            ui.skyMessage(tr("请等待连接就绪或上一条操作完成"),false);return;
        }
        busyUntil=now()+7400;
        socket.send("{\"type\":\"skydive\",\"action\":\""+action+"\",\"beacon\":"+beacon+"}");
    }
    static long now() {return SystemClock.elapsedRealtime();}

    Link(Pairing pairing, Surface surface, UI ui) {
        this.pairing=pairing;
        this.ui=ui;
        decoder=surface==null ? null : new Decoder(surface,this);
        // A locally detected loss of network can fail before connect() returns.
        synchronized(this){
            socket=MacSockets.connect(pairing,surface==null ? "/control" : "/stream",this);
            timer.scheduleWithFixedDelay(this::watch,100,100,TimeUnit.MILLISECONDS);
        }
    }
    private synchronized void watch(){
        if(closed)return;
        long time=now(),gap=time-last;
        if(gap>300 || videoPaused || video.stalled(time))cancelDrag();
        if(timedOut(time))return;
        switch(video.check(time)){
            case KEY -> requestKey();
            case RESET -> decoder.resetIfStalled(video);
            case RECONNECT -> {
                android.util.Log.i("MacPilotLink","retry=video_stalled");
                retryTransport(tr("画面未更新，正在重新连接"));
                return;
            }
        }
        if(talk.expired(time,last))interruptTalk(talk.id());
        talk.silence(time,last);
        if(talk.recorderStalled(time))interruptTalk(talk.id());
        updatePause(time);
    }
    private boolean timedOut(long time){
        boolean direct=socket instanceof MacSockets s && s.direct();
        if(time-last<ResumeRoute.timeout(direct,opened,beacon!=0))return false;
        android.util.Log.i("MacPilotLink",beacon!=0?"retry=heartbeat_timeout":"retry=setup_timeout");
        retryTransport(tr("连接超时，请确认 Mac 在线"));
        return true;
    }
    private void updatePause(long time){
        boolean missingTick=beacon!=0 && time-last>=1000;
        boolean stalled=videoPaused || video.stalled(time) || missingTick;
        boolean videoOnly=stalled && !missingTick;
        if(stalled!=networkNotice || videoOnly!=videoNotice){
            networkNotice=stalled;
            videoNotice=videoOnly;
            ui.paused(stalled,videoOnly);
        }
        boolean audio=talk.showPause(time);
        if(audio!=audioNotice)ui.audioPaused(talk.id(),audioNotice=audio);
        if(talk.paused() && desktopOutput!=null)desktopOutput.clear();
    }
    @Override public void onOpen(WebSocket ws,Response r) {
        synchronized(this){
            if(closed)return;
            tls=r.handshake()!=null && r.request().isHttps();
            last=now();
            opened=true;
        }
        try {if (!closed) ws.send(pairing.hello(tls));}
        catch (Exception e) {fail(tr("设备密钥不可用，请重新扫码"),true);}
    }
    @Override public void onMessage(WebSocket ws,ByteString packet) {
        if (closed) return;
        // Video sequence zero is reserved. Never feed old/malformed audio to
        // the decoder, or acknowledge it as a video frame.
        if (packet.startsWith(AUDIO_MARKER)) {
            if (ready && decoder!=null && packet.size()==VoiceReplyPlayer.DESKTOP_PACKET_BYTES) {
                int p=packet.asByteBuffer().getInt(4);
                synchronized(this) {
                    if(talk.acceptsReply(p) && now()-last<TalkPress.FRESH_MS)desktopOutput.enqueue(packet);
                }
            }
            return;
        }
        if (decoder==null || !ready || packet.size()<14 || packet.size()>10_000_000) {fail(tr("视频包格式异常"));return;}
        byte[] data=packet.toByteArray();
        long seq=ByteBuffer.wrap(data).getInt() & 0xffffffffL;
        decoder.enqueue(data,()->ws.send("ack:"+seq));
    }
    @Override public void onMessage(WebSocket ws,String s) {
        if (closed) return;
        try {
            JSONObject j=new JSONObject(s);
            String type=j.getString("type");
            if (!ready) {
                if (!challenged && type.equals("challenge")) {
                    challenged=true;
                    ws.send(pairing.sign(j.getString("nonce")));
                } else if (challenged && type.equals("ready")) {
                    pairing.ready();
                    // A direct pipe has no TLS handshake and cannot provision its own replacement.
                    if(tls && socket instanceof MacSockets session && j.opt("p2pProfile") instanceof String profile)
                        session.provision(profile);
                    ready=true;
                    first=last=now();
                } else fail(tr("身份验证失败"),true);
                return;
            }
            switch(type) {
                case "locked":
                    locked(j.opt("sharing") instanceof Boolean ? j.getBoolean("sharing") : null,
                           j.opt("tailnet") instanceof Boolean ? j.getBoolean("tailnet") : null,
                           j.optString("tailnetIPv4",""),Boolean.TRUE.equals(j.opt("directLogin")));
                    break;
                case "tick":
                    synchronized(this) {
                        long time=now();
                        if(closed || timedOut(time))return;
                        int next=j.getInt("beacon");
                        if(next<=beacon)return;
                        mode=j.getString("mode");
                        duplexEnabled=Boolean.TRUE.equals(j.opt("duplex")) && !mode.equals("off");
                        voiceGrace=Boolean.TRUE.equals(j.opt("voiceGrace"));
                        videoPaused=j.optBoolean("videoPaused");
                        videoReady=j.optBoolean("videoReady",true) && !videoPaused;
                        int hostPress=j.optInt("press");
                        if(talk.expired(time,last) || talk.lost(!mode.equals("off"),hostPress)
                                || (talk.duplex() && !duplexEnabled))
                            interruptTalk(talk.id());
                        beacon=next;
                        boolean paused=talk.paused();
                        talk.tick(time,last,beacon,j.optInt("ackBeacon"),j.optBoolean("voicePaused"),hostPress);
                        last=time;
                        updatePause(time);
                        if(paused && !talk.paused())notifyAll();
                        control=j.optBoolean("skydive",false);
                        clicks=j.optBoolean("clicks",false);
                        pointerEnabled=j.optBoolean("pointer",false);
                        scrollEnabled=Boolean.TRUE.equals(j.opt("scroll"));
                        textEnabled=Boolean.TRUE.equals(j.opt("desktopText"));
                        liveTyping=textEnabled && Boolean.TRUE.equals(j.opt("desktopLive"));
                        spaceSupport=j.has("spaces");
                        spacesEnabled=j.optBoolean("spaces",false);
                        if(!clicks || !pointerEnabled)cancelDrag();
                        ws.send("{\"type\":\"pong\",\"beacon\":"+beacon+",\"press\":"+talk.id()+"}");
                        if(talk.takeRetry() && !sendDown(talk.id()))interruptTalk(talk.id());
                    }
                    if (decoder==null) {
                        if (!toolReady) {toolReady=true;ui.toolsReady();}
                        break;
                    }
                    if (last-fpsTime>=1000) {
                        fps=(int)Math.round(frames.getAndSet(0)*1000.0/(last-fpsTime));
                        fpsTime=last;
                    }
                    if (first>0 && last-first>10000) {
                        android.util.Log.i("MacPilotLink","retry=first_frame_timeout");
                        retryTransport(tr("未收到可解码画面，请检查 Mac 录屏权限"));
                        return;
                    }
                    ui.status(mode,fps,j.optInt("peak"),j.optInt("press")!=0);
                    break;
                case "desktopText":
                    boolean keyboard=Boolean.TRUE.equals(j.opt("live"));
                    boolean hint=Boolean.TRUE.equals(j.opt("hint"));
                    boolean valid=!hint && (keyboard ? j.opt("window") instanceof Boolean :
                        !j.has("window") && !j.has("live"));
                    ui.desktopText(new TextReply(j.optInt("id"),valid && Boolean.TRUE.equals(j.opt("ok")),
                        j.opt("token") instanceof String token?token:"",keyboard,Boolean.TRUE.equals(j.opt("window")),
                        hint && Boolean.FALSE.equals(j.opt("ok")) && !j.has("token")));
                    break;
                case "pilot": ui.pilot(j); break;
                case "skydive":
                    busyUntil=0;
                    ui.skyMessage(tr(j.optString("message","请查看 Mac 画面")),j.optBoolean("ok",false));
                    break;
                case "gate":
                    synchronized(this) {
                        long time=now();
                        if(closed || timedOut(time))return;
                        int p=talk.id(),denied=j.optInt("denied");
                        if(talk.expired(time,last)){interruptTalk(p);break;}
                        talk.silence(time,last);
                        if(Boolean.TRUE.equals(j.opt("stale")) && talk.retryStale(denied))break;
                        boolean granted=talk.authorized(p);
                        if(talk.denied(j.optInt("press"),denied))interruptTalk(p);
                        else if(!granted && talk.authorized(p) && !talk.duplex())
                            new Thread(()->record(p,false),"PhoneMic").start();
                    }
                    break;
                case "duplex":
                    duplexState(j.optInt("press"),j.optString("state"));
                    break;
                case "view":
                    var r=j.getJSONArray("rect");
                    ui.rect(r.getDouble(0),r.getDouble(1),r.getDouble(2));
                    break;
            }
        } catch (Exception e) {fail(tr("主机响应异常"));}
    }

    @Override public synchronized void onFailure(WebSocket ws,Throwable error,Response response) {
        if(closed)return;
        String issue = error instanceof javax.net.ssl.SSLException ? tr("证书验证失败，请从 Mac 重新扫码") :
            error instanceof java.net.ConnectException ? tr("无法到达 Mac，请检查网络和主机端口") :
            tr("无法连接，请检查网络和 Mac 服务");
        android.util.Log.i("SkydiveMobile","transport: "+error.getClass().getSimpleName()
            +" cause="+(error.getCause()==null?"none":error.getCause().getClass().getSimpleName()));
        boolean forbidden=response!=null && (response.code()==403 || response.code()==401);
        if (pairing.headscale() && !(error instanceof javax.net.ssl.SSLException)) {
            issue=forbidden ? tr("请确认两端已用同一用户连入同一 Tailscale 或 Headscale 私网。")
                : tr("请在手机上连接 Tailscale，确认 Mac 主机已启动，私网内允许访问 TCP 8443。");
        } else if (forbidden) issue=tr("配对码已使用或设备不匹配");
        boolean denied=forbidden || ResumeRoute.denied(error);
        recover=!denied && response==null && VoiceReconnect.transientFailure(error);
        fail(issue,denied);
    }
    @Override public synchronized void onClosing(WebSocket ws,int code,String reason) {
        if(closed)return;
        if(code==4001 && ready) {locked(null,null,null,false);return;}
        recover=ResumeRoute.recoverClose(code,ready);
        ws.close(code,null);
        fail(code==4003?tr("主机处于仅工具模式，请在首页选择工具。"):code==1008?tr("设备未获授权，请重新扫码"):code==1013?tr("Mac 正忙"):
            code==4002?(decoder==null?tr("连接超时，请检查网络。"):tr("网络超时，请在 Mac 选择「1280 · 省流」")):tr("Mac 已断开"),code==1008);
    }
    @Override public synchronized void onClosed(WebSocket ws,int code,String reason) {
        if(closed)return;
        recover=ResumeRoute.recoverClose(code,ready);
        if(code==4001 && ready) locked(null,null,null,false);
        else fail(tr("连接已结束"),code==1008);
    }
    @Override public void size(int w,int h) {ui.size(w,h);}
    @Override public void frame() {
        if(closed)return;
        video.rendered(now());
        if (first!=0) {first=0;ui.firstFrame();}
        frames.incrementAndGet();
    }
    @Override public synchronized void requestKey() {
        if (!closed && now()-lastKey>280) {lastKey=now();socket.send("{\"type\":\"key\"}");}
    }
    synchronized void view(double x,double y,double zoom) {
        cancelDrag();
        viewChanged=now();
        if (!closed) socket.send("{\"type\":\"view\",\"x\":"+x+",\"y\":"+y+",\"zoom\":"+zoom+"}");
    }
    int down() { return down(false); }
    int down(boolean duplex) { return down(duplex,false); }
    synchronized int down(boolean duplex,boolean muted) {
        int p=talk.begin(now(),last,duplex ? canDuplex() : hasFrame() && !mode.equals("off"),duplex,voiceGrace);
        if(p==0)return 0;
        talk.setMuted(muted);
        if(!talk.paused() && !sendDown(p)) {
            talk.end();
            return 0;
        }
        return p;
    }
    private boolean sendDown(int p) {
        String option=talk.duplex(p) ? ",\"duplex\":true" : "";
        return socket.send("{\"type\":\"down\",\"press\":"+p+",\"beacon\":"+beacon+",\"voiceGrace\":true"+option+"}");
    }
    private synchronized void duplexState(int p,String state) {
        if(!talk.duplex(p))return;
        if("ready".equals(state)) {
            long time=now();
            if(timedOut(time))return;
            if(talk.expired(time,last)) { interruptTalk(p);return; }
            talk.silence(time,last);
            if(!talk.startDuplex(p))return;
            try {
                desktopOutput=new VoiceReplyStream(error->interruptTalk(p),true);
                desktopOutput.start();
                new Thread(()->record(p,true),"DesktopMic").start();
            } catch (RuntimeException ex) {
                interruptTalk(p);
                return;
            }
        } else {
            release();
        }
        ui.duplexState(p,state);
    }
    synchronized void setDuplexMuted(boolean muted) {
        talk.setMuted(muted);
        notifyAll();
    }
    // Use the existing Android playback route (speaker or headphones) and
    // attach AEC only to this recorder. Do not change system routing or mode.
    private static AcousticEchoCanceler enableAec(AudioRecord mic) {
        AcousticEchoCanceler effect=null;
        boolean enabled=false;
        try {
            if(AcousticEchoCanceler.isAvailable()) {
                effect=AcousticEchoCanceler.create(mic.getAudioSessionId());
                if(effect!=null){
                    if(!effect.getEnabled())effect.setEnabled(true);
                    enabled=effect.getEnabled();
                }
            }
        } catch (RuntimeException ignored) { /* Optional on some devices. */ }
        android.util.Log.i("MacPilotVoice","Desktop AEC enabled="+enabled);
        return effect;
    }
    @SuppressLint("MissingPermission")
    private void record(int p,boolean duplex) {
        AudioRecord mic=null;
        AcousticEchoCanceler aec=null;
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
            int channel=AudioFormat.CHANNEL_IN_MONO,format=AudioFormat.ENCODING_PCM_16BIT;
            int min=AudioRecord.getMinBufferSize(48000,channel,format);
            if (min<=0) throw new IllegalStateException();
            int source=duplex ? MediaRecorder.AudioSource.VOICE_COMMUNICATION : MediaRecorder.AudioSource.VOICE_RECOGNITION;
            mic=new AudioRecord(source,48000,channel,format,Math.max(min,3840));
            if (talk.id()!=p || closed) return;
            if(duplex)aec=enableAec(mic);
            byte[] bytes=new byte[972];
            ByteBuffer header=ByteBuffer.wrap(bytes);
            int seq=0,filled=0,version=talk.muteVersion();
            boolean recording=false;
            while(!closed && talk.id()==p) {
                if(!talk.canSend(p,version)) {
                    if(recording)mic.stop();
                    recording=false;
                    synchronized(this) {
                        while(!closed && talk.id()==p && (talk.muted() || talk.paused()))wait();
                        version=talk.muteVersion();
                    }
                    continue;
                }
                if(!recording) {
                    filled=0;
                    mic.startRecording();
                    if(mic.getRecordingState()!=AudioRecord.RECORDSTATE_RECORDING)throw new IllegalStateException();
                    recording=true;
                }
                // A stalled recorder must not trap a mute, release or network pause
                // behind a native blocking read. Never reuse a partial frame after stop.
                int n=mic.read(bytes,12+filled,960-filled,AudioRecord.READ_NON_BLOCKING);
                if(n<0)throw new IllegalStateException();
                filled+=n;
                if(filled<960) {
                    Thread.sleep(5);
                    continue;
                }
                filled=0;
                synchronized(this) {
                    if (closed || talk.id()!=p)return;
                    long time=now();
                    talk.silence(time,last);
                    if(time-last>=TalkPress.FRESH_MS || !talk.canSend(p,version))continue;
                    talk.captured(time);
                    if (talk.hasMicRoom(socket.queueSize())) {
                        header.position(0);header.putInt(p).putInt(seq++).putInt(beacon);
                        // A full direct writer can reject just this frame. Never replay it
                        // or infer authorization/connection loss from a dropped sample.
                        socket.send(ByteString.of(bytes));
                    }
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            interruptTalk(p);
        } catch (RuntimeException ex) {
            interruptTalk(p);
        } finally {
            try {
                if(aec!=null)aec.release();
            } finally {
                if (mic!=null) mic.release();
            }
        }
    }
    private synchronized void interruptTalk(int id) {
        if(id==0 || id!=talk.id())return;
        release();
        ui.audioError(id);
    }
    synchronized void release() {
        int old=talk.end();
        if(audioNotice)ui.audioPaused(old,audioNotice=false);
        if (old!=0) socket.send("{\"type\":\"up\",\"press\":"+old+"}");
        notifyAll();
        if(desktopOutput!=null) {
            desktopOutput.stop();
            desktopOutput=null;
        }
    }
    private synchronized void locked(Boolean sharing,Boolean tailnet,String peer,boolean offered) {
        if(closed)return;
        boolean direct=offered && ready && pairing.canResume() && socket instanceof MacSockets session
                && (session.direct() || tls && !pairing.pin.isEmpty() && !pairing.headscale());
        boolean verified=direct || ready && tls && pairing.matchesSavedDevice();
        closeTransport();
        ui.locked(sharing,tailnet,verified ? pairing.origin : null,peer,direct);
    }
    @Override public synchronized void decodeFailure(String reason) {
        // Unsupported codecs at startup still need an actionable error.
        if(hasFrame()){
            android.util.Log.i("MacPilotLink","retry=decoder_stopped");
            retryTransport(reason);
        }else fail(reason);
    }
    void fail(String reason) {fail(reason,false);}
    synchronized void retryTransport(String reason) {
        if(closed)return;
        recover=true;
        fail(reason,false);
    }
    private synchronized void fail(String reason,boolean rejected) {
        if (closed) return;
        if(recover && !rejected)resumeMic=talk.snapshot();
        closeTransport();
        ui.finish(reason,rejected);
    }
    private void closeTransport() {
        cancelDrag();
        closed=true;
        release();
        timer.shutdownNow();
        pairing.close();
        if(decoder!=null)decoder.close();
        if (socket!=null) {
            socket.send("{\"type\":\"close\"}");
            socket.close(1000,null);
        }
    }
}
