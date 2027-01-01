package lab.macpilot;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import org.json.JSONObject;
import org.webrtc.PeerConnectionFactory;
import java.io.IOException;
import java.net.BindException;
import java.net.SocketException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.*;

/** One authenticated, direct-only session. Run on a worker, callbacks run on the same worker. */
public final class DirectPipe implements AutoCloseable {
    public interface Handler {
        void opened(DirectPipe pipe,String route);
        void packet(int kind,int stream,byte[] data);
    }

    private static boolean initialized;
    private final Context app;
    private final String record;
    private final Handler handler;
    private final ConnectivityManager connectivity;
    private final Object sendLock=new Object();
    private final Map<String,Path> paths=new LinkedHashMap<>();
    private final ExecutorService probes=Executors.newFixedThreadPool(6);
    private Network original;
    private PeerConnectionFactory factory;
    private Thread owner;
    private volatile boolean closed;
    private volatile Path selected;
    private volatile long lastPing;

    public DirectPipe(Context context,String record,Handler handler) {
        app=context.getApplicationContext();
        this.record=record;
        this.handler=handler;
        connectivity=app.getSystemService(ConnectivityManager.class);
    }

    private String network() throws SocketException {
        if (closed || original==null || !original.equals(connectivity.getActiveNetwork()))
            throw new SocketException("Network changed");
        NetworkCapabilities caps=connectivity.getNetworkCapabilities(original);
        if (caps==null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) throw new SocketException("No direct network");
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return "cellular";
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "wifi";
        throw new SocketException("No physical Wi-Fi or cellular network");
    }

    private static synchronized void initialize(Context app) {
        if (initialized) return;
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app)
                .createInitializationOptions());
        initialized=true;
    }

    private JSONObject prepareRtc(Signal config) throws Exception {
        JSONObject answers=new JSONObject();
        if (config.offers.length()==0) return answers;
        boolean wifi=network().equals("wifi");
        initialize(app);
        PeerConnectionFactory.Options options=new PeerConnectionFactory.Options();
        options.networkIgnoreMask=PeerConnectionFactory.Options.ADAPTER_TYPE_VPN |
                PeerConnectionFactory.Options.ADAPTER_TYPE_LOOPBACK |
                PeerConnectionFactory.Options.ADAPTER_TYPE_ETHERNET |
                (wifi ? PeerConnectionFactory.Options.ADAPTER_TYPE_CELLULAR :
                        PeerConnectionFactory.Options.ADAPTER_TYPE_WIFI);
        factory=PeerConnectionFactory.builder().setOptions(options).createPeerConnectionFactory();
        Map<String,Future<String>> tasks=new LinkedHashMap<>();
        for (String name:new String[]{"lan","v6","v4"}) {
            if (!config.offers.has(name) || (name.equals("lan") && !wifi)) continue;
            Path.Rtc rtc=new Path.Rtc(factory,config,name);
            rtc.reliableOnly=true;
            paths.put(name,rtc);
            String offer=config.offers.getString(name);
            tasks.put(name,probes.submit(() -> rtc.answer(offer)));
        }
        for (Map.Entry<String,Future<String>> entry:tasks.entrySet()) {
            try {
                answers.put(entry.getKey(),entry.getValue().get());
            } catch (ExecutionException unavailable) {
                paths.remove(entry.getKey()).close();
            }
        }
        return answers;
    }

    private static Object candidate(Future<JSONObject> mapping) throws InterruptedException {
        if (mapping==null) return "bind-failed";
        try {
            return mapping.get(6,TimeUnit.SECONDS);
        } catch (TimeoutException timeout) {
            return "mapping-timeout";
        } catch (ExecutionException failed) {
            return failed.getCause() instanceof BindException ? "bind-failed" : "mapping-failed";
        }
    }

    private void negotiate(ExecutorService signaling) throws Exception {
        Online online=new Online(Pairing.restore(record),original);
        Signal config=signaling.submit(() -> new Signal(app,"",online,network())).get();
        network();
        Future<String> mapping=probes.submit(() -> Mapping.test(original,config.servers));
        Future<JSONObject> tcpMapping=null;
        if (config.so!=null) {
            Path.Tcp tcp=new Path.Tcp(original,config.so);
            tcp.reliableOnly=true;
            paths.put("tcp-so",tcp);
            try { tcpMapping=tcp.mapTcp(probes); }
            catch (IOException unavailable) { /* Keep UDP candidates eligible. */ }
        }
        JSONObject answers=prepareRtc(config);
        Object candidate=candidate(tcpMapping);
        if (config.so!=null && !(candidate instanceof JSONObject)) paths.remove("tcp-so").close();
        String nat=mapping.get(4,TimeUnit.SECONDS);
        signaling.submit(() -> {
            config.answer(answers,nat,network(),candidate);
            return null;
        }).get();
    }

    private String probe(String route,Path path) throws Exception {
        if ("tcp-so".equals(route)) Thread.sleep(110);
        network();
        path.open();
        path.send(network(),false);
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(25);
        while (!closed && System.nanoTime()<until) {
            Object event=path.inbox.poll(250,TimeUnit.MILLISECONDS);
            if (event==null) continue;
            if ("macpilot/1".equals(event)) {
                path.streaming=true;
                return route;
            }
            if (event instanceof String probe && probe.matches("q[0-9]+")) path.send(probe,true);
            else throw new IOException("Direct probe closed");
        }
        throw new TimeoutException();
    }

    private String select() throws Exception {
        CompletionService<String> results=new ExecutorCompletionService<>(probes);
        paths.forEach((route,path) -> results.submit(() -> {
            try {
                return probe(route,path);
            } catch (Exception failed) {
                // This worker is the last user of an unsuccessful or cancelled probe.
                path.close();
                throw failed;
            }
        }));
        for (int i=0;i<paths.size();i++) {
            try { return results.take().get(); }
            catch (ExecutionException unavailable) { /* Let the other direct paths finish. */ }
        }
        throw new IOException("No direct route");
    }

    private void read(String route) throws Exception {
        network();
        Path path=paths.get(route);
        lastPing=System.nanoTime();
        selected=path;
        path.send("macpilot-ready/1",false);
        handler.opened(this,route);
        DirectFrames frames=new DirectFrames();
        while (!closed) {
            Object event=path.inbox.take();
            // A late probe on the unordered channel may cross the reliable selection message.
            if (event instanceof String probe && probe.matches("q[0-9]+")) continue;
            if (!(event instanceof byte[] bytes)) throw new IOException("Direct channel closed");
            DirectFrames.Message message=frames.read(bytes);
            if (message==null) continue;
            if (message.kind=='P') {
                lastPing=System.nanoTime();
                DirectFrames.write('Q',0,message.data,this::write);
            } else {
                handler.packet(message.kind,message.stream,message.data);
            }
        }
    }

    private void watch() {
        try {
            network();
            if (selected==null || System.nanoTime()-lastPing<TimeUnit.SECONDS.toNanos(4)) return;
        } catch (IOException | RuntimeException unavailable) { /* Stop on loss of the physical route. */ }
        close();
        if (selected instanceof Path.Tcp tcp) tcp.close(); // wake a blocked TLS writer
    }

    public void run() throws Exception {
        synchronized (this) {
            if (closed || owner!=null) throw new IOException("Direct session closed");
            owner=Thread.currentThread();
        }
        ScheduledExecutorService monitor=Executors.newSingleThreadScheduledExecutor();
        // HTTPS may still be finishing a timed read after a LAN connection wins.
        ExecutorService signaling=Executors.newSingleThreadExecutor();
        try {
            original=connectivity.getActiveNetwork();
            network();
            monitor.scheduleWithFixedDelay(this::watch,250,250,TimeUnit.MILLISECONDS);
            negotiate(signaling);
            signaling.shutdown();
            String route=select();
            probes.shutdownNow();
            Path tcp=paths.get("tcp-so");
            if (tcp!=null && tcp!=paths.get(route)) tcp.close();
            read(route);
        } finally {
            synchronized (this) {
                closed=true;
                owner=null;
            }
            monitor.shutdownNow();
            signaling.shutdownNow();
            probes.shutdownNow();
            Path tcp=paths.get("tcp-so");
            if (tcp!=null) tcp.close();
            // Only release native channels once no worker can be in answer() or open().
            boolean interrupted=Thread.interrupted();
            while (!probes.isTerminated()) {
                try { probes.awaitTermination(1,TimeUnit.SECONDS); }
                catch (InterruptedException ignored) { interrupted=true; }
            }
            for (Path path:paths.values()) path.close();
            if (factory!=null) factory.dispose();
            selected=null;
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** Called only by a background sender. Never skip a fragment of an ordered message. */
    public void send(int kind,int stream,byte[] data) throws IOException {
        synchronized (sendLock) {
            try { DirectFrames.write(kind,stream,data,this::write); }
            catch (IOException failed) {
                close();
                throw failed;
            }
        }
    }

    private void write(byte[] frame) throws IOException {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        while (!closed && System.nanoTime()<until) {
            Path path=selected;
            if (path==null) break;
            if (path.reliable(frame)) return;
            try { Thread.sleep(4); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IOException(interrupted);
            }
        }
        throw new IOException("Direct channel unavailable");
    }

    /** Safe on the UI thread. The worker owns all network and native cleanup. */
    @Override public synchronized void close() {
        if (closed) return;
        closed=true;
        if (owner!=null && owner!=Thread.currentThread()) owner.interrupt();
    }
}
