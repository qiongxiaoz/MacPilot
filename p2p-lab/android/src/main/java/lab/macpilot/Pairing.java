package lab.macpilot;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import javax.crypto.KeyAgreement;
import javax.crypto.Mac;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** A QR authenticates a single enrollment. Only the derived key is retained. */
final class Pairing {
    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;
    private final boolean trusted;
    final String origin, token;

    Pairing(String qr) { this(qr,false); }

    private Pairing(String qr, boolean stored) {
        String[] fields = qr.split("\\|", -1);
        if (fields.length!=4 || !fields[0].equals(stored ? "device07" : "lab07") || fields[1].length()>260 ||
                !fields[1].matches("https://(?:[a-z0-9][a-z0-9-]{0,62}\\.)+[a-z]{2,63}") ||
                !fields[2].matches("[0-9a-f]{64}") || !fields[3].matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException();
        trusted = stored;
        origin = fields[1];
        token = fields[2];
        key = new SecretKeySpec(decode(fields[3]), "AES");
    }

    boolean enrolled() { return trusted; }

    String exportRecord() {
        if (!trusted) throw new IllegalStateException("unverified invitation");
        return "device07|"+origin+"|"+token+"|"+hex(key.getEncoded());
    }

    static Pairing restore(String record) { return new Pairing(record,true); }

    Pairing withOrigin(String address) {
        if (!trusted || address.contains("|")) throw new IllegalArgumentException();
        return restore("device07|"+address+"|"+token+"|"+hex(key.getEncoded()));
    }

    static final class Join {
        final String box;
        final Pairing device;

        Join(String box, Pairing device) {
            this.box = box;
            this.device = device;
        }
    }

    boolean available(String id, String presence) throws GeneralSecurityException {
        return trusted && open(id,"presence",presence).equals("ready");
    }

    Join join(String id, String presence, String transport) throws GeneralSecurityException {
        if (trusted) {
            if (!available(id,presence)) throw new GeneralSecurityException();
            return new Join(seal(id,"join",transport),this);
        }
        String intro = open(id,"presence",presence);
        if (!intro.matches("pair\\|[0-9a-f]{182}")) throw new GeneralSecurityException();
        PublicKey mac = KeyFactory.getInstance("EC").generatePublic(
                new X509EncodedKeySpec(decode(intro.substring(5))));
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair local = generator.generateKeyPair();
        KeyAgreement exchange = KeyAgreement.getInstance("ECDH");
        exchange.init(local.getPrivate());
        exchange.doPhase(mac,true);

        // RFC 5869, HKDF-SHA256 with one 32-byte output block.
        byte[] prk = hmac(key.getEncoded(),exchange.generateSecret());
        byte[] deviceKey = hmac(prk,("lab07:pair:"+id+"\001").getBytes(StandardCharsets.US_ASCII));
        String request = transport+"|"+hex(local.getPublic().getEncoded());
        Pairing device = restore("device07|"+origin+"|"+token+"|"+hex(deviceKey));
        return new Join(seal(id,"join",request),device);
    }

    private static byte[] hmac(byte[] secret, byte[] data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret,"HmacSHA256"));
        return mac.doFinal(data);
    }

    String authorization(String stage, String id, String box) throws GeneralSecurityException {
        byte[] fresh = new byte[16];
        random.nextBytes(fresh);
        String suffix = (System.currentTimeMillis()/1000)+":"+hex(fresh);
        String value = "lab07:"+stage+":"+id+":"+(box==null ? "" : box)+":"+suffix;
        return "Lab07 "+suffix+":"+hex(hmac(decode(token),value.getBytes(StandardCharsets.US_ASCII)));
    }

    String round() {
        byte[] id = new byte[20];
        random.nextBytes(id);
        return hex(id);
    }

    private static String hex(byte[] data) {
        String alphabet = "0123456789abcdef";
        StringBuilder out = new StringBuilder(data.length * 2);
        for (byte b: data) out.append(alphabet.charAt((b & 255) >> 4)).append(alphabet.charAt(b & 15));
        return out.toString();
    }

    private static byte[] decode(String text) {
        if (text.length()%2!=0 || !text.matches("[0-9a-f]+")) throw new IllegalArgumentException();
        byte[] data = new byte[text.length()/2];
        for (int i=0; i<data.length; i++)
            data[i]=(byte)((Character.digit(text.charAt(2*i),16)<<4) | Character.digit(text.charAt(2*i+1),16));
        return data;
    }

    private Cipher cipher(int mode, byte[] nonce, String id, String stage) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128,nonce));
        cipher.updateAAD(("lab07:"+stage+":"+id).getBytes(StandardCharsets.US_ASCII));
        return cipher;
    }

    String seal(String id, String stage, String data) throws GeneralSecurityException {
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        return hex(nonce)+hex(cipher(Cipher.ENCRYPT_MODE,nonce,id,stage)
                .doFinal(data.getBytes(StandardCharsets.UTF_8)));
    }

    String open(String id, String stage, String box) throws GeneralSecurityException {
        if (box.length()<56 || box.length()>98360) throw new GeneralSecurityException();
        byte[] raw = decode(box);
        Cipher c = cipher(Cipher.DECRYPT_MODE,Arrays.copyOf(raw,12),id,stage);
        return new String(c.doFinal(raw,12,raw.length-12),StandardCharsets.UTF_8);
    }
}
