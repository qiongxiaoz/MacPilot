package lab.macpilot;

import java.nio.ByteBuffer;
import java.security.SecureRandom;

final class StunBinding {
    private static final int COOKIE = 0x2112a442;
    private static final SecureRandom RANDOM = new SecureRandom();

    static byte[] request() {
        byte[] tx = new byte[12];
        RANDOM.nextBytes(tx);
        return ByteBuffer.allocate(20).putInt(0x00010000).putInt(COOKIE).put(tx).array();
    }

    static Long decode(byte[] req, byte[] data, int len) {
        if (len<20 || len>data.length || req.length!=20) return null;
        ByteBuffer buf = ByteBuffer.wrap(data,0,len);
        if (buf.getShort()!=0x101 || (buf.getShort() & 65535)!=len-20) return null;
        for (int i=4; i<20; i++) if (buf.get()!=req[i]) return null;
        while (buf.remaining()>=4) {
            int attr=buf.getShort() & 65535, size=buf.getShort() & 65535;
            int padded=(size+3) & ~3;
            if (padded>buf.remaining()) return null;
            if (attr==0x20 && size==8 && buf.getShort(buf.position())==1) {
                buf.getShort();
                long port=(buf.getShort() & 65535) ^ (COOKIE >>> 16);
                long ip=(buf.getInt() ^ COOKIE) & 0xffffffffL;
                return port==0 ? null : (ip<<16) | port;
            }
            buf.position(buf.position()+padded);
        }
        return null;
    }
}
