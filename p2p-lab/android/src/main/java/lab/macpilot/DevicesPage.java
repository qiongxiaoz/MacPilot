package lab.macpilot;

import android.app.AlertDialog;
import android.graphics.Color;
import android.net.Network;
import android.text.InputType;
import android.view.View;
import android.widget.*;
import java.net.SocketException;
import java.security.GeneralSecurityException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Foreground discovery only. The page never starts a desktop in the background. */
final class DevicesPage {
    private final Lab app;
    private final TrustedDevice store;
    private final ExecutorService disk=Executors.newSingleThreadExecutor();
    private final LinearLayout root;
    private final int pad;
    private int generation;
    private Thread probe;
    private boolean active;

    DevicesPage(Lab app,TrustedDevice store) {
        this.app=app;
        this.store=store;
        pad=(int)(24*app.getResources().getDisplayMetrics().density);
        ScrollView scroll=new ScrollView(app);
        scroll.setBackgroundColor(0xff0c1821);
        root=new LinearLayout(app);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad,pad*2,pad,pad*2);
        scroll.addView(root);
        app.setContentView(scroll);
    }

    void resume() {
        active=true;
        update(null,null);
    }

    void pause() {
        active=false;
        cancelProbe();
    }

    void close() {
        pause();
        disk.shutdown();
    }

    private void cancelProbe() {
        generation++;
        if (probe!=null) probe.interrupt();
        probe=null;
    }

    private TextView text(String value,int size,int color) {
        TextView t=new TextView(app);
        t.setText(value);
        t.setTextColor(color);
        t.setTextSize(size);
        t.setPadding(0,pad/3,0,pad/3);
        root.addView(t);
        return t;
    }

    private void heading(String title) {
        root.removeAllViews();
        text("MACPILOT    /    P2P LAB    0.7",14,0xff83e8cf);
        text(title,26,Color.WHITE);
    }

    private Button button(String title,View.OnClickListener action) {
        Button b=new Button(app);
        b.setText(title);
        b.setAllCaps(false);
        b.setOnClickListener(action);
        root.addView(b);
        return b;
    }

    // Serialize edits with reads. A late result may never replace the scanner or viewer.
    private void update(Pairing original,Pairing replacement) {
        if (!active) return;
        cancelProbe();
        int stamp=generation;
        heading("正在读取配对…");
        disk.execute(()->{
            try {
                if (original!=null) store.save(original.exportRecord(),replacement.exportRecord());
                String saved=store.load();
                Pairing pair=saved==null ? null : Pairing.restore(saved);
                app.runOnUiThread(()->{
                    if (stamp!=generation) return;
                    if (pair==null) unpaired();
                    else paired(pair);
                });
            } catch (Exception e) {
                app.runOnUiThread(()->{
                    if (stamp==generation) storageError();
                });
            }
        });
    }

    private void storageError() {
        heading("配对记录暂不可用");
        text("请重试。若记录已损坏，可先忘记这台 Mac，再重新配对。",16,0xffd0e6f2);
        button("重试",v->resume());
        button("忘记这台 Mac",v->forget());
    }

    private void unpaired() {
        heading("无线连接 Mac");
        text("仅扫描你自己 Mac 上的 Lab 二维码。确认连接后，手机会保存这台 Mac，下次可直接连接。",17,0xffd0e6f2);
        button("扫描 Mac 配对码",v->app.scan());
        text("画面与声音仅直连。操控和麦克风默认关闭。",14,0xff88a4b5);
    }

    private void paired(Pairing pair) {
        heading("已配对的 Mac");
        TextView state=text("",17,0xff83e8cf);
        button("连接 Mac",v->app.paired(pair));
        Button refresh=button("刷新状态",null);
        refresh.setOnClickListener(v->discover(pair,state,refresh));
        text("操控和麦克风默认关闭，仅在你主动连接后共享画面。",14,0xff88a4b5);
        text(pair.origin,15,0xffd0e6f2);
        button("更改信令地址",v->changeOrigin(pair));
        button("忘记这台 Mac",v->forget());
        discover(pair,state,refresh);
    }

    private void discover(Pairing pair,TextView state,Button refresh) {
        cancelProbe();
        int stamp=generation;
        state.setText("正在查询 Mac 状态…");
        refresh.setEnabled(false);
        probe=new Thread(()->{
            String message;
            try {
                Network network=app.activeNetwork();
                message=Online.available(pair,network) ? "Mac 在线" : "Mac 离线或忙碌";
            } catch (SecurityException | GeneralSecurityException e) {
                message="身份验证失败，请检查信令地址和 Mac 授权";
            } catch (SocketException e) {
                message="请检查网络，确认手机 VPN 已关闭";
            } catch (Exception e) {
                message="信令服务暂不可用，请检查地址或刷新";
            }
            String result=message;
            app.runOnUiThread(()->{
                if (generation!=stamp) return;
                state.setText(result);
                refresh.setEnabled(true);
            });
        },"lab-presence");
        probe.start();
    }

    private void changeOrigin(Pairing pair) {
        EditText input=new EditText(app);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI |
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setText(pair.origin);
        input.setSelectAllOnFocus(true);
        input.setSaveEnabled(false);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        AlertDialog dialog=new AlertDialog.Builder(app).setTitle("更改信令地址")
                .setMessage("仅填写自己信任的 HTTPS 域名。保存后将使用新地址查询这台 Mac，已有配对保持不变。")
                .setView(input).setNegativeButton("取消",null).setPositiveButton("保存",null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            try {
                Pairing changed=pair.withOrigin(input.getText().toString().trim());
                dialog.dismiss();
                update(pair,changed);
            } catch (Exception e) {
                input.setError("请输入完整的 https:// 域名，不含路径和端口");
            }
        });
    }

    private void forget() {
        new AlertDialog.Builder(app).setTitle("忘记这台 Mac？")
                .setMessage("将清除本机保存的配对。请同时在 Mac 撤销这次授权，之后才能重新扫码。")
                .setNegativeButton("取消",null).setPositiveButton("忘记",(d,which)->{
                    cancelProbe();
                    int stamp=generation;
                    heading("正在清除配对…");
                    disk.execute(()->{
                        try {
                            store.forget();
                            app.runOnUiThread(()->{ if (generation==stamp) unpaired(); });
                        } catch (Exception e) {
                            app.runOnUiThread(()->{ if (generation==stamp) storageError(); });
                        }
                    });
                }).show();
    }
}
