package lab.macpilot;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.util.Objects;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** A single encrypted pairing record. Keys live outside the app's files. */
final class TrustedDevice {
    interface Keys {
        SecretKey get(boolean create) throws GeneralSecurityException, IOException;
        void forget() throws GeneralSecurityException, IOException;
    }

    private static final Object LOCK = new Object();
    private final File file;
    private final Keys keys;

    TrustedDevice(File file, Keys keys) {
        this.file=file;
        this.keys=keys;
    }

    String load() throws GeneralSecurityException, IOException {
        synchronized(LOCK) {
            if (Files.notExists(file.toPath())) return null;
            if (file.length()<=28 || file.length()>8192) throw new IOException();
            byte[] sealed=Files.readAllBytes(file.toPath());
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE,keys.get(false),new GCMParameterSpec(128,sealed,0,12));
            return new String(cipher.doFinal(sealed,12,sealed.length-12),StandardCharsets.UTF_8);
        }
    }

    void forget() throws GeneralSecurityException, IOException {
        synchronized(LOCK) {
            keys.forget();
            Files.deleteIfExists(file.toPath());
        }
    }

    void save(String expected,String record) throws IOException, GeneralSecurityException {
        synchronized(LOCK) {
            if (!Objects.equals(load(),expected)) throw new GeneralSecurityException();
            Cipher cipher=Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE,keys.get(expected==null));
            byte[] iv=cipher.getIV();
            byte[] encrypted=cipher.doFinal(record.getBytes(StandardCharsets.UTF_8));
            if (iv.length!=12 || encrypted.length<=16 || iv.length+encrypted.length>8192)
                throw new GeneralSecurityException();
            File next=File.createTempFile("paired-", ".tmp",file.getParentFile());
            try {
                Files.write(next.toPath(),ByteBuffer.allocate(iv.length+encrypted.length)
                    .put(iv).put(encrypted).array());
                Files.move(next.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(next.toPath());
            }
        }
    }
}
