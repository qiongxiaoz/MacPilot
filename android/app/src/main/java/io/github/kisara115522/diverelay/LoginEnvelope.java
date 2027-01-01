package io.github.kisara115522.diverelay;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;

/** Only the encrypted record can be persisted. No credentials in toString or error messages. */
final class LoginEnvelope {
    final String account,password;

    private LoginEnvelope(String account,String password){
        this.account=account;
        this.password=password;
    }

    private static Cipher cipher(int mode,Key key) throws GeneralSecurityException {
        Cipher cipher=Cipher.getInstance("RSA/ECB/OAEPPadding");
        // Explicit MGF1 digest for interoperability with AndroidKeyStore on API 30+.
        cipher.init(mode,key,new OAEPParameterSpec("SHA-256","MGF1",MGF1ParameterSpec.SHA1,
                PSource.PSpecified.DEFAULT));
        return cipher;
    }

    private static void check(String value) throws GeneralSecurityException {
        if(value.length()>63 || value.codePoints().anyMatch(c->Character.isISOControl(c)
                || c==0x2028 || c==0x2029 || Character.getType(c)==Character.SURROGATE))
            throw new GeneralSecurityException();
    }

    // The ARD limit is 63 UTF-8 bytes per field. The public key lets the user
    // finish entering the form without extending the biometric unlock window.
    static byte[] seal(PublicKey key,byte[] binding,String account,String password)
            throws GeneralSecurityException {
        check(account);
        check(password);
        byte[] user=account.getBytes(StandardCharsets.UTF_8), secret=password.getBytes(StandardCharsets.UTF_8);
        byte[] plain=new byte[32+1+user.length+secret.length];
        try {
            if(binding.length!=32 || user.length==0 || user.length>63 || secret.length>63)
                throw new GeneralSecurityException();
            ByteBuffer.wrap(plain).put(binding).put((byte)user.length).put(user).put(secret);
            return cipher(Cipher.ENCRYPT_MODE,key).doFinal(plain);
        } finally {
            Arrays.fill(plain,(byte)0);
            Arrays.fill(user,(byte)0);
            Arrays.fill(secret,(byte)0);
        }
    }

    static LoginEnvelope open(PrivateKey key,byte[] binding,byte[] sealed)
            throws GeneralSecurityException {
        if(sealed.length!=256 || binding.length!=32)throw new GeneralSecurityException();
        byte[] plain=cipher(Cipher.DECRYPT_MODE,key).doFinal(sealed);
        try {
            if(plain.length<34 || !MessageDigest.isEqual(binding,Arrays.copyOf(plain,32)))
                throw new GeneralSecurityException();
            int user=plain[32]&255,secret=plain.length-33-user;
            if(user==0 || user>63 || secret<0 || secret>63)throw new GeneralSecurityException();
            String account=new String(plain,33,user,StandardCharsets.UTF_8);
            String password=new String(plain,33+user,secret,StandardCharsets.UTF_8);
            check(account);
            check(password);
            return new LoginEnvelope(account,password);
        } finally {Arrays.fill(plain,(byte)0);}
    }
}
