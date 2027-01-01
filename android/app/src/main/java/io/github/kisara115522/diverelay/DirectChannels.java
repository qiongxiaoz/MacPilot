package io.github.kisara115522.diverelay;

import java.io.IOException;
import java.net.ProtocolException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.*;
import okhttp3.*;
import okio.ByteString;

/** OkHttp-compatible logical connections on one authenticated, ordered direct pipe. */
final class DirectChannels {
    interface Pipe {
        void run(DirectChannels events) throws Exception;
        void send(int kind,int stream,byte[] data) throws IOException;
        void close();
    }

    private final Pipe pipe;
    private final Map<Integer,Channel> streams=new LinkedHashMap<>();
    private final ThreadPoolExecutor writer=worker("DirectWriter");
    private int sequence;
    private String route;
    private boolean stopped;

    private static ThreadPoolExecutor worker(String name) {
        return new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(128),r->{
            Thread t=new Thread(r,name);
            t.setDaemon(true);
            return t;
        });
    }

    DirectChannels(Pipe pipe) { this.pipe=pipe; }

    /** Null means the last stream has already retired this pipe. */
    synchronized WebSocket open(Request request, WebSocketListener listener) {
        if(stopped)return null;
        if(streams.size()>=8 || sequence==Integer.MAX_VALUE)throw new IllegalStateException();
        Channel channel=new Channel(++sequence,request,listener);
        streams.put(sequence,channel);
        if(sequence==1) {
            Thread thread=new Thread(()->{
                try {pipe.run(this);}
                catch(Exception error){fail(error);return;}
                fail(new IOException("Direct pipe ended"));
            },"DirectReader");
            thread.setDaemon(true);
            thread.start();
        } else if(route!=null)channel.opened();
        return channel;
    }

    synchronized void opened(String name) {
        if(stopped || route!=null)return;
        route=name;
        for(Channel c:streams.values())c.opened();
    }

    synchronized void packet(int kind,int id,byte[] data) {
        Channel c=streams.get(id);
        if(c==null || c.closed)return;
        if(route==null || data.length==0 || data.length>10_000_000 ||
                !(kind=='T' || kind=='B' || (kind=='C' && data.length==2))) {
            fail(new ProtocolException("Bad direct message"));return;
        }
        if(kind=='C'){
            int code=(data[0]&255)*256+(data[1]&255);
            c.closed=true;
            c.dispatch(()->{
                c.listener.onClosing(c,code,"");
                c.listener.onClosed(c,code,"");
            },0);
            c.reader.shutdown();
            release(c);
        }else c.dispatch(()->{
            if(kind=='T')c.listener.onMessage(c,new String(data,StandardCharsets.UTF_8));
            else c.listener.onMessage(c,ByteString.of(data));
        },data.length);
    }

    synchronized void fail(Throwable cause) {
        if(stopped)return;
        stopped=true;
        writer.shutdownNow();
        pipe.close();
        for(Channel c:streams.values()){
            c.reader.getQueue().clear();
            if(!c.closed){
                c.closed=true;
                c.reader.execute(()->c.listener.onFailure(c,cause,null));
            }
            c.reader.shutdown();
        }
        streams.clear();
    }

    private void release(Channel c) {
        streams.remove(c.id);
        if(streams.isEmpty() && !stopped) {
            stopped=true;
            writer.shutdown();
            // Drain a queued hangup or close before releasing the last transport.
            if(writer.isTerminated())pipe.close();
            else {
                Thread drain=new Thread(()->{
                    try {writer.awaitTermination(1,TimeUnit.SECONDS);}
                    catch(InterruptedException e){Thread.currentThread().interrupt();}
                    finally {pipe.close();writer.shutdownNow();}
                },"DirectDrain");
                drain.setDaemon(true);
                drain.start();
            }
        }
    }

    private final class Channel implements WebSocket {
        final int id;
        final Request request;
        final WebSocketListener listener;
        // Slow provider I/O on /files must not block a heartbeat or voice callback.
        final ThreadPoolExecutor reader=worker("DirectStream");
        long pending, incoming;
        boolean closed;
        Channel(int id,Request request,WebSocketListener listener){
            this.id=id;
            this.request=request;
            this.listener=listener;
        }
        void opened() {
            if(!write('O',request.url().encodedPath().getBytes(StandardCharsets.US_ASCII))){
                fail(new IOException("Direct writer full"));
                return;
            }
            Response ready=new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(101).message("Switching Protocols").build();
            dispatch(()->listener.onOpen(this,ready),0);
        }

        void dispatch(Runnable action,int size){
            if(incoming+size>16*1024*1024 || reader.getQueue().remainingCapacity()==0){
                fail(new IOException("Direct reader full"));return;
            }
            incoming+=size;
            reader.execute(()->{
                try {action.run();}
                catch(RuntimeException e){fail(e);}
                finally {synchronized(DirectChannels.this){incoming-=size;}}
            });
        }

        boolean write(int kind,byte[] data) {
            synchronized(DirectChannels.this){
                if(stopped || closed || route==null || data.length==0 || data.length>128*1024 ||
                        pending+data.length>512*1024 || writer.getQueue().remainingCapacity()==0)return false;
                pending+=data.length;
                writer.execute(()->{
                    try {pipe.send(kind,id,data);}
                    catch(IOException | RuntimeException e){fail(e);}
                    finally {synchronized(DirectChannels.this){pending-=data.length;}}
                });
                return true;
            }
        }

        @Override public Request request(){return request;}
        @Override public long queueSize(){synchronized(DirectChannels.this){return pending;}}
        @Override public boolean send(String s){return write('T',s.getBytes(StandardCharsets.UTF_8));}
        @Override public boolean send(ByteString b){return write('B',b.toByteArray());}
        @Override public boolean close(int code,String reason){
            synchronized(DirectChannels.this){
                if(closed)return false;
                if(route!=null && !write('C',new byte[]{(byte)(code>>>8),(byte)code})){
                    fail(new IOException("Direct writer full"));return false;
                }
                closed=true;
                reader.getQueue().clear();
                reader.shutdown();
                release(this);
                return true;
            }
        }
        @Override public void cancel(){close(1000,null);}
    }
}
