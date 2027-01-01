package lab.macpilot;

import android.net.Network;
import java.io.IOException;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

// Diagnostic socket on the active network, separate from WebRTC's internal ports.
// Compare only source-checked, transaction-matched IPv4 Binding responses.
final class Mapping {

    static String test(Network network, List<String> servers) {
        if (servers.isEmpty()) return "disabled";
        Set<InetSocketAddress> targets = ConcurrentHashMap.newKeySet();
        ExecutorService dns = Executors.newFixedThreadPool(servers.size());
        try (DatagramSocket socket = new DatagramSocket(null)) {
            network.bindSocket(socket);
            socket.bind(new InetSocketAddress("0.0.0.0",0));
            for (String server : servers) dns.submit(() -> {
                String[] uri = server.split(":");
                try {
                    for (InetAddress ip : network.getAllByName(uri[1])) {
                        if (ip instanceof Inet4Address) {
                            targets.add(new InetSocketAddress(ip,Integer.parseInt(uri[2])));
                            break;
                        }
                    }
                } catch (IOException ignored) {}
            });
            dns.shutdown();
            dns.awaitTermination(1500,TimeUnit.MILLISECONDS);
            Map<InetSocketAddress,byte[]> pending = new HashMap<>();
            for (InetSocketAddress target : targets) pending.put(target,StunBinding.request());
            List<Long> mapped = new ArrayList<>();
            socket.setSoTimeout(100);
            for (int i=0;i<3 && !pending.isEmpty();i++) {
                for (Map.Entry<InetSocketAddress,byte[]> entry : pending.entrySet()) {
                    byte[] buf = entry.getValue();
                    try { socket.send(new DatagramPacket(buf,buf.length,entry.getKey())); }
                    catch (IOException ignored) {}
                }
                long end = System.nanoTime()+500_000_000L;
                while (!pending.isEmpty() && System.nanoTime()<end) {
                    DatagramPacket p = new DatagramPacket(new byte[1024],1024);
                    try { socket.receive(p); } catch (SocketTimeoutException e) { continue; }
                    byte[] req = pending.get(p.getSocketAddress());
                    if (req == null) continue;
                    Long mapping = StunBinding.decode(req,p.getData(),p.getLength());
                    if (mapping != null) {
                        mapped.add(mapping);
                        pending.remove(p.getSocketAddress());
                    }
                }
            }
            if (mapped.size()<2) return mapped.isEmpty()?"no-response":"insufficient";
            return Collections.frequency(mapped,mapped.get(0)) == mapped.size() ? "same":"changed";
        } catch (Exception e) { return "insufficient"; }
        finally { dns.shutdownNow(); }
    }

    static String label(String value) {
        switch(value) {
            case "same": return "映射相同";
            case "changed": return "映射变化";
            case "no-response": return "无应答";
            case "disabled": return "未探测";
            default: return "样本不足";
        }
    }
}
