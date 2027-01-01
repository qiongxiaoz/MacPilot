package lab.macpilot;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import java.nio.ByteBuffer;

/** Annex-B H.264 from the Mac's hardware encoder. No frame files. */
final class VideoSink implements AutoCloseable {
    private final Fragments input = new Fragments();
    private final Surface surface;
    private final MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
    private int w, h;
    private MediaCodec codec;
    private boolean needKey = true;
    volatile int rendered, lastSeq;

    VideoSink(Surface surface) { this.surface = surface; }

    void format(int width, int height) {
        if (width<320 || width>1920 || height<120 || height>4096) throw new IllegalArgumentException();
        close();
        w=width;
        h=height;
    }

    private static int next(byte[] b,int start) {
        for(int i=start;i+4<b.length;i++)
            if(b[i]==0 && b[i+1]==0 && b[i+2]==0 && b[i+3]==1) return i;
        return b.length;
    }

    private void start(byte[] b) throws Exception {
        int pps=next(b,5), end=next(b,pps+5);
        if (w==0 || b.length<14 || (b[4]&31)!=7 || pps+5>=b.length || (b[pps+4]&31)!=8)
            throw new IllegalArgumentException();
        MediaFormat fmt=MediaFormat.createVideoFormat("video/avc",w,h);
        fmt.setByteBuffer("csd-0",ByteBuffer.wrap(b,0,pps).slice());
        fmt.setByteBuffer("csd-1",ByteBuffer.wrap(b,pps,end-pps).slice());
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE,2_000_000);
        fmt.setInteger(MediaFormat.KEY_PRIORITY,0);
        codec=MediaCodec.createDecoderByType("video/avc");
        if(Build.VERSION.SDK_INT>=30 && codec.getCodecInfo().getCapabilitiesForType("video/avc")
                .isFeatureSupported("low-latency")) fmt.setInteger(MediaFormat.KEY_LOW_LATENCY,1);
        codec.configure(fmt,surface,null,0);
        codec.setOnFrameRenderedListener((c,pts,ns)->{
            if (c==codec && pts>0 && pts<Long.MAX_VALUE) {
                lastSeq=(int)(pts/16667);
                rendered++;
            }
        }, new Handler(Looper.getMainLooper()));
        codec.start();
    }

    boolean accept(byte[] packet) throws Exception {
        byte[] frame;
        try { frame=input.add(packet); }
        catch (IllegalArgumentException e) { needKey=true; return false; }
        if (frame==null) return true;
        if (needKey && !input.key) return false;
        if (codec==null) start(frame);
        drain();
        int i=codec.dequeueInputBuffer(5000);
        if(i<0) {needKey=true;return false;}
        codec.getInputBuffer(i).put(frame);
        codec.queueInputBuffer(i,0,frame.length,input.seq*16667L,
            input.key?MediaCodec.BUFFER_FLAG_KEY_FRAME:0);
        needKey=false;
        drain();
        return true;
    }

    void drain() {
        if (codec==null) return;
        int newest=-1;
        for(;;) {
            int i=codec.dequeueOutputBuffer(info,0);
            if(i==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
            if(i<0) break;
            if(newest>=0) codec.releaseOutputBuffer(newest,false);
            newest=i;
        }
        if(newest>=0) codec.releaseOutputBuffer(newest,true);
    }

    public void close() {
        MediaCodec old=codec;
        codec=null;
        needKey=true;
        if(old!=null) old.release();
    }
}
