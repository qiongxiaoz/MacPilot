package lab.macpilot;
import java.nio.ByteBuffer;
import java.util.Arrays;
public final class MediaTest {
    static byte[] frame(int offset, int n) {
        return ByteBuffer.allocate(14+n).put((byte)'V').putInt(2).put((byte)1)
            .putInt(offset).putInt(64).put(new byte[n]).array();
    }
    public static void main(String[] args) {
        Fragments f=new Fragments();
        if(f.add(frame(0,16))!=null) throw new AssertionError();
        if(f.add(frame(16,48)).length!=64 || !f.key || f.seq!=2) throw new AssertionError();
        for (byte[] bad : new byte[][] {frame(1,24),frame(0,65),new byte[2],
                ByteBuffer.wrap(frame(0,8)).putInt(10,Integer.MAX_VALUE).array()}) {
            try { f.add(bad); throw new AssertionError(); } catch(IllegalArgumentException expected) {}
        }
        if (!Arrays.equals(f.add(frame(0,64)),new byte[64])) throw new AssertionError();
    }
}
