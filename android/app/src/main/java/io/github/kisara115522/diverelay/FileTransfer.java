package io.github.kisara115522.diverelay;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;
import org.json.JSONArray;
import org.json.JSONObject;

/** One operation, one authenticated connection. File I/O runs on OkHttp's reader thread.
 * The receiver must acknowledge each chunk before the next one can be queued. */
final class FileTransfer extends WebSocketListener {
    static final long LIMIT = 50L * 1024 * 1024;
    private static final int CHUNK = 64 * 1024;
    private final FileShareActivity app;
    private final Pairing pairing;
    private final JSONObject request;
    private final Uri uri;
    private final String operation;
    private volatile WebSocket socket;
    private volatile boolean closed;
    private InputStream input;
    private OutputStream output;
    private long bytes, length = -1;
    private boolean challenged, ready, sentEnd;
    private int stage;

    FileTransfer(FileShareActivity app, String op, List<String> path, int offset, String name, Uri uri)
            throws Exception {
        this.app = app;
        this.uri = uri;
        operation = op;
        request = new JSONObject().put("op", op).put("path", new JSONArray(path))
                .put("offset", offset).put("name", name);
        pairing = new Pairing(app, null);
    }

    void start() {
        OkHttpClient client = pairing.pin.isEmpty() ? Link.HTTP :
                LanIdentity.client(Link.HTTP,pairing.uri,pairing.pin);
        Request req = new Request.Builder().url(pairing.origin+"/files")
                .header("Origin",pairing.origin).build();
        socket = client.newWebSocket(req,this);
    }

    private static void closeStream(Closeable stream) {
        if (stream != null) try { stream.close(); } catch (IOException ignored) {}
    }

    void cancel() {
        closed = true;
        if (socket != null) socket.cancel();
        pairing.close();
        closeStream(input);
        closeStream(output);
    }

    private void failure(String code) {
        if (closed) return;
        cancel();
        app.failed(this, code);
    }

    private void send(WebSocket ws, String text) throws IOException {
        if (!ws.send(text)) throw new IOException();
    }

    @Override public void onOpen(WebSocket ws, Response response) {
        try { if (!closed) send(ws,pairing.hello()); }
        catch (Exception ex) { failure("pair"); }
    }

    private void uploadMeta(ContentResolver resolver) throws Exception {
        String name = null;
        try (Cursor c = resolver.query(uri,new String[]{OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE},
                null,null,null)) {
            if (c != null && c.moveToFirst()) {
                int n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int size = c.getColumnIndex(OpenableColumns.SIZE);
                if (n >= 0) name = c.getString(n);
                if (size >= 0 && !c.isNull(size)) length = c.getLong(size);
            }
        }
        if (name == null || name.isEmpty()) name = "Android-" + System.currentTimeMillis();
        request.put("name",name).put("size",length);
    }

    private void uploadBlock(WebSocket ws, JSONObject message) throws Exception {
        if (message.getLong("ack") != bytes || sentEnd) throw new IOException();
        if (input == null) input = app.getContentResolver().openInputStream(uri);
        if (input == null) throw new IOException();
        byte[] block = new byte[CHUNK];
        int n = input.read(block);
        if (n == -1) {
            input.close();
            input = null;
            sentEnd = true;
            send(ws,new JSONObject().put("finish",bytes).toString());
        } else if (bytes+n > LIMIT) {
            failure("size");
        } else {
            if (n <= 0 || !ws.send(ByteString.of(block,0,n))) throw new IOException();
            bytes += n;
            app.progress(this,bytes,length);
        }
    }

    @Override public void onMessage(WebSocket ws, String text) {
        if (closed) return;
        try {
            JSONObject message = new JSONObject(text);
            String type = message.getString("type");
            if (type.equals("error")) { failure(message.optString("error")); return; }
            if (!challenged && type.equals("challenge")) {
                challenged = true;
                send(ws,pairing.sign(message.getString("nonce")));
                return;
            }
            if (!ready && challenged && type.equals("ready")) {
                ready = true;
                if (operation.equals("put")) {
                    uploadMeta(app.getContentResolver());
                    if (length > LIMIT) { failure("size"); return; }
                }
                send(ws,request.toString());
                return;
            }
            if (!ready) throw new IOException();
            if (type.equals("put") && operation.equals("put")) {
                uploadBlock(ws,message);
                return;
            }
            if (type.equals("get") && operation.equals("get") && stage == 0) {
                stage = 1;
                length = message.getLong("size");
                if (length < 0 || length > LIMIT) { failure("size"); return; }
                output = app.getContentResolver().openOutputStream(uri, "w");
                if (output == null) throw new IOException();
                return;
            }
            if (type.equals("done") && !operation.equals("list")) {
                if (message.getLong("size") != bytes) throw new IOException();
                if (operation.equals("put") && !sentEnd) throw new IOException();
                if (operation.equals("get")) {
                    if (output == null || bytes != length) throw new IOException();
                    output.close();
                    output = null;
                }
            } else if (!type.equals("list") || !operation.equals("list") || message.optJSONArray("entries") == null) {
                throw new IOException();
            }
            closed = true;
            ws.close(1000,null);
            pairing.close();
            app.complete(this, message);
        } catch (Exception ex) {
            failure("io");
        } finally {
            if (closed) { closeStream(input); closeStream(output); }
        }
    }

    @Override public void onMessage(WebSocket ws, ByteString block) {
        if (closed) return;
        try {
            if (output == null || block.size() < 1 || block.size() > CHUNK || bytes+block.size() > length)
                throw new IOException();
            output.write(block.toByteArray());
            bytes += block.size();
            send(ws,new JSONObject().put("ack",bytes).toString());
            app.progress(this,bytes,length);
        } catch (Exception ex) { failure("io"); }
    }

    @Override public void onClosing(WebSocket ws,int code,String reason) {
        failure(code == 1008 ? "pair" : "network");
    }
    @Override public void onFailure(WebSocket ws,Throwable t,Response r) { failure("network"); }
}
