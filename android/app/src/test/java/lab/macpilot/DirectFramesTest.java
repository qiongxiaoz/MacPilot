package lab.macpilot;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class DirectFramesTest {
    private interface Run { void run() throws IOException; }
    private static void reject(Run op) {
        try { op.run(); throw new AssertionError("invalid frame accepted"); }
        catch (IOException expected) {}
    }
    public static void main(String[] args) throws Exception {
        List<byte[]> wire=new ArrayList<>();
        byte[] payload=new byte[12280];
        payload[12279]=79;
        DirectFrames.write('B',0x01020304,payload,wire::add);
        if (wire.size()!=2 || wire.get(0).length!=12288 ||
                !Arrays.equals(wire.get(1),new byte[]{'B',1,2,3,4,0,0,47,(byte)248,79}))
            throw new AssertionError("incorrect fragment boundary or network byte order");
        DirectFrames reader=new DirectFrames();
        if (reader.read(wire.get(0))!=null) throw new AssertionError("partial delivery");
        DirectFrames.Message other=reader.read(new byte[]{'T',0,0,0,1,0,0,0,1,65});
        if (other.kind!='T' || other.stream!=1 || !Arrays.equals(other.data,new byte[]{65}))
            throw new AssertionError("second stream blocked");
        DirectFrames.Message result=reader.read(wire.get(1));
        if (result.kind!='B' || result.stream!=0x01020304 || !Arrays.equals(result.data,payload))
            throw new AssertionError("reassembly");
        reject(()->DirectFrames.write('B',1,new byte[131073],wire::add));
        reject(()->DirectFrames.write('T',0,new byte[1],wire::add));
        reject(()->DirectFrames.write('C',1,new byte[1],wire::add));
        reject(()->DirectFrames.write('O',1,new byte[0],wire::add));
        reject(()->DirectFrames.write('O',1,new byte[65],wire::add));
        reject(()->DirectFrames.write('O',1,new byte[]{(byte)0x80},wire::add));
        reject(()->DirectFrames.write('P',0,new byte[1],wire::add));
        reject(()->reader.read(new byte[9]));
        reject(()->reader.read(new byte[12289]));
        reject(()->reader.read(new byte[]{'O',0,0,0,1,0,0,0,1,0}));
        reject(()->reader.read(new byte[]{'B',0,0,0,1,1,0,0,0,0}));
        reject(()->reader.read(new byte[]{'B',0,0,0,1,0,0,0,1,0,0}));
        reject(()->reader.read(new byte[]{'P',0,0,0,1,0,0,0,1,0}));
        reject(()->reader.read(new byte[]{'T',(byte)128,0,0,1,0,0,0,1,0}));
        for (byte id=1;id<=8;id++) reader.read(new byte[]{'T',0,0,0,id,0,0,0,3,0});
        reject(()->reader.read(new byte[]{'T',0,0,0,9,0,0,0,3,0}));
        reject(()->reader.read(new byte[]{'T',0,0,0,8,0,0,0,4,0}));
        reject(()->reader.read(new byte[]{'B',0,0,0,8,0,0,0,3,0}));
        DirectFrames.Message ping=reader.read(new byte[]{'P',0,0,0,0,0,0,0,1,6});
        if (ping.kind!='P' || ping.stream!=0 || ping.data[0]!=6)
            throw new AssertionError("heartbeat behind other streams");
        DirectFrames full=new DirectFrames();
        for (byte id=1;id<=2;id++) full.read(new byte[]{'B',0,0,0,id,0,(byte)128,0,0,1});
        reject(()->full.read(new byte[]{'B',0,0,0,3,0,0,0,2,1}));
        if (full.read(new byte[]{'P',0,0,0,0,0,0,0,1,6}).data[0]!=6)
            throw new AssertionError("heartbeat behind large fragments");
        wire.clear();
        DirectFrames.write('Q',0,ping.data,wire::add);
        if (!Arrays.equals(wire.get(0),new byte[]{'Q',0,0,0,0,0,0,0,1,6}))
            throw new AssertionError("heartbeat response");
    }
}
