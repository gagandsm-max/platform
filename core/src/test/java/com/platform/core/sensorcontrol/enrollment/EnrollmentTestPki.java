package com.platform.core.sensorcontrol.enrollment;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Set;

/**
 * Ephemeral test PKI. Keys are generated in the test process and are not live secrets.
 */
final class EnrollmentTestPki {

    private EnrollmentTestPki() {
    }

    static KeyPair sensorKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        return generator.generateKeyPair();
    }

    static String csrPem(KeyPair key) throws Exception {
        byte[] info = Der.sequence(
                Der.integer(0),
                Der.sequence(),
                key.getPublic().getEncoded(),
                Der.tlv(0xa0, new byte[0])
        );
        Signature signature = Signature.getInstance("SHA256withECDSA");
        signature.initSign(key.getPrivate());
        signature.update(info);
        byte[] request = Der.sequence(
                info,
                Der.sequence(Der.oid("1.2.840.10045.4.3.2")),
                Der.bitString(signature.sign())
        );
        return SensorCertificateSigner.pem("CERTIFICATE REQUEST", request);
    }

    static IssuedCa rsaCa(Path directory) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return writeCa(directory, generator.generateKeyPair(), "SHA256withRSA", true);
    }

    static IssuedCa ecCa(Path directory) throws Exception {
        return writeCa(directory, sensorKey(), "SHA256withECDSA", false);
    }

    private static IssuedCa writeCa(Path directory, KeyPair key, String algorithm, boolean rsa) throws Exception {
        Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        byte[] name = Der.sequence(Der.set(Der.sequence(Der.oid("2.5.4.3"), Der.utf8("platform-test-ca"))));
        byte[] tbs = Der.sequence(
                Der.explicit(0, Der.integer(2)),
                Der.integer(BigInteger.ONE),
                rsa
                        ? Der.sequence(Der.oid("1.2.840.113549.1.1.11"), Der.nul())
                        : Der.sequence(Der.oid("1.2.840.10045.4.3.2")),
                name,
                Der.sequence(Der.utcTime(now.minusSeconds(60)), Der.utcTime(now.plusSeconds(86400 * 400))),
                name,
                key.getPublic().getEncoded(),
                Der.explicit(3, Der.sequence(
                        Der.sequence(Der.oid("2.5.29.19"), Der.bool(true), Der.octetString(Der.sequence(Der.bool(true))))
                ))
        );
        Signature signature = Signature.getInstance(algorithm);
        signature.initSign(key.getPrivate());
        signature.update(tbs);
        byte[] certDer = Der.sequence(
                tbs,
                rsa
                        ? Der.sequence(Der.oid("1.2.840.113549.1.1.11"), Der.nul())
                        : Der.sequence(Der.oid("1.2.840.10045.4.3.2")),
                Der.bitString(signature.sign())
        );
        Path cert = directory.resolve("ca.crt");
        Path keyPath = directory.resolve("ca.key");
        Files.writeString(cert, SensorCertificateSigner.pem("CERTIFICATE", certDer));
        Files.writeString(keyPath, SensorCertificateSigner.pem("PRIVATE KEY", key.getPrivate().getEncoded()));
        Files.setPosixFilePermissions(keyPath, Set.of(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE));
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        X509Certificate certificate = (X509Certificate) factory.generateCertificate(Files.newInputStream(cert));
        certificate.verify(key.getPublic());
        return new IssuedCa(cert, keyPath, certificate);
    }

    static boolean isP256(java.security.PublicKey key) {
        return key instanceof ECPublicKey;
    }

    record IssuedCa(Path certificatePath, Path privateKeyPath, X509Certificate certificate) {
    }
}
