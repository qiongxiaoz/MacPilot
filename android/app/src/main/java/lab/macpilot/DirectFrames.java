package lab.macpilot;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

/** Reliable ordered channel, one incomplete message per logical stream. */
final class DirectFrames {
    static final int HEADER=9, FRAME=12288;
    private static final int MAX_DOWN=10_000_000, MAX_UP=128*1024;
    private final Map<Integer,Message> partial=new HashMap<>();
    private int pending;

    private static void validate(int kind, int stream, int size, boolean inbound) throws IOException {
        if (kind==(inbound?'P':'Q') && stream==0 && size==1) return;
        if (stream<=0 || size<=0 || size>(inbound?MAX_DOWN:MAX_UP))
            throw new IOException("Bad frame bounds");
        if (kind=='T' || kind=='B' || (kind=='C' && size==2) || (!inbound && kind=='O' && size<=64)) return;
        throw new IOException("Bad frame kind");
    }

    interface Sender { void send(byte[] frame) throws IOException; }

    static final class Message {
        final int kind, stream;
        final byte[] data;
        int used;

        Message(int kind, int stream, int count) {
            this.kind=kind;
            this.stream=stream;
            this.data=new byte[count];
        }
    }

    static void write(int kind,int stream,byte[] data,Sender sender) throws IOException {
        validate(kind,stream,data.length,false);
        if (kind=='O') for (byte b:data) if (b<0) throw new IOException("Non-ASCII path");
        for (int pos=0;pos<data.length;) {
            int count=Math.min(FRAME-HEADER,data.length-pos);
            byte[] frame=ByteBuffer.allocate(HEADER+count).put((byte)kind)
                    .putInt(stream).putInt(data.length).put(data,pos,count).array();
            sender.send(frame);
            pos+=count;
        }
    }

    Message read(byte[] frame) throws IOException {
        if (frame.length<=HEADER || frame.length>FRAME) throw new IOException("Bad frame size");
        ByteBuffer input=ByteBuffer.wrap(frame);
        int kind=input.get() & 255, stream=input.getInt(), size=input.getInt();
        validate(kind,stream,size,true);
        int count=input.remaining();
        Message msg=partial.get(stream);
        if (msg==null) {
            if (count>size || (stream!=0 && (partial.size()>=8 || pending+size>16*1024*1024)))
                throw new IOException("Too many pending frames");
            msg=new Message(kind,stream,size);
            partial.put(stream,msg);
            pending+=size;
        } else if (msg.kind!=kind || msg.data.length!=size || count>size-msg.used) {
            throw new IOException("Inconsistent fragments");
        }
        input.get(msg.data,msg.used,count);
        msg.used+=count;
        if (msg.used!=size) return null;
        partial.remove(stream);
        pending-=size;
        return msg;
    }
}
