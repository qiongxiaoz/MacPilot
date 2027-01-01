package lab.macpilot;

import android.app.Activity;
import android.os.Bundle;
import android.net.*;
import android.graphics.*;
import android.view.*;
import android.widget.*;
import org.json.JSONObject;
import org.webrtc.*;
import java.util.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;


public final class Lab extends Activity {
    private TextView status, details;
    private Viewer viewer;
    private Scan scanner;
    private volatile Pairing pairing;
    private TrustedDevice store;
    private DevicesPage devices;
    private volatile String lastError;
    private String invite="";
    private volatile boolean finished;
    private volatile boolean mediaActive;

    private int tries;

    private String readInvite() throws IOException {
        File f=new File(getDataDir(),"lab-invite");
        try (BufferedReader r=new BufferedReader(new FileReader(f))) {
            String id=r.readLine();
            if (id==null || !id.matches("[0-9a-f]{40}")) throw new IOException();
            return id;
        } finally { f.delete(); }
    }

    private synchronized void ready(String token) throws IOException {
        if(finished && !token.equals("stop")) throw new IOException();
        File f=new File(getDataDir(),"lab-ready");
        try(FileOutputStream out=new FileOutputStream(f)) {
            out.write(token.getBytes(StandardCharsets.US_ASCII));
        }
    }

    void connect() {
        worker=new Thread(()->{
            try {
                for(tries=0; tries<4 && !finished && viewer.requested(); tries++) {
                    if(tries>0) viewer.note("连接中断，正在重新选路 · "+tries+"/3");
                    if (pairing==null) {
                        ready(invite);
                        long end=System.nanoTime()+30_000_000_000L;
                        while(!new File(getDataDir(),"lab-session").exists()) {
                            if(finished || System.nanoTime()>end) throw new IOException();
                            Thread.sleep(100);
                        }
                    } else if (tries>0) {
                        Thread.sleep(1000L*tries);
                    }
                    lastError=null;
                    original=cm.getActiveNetwork();
                    if (finished || !viewer.requested()) break;
                    runTest();
                }
            } catch(Exception ignored) {
                // A stopped foreground activity cannot consent to a new session.
            } finally {
                viewer.stop();
                if(!finished) viewer.disconnected(lastError,pairing!=null && pairing.enrolled());
            }
        },"lab-desktop");
        worker.start();
    }

    void stopViewer() {
        if(viewer!=null && !finished) {
            finished=true;
            viewer.stop();
            if (pairing==null) {
                try { ready("stop"); } catch(IOException ignored) {}
            }
        }
        finish();
    }

    @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] results) {
        super.onRequestPermissionsResult(code,permissions,results);
        if (code==52 && !isFinishing()) {
            if (results.length>0 && results[0]==android.content.pm.PackageManager.PERMISSION_GRANTED)
                scan();
            else Toast.makeText(this,"扫码需要相机权限，图像仅在手机上识别。",Toast.LENGTH_LONG).show();
        }
        if(code==51 && viewer!=null && results.length>0 &&
                results[0]==android.content.pm.PackageManager.PERMISSION_GRANTED) viewer.enableMic();
    }

    @Override protected void onStart() {
        super.onStart();
        if (devices!=null && viewer==null && scanner==null) devices.resume();
    }

    @Override protected void onStop() {
        if (devices!=null) devices.pause();
        if(scanner!=null) { scanner.close(); finish(); }
        if(viewer!=null && !finished) stopViewer();
        super.onStop();
    }

    private Thread worker;
    private ConnectivityManager cm;
    private Network original;
    private volatile String diagnostics = "";

    private TextView label(LinearLayout root, String s, int size, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setLineSpacing(10,1.12f);
        t.setPadding(0,18,0,18);
        root.addView(t);
        return t;
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        cm = getSystemService(ConnectivityManager.class);
        if (getIntent().getBooleanExtra("desktop",false)) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            try {
                invite=readInvite();
                viewer=new Viewer(this);
                return;
            } catch(IOException e) { finish();return; }
        }
        if (!new File(getDataDir(),"lab-session").exists()) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            store=new TrustedDevice(new File(getNoBackupFilesDir(),"trusted-device"),new DeviceKeys());
            devices=new DevicesPage(this,store);
            return;
        }
        benchmarkPage();
        original = cm.getActiveNetwork();
        worker = new Thread(this::runTest, "p2p-lab");
        worker.start();
    }

    void scan() {
        if (isFinishing() || scanner!=null || viewer!=null) return;
        if (checkSelfPermission(android.Manifest.permission.CAMERA)
                !=android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.CAMERA},52);
            return;
        }
        devices.pause();
        scanner=new Scan(this);
    }

    void paired(Pairing pair) {
        if (isFinishing() || viewer!=null) return;
        scanner=null;
        devices.close();
        devices=null;
        pairing=pair;
        viewer=new Viewer(this);
        if (pair.enrolled()) viewer.begin();
        else viewer.note("已读取 Mac 邀请\n\n信令服务\n"+pair.origin+
                "\n\n请确认来自你的 Mac。点「连接 Mac」配对并保存。操控和语音需单独开启。");
    }

    void scanFailed(String hint) {
        scanner=null;
        devices.close();
        devices=new DevicesPage(this,store);
        devices.resume();
        Toast.makeText(this,hint,Toast.LENGTH_LONG).show();
    }

    private void benchmarkPage() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int)(24*getResources().getDisplayMetrics().density);
        root.setPadding(pad,pad*3,pad,pad*2);
        scroll.setBackgroundColor(0xff0c1821);
        scroll.addView(root);
        setContentView(scroll);
        label(root,"MACPILOT    /    P2P LAB    0.7",14,0xff83e8cf);
        status = label(root,"准备测试",27, Color.WHITE);
        details = label(root,"",17,0xffd0e6f2);
        label(root,"测速模式  ·  无 TURN 中继\n不录屏，不使用麦克风",14,0xff88a4b5);
        Button stop = new Button(this);
        stop.setText("结束并退出");
        stop.setOnClickListener(v -> finish());
        root.addView(stop);
    }

    private void show(String s, String d) {
        if(viewer!=null) {viewer.note(s+"\n"+d);return;}
        runOnUiThread(() -> {status.setText(s); details.setText(d);});
    }

    Network activeNetwork() throws java.net.SocketException {
        Network active=cm.getActiveNetwork();
        network(active);
        return active;
    }

    String network() throws java.net.SocketException {
        return network(original);
    }

    private String network(Network active) throws java.net.SocketException {
        if (active==null) throw new java.net.SocketException();
        NetworkCapabilities c=cm.getNetworkCapabilities(active);
        if (c == null || !active.equals(cm.getActiveNetwork()) ||
                !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) ||
                c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) throw new java.net.SocketException();
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return "cellular";
        if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return "wifi";
        throw new java.net.SocketException();
    }

    private static String title(String route) {
        switch (route) {
            case "lan": return "局域网 UDP";
            case "v6": return "IPv6 UDP";
            case "v4": return "IPv4 UDP";
            case "public-tcp": return "公网 TCP · TLS";
            case "tcp-so": return "TCP 同时打开";
            default: return "局域网 TCP · TLS";
        }
    }

    private void serve(Signal config, String name, Path path) throws Exception {
        // Give the paired Mac time to read the signed answer and start connect().
        if (name.equals("tcp-so")) Thread.sleep(110);
        network();
        path.open();
        path.send(network(),false);
        int rate = 0;
        long deadline = System.nanoTime()+110_000_000_000L;
        while (true) {
            if (System.nanoTime()>deadline) throw new TimeoutException();
            Object event = path.inbox.poll(350,TimeUnit.MILLISECONDS);
            if (finished) return;
            if (!(event instanceof String s)) continue;
            if (s.equals("live") && viewer!=null) {
                synchronized(this) {
                    if (mediaActive || finished || !viewer.requested()) throw new IOException();
                    mediaActive=true;

                }
                try { viewer.watch(path,title(name)); }
                catch (Exception e) { if(!finished && viewer.requested()) viewer.note("正在恢复直连"); }
                finally { mediaActive=false; }
                return;
            }
            network();

            if (s.equals("closed")) throw new java.io.IOException();
            if (s.matches("[pq][0-9]+")) path.send(s,true);
            if (s.startsWith("start ")) {
                rate = Integer.parseInt(s.substring(6));
                if (rate<1 || rate>config.mbps) throw new java.io.IOException();
                show(title(name)+" · 下行",diagnostics+"\n当前负载 "+rate+" Mbps");
            }
            if (rate==0) continue;
            if (s.equals("end")) path.send("count "+path.down.get(),false);
            if (s.startsWith("upload")) {
                if (!s.equals("upload")) rate = Integer.parseInt(s.substring(7));
                if (rate<1 || rate>config.mbps) throw new java.io.IOException();
                break;
            }
        }
        show(title(name)+" · 上行",diagnostics+"\n当前负载 "+rate+" Mbps");
        long start=System.nanoTime(), check=start;
        int sent=0;
        byte[] block=new byte[1000];
        while (System.nanoTime()-start < config.seconds*1_000_000_000L) {
            long now = System.nanoTime();
            if (now>=check) { network(); check=now+100_000_000L; }
            int target=(int)((now-start)*rate*125/1_000_000_000L);
            int batch=Math.min(16,target-sent);
            for (int i=0;i<batch && path.upload(block);i++) sent++;
            Thread.sleep(4);
        }
        path.send("sent "+sent,false);
        JSONObject r = new JSONObject((String)path.inbox.poll(6,TimeUnit.SECONDS));
        network();
        path.send("received",false);
        show("直连完成 · "+title(name), diagnostics+
             "\n目标 → 最终    "+r.getInt("target_mbps")+" → "+r.getInt("final_mbps")+" Mbps"+
             "\n\n下行    "+r.getString("down_mbps")+" Mbps"+
             "\n上行    "+r.getString("up_mbps")+" Mbps"+
             "\n往返中位数    "+r.getString("median_ms")+" ms"+
             "\n往返 P95    "+r.getString("p95_ms")+" ms"+
             "\n相邻往返差    "+r.getString("variation_ms")+" ms"+
             "\n下行消息丢失    "+r.getString("down_loss_pct")+"%"+
             "\n上行消息丢失    "+r.getString("up_loss_pct")+"%");
        Thread.sleep(350);
    }

    private void runTest() {
        PeerConnectionFactory factory = null;
        ExecutorService pool = Executors.newFixedThreadPool(6);
        Map<String,Path> paths = new LinkedHashMap<>();
        Path.Tcp so = null;
        String phase=pairing==null ? "USB 信令" : "公网信令";
        try {
            String transport = network();
            Online online = pairing==null ? null : new Online(pairing, original);
            if (online!=null) {
                viewer.note("正在通过 HTTPS 交换直连地址 · 第 "+(tries+1)+" 轮");
            }
            Signal config = new Signal(this,invite,online,transport);
            if (finished) return;
            boolean wifi = network().equals("wifi");
            show("并行探测中", (wifi?"Wi-Fi":"蜂窝网络")+" · 正在检查映射和直连地址");
            Future<String> mapping = pool.submit(() -> Mapping.test(original,config.servers));
            Future<JSONObject> tcpMapping = null;
            if (config.so!=null) {
                so = new Path.Tcp(original,config.so);
                try { tcpMapping = so.mapTcp(pool); }
                catch (java.io.IOException ignored) { /* UDP still eligible. */ }
            }
            phase="WebRTC 初始化";
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(
                getApplicationContext()).createInitializationOptions());
            PeerConnectionFactory.Options opts = new PeerConnectionFactory.Options();
            opts.networkIgnoreMask = PeerConnectionFactory.Options.ADAPTER_TYPE_VPN |
                PeerConnectionFactory.Options.ADAPTER_TYPE_LOOPBACK |
                PeerConnectionFactory.Options.ADAPTER_TYPE_ETHERNET |
                (wifi ? PeerConnectionFactory.Options.ADAPTER_TYPE_CELLULAR :
                        PeerConnectionFactory.Options.ADAPTER_TYPE_WIFI);
            factory = PeerConnectionFactory.builder().setOptions(opts).createPeerConnectionFactory();
            phase="ICE 探测";
            Map<String,Future<String>> tasks = new LinkedHashMap<>();
            for (String name : new String[]{"lan","v6","v4"}) {
                if (!config.offers.has(name) || (name.equals("lan") && !wifi)) continue;
                Path.Rtc rtc = new Path.Rtc(factory,config,name);
                paths.put(name,rtc);
                tasks.put(name,pool.submit(() -> rtc.answer(config.offers.getString(name))));
            }
            JSONObject answers = new JSONObject();
            List<String> labels = new ArrayList<>();
            for (Map.Entry<String,Future<String>> entry : tasks.entrySet()) {
                try {
                    answers.put(entry.getKey(),entry.getValue().get());
                    labels.add(title(entry.getKey()));
                } catch (ExecutionException ignored) { /* Other paths can still work. */ }
            }
            String tcpNote = switch (config.tcpStatus) {
                case "no-public-address" -> "\n公网 TCP 已跳过 · Mac 网卡无公网地址";
                case "bind-failed" -> "\nTCP 已跳过 · Mac 临时监听失败";
                case "no-shared-wifi" -> "\n局域网 TCP 已跳过 · 无共同 Wi-Fi";
                default -> "";
            };
            if (config.tcp!=null) {
                boolean global = config.tcp.optBoolean("public",false);
                if (global || wifi) {
                    String route = global ? "public-tcp" : "tcp";
                    paths.put(route,new Path.Tcp(original,config.tcp));
                    labels.add(title(route));
                }
            }
            String nat=mapping.get(4,TimeUnit.SECONDS);
            Object candidate = "bind-failed";
            if (tcpMapping!=null) {
                try { candidate = tcpMapping.get(6,TimeUnit.SECONDS); }
                catch (TimeoutException e) { candidate = "mapping-timeout"; }
                catch (ExecutionException e) {
                    candidate = e.getCause() instanceof java.net.BindException ? "bind-failed" : "mapping-failed";
                }
            }
            if (candidate instanceof JSONObject) {
                paths.put("tcp-so",so);
                labels.add(title("tcp-so"));
                tcpNote += "\nTCP 映射已交换 · 两端复用本地端口";
            } else if (so!=null) {
                so.close();
                tcpNote += "bind-failed".equals(candidate) ? "\n手机 TCP 端口复用失败" : "\n手机 TCP 映射失败";
            } else if (!"off".equals(config.soStatus)) {
                tcpNote += "\nMac 无可用 TCP 映射";
            }
            if (finished) return;
            phase="发送直连应答";
            config.answer(answers,nat,network(),candidate);
            if (online!=null && !pairing.enrolled()) {
                try {
                    Pairing confirmed=online.enrolledPair();
                    if (!confirmed.enrolled()) throw new SecurityException();
                    store.save(null,confirmed.exportRecord());
                    pairing=confirmed;
                    runOnUiThread(()->Toast.makeText(this,"已配对，下次可直接连接 Mac",Toast.LENGTH_SHORT).show());
                } catch (Exception e) {
                    lastError="手机未能保存配对。请在 Mac 撤销此次授权后重试。";
                    viewer.stop();
                    return;
                }
            }
            diagnostics=(wifi?"Wi-Fi":"蜂窝网络")+" · 无中继\nMac NAT    "+config.macNat+
                "\n手机 NAT    "+Mapping.label(nat)+tcpNote+"\n探测    "+(labels.isEmpty()?"无共同候选":String.join(" / ",labels));
            if (labels.isEmpty()) {
                lastError="没有共同直连路径，请检查网络后重试。";
                show("没有可用直连路径",diagnostics+"\n"+lastError);
                return;
            }
            phase="连通性检查";
            show("正在选择路径",diagnostics);
            CompletionService<Boolean> results = new ExecutorCompletionService<>(pool);
            for (String name : paths.keySet()) {
                if (answers.has(name) || paths.get(name) instanceof Path.Tcp)
                    results.submit(() -> {serve(config,name,paths.get(name)); return true;});
            }
            for (int i=0; i<labels.size(); i++) {
                try { if (results.take().get()) return; }
                catch (ExecutionException ignored) { /* Await the remaining direct paths. */ }
            }
            String stage = paths.containsKey("tcp-so") ? "\nTCP 同时打开停止于"+so.phase+"阶段" : "";
            lastError="所有直连路径均不可用，未使用中继。";
            show("直连未完成",diagnostics+stage+"\n\n"+lastError);
        } catch (Online.Offline e) {
            lastError="Mac 暂时离线或忙碌。请确认已解锁并开启共享。";
            if (tries==0) viewer.stop();
        } catch (java.io.FileNotFoundException e) {
            show("等待 Mac 发起","连接 USB 后，从 Mac 运行测试程序。");
        } catch (SecurityException | java.security.GeneralSecurityException e) {
            lastError=pairing!=null && pairing.enrolled() ? "请检查信令地址和 Mac 上的配对授权" :
                    "信令验证失败，请结束并重新扫描 Mac 配对码";
            show("验证失败",lastError);
            tries=4;
        } catch (java.net.SocketException e) {
            lastError="网络已变化或 VPN 开启 · 请检查网络";
            show("请检查网络","确认手机 VPN 已断开，网络未切换。");
        } catch (Exception e) {
            lastError=phase+"未完成 · "+e.getClass().getSimpleName()+" · 未使用中继";
            show("测试未完成",phase+" · "+e.getClass().getSimpleName()+"\n未使用中继，请从 Mac 重试。");
        } finally {
            pool.shutdownNow();
            if (so!=null && !paths.containsKey("tcp-so")) so.close();
            for (Path path : paths.values()) if (path instanceof Path.Tcp) path.close();
            try { pool.awaitTermination(5,TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            for (Path path : paths.values()) path.close();
            if (factory!=null) factory.dispose();
        }
    }
    @Override protected void onDestroy() {
        if (devices!=null) devices.close();
        if (scanner!=null) scanner.close();
        if (worker!=null && !mediaActive) worker.interrupt();
        super.onDestroy();
    }
}
