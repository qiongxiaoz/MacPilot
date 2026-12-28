package io.github.kisara115522.diverelay;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Local zh-CN command grammar. No UI copy, model calls or execution here. */
final class LocalCommands {
    private LocalCommands() {}

    private static final int MAX_LENGTH = 256;
    private static final Pattern POLITE = Pattern.compile("^(?:请)?(?:帮我|给我)?[，, ]*");
    private static final Pattern SPACES = Pattern.compile("\\s+");
    private static final Pattern HAN_GAP = Pattern.compile("(?<=\\p{script=Han})\\s+(?=\\p{script=Han})");
    private static final Pattern RUNNING = Pattern.compile("(?:正在)?运行(?:中|中?的?(?:应用程序|应用|程序|软件|列表))");
    private static final Pattern OPEN = Pattern.compile("^(打开|启动|切换到|切到|切换|进入)(.+)$");
    private static final Pattern SHORTCUT = Pattern.compile("^(?:运行|执行|启动) *快捷指令[ :]*(.+)$");
    private static final Pattern VOLUME = Pattern.compile(
            "^(?:把|将)?(?:系统|电脑|mac)?(?:音量|声音)(?:调到|调整到|调至|调整为|设为|设置为|设置成|调为|调成)?"
            + "(?:百分之)?([0-9]{1,3}|[零〇一二两三四五六七八九十百]{1,3})%?$");
    private static final String[] NAMES = {
            "微信|wechat", "chrome|googlechrome|谷歌浏览器|谷歌chrome",
            "idea|intellijidea|intellijideace|intellijideacommunityedition",
            "vscode|visualstudiocode", "访达|finder", "钉钉|dingtalk", "飞书|lark",
            "备忘录|notes", "终端|terminal", "系统设置|systemsettings", "日历|calendar",
            "计算器|calculator", "safari|safari浏览器", "活动监视器|activitymonitor"
    };

    // Vosk separates Chinese words. Keep typed shortcut names and Latin word boundaries intact.
    static String fromSpeech(String transcript) {
        if (transcript == null || transcript.length() > MAX_LENGTH) return "";
        String text = HAN_GAP.matcher(transcript.trim()).replaceAll("");
        // The Mandarin model can merge the verb with the start of "Codex".
        // Match that transcript only as a whole utterance, never as a suffix.
        if (text.equals("开口的")) return "打开 Codex";
        // Otherwise require an open verb and an exact spoken app target.
        Matcher open = OPEN.matcher(POLITE.matcher(text).replaceFirst(""));
        if (open.matches() && (open.group(2).equals("口袋是") || open.group(2).equals("考证"))) {
            return open.group(1) + " Codex";
        }
        return text;
    }

    static String parse(String phrase, List<String> appNames) {
        if (phrase == null || phrase.length() > MAX_LENGTH) return "";
        String original = Normalizer.normalize(phrase, Normalizer.Form.NFKC).trim();
        String text = POLITE.matcher(original).replaceFirst("").replaceFirst("[。.!?，,]+$", "").trim();
        Matcher shortcut = SHORTCUT.matcher(text);
        if (shortcut.matches()) {
            String name = shortcut.group(1).trim();
            if (name.isEmpty() || name.equals(":")) return "";
            return "shortcut:" + name;
        }

        String key = compact(text);
        String target = key.replaceFirst("^(?:查看|看看|显示|查询|打开)", "")
                           .replaceFirst("^(?:电脑|设备|mac|系统|主机)(?:的)?", "");
        if (RUNNING.matcher(target).matches()) return "running";
        switch (target) {
            case "状态": case "监控": case "cpu": case "内存": case "电量": case "磁盘": case "性能":
                return "status";
            case "进程": case "进程管理": case "进程列表": case "任务管理器":
                return "processes";
            case "剪贴板": case "剪切板":
                return "clipboard";
        }
        if (key.equals("静音") || key.equals("开启静音") || key.equals("打开静音")) return "mute";
        if (key.equals("取消静音") || key.equals("关闭静音") || key.equals("恢复声音")) return "unmute";
        Matcher volume = VOLUME.matcher(key);
        if (volume.matches()) {
            int percent = percent(volume.group(1));
            return percent >= 0 && percent <= 100 ? "volume:" + percent : "";
        }
        Matcher open = OPEN.matcher(key);
        if (!open.matches() || appNames == null) return "";
        return app(open.group(2), appNames);
    }

    private static String compact(String value) {
        return SPACES.matcher(value).replaceAll("").toLowerCase(Locale.ROOT);
    }

    private static String app(String requested, List<String> names) {
        Pattern aliases = null;
        for (String group : NAMES) {
            if (requested.matches(group)) { aliases = Pattern.compile(group); break; }
        }
        String result = "";
        for (String name : names) {
            if (name == null || name.isEmpty()) continue;
            String key = compact(Normalizer.normalize(name, Normalizer.Form.NFKC));
            if (!requested.equals(key) && (aliases == null || !aliases.matcher(key).matches())) continue;
            // Never guess between two editions of the same app.
            if (!result.isEmpty()) return "";
            result = "open:" + name;
        }
        // Prefer the requested app. Some Mac installations list Codex as
        // ChatGPT. Never map ChatGPT back to Codex or guess between duplicates.
        if (result.isEmpty() && requested.equals("代码工具")) return app("codex", names);
        if (result.isEmpty() && requested.equals("codex")) return app("chatgpt", names);
        return result;
    }

    private static int percent(String value) {
        if (value.matches("[0-9]{1,3}")) return Integer.parseInt(value);
        if (value.equals("一百")) return 100;
        String digits = "零一二三四五六七八九";
        String number = value.replace('两', '二').replace('〇', '零');
        if (number.length() == 1 && !number.equals("十")) return digits.indexOf(number);
        if (!number.matches("[一二三四五六七八九]?十[一二三四五六七八九]?")) return -1;
        int tens = number.startsWith("十") ? 1 : digits.indexOf(number.charAt(0));
        int ones = number.endsWith("十") ? 0 : digits.indexOf(number.charAt(number.length()-1));
        return tens * 10 + ones;
    }
}
