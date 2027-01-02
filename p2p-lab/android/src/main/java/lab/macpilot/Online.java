package lab.macpilot;

import android.net.Network;
import android.os.SystemClock;
import java.io.*;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONObject;

/** One round only. No sockets to the signaling service during streaming. */
final class Online {
    private final Pairing pair;
    private final Network network;
    static final class Offline extends IOException {}

    private Pairing verified;
    String id = "";

    Online(Pairing pair, Network network) {
        this.pair = pair;
        this.network = network;
    }

    static boolean available(Pairing pair, Network network) throws Exception {
        Online check = new Online(pair,network);
        JSONObject msg = check.post("discover",null,SystemClock.elapsedRealtime()+8500);
        return msg!=null && pair.available(msg.getString("id"),msg.getString("box"));
    }

    Pairing enrolledPair() {
        if (verified==null) throw new IllegalStateException();
        return verified;
    }

    JSONObject request(String transport) throws Exception {
        long deadline = SystemClock.elapsedRealtime()+6500;
        JSONObject presence;
        do {
            presence = post("discover",null,deadline);
            if (presence!=null) break;
            Thread.sleep(700);
        } while (SystemClock.elapsedRealtime()<deadline);
        if (presence==null) throw new Offline();
        deadline = SystemClock.elapsedRealtime()+32000;
        id = presence.getString("id");
        Pairing.Join join = pair.join(id,presence.getString("box"),transport);
        post("join",join.box,deadline);
        JSONObject offer = post("wait/offer",null,deadline);
        JSONObject payload = new JSONObject(join.device.open(id,"offer",offer.getString("box")));
        verified = join.device;
        return payload;
    }

    void answer(JSONObject response) throws Exception {
        post("answer",enrolledPair().seal(id,"answer",response.toString()),
                SystemClock.elapsedRealtime()+15000);
    }

    private JSONObject post(String op, String box, long deadline) throws Exception {
        URL target = new URL(pair.origin+"/v2/"+op);
        JSONObject msg = new JSONObject().put("id",id);
        if (box!=null) msg.put("box",box);
        byte[] data = msg.toString().getBytes(StandardCharsets.UTF_8);
        while (SystemClock.elapsedRealtime()<deadline) {
            if (Thread.interrupted()) throw new InterruptedException();
            HttpsURLConnection conn = (HttpsURLConnection)network.openConnection(target);
            try {
                conn.setInstanceFollowRedirects(false);
                conn.setUseCaches(false);
                conn.setConnectTimeout(5500);
                conn.setReadTimeout(12500);
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type","application/json");
                conn.setRequestProperty("Authorization",pair.authorization(op,id,box));
                conn.setRequestProperty("Accept-Encoding","identity");
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(data.length);
                try (OutputStream out = conn.getOutputStream()) { out.write(data); }
                int status = conn.getResponseCode();
                if (status==204 && (box!=null || op.equals("discover"))) return null;
                // A retired or claimed round needs fresh discovery, not a retry of this envelope.
                if (status==409) throw new Offline();
                if (status==200 && box==null) {
                    try (InputStream in = conn.getInputStream()) {
                        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                        byte[] buffer = new byte[4096];
                        int n;
                        while ((n=in.read(buffer))!=-1) {
                            if (bytes.size()+n>102400) throw new SecurityException();
                            bytes.write(buffer,0,n);
                        }
                        JSONObject reply = new JSONObject(bytes.toString("UTF-8"));
                        String rid = reply.getString("id");
                        if (!rid.matches("[a-f0-9]{40}") || reply.length()!=2 ||
                                (!op.equals("discover") && !id.equals(rid)))
                            throw new SecurityException();
                        return reply;
                    }
                }
                if (status!=204 && status!=429 && status<500)
                    throw new SecurityException();
            } catch (Offline | javax.net.ssl.SSLException | java.net.ProtocolException error) {
                throw error;
            } catch (IOException transientFailure) {
                // Retry this exact envelope if the response was lost.
            } finally {
                conn.disconnect();
            }
            Thread.sleep(500);
        }
        throw new java.net.SocketTimeoutException();
    }
}
