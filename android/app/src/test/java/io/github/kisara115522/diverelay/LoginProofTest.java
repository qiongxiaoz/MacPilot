package io.github.kisara115522.diverelay;

import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.SignatureException;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;

/** Standalone protocol checks. Android holds the real signing operation in a CryptoObject. */
public final class LoginProofTest {
    public static void main(String[] args) throws Exception {
        var generator=KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        var key=generator.generateKeyPair();
        Signature operation=Signature.getInstance("SHA256withECDSA");
        operation.initSign(key.getPrivate());
        String nonce="ad".repeat(32);
        LoginProof proof=new LoginProof(nonce,operation);
        byte[] signature=Base64.getDecoder().decode(proof.complete(operation));
        Signature verifier=Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(key.getPublic());
        verifier.update(("MacPilot/login/v1|"+nonce).getBytes(StandardCharsets.US_ASCII));
        if(!verifier.verify(signature))throw new AssertionError("wrong challenge signature");
        verifier.update(("DiveRelay/v1|"+nonce).getBytes(StandardCharsets.US_ASCII));
        if(verifier.verify(signature))throw new AssertionError("reused as ordinary pairing");
        rejected(proof,operation);
        Signature other=Signature.getInstance("SHA256withECDSA");
        other.initSign(key.getPrivate());
        LoginProof wrong=new LoginProof(nonce,operation);
        rejected(wrong,other);
        rejected(wrong,operation);
        LoginProof cancelled=new LoginProof(nonce,operation);
        if(!cancelled.cancel() || cancelled.cancel() || proof.cancel())throw new AssertionError("cancel twice");
        rejected(cancelled,operation);
        for(String bad:new String[]{"",nonce.substring(1),nonce+"f",nonce.toUpperCase(),nonce+"\n","0".repeat(63)+"g"}){
            try {
                new LoginProof(bad,operation);
                throw new AssertionError("invalid challenge accepted");
            } catch(IllegalArgumentException expected) {}
        }
    }

    private static void rejected(LoginProof proof,Signature operation) throws Exception {
        try {
            proof.complete(operation);
            throw new AssertionError("stale or mismatched authentication accepted");
        } catch (SignatureException expected) {}
    }
}
