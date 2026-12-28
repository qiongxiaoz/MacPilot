package io.github.kisara115522.diverelay;

import static io.github.kisara115522.diverelay.Language.tr;
import android.app.Instrumentation;
import android.content.Context;
import android.view.View;
import android.widget.TextView;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;
import java.io.File;
import java.io.FileInputStream;
import java.util.Arrays;
import java.util.List;

/** Optional synthetic PCM fixtures live in the test device cache, never in the APK. */
final class OfflineSpeechTest {
    // Opt in only on a silent test emulator with RECORD_AUDIO granted.
    static void verifyButton(Instrumentation test, MainActivity app) throws Exception {
        AtomicInteger requests = new AtomicInteger();
        FutureTask<PilotPanel> create = new FutureTask<>(() -> {
            PilotPanel panel = new PilotPanel(app,(action,value) -> requests.incrementAndGet(),true);
            panel.show(() -> {});
            panel.receive(new org.json.JSONObject("{seq:1,apps:[]}"));
            return panel;
        });
        test.runOnMainSync(create);
        PilotPanel panel = create.get();
        View root = panel.dialog.getWindow().getDecorView();
        try {
            for (int pass=0; pass<3; pass++) {
                test.runOnMainSync(() -> {
                    root.findViewWithTag("pilot:VOICE").performClick();
                    root.findViewWithTag("pilot:speak").performClick();
                });
                await(test, root, "pilot:note", "正在听，请说一句中文指令");
                if (pass == 0) {
                    test.runOnMainSync(() -> root.findViewWithTag("pilot:speak").performClick());
                    await(test, root, "pilot:speak", "说一句指令");
                } else if (pass == 1) {
                    test.runOnMainSync(() -> root.findViewWithTag("pilot:CLIP").performClick());
                } else {
                    await(test, root, "pilot:note", "没有听清，请重试或输入文字指令。");
                }
            }
            if (requests.get()!=1) throw new AssertionError("Unexpected action");
        } finally {
            test.runOnMainSync(panel::dismiss);
        }
    }

    private static void await(Instrumentation test, View root, String tag, String expected) throws Exception {
        String text = "";
        for (int i=0; i<180; i++) {
            FutureTask<String> read = new FutureTask<>(() -> ((TextView) root.findViewWithTag(tag)).getText().toString());
            test.runOnMainSync(read);
            text = read.get();
            if (tr(expected).equals(text)) return;
            Thread.sleep(100);
        }
        throw new AssertionError("Unexpected " + tag + " " + text);
    }

    static String verify(Context app, boolean fixtures) throws Exception {
        StringBuilder report = new StringBuilder();
        try (OfflineSpeech speech = new OfflineSpeech(app)) {
            int[] remaining = {40};
            String blank = speech.recognize(buffer -> {
                Arrays.fill(buffer, (byte) 0);
                return remaining[0]-- > 0 ? buffer.length : 0;
            });
            if (!blank.isEmpty()) throw new AssertionError("Silence produced text");
            if (!speech.recognize(buffer -> -1).isEmpty()) throw new AssertionError("Canceled result");
            if (fixtures) {
                String[][] cases = {{"wechat", "open:WeChat"}, {"running", "running"}, {"volume", "volume:30"},
                        {"codex", "open:ChatGPT"}, {"codeapp", "open:ChatGPT"}};
                boolean valid = true;
                for (String[] sample : cases) {
                    File file = new File(app.getCacheDir(), sample[0] + ".pcm");
                    if (sample[1].equals("open:ChatGPT") && !file.isFile()) continue;
                    try (FileInputStream pcm = new FileInputStream(file)) {
                        String text = speech.recognize(buffer -> Math.max(0, pcm.read(buffer)));
                        String op = LocalCommands.parse(text, List.of("WeChat", "Terminal", "ChatGPT"));
                        report.append(sample[0]).append("=").append(text).append(" -> ").append(op).append(" ");
                        valid &= op.equals(sample[1]);
                    }
                }
                if (!valid) throw new AssertionError(report.toString());
            }
        }
        try (OfflineSpeech warm = new OfflineSpeech(app)) {
            if (!warm.recognize(buffer -> 0).isEmpty()) throw new AssertionError("Empty result");
        }
        return "PASS bundled Mandarin model, silence, cancel, reopen " + report;
    }
}
