package lab.macpilot;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

final class DeviceKeys implements TrustedDevice.Keys {
    private static final String ALIAS="macpilot.p2plab.device.v1";

    private KeyStore open() throws GeneralSecurityException, IOException {
        KeyStore store=KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        return store;
    }

    @Override public SecretKey get(boolean create) throws GeneralSecurityException, IOException {
        KeyStore store=open();
        if (store.containsAlias(ALIAS)) {
            SecretKey key=(SecretKey)store.getKey(ALIAS,null);
            if (key==null) throw new GeneralSecurityException();
            return key;
        }
        if (!create) throw new GeneralSecurityException();
        KeyGenerator generator=KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,"AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build());
        return generator.generateKey();
    }

    @Override public void forget() throws GeneralSecurityException, IOException {
        open().deleteEntry(ALIAS);
    }
}
