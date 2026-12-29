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
        void locked(Boolean sharing,Boolean tailnet,String verified,String peer);
        void rect(double x,double y,double zoom);
        void audioError(int press);
        default void duplexState(int press,String state) {}
        default void desktopText(int id,boolean ok,String token) {}
        void pilot(JSONObject result);
        void skyMessage(String message,boolean ok);
    }

    static final OkHttpClient HTTP = new OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(7,TimeUnit.SECONDS).build();
    private final UI ui;
    private final ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor();
    private final AtomicInteger frames=new AtomicInteger();
    private final Decoder decoder;
    private volatile WebSocket socket;
    private volatile int beacon;
    private final TalkPress talk=new TalkPress();
    private static final ByteString AUDIO_MARKER=ByteString.of(new byte[4]);
    private volatile boolean duplexEnabled;
    private volatile boolean textEnabled;
    private int textSeq;
    private VoiceReplyStream desktopOutput;
    private volatile boolean closed;
    private volatile String mode="off";
    private volatile long last=now();
    private long fpsTime=now(),lastKey=0;
    private volatile long first=now();
    private int fps;
    private final Pairing pairing;
    private boolean challenged,ready;
    private volatile boolean control,clicks,pointerEnabled,scrollEnabled;
    boolean hasFrame(){return first==0 && !closed;}
    boolean canClick(){return clicks && hasFrame();}
    boolean canPoint(){return canClick() && pointerEnabled;}
    boolean canScroll(){return canPoint() && scrollEnabled;}
    boolean canDuplex(){return hasFrame() && decoder!=null && duplexEnabled;}
    boolean canType(){return canPoint() && decoder!=null && textEnabled && talk.id()==0;}

    synchronized int desktopText(boolean auto,String token,String text){
        if(!canType() || dragging || beacon==0 || now()-last>300 || now()-viewChanged<330
                || socket.queueSize()>4096 || textSeq==Integer.MAX_VALUE)return 0;
        try {
            JSONObject msg=new JSONObject().put("type","desktopText").put("id",++textSeq)
                .put("beacon",beacon).put("action",text==null?"focus":"insert");
            if(text==null)msg.put("auto",auto).put("general",true);
            else msg.put("token",token).put("text",text);
            return socket.send(msg.toString())?textSeq:0;
        } catch(org.json.JSONException invalid){return 0;}
    }
    private boolean spaceSupport, spacesEnabled;
    private long lastSpace = -1000;

    // A null result means it was queued. The host rechecks authorization at delivery.
    synchronized String switchSpace(SpaceSwipe.Target target) {
        long time=now();
        if(!hasFrame() || decoder==null || beacon==0 || talk.blocksPointer() || dragging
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
        if (closed || (!hasFrame() && !toolReady) || beacon == 0 || now() - last > 1400) return 0;
        try {
            JSONObject msg = new JSONObject().put("type","pilot").put("seq",++pilotSeq)
                    .put("beacon",beacon).put("action",action);
            if (value != null) msg.put(action.equals("open") ? "app" : "value", value);
            return socket.send(msg.toString()) ? pilotSeq : 0;
        } catch (org.json.JSONException invalid) { return 0; }
    }

    private volatile long busyUntil=0;
    boolean canControl() { return control && first==0 && !closed; }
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
        OkHttpClient client=pairing.pin.isEmpty()?HTTP:LanIdentity.client(HTTP,pairing.uri,pairing.pin);
        Request req=new Request.Builder().url(pairing.origin+(surface==null ? "/control" : "/stream")).header("Origin",pairing.origin).build();
        this.ui=ui;
        decoder=surface==null ? null : new Decoder(surface,this);
        socket=client.newWebSocket(req,this);
        timer.scheduleWithFixedDelay(()->{
            long gap;
            synchronized(this) {
                long time=now();
                gap=time-last;
                if(gap>300)cancelDrag();
                if(talk.expired(time,last)) interruptTalk(talk.id());
            }
            if (gap>(beacon==0?12000:5000)) fail(tr("连接超时，请确认 Mac 在线"));
        },100,100,TimeUnit.MILLISECONDS);
    }
    @Override public void onOpen(WebSocket ws,Response r) {
        try {if (!closed) ws.send(pairing.hello());}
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
                    if(talk.acceptsReply(p) && !talk.expired(now(),last)) desktopOutput.enqueue(packet);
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
                    ready=true;
                    first=last=now();
                } else fail(tr("身份验证失败"),true);
                return;
            }
            switch(type) {
                case "locked":
                    locked(j.opt("sharing") instanceof Boolean ? j.getBoolean("sharing") : null,
                           j.opt("tailnet") instanceof Boolean ? j.getBoolean("tailnet") : null, j.optString("tailnetIPv4",""));
                    break;
                case "tick":
                    synchronized(this) {
                        long time=now();
                        mode=j.getString("mode");
                        duplexEnabled=Boolean.TRUE.equals(j.opt("duplex")) && !mode.equals("off");
                        if(talk.expired(time,last) || talk.lost(!mode.equals("off"),j.optInt("press"))
                                || (talk.duplex() && !duplexEnabled))
                            interruptTalk(talk.id());
                        last=time;
                        beacon=j.getInt("beacon");
                        control=j.optBoolean("skydive",false);
                        clicks=j.optBoolean("clicks",false);
                        pointerEnabled=j.optBoolean("pointer",false);
                        scrollEnabled=Boolean.TRUE.equals(j.opt("scroll"));
                        textEnabled=Boolean.TRUE.equals(j.opt("desktopText"));
                        spaceSupport=j.has("spaces");
                        spacesEnabled=j.optBoolean("spaces",false);
                        if(!clicks || !pointerEnabled)cancelDrag();
                        ws.send("{\"type\":\"pong\",\"beacon\":"+beacon+",\"press\":"+talk.id()+"}");
                    }
                    if (decoder==null) {
                        if (!toolReady) {toolReady=true;ui.toolsReady();}
                        break;
                    }
                    if (last-fpsTime>=1000) {
                        fps=(int)Math.round(frames.getAndSet(0)*1000.0/(last-fpsTime));
                        fpsTime=last;
                    }
                    if (first>0 && last-first>10000) { fail(tr("未收到可解码画面，请检查 Mac 录屏权限"));return; }
                    ui.status(mode,fps,j.optInt("peak"),j.optInt("press")!=0);
                    break;
                case "desktopText":
                    ui.desktopText(j.optInt("id"),Boolean.TRUE.equals(j.opt("ok")),j.optString("token",""));
                    break;
                case "pilot": ui.pilot(j); break;
                case "skydive":
                    busyUntil=0;
                    ui.skyMessage(tr(j.optString("message","请查看 Mac 画面")),j.optBoolean("ok",false));
                    break;
                case "gate":
                    synchronized(this) {
                        if(talk.expired(now(),last) || talk.denied(j.optInt("press"),j.optInt("denied")))
                            interruptTalk(talk.id());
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

    @Override public void onFailure(WebSocket ws,Throwable error,Response response) {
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
        fail(issue,forbidden || error instanceof javax.net.ssl.SSLException);
    }
    @Override public void onClosing(WebSocket ws,int code,String reason) {
        if(code==4001 && ready) {locked(null,null,null);return;}
        ws.close(code,null);
        fail(code==4003?tr("主机处于仅工具模式，请在首页选择工具。"):code==1008?tr("设备未获授权，请重新扫码"):code==1013?tr("Mac 正忙"):
            code==4002?(decoder==null?tr("连接超时，请检查网络。"):tr("网络超时，请在 Mac 选择「1280 · 省流」")):tr("Mac 已断开"),code==1008);
    }
    @Override public void onClosed(WebSocket ws,int code,String reason) {
        if(code==4001 && ready) locked(null,null,null);
        else fail(tr("连接已结束"),code==1008);
    }
    @Override public void size(int w,int h) {ui.size(w,h);}
    @Override public void frame() {
        if (first!=0) {first=0;ui.firstFrame();}
        frames.incrementAndGet();
    }
    @Override public void requestKey() {
        if (now()-lastKey>280) {lastKey=now();socket.send("{\"type\":\"key\"}");}
    }
    synchronized void view(double x,double y,double zoom) {
        cancelDrag();
        viewChanged=now();
        if (!closed) socket.send("{\"type\":\"view\",\"x\":"+x+",\"y\":"+y+",\"zoom\":"+zoom+"}");
    }
    int down() { return down(false); }
    synchronized int down(boolean duplex) {
        int p=talk.begin(now(),last,duplex ? canDuplex() : hasFrame() && !mode.equals("off"),duplex);
        if(p==0)return 0;
        String option=duplex ? ",\"duplex\":true" : "";
        if(!socket.send("{\"type\":\"down\",\"press\":"+p+",\"beacon\":"+beacon+option+"}")) {
            talk.end();
            return 0;
        }
        if(!duplex)new Thread(()->record(p,false),"PhoneMic").start();
        return p;
    }
    private synchronized void duplexState(int p,String state) {
        if(!talk.duplex(p))return;
        if("ready".equals(state)) {
            if(talk.expired(now(),last)) { interruptTalk(p);return; }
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
            int seq=0,version=talk.muteVersion();
            boolean recording=false;
            while(!closed && talk.id()==p) {
                if(duplex && !talk.canSend(p,version)) {
                    if(recording)mic.stop();
                    recording=false;
                    synchronized(this) {
                        while(!closed && talk.id()==p && talk.muted())wait();
                        version=talk.muteVersion();
                    }
                    continue;
                }
                if(!recording) {
                    mic.startRecording();
                    if(mic.getRecordingState()!=AudioRecord.RECORDSTATE_RECORDING)throw new IllegalStateException();
                    recording=true;
                }
                int n=mic.read(bytes,12,960,AudioRecord.READ_BLOCKING);
                if (n<=0) throw new IllegalStateException();
                if (n!=960 || now()-last>350) continue;
                synchronized(this) {
                    if (!closed && talk.canSend(p,version) && talk.hasMicRoom(socket.queueSize())) {
                        header.position(0);header.putInt(p).putInt(seq++).putInt(beacon);
                        if(!socket.send(ByteString.of(bytes)))interruptTalk(p);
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
        if (old!=0) socket.send("{\"type\":\"up\",\"press\":"+old+"}");
        notifyAll();
        if(desktopOutput!=null) {
            desktopOutput.stop();
            desktopOutput=null;
        }
    }
    private synchronized void locked(Boolean sharing,Boolean tailnet,String peer) {
        if(closed)return;
        closeTransport();
        ui.locked(sharing,tailnet,ready && pairing.matchesSavedDevice() ? pairing.origin : null,peer);
    }
    @Override public void fail(String reason) {fail(reason,false);}
    private synchronized void fail(String reason,boolean rejected) {
        if (closed) return;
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
