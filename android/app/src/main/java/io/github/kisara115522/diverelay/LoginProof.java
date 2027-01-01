package io.github.kisara115522.diverelay;

import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.security.SignatureException;
import java.util.Base64;

/** One phone login challenge, separate from the automatic pairing proof. */
final class LoginProof {
    private final String nonce;
    private Signature operation;

    LoginProof(String nonce,Signature operation){
        if(nonce==null || !nonce.matches("[a-f0-9]{64}") || operation==null)throw new IllegalArgumentException();
        this.nonce=nonce;
        this.operation=operation;
    }

    boolean cancel(){
        if(operation==null)return false;
        operation=null;
        return true;
    }

    String complete(Signature authenticated) throws SignatureException {
        Signature expected=operation;
        operation=null;
        if(authenticated==null || authenticated!=expected)throw new SignatureException();
        authenticated.update(("MacPilot/login/v1|"+nonce).getBytes(StandardCharsets.US_ASCII));
        return Base64.getEncoder().encodeToString(authenticated.sign());
    }
}
