package io.github.kisara115522.diverelay;

import android.content.Context;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.AtomicFile;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;

/** A single encrypted record per local pairing. No Android backup or cloud credential provider. */
final class LoginVault {
    private final Pairing pair;
    private final PublicKey publicKey;
    private final byte[] binding;

    private static String keyName(String alias){return alias+".account";}
    private static AtomicFile file(Context app,String alias){
        if(!alias.matches("skydive[.]mobile[.][a-zA-Z0-9-]+"))throw new SecurityException();
        return new AtomicFile(new File(app.getNoBackupFilesDir(),keyName(alias)));
    }
    static boolean hasSaved(Context app){
        String alias=Pairing.prefs(app).getString("alias",null);
        return alias!=null && alias.matches("skydive[.]mobile[.][a-zA-Z0-9-]+")
                && file(app,alias).getBaseFile().exists();
    }
    static boolean clear(Context app){
        String alias=Pairing.prefs(app).getString("alias",null);
        return alias==null || remove(app,alias);
    }
    static synchronized boolean remove(Context app,String alias){
        try {
            var record=file(app,alias);
            record.delete();
            var ks=Pairing.keys();
            ks.deleteEntry(keyName(alias));
            return !record.getBaseFile().exists() && !ks.containsAlias(keyName(alias));
        }catch(Exception unavailable){return false;}
    }

    // Run off the main thread, only after the per-operation biometric signature
    // and the Mac's first authenticated locked status. Never regenerate a login signer.
    LoginVault(Pairing pair) throws Exception {
        this.pair=pair;
        synchronized(LoginVault.class){
            if(Build.VERSION.SDK_INT<30 || !pair.canResume() || pair.pin.isEmpty() || pair.headscale())
                throw new SecurityException();
            var keys=Pairing.keys();
            var signer=keys.getCertificate(FingerprintLogin.name(pair.alias));
            if(signer==null)throw new SecurityException();
            var hash=MessageDigest.getInstance("SHA-256");
            hash.update(("MacPilot/login-memory/v1|"+pair.alias+"|"+pair.pin+"|").getBytes(StandardCharsets.UTF_8));
            binding=hash.digest(signer.getPublicKey().getEncoded());
            String name=keyName(pair.alias);
            var cert=keys.getCertificate(name);
            if(cert==null){
                file(pair.app,pair.alias).delete();
                var generator=KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA,"AndroidKeyStore");
                generator.initialize(new KeyGenParameterSpec.Builder(name,KeyProperties.PURPOSE_DECRYPT)
                        .setKeySize(2048)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                        .setDigests(KeyProperties.DIGEST_SHA256)
                        .setUserAuthenticationRequired(true)
                        .setUserAuthenticationParameters(15,KeyProperties.AUTH_BIOMETRIC_STRONG)
                        .build());
                publicKey=generator.generateKeyPair().getPublic();
            }else publicKey=cert.getPublicKey();
        }
    }

    LoginEnvelope read() throws Exception {
        synchronized(LoginVault.class){
            if(!pair.canResume())throw new SecurityException();
            var record=file(pair.app,pair.alias);
            if(!record.getBaseFile().exists())return null;
            if(record.getBaseFile().length()!=256)throw new IOException();
            PrivateKey key=(PrivateKey)Pairing.keys().getKey(keyName(pair.alias),null);
            return LoginEnvelope.open(key,binding,record.readFully());
        }
    }
    byte[] seal(String user,String password) throws Exception {
        if(!pair.canResume())throw new SecurityException();
        return LoginEnvelope.seal(publicKey,binding,user,password);
    }
    void commit(byte[] encrypted) throws Exception {
        synchronized(LoginVault.class){
            if(!pair.canResume() || encrypted.length!=256)throw new SecurityException();
            var cert=Pairing.keys().getCertificate(keyName(pair.alias));
            // The generated key and the certificate key can use different
            // provider classes. Compare the public encodings, not object identity.
            if(cert==null || !MessageDigest.isEqual(publicKey.getEncoded(),cert.getPublicKey().getEncoded()))
                throw new SecurityException();
            var record=file(pair.app,pair.alias);
            var out=record.startWrite();
            try {
                out.write(encrypted);
                record.finishWrite(out);
            }catch(Exception error){
                record.failWrite(out);
                throw error;
            }
        }
    }
}
