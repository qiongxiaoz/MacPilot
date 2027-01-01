package lab.macpilot;

import android.content.Context;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class Signal {
    private final byte[] key = new byte[32];
    private final File dir;
    private final Online online;
    final JSONObject offers, tcp, so;
    final String soStatus;
    final List<String> servers = new ArrayList<>();
    final String macNat, tcpStatus;
    final int seconds, mbps;


    private static JSONObject fromUsb(Context context) throws Exception {
        File f = new File(context.getDataDir(), "lab-session");
        JSONObject input;
        try (BufferedReader reader = new BufferedReader(new FileReader(f))) {
            input = new JSONObject(reader.readLine());
        } finally {
            f.delete();
        }
        return input;
    }

    Signal(Context context, String invite, Online online, String transport) throws Exception {
        this.online = online;
        dir = context.getDataDir();
        JSONObject input = online==null ? fromUsb(context) : online.request(transport);
        String payload = input.getString("payload");
        String hex = input.getString("key");
        if (!hex.matches("[a-f0-9]{64}")) throw new IOException();
        for (int i=0; i<32; i++) key[i] = (byte) Integer.parseInt(hex.substring(i*2,i*2+2),16);
        if (!MessageDigest.isEqual(proof("batch:"+payload).getBytes(StandardCharsets.US_ASCII),
                input.getString("proof").getBytes(StandardCharsets.US_ASCII))) throw new IOException();
        input = new JSONObject(payload);
        if (!(online==null ? invite : online.id).equals(input.optString("live",""))) throw new IOException();
        seconds = input.getInt("seconds");
        mbps = input.getInt("mbps");
        if (seconds < 1 || seconds > 15 || mbps < 1 || mbps > 16) throw new IOException();
        org.json.JSONArray urls = input.getJSONArray("servers");
        if (urls.length()>4) throw new IOException();
        for (int i=0;i<urls.length();i++) {
            String uri=urls.getString(i);
            if (!uri.matches("stun:[a-zA-Z0-9.-]+:[0-9]{1,5}")) throw new IOException();
            servers.add(uri);
        }
        offers = input.getJSONObject("offers");
        tcp = input.optJSONObject("tcp");
        tcpStatus = input.optString("tcpStatus","off");
        so = input.optJSONObject("so");
        soStatus = input.optString("soStatus","off");
        if (so!=null && (!so.getBoolean("public") || !"mapped".equals(soStatus))) throw new IOException();
        if (online!=null && tcp!=null) throw new IOException();
        for (Iterator<String> it=offers.keys(); it.hasNext();) {
            String route = it.next();
            if (!route.matches("lan|v4|v6") || (route.equals("lan") && !transport.equals("wifi")))
                throw new IOException();
            String sdp = offers.getString(route);
            if (sdp.length()>8192 || !sdp.equals(compact(sdp,route).replace(
                    "a=setup:active","a=setup:actpass"))) throw new IOException();
        }
        org.json.JSONArray mapping = input.getJSONArray("mapping");
        macNat = Mapping.label(mapping.optString(0,servers.isEmpty()?"disabled":"insufficient"));
    }

    private String proof(String payload) throws Exception {
        Mac hmac = Mac.getInstance("HmacSHA256");
        hmac.init(new SecretKeySpec(key,"HmacSHA256"));
        StringBuilder hex = new StringBuilder();
        for (byte b : hmac.doFinal(payload.getBytes(StandardCharsets.UTF_8)))
            hex.append(String.format(Locale.ROOT,"%02x",b & 255));
        return hex.toString();
    }

    void answer(JSONObject answers, String nat, String network, Object candidate) throws Exception {
        JSONObject reply = new JSONObject().put("answers",answers).put("nat",nat).put("network",network);
        if (so!=null) reply.put("so",candidate);
        String payload = reply.toString();
        JSONObject response = new JSONObject().put("payload",payload).put("proof",proof("reply:"+payload));
        if (online!=null) {
            try { online.answer(response); }
            finally { Arrays.fill(key,(byte)0); }
            return;
        }
        File temp = new File(dir,"lab-writing");
        try (FileOutputStream out = new FileOutputStream(temp)) {
            out.write(response.toString().getBytes(StandardCharsets.UTF_8));
        } finally { Arrays.fill(key,(byte)0); }
        if (!temp.renameTo(new File(dir,"lab-answer"))) throw new IOException();
    }

    // Keep only fields needed by this one negotiated SCTP transport.
    static String compact(String raw, String route) throws Exception {
        String[] lines = raw.split("\r?\n");
        List<String> output = new ArrayList<>(Arrays.asList(
            "v=0","o=- 1 1 IN IP4 0.0.0.0","s=-","t=0 0","a=group:BUNDLE 0",
            "m=application 9 UDP/DTLS/SCTP webrtc-datachannel","c=IN IP4 0.0.0.0",
            "a=mid:0","a=sctp-port:5000","a=max-message-size:65536","a=setup:active"));
        for (String prefix : new String[]{"a=ice-ufrag:","a=ice-pwd:","a=fingerprint:sha-256 "}) {
            output.add(Arrays.stream(lines).filter(l -> l.startsWith(prefix)).findFirst().get());
        }
        Set<String> seen = new HashSet<>();
        for (String line : lines) {
            if (!line.startsWith("a=candidate:")) continue;
            String[] parts = line.split(" ");
            if (parts[7].equals("relay")) throw new IOException();
            if (!parts[2].equalsIgnoreCase("udp") || !parts[4].matches("[a-fA-F0-9:.]+")) continue;
            InetAddress ip = InetAddress.getByName(parts[4]);
            if (ip.isLoopbackAddress() || ip.isLinkLocalAddress() || ip.isAnyLocalAddress()
                    || ip.isMulticastAddress() || parts[4].startsWith("fd7a:115c:a1e0:")) continue;
            byte[] addr = ip.getAddress();
            if (addr.length == 4 && addr[0] == 100 && (addr[1] & 192) == 64) continue;
            if (addr.length == 16 && (addr[0] & 0xe0)!=0x20) continue;
            String lane = addr.length==16?"v6":ip.isSiteLocalAddress()?"lan":"v4";
            if (!route.equals(lane) || !seen.add(parts[4]+"@"+parts[5])) continue;
            parts[2] = "udp";
            output.add(String.join(" ",Arrays.copyOf(parts,8)));
        }
        if (output.size() == 14) throw new NoRouteToHostException();
        output.add("a=end-of-candidates");
        return String.join("\r\n",output)+"\r\n";
    }
}
