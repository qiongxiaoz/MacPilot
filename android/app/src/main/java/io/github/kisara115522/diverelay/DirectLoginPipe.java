package io.github.kisara115522.diverelay;

import static io.github.kisara115522.diverelay.Language.tr;

import android.os.Handler;
import android.os.Looper;
import java.util.function.Consumer;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;
import org.json.JSONObject;

/** One encrypted P2P login stream. The viewer deals with macOS account
 * authentication; this class handles only transport and signed device proofs. */
final class DirectLoginPipe extends WebSocketListener implements AutoCloseable {
    private final MainActivity app;
    private final Pairing pair;
    private WebSocket socket;
    private final Consumer<String> deliver, failure;
    private final Runnable handoff;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final DirectLoginState gate=new DirectLoginState();
    private final Runnable timeout=this::lost;
    private Runnable cancelPrompt;
    private boolean closed;

    DirectLoginPipe(MainActivity app,String origin,Consumer<String> deliver,Runnable handoff,
                    Consumer<String> failure){
        this.app=app;
        this.deliver=deliver;
        this.handoff=handoff;
        this.failure=failure;
        pair=new Pairing(app,null);
        if(!app.foreground || !pair.origin.equals(origin))throw new SecurityException();
        socket=MacSockets.login(pair,this);
        renew(45000);
    }

    private void renew(long millis){
        main.removeCallbacks(timeout);
        main.postDelayed(timeout,millis);
    }
    private void lost(){
        fail(tr("直连登录已结束，请检查网络、屏幕共享和本机授权后重试。"));
    }
    private void fail(String message){
        if(closed)return;
        close();
        failure.accept(message);
    }
    @Override public void close(){
        if(closed)return;
        closed=true;
        gate.close();
        main.removeCallbacksAndMessages(null);
        socket.cancel();
        pair.close();
        if(cancelPrompt!=null){cancelPrompt.run();cancelPrompt=null;}
    }

    private boolean active(){
        if(closed)return false;
        if(app.foreground && pair.canResume())return true;
        lost();
        return false;
    }
    @Override public void onOpen(WebSocket ws,Response response){
        main.post(()->{
            if(!active())return;
            try {
                gate.opened();
                renew(10000);
                if(!ws.send(pair.hello()))lost();
            } catch(Exception e){lost();}
        });
    }

    private void signed(String signature){
        if(!active())return;
        cancelPrompt=null;
        try {
            gate.proof();
            renew(15000);
            if(!socket.send(new JSONObject().put("type","unlockProof")
                    .put("signature",signature).toString()))lost();
        } catch(Exception e){lost();}
    }

    @Override public void onMessage(WebSocket ws,String text){
        long received=Link.now();
        main.post(()->{
            if(!active())return;
            try {
                if(text.length()>4096 || Link.now()-received>4000){lost();return;}
                var msg=new JSONObject(text);
                switch(msg.getString("type")){
                    case "challenge" -> {
                        String nonce=msg.getString("nonce");
                        gate.challenge(nonce);
                        if(!socket.send(pair.sign(nonce)))lost();
                    }
                    case "unlockChallenge" -> {
                        String nonce=msg.getString("nonce");
                        gate.unlockChallenge(nonce);
                        renew(45000);
                        cancelPrompt=FingerprintLogin.authenticate(app,pair,nonce,this::signed,
                                ()->fail(tr("指纹验证已取消或失败，请重新发起登录。")));
                    }
                    case "desktop" -> {
                        if(!(msg.opt("locked") instanceof Boolean locked) ||
                                !(msg.opt("sequence") instanceof Number seq) ||
                                seq.doubleValue()!=seq.longValue()){lost();return;}
                        var event=gate.status(seq.longValue(),locked,Boolean.TRUE.equals(msg.opt("wakeDisplay")));
                        if(!socket.send("ack:"+seq.longValue())){lost();return;}
                        renew(5000);
                        if(event==DirectLoginState.Event.HANDOFF)handoff.run();
                        if(!gate.interactive())return;
                        var view=new JSONObject().put("locked",true);
                        if(msg.optJSONArray("displays")!=null)view.put("displays",msg.getJSONArray("displays"));
                        if(msg.optJSONArray("pixelDisplays")!=null)view.put("pixelDisplays",msg.getJSONArray("pixelDisplays"));
                        deliver.accept("status:"+view);
                        if(event==DirectLoginState.Event.OPEN)deliver.accept("open");
                    }
                    default -> lost();
                }
            }catch(Exception e){lost();}
        });
    }

    void accountReady(){
        if(!active())return;
        try {gate.accountReady();}
        catch(SecurityException invalid){lost();}
    }
    boolean canWake(){return gate.canWake();}
    boolean wakeDisplay(){
        if(!active() || !gate.wake(Link.now()))return false;
        if(socket.send("wake-display"))return true;
        lost();
        return false;
    }
    void read(){
        if(!active())return;
        try {
            gate.read();
            if(!socket.send("next"))lost();
        }catch(SecurityException e){lost();}
    }
    @Override public void onMessage(WebSocket ws,ByteString bytes){
        main.post(()->{
            if(!active())return;
            try {
                gate.received(bytes.size());
                deliver.accept("data:"+bytes.base64());
            }catch(SecurityException e){lost();}
        });
    }
    void write(String data){
        if(!active())return;
        ByteString bytes=data.length()<=90000 ? ByteString.decodeBase64(data) : null;
        if(!gate.interactive() || bytes==null || bytes.size()==0 || bytes.size()>65536 ||
                !socket.send(bytes))lost();
    }
    @Override public void onFailure(WebSocket ws,Throwable error,Response response){
        main.post(()->{
            if(!active())return;
            if(response!=null || !gate.retryDiscovery(error)){lost();return;}
            socket.cancel();
            // The original 45 s deadline continues to run while retrying.
            main.postDelayed(()->{
                if(!active())return;
                try {socket=MacSockets.login(pair,this);}
                catch(RuntimeException unavailable){lost();}
            },800);
        });
    }
    @Override public void onClosing(WebSocket ws,int code,String reason){main.post(this::lost);}
    @Override public void onClosed(WebSocket ws,int code,String reason){main.post(this::lost);}
}
