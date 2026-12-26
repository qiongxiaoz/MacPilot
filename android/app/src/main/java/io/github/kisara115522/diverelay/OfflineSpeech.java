package io.github.kisara115522.diverelay;

import android.content.Context;
import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.json.JSONException;
import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;

/** Single worker only. The model stays warm while the voice page is open. */
final class OfflineSpeech implements AutoCloseable {
    static final int RATE = 16000;
    private static final String NAME = "vosk-model-small-cn-0.22";
    private final Model model;

    OfflineSpeech(Context context) throws IOException {
        File dir = new File(context.getNoBackupFilesDir(), NAME);
        File ready = new File(dir, ".ready");
        if (!ready.isFile()) {
            // An interrupted first launch can safely retry. Only the APK supplies these files.
            String prefix = dir.getCanonicalPath() + File.separator;
            try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(
                    context.getAssets().open(NAME + ".zip")))) {
                for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                    if (entry.isDirectory()) continue;
                    File target = new File(context.getNoBackupFilesDir(), entry.getName());
                    if (!target.getCanonicalPath().startsWith(prefix)) throw new IOException("Invalid model path");
                    Files.createDirectories(target.getParentFile().toPath());
                    Files.copy(zip, target.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        try {
            model = new Model(dir.getAbsolutePath());
        } catch (IOException invalid) {
            Files.deleteIfExists(ready.toPath());
            throw invalid;
        }
        try {
            ready.createNewFile();
        } catch (IOException failure) {
            model.close();
            throw failure;
        }
    }

    interface PcmSource {
        // Return 0 at end of input and a negative value to discard the utterance.
        int read(byte[] buffer) throws IOException;
    }

    String recognize(PcmSource source) throws IOException, JSONException {
        try (Recognizer decoder = new Recognizer(model, RATE)) {
            byte[] frame = new byte[RATE / 10]; // 50 ms, mono PCM16
            for (;;) {
                int size = source.read(frame);
                if (size < 0) return "";
                if (size == 0) return transcript(decoder.getFinalResult());
                if (decoder.acceptWaveForm(frame, size)) {
                    String text = transcript(decoder.getResult());
                    if (!text.isEmpty()) return text;
                }
            }
        }
    }

    private static String transcript(String json) throws JSONException {
        return LocalCommands.fromSpeech(new JSONObject(json).optString("text"));
    }

    @Override public void close() { model.close(); }
}
