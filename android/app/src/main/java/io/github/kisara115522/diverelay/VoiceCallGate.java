package io.github.kisara115522.diverelay;

import static io.github.kisara115522.diverelay.Language.tr;

import java.util.LinkedHashMap;
import java.util.function.Predicate;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** A new handshake per socket. Only a live, confirmed call can authorize a reconnect. */
final class VoiceCallGate {
    private enum Phase { CHALLENGE, PROJECT, CHOOSE, CONFIRM, CONNECT, LIVE, HISTORY, CLOSED }
    private volatile Phase phase = Phase.CHALLENGE;
    final boolean project, historyOnly, restoring;
    private String directory, grant, resumeKey;
    private LinkedHashMap<String,String> projects;
    private boolean localUpgrade, upgradePending;

    VoiceCallGate(boolean project) { this(project, false); }
    VoiceCallGate(boolean project, boolean historyOnly) {
        if (historyOnly && !project) throw new IllegalArgumentException("history requires project");
        this.project = project;
        this.historyOnly = historyOnly;
        this.restoring = false;
    }
    private VoiceCallGate(VoiceCallGate previous) {
        restoring = true;
        project = previous.project;
        historyOnly = false;
        directory = previous.directory;
        grant = previous.grant;
        resumeKey = previous.resumeKey;
        upgradePending = previous.upgradePending;
    }

    String path() { return historyOnly ? "/codex-history" : project ? "/codex-project" : "/codex-voice"; }
    boolean live() { return phase == Phase.LIVE; }
    boolean choosing() { return phase == Phase.CHOOSE; }
    boolean pending() { return phase == Phase.CONFIRM; }
    synchronized void close() { phase = Phase.CLOSED; grant = resumeKey = null; projects = null; }

    // A reconnect is only a request for the exact retained call, never a fresh dial.
    synchronized String resumeRef() {
        require(Phase.CHALLENGE);
        return historyOnly ? null : restoring ? resumeKey : "new";
    }

    synchronized VoiceCallGate reconnect() {
        if (historyOnly || resumeKey == null || (project && grant == null) || !(live() || restoring))
            return null;
        return new VoiceCallGate(this);
    }

    private void require(Phase expected) {
        if (phase != expected) throw new IllegalStateException("unexpected call state");
    }

    synchronized void challenge() {
        require(Phase.CHALLENGE);
        phase = project ? Phase.PROJECT : Phase.CONNECT;
    }

    // A name is a display label, never a path or an instruction from the phone.
    private static String name(Object raw) {
        if (!(raw instanceof String text) || text.trim().isEmpty() || text.length() > 512
                || text.equals(".") || text.equals("..")
                || text.matches("(?s).*[\\p{Cc}\\p{Zl}\\p{Zp}/\\\\\\u202A-\\u202E\\u2066-\\u2069].*"))
            throw new IllegalArgumentException("invalid display name");
        return text;
    }

    private static boolean validGrant(Object raw) {
        return raw instanceof String token && !token.trim().isEmpty() && token.length() <= 256;
    }

    // Only labels go to the dialog. The corresponding grants are scoped to this socket.
    synchronized String[] choices(JSONArray items) {
        require(Phase.PROJECT);
        if (grant != null) throw new IllegalStateException("project already selected");
        if (items.length() < 2 || items.length() > 64) throw new IllegalArgumentException("invalid project count");
        LinkedHashMap<String,String> options = new LinkedHashMap<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) throw new IllegalArgumentException("invalid project");
            String label = name(item.opt("name"));
            Object token = item.opt("grant");
            if (!validGrant(token) || options.containsKey(label) || options.containsValue(token))
                throw new IllegalArgumentException("invalid or duplicate project");
            options.put(label, (String)token);
        }
        projects = options;
        phase = Phase.CHOOSE;
        return options.keySet().toArray(new String[0]);
    }

    synchronized boolean select(String label, Predicate<String> send) {
        if (!choosing()) return false;
        String token = projects.get(label);
        if (token == null || !send.test("{\"type\":\"selectProject\",\"grant\":" + JSONObject.quote(token) + "}"))
            return false;
        directory = label;
        grant = token;
        projects = null;
        phase = Phase.PROJECT;
        return true;
    }

    synchronized String offer(JSONObject message) throws JSONException {
        require(Phase.PROJECT);
        String offered = name(message.get("name"));
        Object token = message.opt("grant");
        if (!validGrant(token) || (grant != null && (!directory.equals(offered) || !grant.equals(token)))) {
            close();
            throw new SecurityException("project authorization changed");
        }
        directory = offered;
        grant = (String)token;
        phase = Phase.CONFIRM;
        return directory;
    }

    synchronized boolean confirm(Predicate<String> send) {
        if (!pending() || !send.test("{\"type\":\"confirmProject\",\"history\":true}")) return false;
        phase = Phase.CONNECT;
        return true;
    }

    void ready() { ready(null); }

    synchronized void ready(JSONObject message) {
        require(Phase.CONNECT);
        if (historyOnly) throw new IllegalStateException("history has no audio");
        Object key = message == null ? null : message.opt("voiceResume");
        if ((key != null && (!(key instanceof String s) || !s.matches("[0-9a-f]{64}")))
                || (restoring && !resumeKey.equals(key))) {
            close();
            throw new SecurityException("call changed");
        }
        resumeKey = (String)key;
        localUpgrade = project && message != null && "ready".equals(message.opt("type"))
                && Boolean.TRUE.equals(message.opt("localUpgrade"));
        phase = Phase.LIVE;
    }

    synchronized boolean upgradeEnabled() { return live() && localUpgrade; }
    synchronized boolean canRequestUpgrade() { return upgradeEnabled() && !upgradePending; }

    static boolean validVersion(String version) {
        return version != null && version.matches("[0-9]{1,4}(?:\\.[0-9]{1,4}){2}");
    }

    synchronized boolean requestUpgrade(String target, String version, Predicate<String> send) {
        if (!canRequestUpgrade() || !validVersion(version)
                || !("mac".equals(target) || "android".equals(target) || "both".equals(target))) return false;
        upgradePending = send.test("{\"type\":\"requestUpgrade\",\"target\":" + JSONObject.quote(target)
                + ",\"version\":" + JSONObject.quote(version) + "}");
        return upgradePending;
    }

    synchronized String upgradeState(Object state) {
        // Unknown upgrade notices must not affect the call or release a pending request.
        if (!upgradeEnabled() || !(state instanceof String value)) return null;
        String text = switch (value) {
            case "pending" -> tr("正在核验升级或等待 Mac 确认");
            case "completed" -> tr("升级完成");
            case "declined" -> tr("升级申请已拒绝");
            case "failed" -> tr("升级失败");
            case "partial" -> tr("仅 Mac 端升级完成，请核对手机版本");
            default -> null;
        };
        if (text != null) upgradePending = value.equals("pending");
        return text;
    }

    synchronized void history() {
        if (historyOnly) {
            require(Phase.CONNECT);
            phase = Phase.HISTORY;
        } else requireProjectCall();
    }

    synchronized void requireProjectCall() {
        require(Phase.LIVE);
        if (!project) throw new IllegalStateException("read-only call");
    }

    synchronized String task(JSONObject message) throws JSONException {
        requireProjectCall();
        String state = switch (message.getString("state")) {
            case "started" -> tr("任务已开始");
            case "editing" -> tr("正在编辑文件");
            case "completed" -> tr("任务已结束");
            case "failed" -> tr("任务失败");
            case "interrupted" -> tr("任务已中断");
            case "blocked" -> tr("额外权限请求已拒绝");
            default -> throw new IllegalArgumentException("unexpected task state");
        };
        int files = message.getInt("files");
        if (files < 0) throw new IllegalArgumentException("invalid file count");
        if (files == 0) return state; // Shell edits may not report a file list.
        String file = message.isNull("name") || "".equals(message.opt("name")) ? "" : "\n" + name(message.get("name"));
        return state + "  ·  " + tr("涉及文件") + " " + files + file;
    }
}
