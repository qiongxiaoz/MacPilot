package lab.macpilot;

import java.nio.ByteBuffer;

final class Fragments {
    private byte[] buffer;
    private int received;
    int seq;
    boolean key;

    byte[] add(byte[] chunk) {
        if (chunk.length<=14 || chunk.length>12288 || chunk[0]!='V')
            throw new IllegalArgumentException();
        ByteBuffer b=ByteBuffer.wrap(chunk);
        b.get();
        int id=b.getInt(), flags=b.get(), offset=b.getInt(), total=b.getInt();
        if (id<1 || (flags!=0 && flags!=1) || total<=0 || total>2_000_000
                || offset<0 || offset>total-b.remaining()) throw new IllegalArgumentException();
        if (offset==0) {
            buffer=new byte[total];
            received=0;
            seq=id;
            key=flags==1;
        }
        if (buffer==null || total!=buffer.length || seq!=id || key!=(flags==1) || offset!=received)
            throw new IllegalArgumentException();
        received+=b.remaining();
        b.get(buffer,offset,chunk.length-14);
        if (received<total) return null;
        byte[] frame=buffer;
        buffer=null;
        return frame;
    }
}
