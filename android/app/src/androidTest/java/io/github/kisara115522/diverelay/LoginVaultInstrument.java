package io.github.kisara115522.diverelay;

import android.app.Instrumentation;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/** Opt-in: fresh emulator only, with an enrolled test fingerprint. No network. */
final class LoginVaultInstrument {
    static void verify(Instrumentation run,MainActivity app) throws Exception {
        if(!android.os.Build.FINGERPRINT.startsWith("generic") &&
                !android.os.Build.MODEL.contains("sdk_gphone") &&
                !android.os.Build.HARDWARE.startsWith("ranchu"))throw new AssertionError("test emulator required");
        if(!Pairing.prefs(app).getAll().isEmpty())throw new AssertionError("fresh app required");
        var seed=new Pairing(app,"https://10.0.2.2:8443/#"+"b".repeat(32)+"."+"ac".repeat(32));
        seed.hello();
        seed.ready();
        try{
            var pair=new Pairing(app,null);
            if(FingerprintLogin.publicKey(pair)==null)throw new AssertionError("test biometric unavailable");
            var vault=new LoginVault(pair);
            if(vault.read()!=null)throw new AssertionError("unexpected stored login");
            byte[] encrypted=vault.seal("sample","test-only");
            vault.commit(encrypted);
            if(!LoginVault.hasSaved(app))throw new AssertionError("write failed");
            var proof=new LinkedBlockingQueue<Boolean>();
            run.runOnMainSync(()->FingerprintLogin.authenticate(app,pair,"ba".repeat(32),
                    signature->proof.offer(true),()->proof.offer(false)));
            if(!Boolean.TRUE.equals(proof.poll(30,TimeUnit.SECONDS)))throw new AssertionError("signing");
            var reopened=new LoginVault(pair);
            var info=reopened.read();
            if(!"sample".equals(info.account) || !"test-only".equals(info.password))
                throw new AssertionError("read after biometric");
            reopened.commit(reopened.seal("sample",""));
            if(!new LoginVault(pair).read().password.isEmpty())throw new AssertionError("account only");
            if(!LoginVault.clear(app) || LoginVault.hasSaved(app))throw new AssertionError("forget");
            var fresh=new LoginVault(pair);
            fresh.commit(fresh.seal("sample",""));
            if(fresh.read()==null)throw new AssertionError("re-enroll");
            Thread.sleep(16500);
            try {
                fresh.read();
                throw new AssertionError("decrypted after biometric window expired");
            }catch(android.security.keystore.UserNotAuthenticatedException expected){}
            Pairing.forget(app);
            if(LoginVault.hasSaved(app) || Pairing.keys().containsAlias(pair.alias+".account"))
                throw new AssertionError("unpair left data");
            try{
                fresh.commit(encrypted);
                throw new AssertionError("obsolete pairing restored data");
            }catch(SecurityException expected){}
        } finally {
            if(seed.alias.equals(Pairing.prefs(app).getString("alias",null)))Pairing.forget(app);
            Pairing.prefs(app).edit().commit(); // wait for apply before the test process exits
        }
    }
}
