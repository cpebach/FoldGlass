package com.foldglass;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;

/** This app's ADB identity: an RSA key and the self-signed certificate that TLS needs around it. */
final class AdbKey {
    final PrivateKey key;
    final Certificate cert;

    private AdbKey(PrivateKey key, Certificate cert) { this.key = key; this.cert = cert; }

    static AdbKey load(File f) throws Exception {
        KeyFactory kf = KeyFactory.getInstance("RSA");
        PrivateKey k;
        if (f.exists()) {
            k = kf.generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(f.toPath())));
        } else {
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            k = g.generateKeyPair().getPrivate();
            File tmp = new File(f.getPath() + ".tmp");
            try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(k.getEncoded()); }
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
        RSAPrivateCrtKey r = (RSAPrivateCrtKey) k;
        return new AdbKey(k, certificate(k, kf.generatePublic(new RSAPublicKeySpec(r.getModulus(), r.getPublicExponent()))));
    }

    /** adbd compares only the public key, so everything else is a fixed minimum. */
    private static Certificate certificate(PrivateKey k, PublicKey pub) throws Exception {
        byte[] alg = der(0x30, new byte[]{6, 9, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 1, 1, 11}, new byte[]{5, 0});
        byte[] name = der(0x30, der(0x31, der(0x30, new byte[]{6, 3, 0x55, 4, 3}, der(0x0c, ascii("FoldGlass")))));
        byte[] tbs = der(0x30, der(0xa0, new byte[]{2, 1, 2}), new byte[]{2, 1, 1}, alg, name,
                der(0x30, der(0x17, ascii("240101000000Z")), der(0x17, ascii("490101000000Z"))), name, pub.getEncoded());
        Signature s = Signature.getInstance("SHA256withRSA");
        s.initSign(k);
        s.update(tbs);
        byte[] cert = der(0x30, tbs, alg, der(0x03, new byte[]{0}, s.sign()));
        return CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(cert));
    }

    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }

    private static byte[] der(int tag, byte[]... parts) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream(), out = new ByteArrayOutputStream();
        for (byte[] p : parts) body.write(p);
        int n = body.size();
        out.write(tag);
        if (n >= 256) { out.write(0x82); out.write(n >> 8); } else if (n >= 128) out.write(0x81);
        out.write(n);
        body.writeTo(out);
        return out.toByteArray();
    }
}
