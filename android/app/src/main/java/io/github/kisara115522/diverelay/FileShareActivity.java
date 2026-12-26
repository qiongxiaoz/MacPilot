package io.github.kisara115522.diverelay;

import static io.github.kisara115522.diverelay.Language.tr;
import static io.github.kisara115522.diverelay.MainActivity.*;
import android.app.Activity;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import java.util.ArrayList;
import org.json.JSONArray;
import org.json.JSONObject;

/** Folder browser available from the paired home. Never starts a screen or microphone. */
public final class FileShareActivity extends Activity {
    private static final int PICK = 21, SAVE = 22;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ArrayList<String> path = new ArrayList<>();
    private FileTransfer active;
    private TextView location, note, back, upload, refresh;
    private LinearLayout entries;
    private ProgressBar progress;
    private ScrollView listing;
    private String downloading, operation, notice = "";
    private int offset;
    private final Runnable timeout = () -> { if (active != null) failed(active,"network"); };

    private int dp(int n){ return Math.round(n * getResources().getDisplayMetrics().density); }

    private TextView text(String label, int size, int color) {
        TextView v = new TextView(this);
        v.setText(label);
        v.setTextColor(color);
        v.setTextSize(size);
        v.setGravity(Gravity.CENTER_VERTICAL);
        return v;
    }

    private LinearLayout row(boolean vertical){
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(vertical ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        return box;
    }

    private TextView button(String label, boolean primary, View.OnClickListener click) {
        TextView v = text(label,15,primary ? DARK : WHITE);
        GradientDrawable fill = new GradientDrawable();
        fill.setColor(primary ? MINT : 0xff1c2b31);
        fill.setCornerRadius(dp(15));
        v.setBackground(fill);
        v.setGravity(Gravity.CENTER);
        v.setPadding(dp(14),0,dp(14),0);
        v.setMinimumHeight(dp(48));
        v.setFocusable(true);
        v.setOnClickListener(click);
        return v;
    }

    private void grow(LinearLayout box, View child) {
        box.addView(child,new LinearLayout.LayoutParams(0,WRAP,1));
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Language.initialize(this);
        CaptureSettings.apply(getWindow(),false);
        if (saved != null) {
            path.addAll(saved.getStringArrayList("folder"));
            downloading = saved.getString("downloading");
            offset = saved.getInt("offset");
        }
        LinearLayout body = row(true);
        body.setFitsSystemWindows(true);
        body.setBackgroundColor(DARK);
        body.setPadding(dp(18),dp(14),dp(18),dp(12));
        LinearLayout header = row(false);
        back = button(tr("返回"),false,v->up());
        header.addView(back);
        TextView title = text(tr("共享文件"),21,WHITE);
        title.setGravity(Gravity.CENTER);
        grow(header,title);
        refresh = button(tr("刷新"),false,v->browse());
        header.addView(refresh);
        body.addView(header,MATCH,WRAP);
        location = text("",16,MINT);
        location.setEllipsize(TextUtils.TruncateAt.START);
        location.setSingleLine();
        location.setMinHeight(dp(50));
        body.addView(location,MATCH,WRAP);
        note = text("",14,DIM);
        note.setMinHeight(dp(36));
        body.addView(note,MATCH,WRAP);
        progress = new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        body.addView(progress,MATCH,dp(10));
        entries = row(true);
        listing = new ScrollView(this);
        listing.addView(entries,MATCH,WRAP);
        body.addView(listing,new LinearLayout.LayoutParams(MATCH,0,1));
        upload = button(tr("上传到当前文件夹"),true,v -> {
            Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
            choose(pick,PICK);
        });
        body.addView(upload,MATCH,dp(52));
        setContentView(body);
        if (saved == null) browse();
        else {
            idle();
            location.setText("MacPilot Share / " + TextUtils.join(" / ",path));
            note.setText(tr("点击刷新重新读取文件夹"));
        }
    }

    @Override protected void onSaveInstanceState(Bundle bundle){
        bundle.putStringArrayList("folder",path);
        bundle.putString("downloading",downloading);
        bundle.putInt("offset",offset);
        super.onSaveInstanceState(bundle);
    }

    private void choose(Intent intent, int code) {
        if (active != null) return;
        try { startActivityForResult(intent,code); }
        catch (android.content.ActivityNotFoundException ex) { problem(tr("无法打开系统文件选择器")); }
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code,result,data);
        if (result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        if (!"content".equals(uri.getScheme())) { problem(tr("无法访问此文件")); return; }
        if (code == PICK) start("put",null,uri);
        else if (code == SAVE && downloading != null) start("get",downloading,uri);
    }

    private void up() {
        if (active != null) {
            stopTransfer();
            problem(tr("操作已取消，下载目标可能有未完成的文件。"));
        } else if (path.isEmpty()) finish();
        else {
            path.remove(path.size()-1);
            offset = 0;
            browse();
        }
    }
    @Override public void onBackPressed(){ up(); }

    private void browse(){
        if (active != null) return;
        entries.removeAllViews();
        location.setText("MacPilot Share / " + TextUtils.join(" / ",path));
        start("list",null,null);
    }

    private void start(String op, String name, Uri uri){
        if (active != null) return;
        operation = op;
        try {
            active = new FileTransfer(this,op,path,offset,name,uri);
            back.setText(tr("取消"));
            refresh.setEnabled(false);
            upload.setEnabled(false);
            progress.setIndeterminate(true);
            progress.setVisibility(View.VISIBLE);
            note.setTextColor(DIM);
            note.setText(tr("正在连接 Mac…"));
            main.postDelayed(timeout,25000);
            active.start();
        } catch(Exception e) { failed(active,"pair"); }
    }

    private void idle() {
        main.removeCallbacks(timeout);
        active = null;
        refresh.setEnabled(true);
        upload.setEnabled(true);
        back.setText(tr("返回"));
        progress.setVisibility(View.INVISIBLE);
    }

    private void stopTransfer() {
        FileTransfer old = active;
        idle();
        if(old != null)old.cancel();
    }

    @Override protected void onStop(){
        if (active != null) {
            stopTransfer();
            problem(tr("操作已取消，下载目标可能有未完成的文件。"));
        }
        super.onStop();
    }

    void progress(FileTransfer task,long bytes,long size) {
        runOnUiThread(()->{
            if (active != task) return;
            main.removeCallbacks(timeout);
            main.postDelayed(timeout,25000);
            progress.setIndeterminate(size <= 0);
            if (size > 0) progress.setProgress((int)(bytes*100/size));
            String action = operation.equals("put") ? tr("上传中") : tr("下载中");
            note.setText(action + "   " + Formatter.formatFileSize(this,bytes)
                    + (size > 0 ? " / "+Formatter.formatFileSize(this,size) : ""));
        });
    }

    void complete(FileTransfer task, JSONObject result){
        runOnUiThread(()->{
            if (active != task) return;
            idle();
            if (operation.equals("put")) {
                notice = tr("上传完成");
                browse();
            } else if (operation.equals("get")) {
                note.setTextColor(MINT);
                note.setText(tr("已保存到手机"));
            } else {
                display(result.optJSONArray("entries"),result.optBoolean("more"));
            }
        });
    }

    private void display(JSONArray items, boolean more) {
        note.setTextColor(DIM);
        note.setText(notice.isEmpty() ? (items.length()==0 ? tr("文件夹为空") : tr("点文件下载 · 每个文件最多 50 MiB")) : notice);
        notice = "";
        if (offset > 0) entries.addView(button(tr("上一页"),false,v -> {
            if(active == null){offset = Math.max(0,offset-100);browse();}
        }),MATCH,WRAP);
        for (int i=0;i<items.length();i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            String name = item.optString("name");
            boolean directory = item.optBoolean("directory");
            long size = item.optLong("size");
            LinearLayout entry = row(false);
            entry.setMinimumHeight(dp(60));
            TextView label = text(name,16,directory ? MINT : WHITE);
            label.setMaxLines(2);
            label.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            label.setPadding(0,dp(9),dp(12),dp(9));
            grow(entry,label);
            entry.addView(text(directory ? tr("文件夹  ›") : Formatter.formatFileSize(this,size),13,DIM));
            entry.setFocusable(true);
            entry.setOnClickListener(v -> {
                if(active != null) return;
                if (directory) {
                    path.add(name);
                    offset = 0;
                    browse();
                } else if(size > FileTransfer.LIMIT) problem(tr("单个文件上限为 50 MiB。"));
                else {
                    downloading = name;
                    choose(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                            .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE,name),SAVE);
                }
            });
            entries.addView(entry,MATCH,WRAP);
        }
        if (more) entries.addView(button(tr("下一页"),false,v -> {
            if(active == null){offset += items.length();browse();}
        }),MATCH,WRAP);
        listing.scrollTo(0,0);
    }

    private void problem(String error){
        note.setTextColor(0xffffae93);
        note.setText(error);
    }

    void failed(FileTransfer task, String code) {
        runOnUiThread(()->{
            if (active != task) return;
            stopTransfer();
            notice = "";
            String error = switch (code) {
                case "disabled" -> tr("请在 MacPilot 主机设置中开启「文件收发」。");
                case "locked" -> tr("请先解锁 Mac。");
                case "pair", "revoked" -> tr("请先在首页重新配对。");
                case "busy" -> tr("另一台设备或传输正忙，请稍后再试。");
                case "path" -> tr("不支持此文件名或路径。");
                case "exists" -> tr("Mac 中已有同名文件，请改名后再上传。");
                case "size" -> tr("单个文件上限为 50 MiB。");
                case "changed" -> tr("文件已更改，请刷新后重试。");
                default -> tr("操作失败，请检查连接、文件权限及 Mac 主机版本。");
            };
            problem(error + ("get".equals(operation) ? tr("下载目标可能有未完成的文件。") : ""));
        });
    }
}
