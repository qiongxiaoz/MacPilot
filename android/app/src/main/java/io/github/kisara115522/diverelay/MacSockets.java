package io.github.kisara115522.diverelay;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import lab.macpilot.DirectPipe;
import lab.macpilot.DirectStore;
import okhttp3.*;
import okio.ByteString;

/** Connection entry for paired services. Authentication stays in each existing listener. */
final class MacSockets extends WebSocketListener implements WebSocket {
    // Serialize profile reads with TLS-provisioned writes, replacement and forget.
    private static final ExecutorService profiles=Executors.newSingleThreadExecutor();
    private static final AtomicReference<Shared> current=new AtomicReference<>();

    static void forget(Context context) {
        Context app=context.getApplicationContext();
        profiles.execute(()->clear(app));
    }

    private static void clear(Context app){
        Shared shared=current.getAndSet(null);
        if(shared!=null)shared.channels.fail(new SecurityException("Profile removed"));
        try {DirectStore.forget(app);} catch(Exception ignored){}
    }

    void provision(String record) {
        profiles.execute(()->{
            if(!pair.canResume() || shared!=null)return;
            if(record.isEmpty()){
                configured=false;
                clear(pair.app);
                return;
            }
            try {DirectStore.save(pair.app,pair.alias,record);}
            catch(Exception ignored){return;}
            configured=!"unknown".equals(network());
            Shared shared=current.get();
            if(shared!=null && !shared.matches(pair,record))
                shared.channels.fail(new SecurityException("Profile replaced"));
        });
    }

    static WebSocket connect(Pairing pair,String path,WebSocketListener listener) {
        if(!ResumeRoute.path(path))throw new IllegalArgumentException();
        OkHttpClient client=pair.pin.isEmpty()?Link.HTTP:LanIdentity.client(Link.HTTP,pair.uri,pair.pin);
        if(path.startsWith("/codex-"))client=client.newBuilder().pingInterval(8,TimeUnit.SECONDS).build();
        Request request=new Request.Builder().url(pair.origin+path).header("Origin",pair.origin).build();
        if(!pair.canResume())return client.newWebSocket(request,listener);
        MacSockets socket=new MacSockets(pair,client,request,listener);
        profiles.execute(socket::start);
        return socket;
    }

    // Deliberately kept out of the generic path list. Never open a LAN websocket
    // or accept a destination supplied by a peer for a direct system login.
    private static final String LOGIN="/screen-login";
    static WebSocket login(Pairing pair,WebSocketListener listener){
        if(!pair.canResume())throw new SecurityException();
        Request request=new Request.Builder().url(pair.origin+LOGIN).build();
        MacSockets socket=new MacSockets(pair,Link.HTTP,request,listener);
        profiles.execute(socket::start);
        return socket;
    }

    private final Pairing pair;
    private final OkHttpClient client;
    private final Request request;
    private final WebSocketListener listener;
    private volatile WebSocket socket;
    private volatile ResumeRoute preference=ResumeRoute.ORIGINAL;
    private volatile Shared shared;
    private volatile boolean closed,opened,configured;

    private MacSockets(Pairing pair,OkHttpClient client,Request request,WebSocketListener listener){
        this.pair=pair;
        this.client=client;
        this.request=request;
        this.listener=listener;
    }

    private String network(){
        ConnectivityManager manager=pair.app.getSystemService(ConnectivityManager.class);
        try {
            android.net.Network active=manager.getActiveNetwork();
            NetworkCapabilities caps=active==null?null:manager.getNetworkCapabilities(active);
            if(caps==null)return "offline";
            if(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)){
                if(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))return "wifi";
                if(caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR))return "cellular";
            }
        } catch(SecurityException ignored){}
        return "unknown";
    }

    private void start(){
        if(closed)return;
        try {
            String profile=DirectStore.load(pair.app,pair.alias);
            String host=pair.uri.getHost();
            preference=LOGIN.equals(request.url().encodedPath()) ?
                    ResumeRoute.login(pair.canResume(),profile!=null,network()) :
                    ResumeRoute.select(pair.canResume(),profile!=null,profile==null?"unknown":network(),
                    LanIdentity.isPrivateHost(host) || host.endsWith(".ts.net"));
            configured=preference!=ResumeRoute.ORIGINAL;
            if(preference==ResumeRoute.WAIT_NETWORK){
                // Preserve the foreground recovery budget while Android switches networks.
                if(!closed)listener.onFailure(this,new java.net.NoRouteToHostException(),null);
                return;
            }
            synchronized(this){
                if(closed)return;
                if(!pair.canResume())throw new SecurityException();
                if(preference==ResumeRoute.DIRECT){
                    direct(profile);
                    return;
                }
                if(configured && reuse(profile))return;
                OkHttpClient original=configured?
                        client.newBuilder().connectTimeout(1300,TimeUnit.MILLISECONDS).build():client;
                socket=original.newWebSocket(request,this);
            }
        } catch(RuntimeException e){listener.onFailure(this,e,null);}
    }

    private boolean reuse(String profile){
        Shared active=current.get();
        if(active==null || !active.matches(pair,profile))return false;
        WebSocket channel=active.channels.open(request,listener);
        if(channel==null)return false;
        shared=active;
        socket=channel;
        return true;
    }

    // Called only on the serialized profile worker, never during an authenticated stream.
    private void direct(String profile){
        if(reuse(profile))return;
        shared=new Shared(pair,profile);
        current.set(shared);
        socket=shared.channels.open(request,listener);
    }

    @Override public void onFailure(WebSocket ws,Throwable error,Response response){
        if(closed)return;
        if(!preference.retryDirect(opened,response!=null,error)){
            listener.onFailure(ws,error,response);
            return;
        }
        profiles.execute(()->{
            try {
                String profile=DirectStore.load(pair.app,pair.alias);
                synchronized(this){
                    if(closed || socket!=ws)return;
                    String transport=network();
                    if(profile!=null && pair.canResume() && ("wifi".equals(transport) || "cellular".equals(transport))){
                        direct(profile);
                        return;
                    }
                }
            } catch(RuntimeException e){listener.onFailure(this,e,null);return;}
            listener.onFailure(ws,error,response);
        });
    }

    boolean configured(){return configured;}
    boolean direct(){return shared!=null;}
    String label(){
        if(shared==null)return configured && !pair.headscale() && LanIdentity.isPrivateHost(pair.uri.getHost())?"LAN":"";
        return switch(shared.route==null?"":shared.route) {
            case "v6" -> "P2P IPv6";
            case "v4" -> "P2P IPv4";
            case "lan" -> "P2P LAN";
            case "tcp-so" -> "P2P TCP";
            default -> "P2P";
        };
    }

    @Override public void onOpen(WebSocket ws,Response response){
        opened=true;
        if(!closed)listener.onOpen(ws,response);
    }
    @Override public void onMessage(WebSocket ws,ByteString data){if(!closed)listener.onMessage(ws,data);}
    @Override public void onMessage(WebSocket ws,String data){if(!closed)listener.onMessage(ws,data);}
    @Override public void onClosing(WebSocket ws,int code,String reason){
        if(!closed)listener.onClosing(ws,code,reason);
    }
    @Override public void onClosed(WebSocket ws,int code,String reason){
        if(!closed)listener.onClosed(ws,code,reason);
    }
    @Override public Request request(){return request;}
    @Override public long queueSize(){WebSocket ws=socket;return ws==null?0:ws.queueSize();}
    @Override public boolean send(ByteString bytes){WebSocket ws=socket;return !closed && ws!=null && ws.send(bytes);}
    @Override public boolean send(String text){WebSocket ws=socket;return !closed && ws!=null && ws.send(text);}
    @Override public synchronized boolean close(int code,String reason){
        if(closed)return false;
        closed=true;
        if(socket==null)return true;
        if(!opened && shared==null){socket.cancel();return true;}
        return socket.close(code,reason);
    }
    @Override public synchronized void cancel(){
        closed=true;
        if(socket!=null)socket.cancel();
    }

    private static final class Shared implements DirectChannels.Pipe,DirectPipe.Handler {
        final DirectChannels channels=new DirectChannels(this);
        final DirectPipe physical;
        final String alias,profile;
        volatile String route;
        Shared(Pairing pair,String profile){
            this.alias=pair.alias;
            this.profile=profile;
            physical=new DirectPipe(pair.app,profile,this);
        }
        boolean matches(Pairing pair,String profile){
            return alias.equals(pair.alias) && this.profile.equals(profile);
        }
        @Override public void run(DirectChannels events) throws Exception {
            try {physical.run();}
            catch(InterruptedException e){throw new IOException("Network changed",e);}
            catch(java.util.concurrent.TimeoutException e){throw new IOException("Direct probe timeout",e);}
            catch(java.util.concurrent.ExecutionException e){
                if(e.getCause() instanceof Exception cause)throw cause;
                throw e;
            }
        }
        @Override public void send(int kind,int stream,byte[] data) throws IOException {
            physical.send(kind,stream,data);
        }
        @Override public void close(){
            current.compareAndSet(this,null);
            physical.close();
        }
        @Override public void opened(DirectPipe pipe,String name){
            route=name;
            channels.opened(name);
        }
        @Override public void packet(int kind,int stream,byte[] data){channels.packet(kind,stream,data);}
    }
}
