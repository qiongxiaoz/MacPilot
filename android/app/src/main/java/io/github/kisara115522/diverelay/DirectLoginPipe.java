package io.github.kisara115522.diverelay;

import static io.github.kisara115522.diverelay.Language.tr;

import android.os.Handler;
import android.os.Looper;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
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
    private final Consumer<Boolean> interrupted;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final DirectLoginState gate=new DirectLoginState();
    private static final ExecutorService credentials=Executors.newSingleThreadExecutor();
    private LoginVault vault;
    private boolean automatic;
    private final Runnable timeout=()->transportLost(4002);
    private Runnable cancelPrompt;
    private boolean closed;

    DirectLoginPipe(MainActivity app,String origin,Consumer<String> deliver,Runnable handoff,
                    Consumer<String> failure,Consumer<Boolean> interrupted){
        this.app=app;
        this.deliver=deliver;
        this.handoff=handoff;
        this.interrupted=interrupted;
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
    private void transportLost(int code){
        if(!active())return;
        boolean relocked=gate.relocked(code);
        if(!relocked && !gate.recoverDesktop(code)){lost();return;}
        close();
        interrupted.accept(relocked);
    }
    private void fail(String message){
        if(closed)return;
        close();
        failure.accept(message);
    }
    @Override public void close(){
        if(closed)return;
        closed=true;
        vault=null;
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
                if(text.length()>4096){lost();return;}
                if(Link.now()-received>4000){transportLost(4002);return;}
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
                        boolean acknowledged=socket.send("ack:"+seq.longValue());
                        // Retire the interactive viewer even if this very ACK could not be queued.
                        if(event==DirectLoginState.Event.HANDOFF)handoff.run();
                        if(closed)return;
                        if(!acknowledged){transportLost(1006);return;}
                        renew(5000);
                        if(!gate.interactive())return;
                        var view=new JSONObject().put("locked",true);
                        if(msg.optJSONArray("displays")!=null)view.put("displays",msg.getJSONArray("displays"));
                        if(msg.optJSONArray("pixelDisplays")!=null)view.put("pixelDisplays",msg.getJSONArray("pixelDisplays"));
                        deliver.accept("status:"+view);
                        if(event==DirectLoginState.Event.OPEN)openViewer();
                    }
                    default -> lost();
                }
            }catch(Exception e){lost();}
        });
    }

    private void openViewer(){
        if(android.os.Build.VERSION.SDK_INT<30){deliver.accept("open");return;}
        gate.beginMemory();
        // Do not wait for disk or AndroidKeyStore on the heartbeat thread.
        credentials.execute(()->{
            try {
                LoginVault store=new LoginVault(pair);
                LoginEnvelope saved=store.read();
                main.post(()->{
                    if(!active() || !gate.interactive())return;
                    try {
                        vault=store;
                        automatic=saved!=null && !saved.password.isEmpty();
                        var values=new JSONObject().put("account",saved==null?"":saved.account)
                                .put("password",saved==null?"":saved.password);
                        deliver.accept("memory:"+values);
                        deliver.accept("open");
                    }catch(Exception invalid){lost();}
                });
            }catch(Exception unavailable){
                // Never fall back to a device PIN, plaintext or a different Mac.
                main.post(()->{
                    if(!active() || !gate.interactive())return;
                    app.toast(tr("本机登录记忆不可用，请手动输入。"));
                    deliver.accept("open");
                });
            }
        });
    }

    // Only the bundled viewer can request a save. Nothing in this message is
    // written to the WebSocket. Retain ciphertext until ARD accepts the account.
    void memoryEvent(String message){
        if(!active())return;
        if(vault==null || !gate.interactive() || message.length()>1024){lost();return;}
        try {
            if(automatic && message.equals("rejectMemory")){
                LoginVault.remove(app,pair.alias);
                fail(tr("已存登录信息未通过验证，请重新手动登录。"));
            }else if(!automatic && message.equals("forgetMemory")){
                gate.stageMemory(new byte[0]);
            }else if(!automatic && message.startsWith("remember:")){
                var values=new JSONObject(message.substring(9));
                gate.stageMemory(vault.seal(values.getString("account"),values.getString("password")));
            }else lost();
        }catch(SecurityException invalid){lost();}
        catch(Exception unavailable){app.toast(tr("未能保存登录信息，本次仍可登录。"));}
    }

    void accountReady(){
        if(!active())return;
        try {
            byte[] encrypted=gate.accountReady();
            LoginVault store=vault;
            vault=null;
            if(encrypted==null)return;
            if(encrypted.length==0){
                if(!LoginVault.remove(app,pair.alias))app.toast(tr("清除失败，请重试。"));
                return;
            }
            credentials.execute(()->{
                try {store.commit(encrypted);}
                catch(Exception unavailable){
                    main.post(()->{if(!closed && app.foreground)app.toast(tr("未能保存登录信息，本次仍可登录。"));});
                }
            });
        }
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
            if(response!=null){lost();return;}
            if(!gate.retryDiscovery(error)){
                if(VoiceReconnect.transientFailure(error))transportLost(1006);
                else lost();
                return;
            }
            socket.cancel();
            // The original 45 s deadline continues to run while retrying.
            main.postDelayed(()->{
                if(!active())return;
                try {socket=MacSockets.login(pair,this);}
                catch(RuntimeException unavailable){lost();}
            },800);
        });
    }
    @Override public void onClosing(WebSocket ws,int code,String reason){main.post(()->transportLost(code));}
    @Override public void onClosed(WebSocket ws,int code,String reason){main.post(()->transportLost(code));}
}
