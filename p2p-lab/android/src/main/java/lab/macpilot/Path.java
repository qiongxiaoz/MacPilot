package lab.macpilot;

import android.net.InetAddresses;
import android.net.Network;
import org.json.JSONObject;
import org.webrtc.*;
import java.io.*;
import java.net.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.*;

abstract class Path implements AutoCloseable {
    final AtomicInteger down = new AtomicInteger();
    volatile boolean streaming;
    // The production multiplexer requires ordered, lossless binary frames.
    // The separate Lab's audio and benchmark traffic retain their original policy.
    volatile boolean reliableOnly;
    private volatile boolean failed;

    abstract boolean reliable(byte[] packet) throws IOException;

    final void failInbox() {
        failed=true;
        inbox.clear();
        inbox.offer("closed");
    }

    final void receive(Object message) {
        if (!failed && !inbox.offer(message) && reliableOnly) failInbox();
    }
    abstract void audio(byte[] packet) throws IOException;
    final BlockingQueue<Object> inbox = new ArrayBlockingQueue<>(256);

    abstract void open() throws Exception;
    abstract void send(String message, boolean probe) throws Exception;
    abstract boolean upload(byte[] bytes) throws Exception;
    public abstract void close();

    static final class Rtc extends Path {
        private final Negotiation agent = new Negotiation();
        private final PeerConnection pc;
        private final DataChannel control, probe;
        private boolean disposed;
        final String name;

        Rtc(PeerConnectionFactory factory, Signal config, String name) {
            this.name = name;
            java.util.List<PeerConnection.IceServer> servers = new java.util.ArrayList<>();
            if ("v4".equals(name)) for (String url : config.servers)
                servers.add(PeerConnection.IceServer.builder(url).createIceServer());
            PeerConnection.RTCConfiguration rtc = new PeerConnection.RTCConfiguration(servers);
            rtc.enableIceGatheringOnAnyAddressPorts = true;
            rtc.tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED;
            pc = factory.createPeerConnection(rtc,agent);
            if (pc==null) throw new IllegalStateException();
            control = channel(0);
            probe = channel(2);
        }

        private DataChannel channel(int id) {
            DataChannel.Init init = new DataChannel.Init();
            init.id=id;
            init.negotiated=true;
            if (id==2) {init.maxRetransmits=0; init.ordered=false;}
            DataChannel dc = pc.createDataChannel(id==0?"control":"probe",init);
            dc.registerObserver(new DataChannel.Observer() {
                public void onBufferedAmountChange(long amount) {}
                public void onStateChange() {}
                public void onMessage(DataChannel.Buffer b) {
                    if (reliableOnly && (b.binary
                            ? !streaming || id!=0 || b.data.remaining()>12288
                            : b.data.remaining()>1024)) {
                        failInbox();
                        return;
                    }
                    if (streaming && b.binary && b.data.remaining()<=12288) {
                        byte[] packet=new byte[b.data.remaining()];
                        b.data.get(packet);
                        receive(packet);
                    } else if (id==2 && b.binary && b.data.remaining()==1000) down.incrementAndGet();
                    if (!b.binary && b.data.remaining()<=1024)
                        receive(StandardCharsets.UTF_8.decode(b.data).toString());
                }
            });
            return dc;
        }

        String answer(String offer) throws Exception { return agent.answer(pc,offer,name); }

        void open() throws Exception {
            long end = System.nanoTime()+15_000_000_000L;
            while (control.state()!=DataChannel.State.OPEN || probe.state()!=DataChannel.State.OPEN) {
                if (System.nanoTime()>end || pc.iceConnectionState()==PeerConnection.IceConnectionState.FAILED)
                    throw new TimeoutException();
                Thread.sleep(25);
            }
        }

        void send(String message, boolean test) throws IOException {
            DataChannel dc = test?probe:control;
            if (!dc.send(new DataChannel.Buffer(StandardCharsets.UTF_8.encode(message),false)))
                throw new IOException();
        }

        void audio(byte[] packet) {
            if (probe.bufferedAmount()<4096) probe.send(new DataChannel.Buffer(ByteBuffer.wrap(packet),true));
        }

        boolean upload(byte[] block) {
            return probe.bufferedAmount() < 64000 && probe.send(new DataChannel.Buffer(ByteBuffer.wrap(block),true));
        }

        synchronized boolean reliable(byte[] packet) throws IOException {
            if (disposed || control.state()!=DataChannel.State.OPEN) throw new IOException();
            if (control.bufferedAmount()>256*1024) return false;
            if (!control.send(new DataChannel.Buffer(ByteBuffer.wrap(packet),true))) throw new IOException();
            return true;
        }
        public synchronized void close() {
            if (disposed) return;
            disposed=true;
            probe.dispose();
            control.dispose();
            pc.dispose();
        }
    }

    static final class Tcp extends Path {
        private final Network network;
        private final JSONObject settings;
        private volatile SSLSocket socket;
        private TcpOpen simultaneous;
        volatile String phase = "映射";
        private DataOutputStream out;
        private Thread reader;

        Tcp(Network network, JSONObject settings) { this.network=network; this.settings=settings; }

        Future<JSONObject> mapTcp(ExecutorService pool) throws IOException {
            simultaneous = new TcpOpen(network.getSocketFactory());
            return pool.submit(() -> {
                for (InetAddress address : network.getAllByName(TcpOpen.SERVER)) {
                    if (address instanceof Inet4Address && TcpTarget.allowed(address,true)) {
                        InetSocketAddress mapped = simultaneous.discover(new InetSocketAddress(address,3478));
                        return new JSONObject().put("host",mapped.getAddress().getHostAddress())
                                .put("port",mapped.getPort());
                    }
                }
                throw new UnknownHostException();
            });
        }

        void open() throws Exception {
            String literal = settings.getString("host");
            if (literal.contains("%")) throw new IOException();
            InetAddress host = InetAddresses.parseNumericAddress(literal);
            if (simultaneous!=null && !(host instanceof Inet4Address)) throw new IOException();
            if (!TcpTarget.allowed(host,settings.optBoolean("public",false))) throw new IOException();
            int port = settings.getInt("port");
            if (port < 1024 || port > 65535) throw new IOException();
            KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
            trust.load(null,null);
            byte[] cert = settings.getString("cert").getBytes(StandardCharsets.US_ASCII);
            trust.setCertificateEntry("lab",CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(cert)));
            TrustManagerFactory managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            managers.init(trust);
            SSLContext context = SSLContext.getInstance("TLSv1.3");
            context.init(null, managers.getTrustManagers(), null);
            Socket raw = simultaneous==null ? network.getSocketFactory().createSocket() : simultaneous.outgoing();
            try {
                phase = "连接";
                raw.connect(new InetSocketAddress(host,port),simultaneous==null ? 4000 : 6000);
                raw.setTcpNoDelay(true);
                phase = "TLS 握手";
                socket = (SSLSocket)context.getSocketFactory().createSocket(raw,"lab.invalid",raw.getPort(),true);
                socket.setSoTimeout(2500);
                socket.setEnabledProtocols(new String[]{"TLSv1.3"});
                SSLParameters params = socket.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                socket.setSSLParameters(params);
                socket.startHandshake();
            } catch (Exception e) { raw.close(); throw e; }
            phase = "回声和传输";
            socket.setSoTimeout(60000);
            out = new DataOutputStream(socket.getOutputStream());
            out.writeBytes(settings.getString("token")+"\n");
            reader = new Thread(this::read,"lab-tls-receiver");
            reader.start();
        }

        private void read() {
            try (DataInputStream input = new DataInputStream(new BufferedInputStream(socket.getInputStream()))) {
                byte[] block = new byte[1000];
                while (true) {
                    int kind = input.read();
                    if (kind=='B' && !reliableOnly) {input.readFully(block); down.incrementAndGet(); continue;}
                    if (kind=='M') {
                        int n=input.readUnsignedShort();
                        if (!streaming || n==0 || n>12288) return;
                        byte[] packet = new byte[n];
                        input.readFully(packet);
                        receive(packet);
                        continue;
                    }
                    if (kind!='P' && kind!='C') return;
                    StringBuilder line = new StringBuilder();
                    int b;
                    while ((b=input.readUnsignedByte())!='\n') {
                        if (line.length()>=1024) return;
                        line.append((char)b);
                    }
                    receive(line.toString());
                }
            } catch (IOException ignored) {
            } finally { receive("closed"); }
        }

        boolean reliable(byte[] packet) throws IOException {
            audio(packet);
            return true;
        }

        synchronized void audio(byte[] packet) throws IOException {
            out.writeByte('M');
            out.writeShort(packet.length);
            out.write(packet);
        }

        synchronized void send(String message, boolean test) throws IOException {
            out.writeBytes((test?"P":"C")+message+"\n");
        }
        boolean upload(byte[] block) throws IOException {
            out.writeByte('B');
            out.write(block);
            return true;
        }
        public void close() {
            try { if (socket!=null) socket.close(); } catch (IOException ignored) {}
            if (simultaneous!=null) simultaneous.close();
        }
    }
}
