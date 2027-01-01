package io.github.kisara115522.diverelay;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.io.IOException;
import okhttp3.*;
import okio.ByteString;

public final class DirectChannelsTest {
    static final class Fake implements DirectChannels.Pipe {
        final CountDownLatch connection;
        Fake(){this(0);}
        Fake(int busy){connection=new CountDownLatch(busy);}
        BlockingQueue<String> writes=new LinkedBlockingQueue<>();
        CountDownLatch stopped=new CountDownLatch(1);
        @Override public void run(DirectChannels channel) throws Exception {
            connection.await();
            channel.opened("v6");
            stopped.await();
        }
        @Override public void send(int kind, int id, byte[] data) throws IOException {
            writes.add((char)kind+""+id+":"+(kind=='C' ? ((data[0]&255)*256+(data[1]&255)) :
                    new String(data,StandardCharsets.UTF_8)));
        }
        @Override public void close() { stopped.countDown(); }
    }
    static Request req(String path){
        return new Request.Builder().url("https://host.invalid"+path).build();
    }
    static final class Reader extends WebSocketListener {
        BlockingQueue<String> events=new LinkedBlockingQueue<>();
        @Override public void onOpen(WebSocket ws,Response r) {
            assert r.code()==101 && r.handshake()==null;
            ws.send("hello");
        }
        @Override public void onMessage(WebSocket ws, String s) {events.add(s);}
        @Override public void onMessage(WebSocket ws, ByteString b) {events.add("bytes"+b.size());}
        @Override public void onClosing(WebSocket ws,int code,String reason){events.add("close"+code);}
        @Override public void onFailure(WebSocket ws,Throwable e,Response r){events.add("failed");}
    }
    private static String next(BlockingQueue<String> items) throws Exception {
        String s=items.poll(2,TimeUnit.SECONDS);
        if(s==null)throw new AssertionError("No event");
        return s;
    }
    public static void main(String[] args) throws Exception {
        Fake pipe=new Fake();
        DirectChannels channels=new DirectChannels(pipe);
        Reader desktop=new Reader(), voice=new Reader();
        WebSocket d=channels.open(req("/stream"),desktop);
        assert next(pipe.writes).equals("O1:/stream");
        assert next(pipe.writes).equals("T1:hello");
        WebSocket v=channels.open(req("/codex-voice"),voice);
        assert next(pipe.writes).equals("O2:/codex-voice");
        assert next(pipe.writes).equals("T2:hello");
        channels.packet('B',2,new byte[3]);
        channels.packet('T',1,"ready".getBytes(StandardCharsets.UTF_8));
        assert next(voice.events).equals("bytes3");
        assert next(desktop.events).equals("ready");
        channels.packet('C',2,new byte[]{3,(byte)240});
        assert next(voice.events).equals("close1008");
        assert !v.send("late") && !d.send(ByteString.of(new byte[131073]));
        assert d.send("pong");
        assert next(pipe.writes).equals("T1:pong");
        assert d.close(1000,null) && !d.send("late");
        assert next(pipe.writes).equals("C1:1000");
        assert pipe.stopped.await(1,TimeUnit.SECONDS);
        assert channels.open(req("/stream"),desktop)==null;
        Fake delayed=new Fake(1);
        DirectChannels waiting=new DirectChannels(delayed);
        WebSocket first=waiting.open(req("/control"),new Reader());
        first.cancel();
        assert delayed.stopped.await(1,TimeUnit.SECONDS);
        delayed.connection.countDown();
        assert delayed.writes.isEmpty();

        Fake slow=new Fake(1);
        DirectChannels mux=new DirectChannels(slow);
        WebSocket initial=mux.open(req("/stream"),new Reader());
        for(int i=2;i<=14;i++) mux.open(req("/files"),new Reader()).cancel();
        Reader files=new Reader(), project=new Reader();
        WebSocket f=mux.open(req("/files"),files);
        WebSocket p=mux.open(req("/codex-project"),project);
        initial.cancel();
        slow.connection.countDown();
        // The Mac rejects stream identifiers which arrive out of order.
        assert next(slow.writes).equals("O15:/files");
        assert next(slow.writes).equals("O16:/codex-project");
        mux.fail(new IOException("link failed"));
        assert next(project.events).equals("failed");
        assert next(files.events).equals("failed");
        assert !p.send("late") && !f.send("late");
        assert slow.stopped.await(1,TimeUnit.SECONDS);
        System.out.println("PASS P2P logical socket isolation, order and release");
    }
}
