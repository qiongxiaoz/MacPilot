package lab.macpilot;

import android.content.Context;
import android.media.*;
import android.media.audiofx.AcousticEchoCanceler;
import android.os.SystemClock;
import java.nio.ByteBuffer;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** A fresh audio session per explicit button press. Audio never goes to disk. */
final class Duplex implements AutoCloseable {
    private final AudioManager manager;
    private final Path path;
    private final int press;
    private final ArrayBlockingQueue<byte[]> pending = new ArrayBlockingQueue<>(3);
    private AudioRecord mic;
    private AudioTrack speaker;
    private AcousticEchoCanceler aec;
    private int mode;
    private boolean routed, wasSpeaker;
    private Thread reader, writer;
    volatile boolean running, failed;
    volatile int played, lastPlayed;
    volatile long stamp;
    private int previous;

    Duplex(Context context, Path path, int press) {
        manager=context.getSystemService(AudioManager.class);
        this.path=path;
        this.press=press;
    }

    @SuppressWarnings("deprecation")
    void start() {
        mode=manager.getMode();
        wasSpeaker=manager.isSpeakerphoneOn();
        routed=true;
        manager.setMode(AudioManager.MODE_IN_COMMUNICATION);
        manager.setSpeakerphoneOn(true);
        int pcm=AudioFormat.ENCODING_PCM_16BIT, mono=AudioFormat.CHANNEL_IN_MONO;
        int out=AudioFormat.CHANNEL_OUT_MONO;
        mic=new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,16000,mono,pcm,
            Math.max(2560, AudioRecord.getMinBufferSize(16000,mono,pcm)));
        if (AcousticEchoCanceler.isAvailable()) {
            aec=AcousticEchoCanceler.create(mic.getAudioSessionId());
            if (aec!=null) aec.setEnabled(true);
        }
        speaker=new AudioTrack.Builder().setAudioAttributes(new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(new AudioFormat.Builder().setSampleRate(16000).setChannelMask(out)
            .setEncoding(pcm).build()).setBufferSizeInBytes(Math.max(1920,
            AudioTrack.getMinBufferSize(16000,out,pcm))).setTransferMode(AudioTrack.MODE_STREAM).build();
        speaker.play();
        mic.startRecording();
        if (mic.getRecordingState()!=AudioRecord.RECORDSTATE_RECORDING) throw new IllegalStateException();
        running=true;
        reader=new Thread(this::record,"lab-mic");
        writer=new Thread(this::play,"lab-speaker");
        reader.start();
        writer.start();
    }

    private void record() {
        int seq=0;
        byte[] packet=new byte[657];
        try {
            while (running) {
                int got=mic.read(packet,17,640,AudioRecord.READ_BLOCKING);
                if (got<=0) throw new IllegalStateException();
                if (!running || got!=640 || stamp==0) continue;
                ByteBuffer.wrap(packet).put((byte)'A').putInt(press).putInt(++seq).putLong(stamp);
                path.audio(packet);
            }
        } catch(Exception e) { failed=running; }
    }

    void receive(byte[] packet, long latest) {
        if (packet.length!=657 || !running) return;
        ByteBuffer b=ByteBuffer.wrap(packet);
        if (b.get()!='A' || b.getInt()!=press) return;
        int seq=b.getInt();
        long age=latest-b.getLong();
        if (seq<=previous || age>200 || age< -500) return;
        previous=seq;
        if (!pending.offer(packet)) {
            pending.poll();
            pending.offer(packet);
        }
    }

    private void play() {
        try {
            while (running) {
                byte[] block=pending.poll(100,TimeUnit.MILLISECONDS);
                if (block==null || !running) continue;
                int n=speaker.write(block,17,640,AudioTrack.WRITE_BLOCKING);
                if (n<0) throw new IllegalStateException();
                if (n==640) {
                    played++;
                    lastPlayed=ByteBuffer.wrap(block).getInt(5);
                }
            }
        } catch(Exception e) { failed=running; }
    }

    @Override @SuppressWarnings("deprecation")
    public void close() {
        running=false;
        pending.clear();
        try { if (mic!=null) mic.stop(); } catch (RuntimeException ignored) {}
        try { if (speaker!=null) {speaker.pause();speaker.flush();} } catch (RuntimeException ignored) {}
        for (Thread t : new Thread[]{reader,writer}) if (t!=null) {
            t.interrupt();
            try { t.join(250); } catch(InterruptedException ignored) {}
        }
        if (aec!=null) aec.release();
        if (mic!=null) mic.release();
        if (speaker!=null) speaker.release();
        if (routed) {
            manager.setSpeakerphoneOn(wasSpeaker);
            manager.setMode(mode);
        }
    }
}
