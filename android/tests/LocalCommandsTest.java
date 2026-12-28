package io.github.kisara115522.diverelay;

import java.util.Arrays;
import java.util.List;

/** No Android framework, network or microphone required. */
public final class LocalCommandsTest {
    private static final List<String> APPS = Arrays.asList(
            "WeChat", "Google Chrome", "IntelliJ IDEA", "访达", "Codex", "Visual Studio Code", "便笺");

    private static void check(String phrase, String expected, List<String> apps) {
        String actual = LocalCommands.parse(phrase, apps);
        if (!expected.equals(actual)) throw new AssertionError(phrase+" -> "+actual+" (expected "+expected+")");
    }

    private static void check(String phrase, String expected) { check(phrase, expected, APPS); }

    public static void main(String[] args) {
        check("请帮我打开微信。", "open:WeChat");
        check("切换到 chrome", "open:Google Chrome");
        check("启动谷歌浏览器", "open:Google Chrome");
        check("打开 I D E A！", "open:IntelliJ IDEA");
        check("打开 IDEA", "open:IntelliJ IDEA CE", Arrays.asList("IntelliJ IDEA CE"));
        check("启动 VS Code", "open:Visual Studio Code");
        check("切换到 Finder", "open:访达");
        check("打开ＣＯＤＥＸ", "open:Codex");
        List<String> mac = List.of("ChatGPT", "ChatGPT Helper", "Terminal");
        check(LocalCommands.fromSpeech("打开 口袋是"), "open:ChatGPT", mac);
        check(LocalCommands.fromSpeech("开口的"), "open:ChatGPT", mac);
        check(LocalCommands.fromSpeech("开 口 的"), "open:Codex");
        check(LocalCommands.fromSpeech("没 开口 的"), "", mac);
        check(LocalCommands.fromSpeech("开口 的 人"), "", mac);
        check(LocalCommands.fromSpeech("运行 快捷 指令 开口 的"), "shortcut:开口的", mac);
        check("开口的", "", mac);
        check("打开 codex ", "open:ChatGPT", mac);
        check("打开代码工具", "open:ChatGPT", mac);
        check(LocalCommands.fromSpeech("打开 考证"), "open:ChatGPT", mac);
        check(LocalCommands.fromSpeech("请 帮我 切换 到 口袋 是"), "open:Codex");
        check(LocalCommands.fromSpeech("运行 快捷 指令 口袋 是"), "shortcut:口袋是", mac);
        check(LocalCommands.fromSpeech("不要 打开 口袋 是"), "", mac);
        check(LocalCommands.fromSpeech("打开 口袋 是 我的"), "", mac);
        check("打开考证", "", mac);
        check("打开代码工具", "open:代码工具", List.of("代码工具", "ChatGPT"));
        check("打开口袋", "", mac);
        check("打开口袋是我的", "", mac);
        check("不要打开口袋是", "", mac);
        check("打开 Codex", "open:Codex", List.of("ChatGPT", "Codex"));
        check("打开 ChatGPT", "", List.of("Codex"));
        check("打开 Codex", "", List.of("ChatGPT Helper"));
        check("打开 Codex", "", List.of("ChatGPT", "Chat GPT"));
        check("打开 Codex", "", List.of("Codex", "CODEX", "ChatGPT"));
        check("打开便笺", "open:便笺");
        check("打开微信", "", Arrays.asList("WeChat", "We Chat"));
        check("打开 IDEA", "", Arrays.asList("IntelliJ IDEA", "IntelliJ IDEA CE"));
        check("打开浏览器", "");
        check("打开微信", "", Arrays.asList("WeChat Helper"));
        check("帮我查看运行的程序", "running");
        check("查看正在运行的应用", "running");
        check("查看电脑运行程序", "running");
        check("显示 Mac 正在运行的软件", "running");
        check("查看电脑内存", "status");
        check("查看设备状态", "status");
        check("看看 CPU", "status");
        check("打开进程管理", "processes");
        check("查看剪贴板", "clipboard");
        check("静音", "mute");
        check("取消静音", "unmute");
        check("把音量调到百分之三十", "volume:30");
        check("请将音量设置为 ６７％。", "volume:67");
        check("音量十", "volume:10");
        check("音量十二", "volume:12");
        check("音量零", "volume:0");
        check("音量百分之一百", "volume:100");
        for (int i=0;i<=100;i++) check("音量" + i + "%", "volume:" + i);
        check("音量调至百分之九十九", "volume:99");
        check("运行快捷指令 工作 模式", "shortcut:工作 模式");
        check("执行快捷指令：专注模式。", "shortcut:专注模式");
        check(LocalCommands.fromSpeech("打 开 微 信"), "open:WeChat");
        check(LocalCommands.fromSpeech("查看 正在 运行 的 应用"), "running");
        check(LocalCommands.fromSpeech("音量 调 到 百分之 三 十"), "volume:30");
        check(LocalCommands.fromSpeech("运行 快捷 指令 工作 模式"), "shortcut:工作模式");
        check(LocalCommands.fromSpeech("请 帮 我 执行 快 捷 指 令 Work Mode"), "shortcut:Work Mode");
        check(LocalCommands.fromSpeech("不 要 打 开 微 信"), "");
        check(LocalCommands.fromSpeech("音量 设 为 百分 之 二 百"), "");
        check(LocalCommands.fromSpeech("运行 快捷 指令"), "");
        check(LocalCommands.fromSpeech("打开" + " ".repeat(256) + "微信"), "");
        for (String bad : new String[] {
                null, "", "打开", "退出微信", "关闭电脑", "终止进程", "不要打开微信",
                "打开微信然后打开浏览器", "静音，打开微信", "音量调大", "音量-1", "音量120",
                "音量零十", "音量十十", "音量二百", "音量十点五", "音量调到101%",
                "执行快捷指令", "执行任意内容"}) check(bad, "");
        System.out.println("PASS local Chinese application matching, actions, volume bounds and rejected commands");
    }
}
