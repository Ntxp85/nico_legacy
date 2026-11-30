package com.xp.nicoics.test;

import java.io.FileOutputStream;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Security;
import java.security.cert.X509Certificate;
import java.util.Date;

import org.bouncycastle.x509.X509V3CertificateGenerator;

/** One-off: writes /tmp/server-key.der (PKCS8) and /tmp/server-cert.der. */
public class GenCert {
    public static void main(String[] args) throws Exception {
        Security.addProvider(new org.bouncycastle.jce.provider.BouncyCastleProvider());
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        KeyPair kp = kpg.generateKeyPair();
        X509V3CertificateGenerator gen = new X509V3CertificateGenerator();
        gen.setSerialNumber(BigInteger.valueOf(System.currentTimeMillis()));
        javax.security.auth.x500.X500Principal name = new javax.security.auth.x500.X500Principal("CN=pipe.test");
        gen.setIssuerDN(name);
        gen.setSubjectDN(name);
        gen.setNotBefore(new Date(System.currentTimeMillis() - 86400000L));
        gen.setNotAfter(new Date(System.currentTimeMillis() + 365L * 86400000L));
        gen.setPublicKey(kp.getPublic());
        gen.setSignatureAlgorithm("SHA256WithRSAEncryption");
        X509Certificate cert = gen.generate(kp.getPrivate());
        write("/tmp/server-key.der", kp.getPrivate().getEncoded());
        write("/tmp/server-cert.der", cert.getEncoded());
        System.out.println("cert+key written");
    }
    static void write(String path, byte[] data) throws Exception {
        FileOutputStream f = new FileOutputStream(path);
        f.write(data); f.close();
    }
}
