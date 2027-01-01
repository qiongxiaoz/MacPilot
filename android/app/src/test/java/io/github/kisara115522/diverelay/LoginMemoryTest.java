package io.github.kisara115522.diverelay;

import java.security.KeyPairGenerator;
import java.security.GeneralSecurityException;
import java.util.Arrays;

public final class LoginMemoryTest {
    private static DirectLoginState start(){
        var state=new DirectLoginState();
        state.opened();
        state.challenge("bd".repeat(32));
        state.unlockChallenge("ae".repeat(32));
        return state;
    }

    private static void rejected(Runnable action){
        try { action.run(); throw new AssertionError("unexpected credential access"); }
        catch(SecurityException expected) {}
    }

    public static void main(String[] args) throws Exception {
        var generator=KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        var keys=generator.generateKeyPair();
        var binding=new byte[32];
        String user="样例",password="a中! b";
        byte[] first=LoginEnvelope.seal(keys.getPublic(),binding,user,password);
        byte[] second=LoginEnvelope.seal(keys.getPublic(),binding,user,password);
        assert first.length==256 && !Arrays.equals(first,second);
        var login=LoginEnvelope.open(keys.getPrivate(),binding,first);
        assert user.equals(login.account) && password.equals(login.password);
        byte[] other=binding.clone();
        other[0]++;
        try {
            LoginEnvelope.open(keys.getPrivate(),other,first);
            throw new AssertionError("foreign pairing");
        }catch(GeneralSecurityException expected){}
        first[0]^=1;
        try {
            LoginEnvelope.open(keys.getPrivate(),binding,first);
            throw new AssertionError("damaged record");
        }catch(GeneralSecurityException expected){}
        rejected(start()::beginMemory); // no biometric
        var signed=start();
        signed.proof();
        rejected(signed::beginMemory); // no Mac permission confirmation
        var success=start();
        success.proof();
        success.status(1,true,false);
        success.beginMemory();
        success.stageMemory(second);
        assert Arrays.equals(success.accountReady(),second);
        rejected(success::beginMemory);
        var dismissed=start();
        dismissed.proof();
        dismissed.status(1,true,false);
        dismissed.beginMemory();
        dismissed.stageMemory(second);
        dismissed.close();
        rejected(dismissed::accountReady);
        var changed=start();
        changed.proof();
        changed.status(1,true,false);
        changed.beginMemory();
        changed.status(2,false,false);
        rejected(()->changed.stageMemory(second));
        var accountOnly=LoginEnvelope.seal(keys.getPublic(),binding,user,"");
        assert LoginEnvelope.open(keys.getPrivate(),binding,accountOnly).password.isEmpty();
        for(String invalid:new String[]{"a\nb","\u0000","密".repeat(22)}){
            try {
                LoginEnvelope.seal(keys.getPublic(),binding,user,invalid);
                throw new AssertionError("invalid input");
            } catch(GeneralSecurityException expected){}
        }
        System.out.println("Login memory OK");
    }
}
