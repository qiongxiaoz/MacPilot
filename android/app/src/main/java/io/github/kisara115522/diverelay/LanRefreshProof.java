package io.github.kisara115522.diverelay;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;

/** A new LAN address must be signed by the exact certificate already pinned on this phone. */
final class LanRefreshProof {
    static final String PREFIX="macpilot-lan-v1";
    final String origin,pin;

    private LanRefreshProof(String origin,String pin) {
        this.origin=origin;
        this.pin=pin;
    }

    static LanRefreshProof verify(String raw,String oldPin,long now) throws GeneralSecurityException {
        if (raw.length()>2048 || oldPin==null || !oldPin.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException();
        String[] fields=raw.split("[|]",-1);
        if (fields.length!=7 || !fields[0].equals(PREFIX) ||
                !fields[2].matches("[a-f0-9]{64}") || fields[2].equals(oldPin) ||
                !fields[3].matches("[0-9]{10}") || !fields[4].matches("[a-f0-9]{32}"))
            throw new IllegalArgumentException();
        long issued=Long.parseLong(fields[3]);
        if (now<issued || now-issued>=300) throw new IllegalArgumentException();
        URI uri=URI.create(fields[1]);
        String host=uri.getHost();
        if (host==null || !LanIdentity.isPrivateHost(host) || host.startsWith("100.") ||
                uri.getPort()<1024 || uri.getPort()>65535 ||
                !fields[1].equals("https://"+host+":"+uri.getPort()))
            throw new IllegalArgumentException();

        byte[] der=Base64.getDecoder().decode(fields[5]);
        byte[] digest=MessageDigest.getInstance("SHA-256").digest(der);
        for (int i=0;i<digest.length;i++)
            if ((digest[i]&255)!=Integer.parseInt(oldPin.substring(i*2,i*2+2),16))
                throw new GeneralSecurityException();
        X509Certificate cert=(X509Certificate)CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
        if (!Arrays.equals(der,cert.getEncoded())) throw new GeneralSecurityException();
        cert.checkValidity(new Date(now*1000));
        cert.verify(cert.getPublicKey());
        Signature proof=Signature.getInstance("SHA256withECDSA");
        proof.initVerify(cert.getPublicKey());
        proof.update(raw.substring(0,raw.lastIndexOf('|')).getBytes(StandardCharsets.US_ASCII));
        if (!proof.verify(Base64.getDecoder().decode(fields[6]))) throw new GeneralSecurityException();
        return new LanRefreshProof(fields[1],fields[2]);
    }
}
