package lab.macpilot;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.security.GeneralSecurityException;

/** Encrypted in MacPilot's app-private storage and its own Android Keystore namespace. */
public final class DirectStore {
    private DirectStore() {}

    private static TrustedDevice store(Context context) {
        return new TrustedDevice(new File(context.getNoBackupFilesDir(),"direct-device"),new DeviceKeys());
    }

    public static synchronized String load(Context context,String alias) {
        try {
            return DirectRecord.forAlias(alias,store(context).load());
        } catch (IOException | GeneralSecurityException | RuntimeException unavailable) {
            return null;
        }
    }

    public static synchronized void save(Context context,String alias,String record)
            throws IOException, GeneralSecurityException {
        String next=DirectRecord.encode(alias,record);
        TrustedDevice device=store(context);
        String previous=device.load();
        if (!next.equals(previous)) device.save(previous,next);
    }

    public static synchronized void forget(Context context) throws IOException, GeneralSecurityException {
        store(context).forget();
    }
}
