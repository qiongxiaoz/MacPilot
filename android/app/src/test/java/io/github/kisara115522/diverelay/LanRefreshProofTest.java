package io.github.kisara115522.diverelay;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.security.GeneralSecurityException;

/** Read a temporary Python-generated old pin and QR from stdin. */
public final class LanRefreshProofTest {
    private static void reject(String qr,String old,long now) {
        try {
            LanRefreshProof.verify(qr,old,now);
            throw new AssertionError("unsafe update accepted");
        } catch (GeneralSecurityException | IllegalArgumentException expected) {}
    }

    public static void main(String[] args) throws Exception {
        BufferedReader reader=new BufferedReader(new InputStreamReader(System.in));
        String old=reader.readLine(), qr=reader.readLine();
        String[] parts=qr.split("[|]");
        long now=Long.parseLong(parts[3]);
        LanRefreshProof proof=LanRefreshProof.verify(qr,old,now+299);
        if (!proof.origin.equals(parts[1]) || !proof.pin.equals(parts[2])) throw new AssertionError();
        reject(qr,proof.pin,now); // already updated
        reject(qr,"",now);
        reject(qr,old,now-1);
        reject(qr,old,now+300);
        reject(qr+"|extra",old,now);
        reject(qr.replace(parts[1],"https://10.2.3.4:9876"),old,now);
        reject(qr.replace(parts[1],"https://example.org:9876"),old,now);
        reject(qr.replace(parts[2],"0".repeat(64)),old,now);
        reject(qr.replace(parts[4],"0".repeat(32)),old,now);
        reject(qr.replace(parts[5],"YQ=="),old,now);
        reject(qr.replace(parts[6],"YQ=="),old,now);
    }
}
