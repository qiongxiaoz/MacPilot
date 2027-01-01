package lab.macpilot;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;

public class TrustedDeviceTest {
    static final class Keys implements TrustedDevice.Keys {
        SecretKey key;
        public SecretKey get(boolean create) throws GeneralSecurityException {
            if (key==null && create) key=KeyGenerator.getInstance("AES").generateKey();
            if (key==null) throw new GeneralSecurityException();
            return key;
        }
        public void forget() { key=null; }
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("lab-trust").toFile();
        File file = new File(dir,"trust");
        try {
            Keys keys = new Keys();
            TrustedDevice first = new TrustedDevice(file,keys);
            if (first.load()!=null) throw new AssertionError();
            String record = "synthetic paired device for persistence test";
            first.save(null,record);
            TrustedDevice restarted = new TrustedDevice(file,keys);
            if (!record.equals(restarted.load())) throw new AssertionError();
            byte[] stored = Files.readAllBytes(file.toPath());
            if (new String(stored,StandardCharsets.ISO_8859_1).contains(record))
                throw new AssertionError("record was saved in plaintext");
            try {
                restarted.save(null,"unconfirmed replacement");
                throw new AssertionError("overwrote the current device");
            } catch (GeneralSecurityException expected) {}
            restarted.save(record,"changed origin");
            if (!"changed origin".equals(first.load())) throw new AssertionError();
            stored[stored.length-1]^=1;
            Files.write(file.toPath(),stored);
            try {
                restarted.save(null,"corrupt record replacement");
                throw new AssertionError("replaced a damaged record");
            } catch (GeneralSecurityException expected) {}
            if (!Arrays.equals(stored,Files.readAllBytes(file.toPath()))) throw new AssertionError();
            restarted.forget();
            if (first.load()!=null || keys.key!=null) throw new AssertionError();
            first.save(null,"new device");
            stored[stored.length-1]^=1;
            Files.write(file.toPath(),stored);
            try {
                restarted.load();
                throw new AssertionError("accepted an old record");
            } catch (GeneralSecurityException expected) {}
        } finally {
            Files.deleteIfExists(file.toPath());
            Files.delete(dir.toPath());
        }
    }
}
