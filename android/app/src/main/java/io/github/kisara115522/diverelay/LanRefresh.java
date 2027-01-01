package io.github.kisara115522.diverelay;

import android.app.AlertDialog;
import android.widget.Toast;
import java.security.GeneralSecurityException;

import static io.github.kisara115522.diverelay.Language.tr;

/** A migration QR cannot enroll a new phone or replace its Android Keystore identity. */
final class LanRefresh {
    private static void invalid(MainActivity activity) {
        Toast.makeText(activity,tr("地址更新码无效或已过期，请在原 Mac 上重新生成。"),Toast.LENGTH_LONG).show();
    }

    static boolean handle(MainActivity activity,String raw,Runnable connect) {
        if (raw==null || !raw.trim().startsWith(LanRefreshProof.PREFIX+"|")) return false;
        String qr=raw.trim();
        Pairing current;
        LanRefreshProof update;
        try {
            current=new Pairing(activity,null);
            update=LanRefreshProof.verify(qr,current.pin,System.currentTimeMillis()/1000);
        } catch (GeneralSecurityException | IllegalArgumentException failed) {
            invalid(activity);
            return true;
        }
        new AlertDialog.Builder(activity)
                .setTitle(tr("更新局域网地址"))
                .setMessage(current.origin+"\n↓\n"+update.origin+"\n\n"+
                        tr("只更新已配对 Mac 的地址，保留原配对和授权。"))
                .setNegativeButton(tr("取消"),null)
                .setPositiveButton(tr("连接桌面"),(dialog,which) -> {
                    if (activity.isFinishing() || activity.isDestroyed() || activity.connecting || activity.live)
                        return;
                    try {
                        // Confirm time and pairing again. Once the pin changes this proof no longer verifies.
                        LanRefreshProof.verify(qr,current.pin,System.currentTimeMillis()/1000);
                        if (!current.canResume() || !Pairing.prefs(activity).edit()
                                .putString("origin",update.origin).putString("pin",update.pin).commit()) {
                            invalid(activity);
                            return;
                        }
                    } catch (GeneralSecurityException | IllegalArgumentException failed) {
                        invalid(activity);
                        return;
                    }
                    LoginVault.remove(activity,current.alias);
                    connect.run();
                }).show();
        return true;
    }
}
