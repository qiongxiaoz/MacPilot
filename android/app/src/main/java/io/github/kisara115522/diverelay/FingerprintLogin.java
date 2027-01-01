package io.github.kisara115522.diverelay;

import static io.github.kisara115522.diverelay.Language.tr;

import android.app.Activity;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.CancellationSignal;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;

import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.util.function.Consumer;

/** Each login requires a new biometric authorization, independent of automatic resume. */
final class FingerprintLogin extends BiometricPrompt.AuthenticationCallback {
    static String name(String alias){return alias+".login";}

    static synchronized void forget(String alias){
        try {Pairing.keys().deleteEntry(name(alias));} catch(Exception ignored) {}
    }

    // Called only on the TLS desktop connection worker, never to regenerate a key during login.
    static synchronized String publicKey(Pairing pair){
        try {
            if(!pair.canResume())return null;
            String alias=name(pair.alias);
            var cert=Pairing.keys().getCertificate(alias);
            if(cert!=null)return Pairing.publicPoint((ECPublicKey)cert.getPublicKey());
            if(Build.VERSION.SDK_INT>=30 && pair.app.getSystemService(BiometricManager.class)
                    .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG)!=BiometricManager.BIOMETRIC_SUCCESS)
                return null;
            var spec=new KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setUserAuthenticationRequired(true)
                .setInvalidatedByBiometricEnrollment(true);
            // API 29 already defaults to biometric authorization for each individual operation.
            if(Build.VERSION.SDK_INT>=30)spec.setUserAuthenticationParameters(0,KeyProperties.AUTH_BIOMETRIC_STRONG);
            var generator=KeyPairGenerator.getInstance("EC","AndroidKeyStore");
            generator.initialize(spec.build());
            return Pairing.publicPoint((ECPublicKey)generator.generateKeyPair().getPublic());
        } catch(Exception unavailable) {
            // Missing biometrics must never disable normal LAN pairing and desktop streaming.
            return null;
        }
    }

    private static synchronized Signature operation(Pairing pair) throws Exception {
        Signature signer=Signature.getInstance("SHA256withECDSA");
        try {
            signer.initSign((PrivateKey)Pairing.keys().getKey(name(pair.alias),null));
        } catch(KeyPermanentlyInvalidatedException invalid) {
            // New enrollments require a fresh LAN key and a new local grant by the Mac owner.
            LoginVault.remove(pair.app,pair.alias);
            forget(pair.alias);
            throw invalid;
        }
        return signer;
    }

    private final Activity app;
    private final Pairing pair;
    private final Consumer<String> signed;
    private final Runnable failed;
    private final CancellationSignal cancel=new CancellationSignal();
    private LoginProof proof;
    private boolean finished;

    private FingerprintLogin(Activity app,Pairing pair,Consumer<String> signed,Runnable failed){
        this.app=app;
        this.pair=pair;
        this.signed=signed;
        this.failed=failed;
    }

    // Main thread. The dialog owns cancellation on dismissal, timeout or backgrounding.
    static Runnable authenticate(Activity app,Pairing pair,String nonce,Consumer<String> signed,Runnable failed){
        var login=new FingerprintLogin(app,pair,signed,failed);
        app.getMainExecutor().execute(()->login.start(nonce));
        return login::cancel;
    }

    private boolean current(){
        return !app.isFinishing() && !app.isDestroyed() && pair.canResume();
    }

    private void start(String nonce){
        if(finished)return;
        try {
            if(!current()){reject();return;}
            Signature signer=operation(pair);
            proof=new LoginProof(nonce,signer);
            var builder=new BiometricPrompt.Builder(app)
                .setTitle(tr("验证身份以登录 Mac"))
                .setSubtitle(pair.uri.getHost())
                .setDescription(LoginVault.hasSaved(app) ?
                        tr("验证后使用这部手机保存的登录信息连接此 Mac。") :
                        tr("验证通过后，请在系统登录窗口输入 Mac 账户密码。"))
                .setNegativeButton(tr("取消"),app.getMainExecutor(),(d,i)->reject());
            if(Build.VERSION.SDK_INT>=30)builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG);
            builder.build().authenticate(new BiometricPrompt.CryptoObject(signer),cancel,app.getMainExecutor(),this);
        } catch(Exception unavailable){reject();}
    }

    private void cancel(){
        if(finished)return;
        finished=true;
        if(proof!=null)proof.cancel();
        cancel.cancel();
    }

    private void reject(){
        if(finished)return;
        cancel();
        failed.run();
    }

    @Override public void onAuthenticationError(int errorCode,CharSequence error){reject();}

    @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result){
        if(finished)return;
        String value;
        try {
            if(!current()){reject();return;}
            value=proof.complete(result.getCryptoObject().getSignature());
        } catch(Exception invalid){reject();return;}
        finished=true;
        signed.accept(value);
    }
}
