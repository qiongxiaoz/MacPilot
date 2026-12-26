package io.github.kisara115522.diverelay;

import static io.github.kisara115522.diverelay.Language.tr;

import android.Manifest;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.SystemClock;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import org.json.JSONException;

/** One foreground utterance per tap. Only the worker owns the decoder and microphone. */
final class LocalVoice {
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private final MainActivity activity;
    private final Consumer<String> heard, status;
    private volatile Object current;
    private OfflineSpeech speech;

    LocalVoice(MainActivity activity, Consumer<String> heard, Consumer<String> status) {
        this.activity = activity;
        this.heard = heard;
        this.status = status;
    }

    boolean active() { return current != null; }

    void start() {
        if (!foreground() || active()) return;
        if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            status.accept(tr("请允许麦克风权限，或输入文字指令。"));
            return;
        }
        Object session = new Object();
        current = session;
        status.accept(tr("正在准备离线中文识别，首次使用需要几秒钟…"));
        WORKER.execute(() -> listen(session));
    }

    void cancel() {
        if (!active()) return;
        current = null;
        status.accept(tr("中文指令只在手机本地识别。"));
    }

    void close() {
        cancel();
        WORKER.execute(() -> {
            if (speech != null) {
                speech.close();
                speech = null;
            }
        });
    }

    private boolean foreground() {
        return activity.foreground && !activity.isFinishing() && !activity.isDestroyed();
    }

    private void listen(Object session) {
        if (session != current) return;
        try {
            if (speech == null) speech = new OfflineSpeech(activity.getApplicationContext());
            if (session != current) return;
            String text = record(session);
            finish(session, text, text.isEmpty() ? "没有听清，请重试或输入文字指令。" : null);
        } catch (SecurityException denied) {
            finish(session, null, "请允许麦克风权限，或输入文字指令。");
        } catch (IllegalStateException busy) {
            finish(session, null, "麦克风或语音服务正忙，请稍后重试。");
        } catch (IOException | JSONException | RuntimeException | LinkageError failed) {
            finish(session, null, speech == null ? "无法加载离线模型，请检查可用空间或输入文字指令。" :
                    "离线识别失败，请重试或输入文字指令。");
        }
    }

    private String record(Object session) throws IOException, JSONException {
        int rate = OfflineSpeech.RATE;
        int channel = AudioFormat.CHANNEL_IN_MONO, format = AudioFormat.ENCODING_PCM_16BIT;
        int min = AudioRecord.getMinBufferSize(rate, channel, format);
        if (min <= 0) throw new IllegalStateException();
        AudioRecord mic = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,
                rate, channel, format, Math.max(min, rate * 2));
        try {
            if (session != current) return "";
            mic.startRecording();
            if (mic.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new IllegalStateException();
            activity.ui.post(() -> {
                if (session == current && foreground()) status.accept(tr("正在听，请说一句中文指令"));
            });
            long deadline = SystemClock.elapsedRealtime() + 12000;
            return speech.recognize(buffer -> {
                if (session != current) return -1;
                if (SystemClock.elapsedRealtime() >= deadline) return 0;
                int n = mic.read(buffer, 0, buffer.length, AudioRecord.READ_BLOCKING);
                if (n <= 0) throw new IllegalStateException();
                return n;
            });
        } finally {
            mic.release();
        }
    }

    private void finish(Object session, String text, String error) {
        activity.ui.post(() -> {
            if (current != session) return;
            current = null;
            if (!foreground()) return;
            status.accept(error == null ? tr("中文指令只在手机本地识别。") : tr(error));
            if (error == null) heard.accept(text);
        });
    }
}
