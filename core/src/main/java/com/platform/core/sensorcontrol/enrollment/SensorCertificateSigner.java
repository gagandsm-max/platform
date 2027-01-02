package com.platform.core.sensorcontrol.enrollment;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;

/**
 * Signs a proven Sensor public key with the deployment CA.
 * The CA private key is read from a configured file and is never returned.
 */
@Component
public class SensorCertificateSigner {

    static final int MAX_CERTIFICATE_PEM_CHARS = 16384;
    static final int MAX_CA_BUNDLE_CHARS = 65536;
    private static final Duration VALIDITY = Duration.ofDays(90);
    private static final Duration BACKDATE = Duration.ofMinutes(5);
    private static final String CN_OID = "2.5.4.3";
    private static final String BASIC_CONSTRAINTS = "2.5.29.19";
    private static final String KEY_USAGE = "2.5.29.15";
    private static final String EXT_KEY_USAGE = "2.5.29.37";
    private static final String CLIENT_AUTH = "1.3.6.1.5.5.7.3.2";
    private static final String SHA256_RSA = "1.2.840.113549.1.1.11";
    private static final String ECDSA_SHA256 = "1.2.840.10045.4.3.2";
    private static final String RSA_ENCRYPTION = "1.2.840.113549.1.1.1";
    private static final String EC_PUBLIC_KEY = "1.2.840.10045.2.1";

    private final String caCertificatePath;
    private final String caPrivateKeyPath;
    private final String caBundlePath;
    private final SecureRandom random = new SecureRandom();

    public SensorCertificateSigner(
            @Value("${platform.sensor-enrollment.ca-certificate-path:}") String caCertificatePath,
            @Value("${platform.sensor-enrollment.ca-private-key-path:}") String caPrivateKeyPath,
            @Value("${platform.sensor-enrollment.ca-bundle-path:}") String caBundlePath
    ) {
        this.caCertificatePath = caCertificatePath == null ? "" : caCertificatePath.trim();
        this.caPrivateKeyPath = caPrivateKeyPath == null ? "" : caPrivateKeyPath.trim();
        this.caBundlePath = caBundlePath == null ? "" : caBundlePath.trim();
    }

    public boolean configured() {
        return !caCertificatePath.isEmpty() && !caPrivateKeyPath.isEmpty();
    }

    IssuedSensorCertificate issue(String sensorId, byte[] subjectPublicKeyInfo) {
        LoadedCa ca = load();
        try {
            Instant now = Instant.now();
            Instant notBefore = now.minus(BACKDATE);
            Instant notAfter = now.plus(VALIDITY);
            if (ca.certificate.getNotAfter().toInstant().isBefore(notAfter)) {
                notAfter = ca.certificate.getNotAfter().toInstant();
            }
            if (!notAfter.isAfter(notBefore.plus(Duration.ofHours(1)))) {
                throw SensorEnrollmentException.rejected();
            }
            byte[] serial = new byte[16];
            random.nextBytes(serial);
            serial[0] &= 0x7f;
            if (serial[0] == 0) {
                serial[0] = 1;
            }
            String signatureAlgorithm = signatureAlgorithm(ca.privateKey);
            byte[] tbs = tbsCertificate(
                    new BigInteger(1, serial),
                    signatureAlgorithm,
                    ca.certificate.getSubjectX500Principal().getEncoded(),
                    notBefore,
                    notAfter,
                    sensorId,
                    subjectPublicKeyInfo
            );
            Signature signature = Signature.getInstance(signatureAlgorithmName(ca.privateKey));
            signature.initSign(ca.privateKey);
            signature.update(tbs);
            byte[] signed = signature.sign();
            byte[] certificateDer = Der.sequence(
                    tbs,
                    algorithmIdentifier(signatureAlgorithm, ca.privateKey),
                    Der.bitString(signed)
            );
            X509Certificate issued = parseCertificate(certificateDer);
            issued.verify(ca.certificate.getPublicKey());
            issued.checkValidity();
            if (!java.util.Arrays.equals(issued.getPublicKey().getEncoded(), subjectPublicKeyInfo)) {
                throw SensorEnrollmentException.requestInvalid();
            }
            String certificatePem = pem("CERTIFICATE", certificateDer);
            if (certificatePem.length() > MAX_CERTIFICATE_PEM_CHARS
                    || ca.bundlePem.length() > MAX_CA_BUNDLE_CHARS) {
                throw SensorEnrollmentException.rejected();
            }
            SensorCsrVerifier.rejectPrivateKey(certificatePem);
            SensorCsrVerifier.rejectPrivateKey(ca.bundlePem);
            return new IssuedSensorCertificate(issued, certificatePem, ca.bundlePem);
        } catch (SensorEnrollmentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw SensorEnrollmentException.rejected();
        }
    }

    private LoadedCa load() {
        if (!configured()) {
            throw SensorEnrollmentException.rejected();
        }
        try {
            Path certPath = Path.of(caCertificatePath);
            Path keyPath = Path.of(caPrivateKeyPath);
            requirePrivateKeyPermissions(keyPath);
            String certPem = Files.readString(certPath, StandardCharsets.US_ASCII);
            String keyPem = Files.readString(keyPath, StandardCharsets.US_ASCII);
            SensorCsrVerifier.rejectPrivateKey(certPem);
            X509Certificate certificate = parsePemCertificate(certPem);
            if (certificate.getBasicConstraints() < 0) {
                throw SensorEnrollmentException.rejected();
            }
            PrivateKey privateKey = readPrivateKey(keyPem, certificate);
            proveKeyMatches(privateKey, certificate);
            String bundlePem = caBundlePath.isEmpty()
                    ? pemCertificatesOnly(certPem)
                    : pemCertificatesOnly(Files.readString(Path.of(caBundlePath), StandardCharsets.US_ASCII));
            if (bundlePem.length() > MAX_CA_BUNDLE_CHARS) {
                throw SensorEnrollmentException.rejected();
            }
            return new LoadedCa(certificate, privateKey, bundlePem);
        } catch (SensorEnrollmentException ex) {
            throw SensorEnrollmentException.rejected();
        } catch (Exception ex) {
            throw SensorEnrollmentException.rejected();
        }
    }

    private static void requirePrivateKeyPermissions(Path keyPath) throws Exception {
        if (!Files.isRegularFile(keyPath)) {
            throw SensorEnrollmentException.rejected();
        }
        if (!FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            return;
        }
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(keyPath);
        if (permissions.contains(PosixFilePermission.GROUP_READ)
                || permissions.contains(PosixFilePermission.GROUP_WRITE)
                || permissions.contains(PosixFilePermission.GROUP_EXECUTE)
                || permissions.contains(PosixFilePermission.OTHERS_READ)
                || permissions.contains(PosixFilePermission.OTHERS_WRITE)
                || permissions.contains(PosixFilePermission.OTHERS_EXECUTE)) {
            throw SensorEnrollmentException.rejected();
        }
    }

    private static PrivateKey readPrivateKey(String pem, X509Certificate certificate) throws Exception {
        String normalized = pem.replace("\r\n", "\n");
        if (normalized.contains("BEGIN PRIVATE KEY")) {
            byte[] der = pemBody(normalized, "PRIVATE KEY");
            return pkcs8(der, certificate.getPublicKey().getAlgorithm());
        }
        if (normalized.contains("BEGIN RSA PRIVATE KEY")) {
            byte[] pkcs1 = pemBody(normalized, "RSA PRIVATE KEY");
            byte[] alg = Der.sequence(Der.oid(RSA_ENCRYPTION), Der.nul());
            byte[] pkcs8 = Der.sequence(Der.integer(0), alg, Der.octetString(pkcs1));
            return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
        }
        if (normalized.contains("BEGIN EC PRIVATE KEY")) {
            byte[] sec1 = pemBody(normalized, "EC PRIVATE KEY");
            String curve = curveOid(certificate);
            byte[] alg = Der.sequence(Der.oid(EC_PUBLIC_KEY), Der.oid(curve));
            byte[] pkcs8 = Der.sequence(Der.integer(0), alg, Der.octetString(sec1));
            return KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(pkcs8));
        }
        throw SensorEnrollmentException.rejected();
    }

    private static PrivateKey pkcs8(byte[] der, String algorithm) throws Exception {
        String factory = "EC".equalsIgnoreCase(algorithm) || "ECDSA".equalsIgnoreCase(algorithm) ? "EC" : "RSA";
        return KeyFactory.getInstance(factory).generatePrivate(new PKCS8EncodedKeySpec(der));
    }

    private static String curveOid(X509Certificate certificate) {
        byte[] spki = certificate.getPublicKey().getEncoded();
        Der.Reader outer = new Der.Reader(spki);
        Der.Tlv sequence = outer.read();
        Der.Reader body = new Der.Reader(sequence.value());
        Der.Tlv algorithm = body.read();
        Der.Reader alg = new Der.Reader(algorithm.value());
        alg.read();
        Der.Tlv curve = alg.read();
        return SensorCsrVerifier.readOid(curve.value());
    }

    private static void proveKeyMatches(PrivateKey privateKey, X509Certificate certificate) throws Exception {
        byte[] nonce = "platform-sensor-enrollment-ca-check".getBytes(StandardCharsets.US_ASCII);
        Signature signer = Signature.getInstance(signatureAlgorithmName(privateKey));
        signer.initSign(privateKey);
        signer.update(nonce);
        byte[] signed = signer.sign();
        Signature verifier = Signature.getInstance(signatureAlgorithmName(privateKey));
        verifier.initVerify(certificate.getPublicKey());
        verifier.update(nonce);
        if (!verifier.verify(signed)) {
            throw SensorEnrollmentException.rejected();
        }
    }

    private static byte[] tbsCertificate(
            BigInteger serial,
            String signatureOid,
            byte[] issuer,
            Instant notBefore,
            Instant notAfter,
            String sensorId,
            byte[] subjectPublicKeyInfo
    ) {
        byte[] subject = Der.sequence(Der.set(Der.sequence(Der.oid(CN_OID), Der.utf8(sensorId))));
        byte[] extensions = Der.explicit(3, Der.sequence(
                extension(BASIC_CONSTRAINTS, true, Der.sequence()),
                extension(KEY_USAGE, true, Der.tlv(0x03, new byte[] {0x07, (byte) 0x80})),
                extension(EXT_KEY_USAGE, false, Der.sequence(Der.oid(CLIENT_AUTH)))
        ));
        return Der.sequence(
                Der.explicit(0, Der.integer(2)),
                Der.integer(serial),
                algorithmIdentifier(signatureOid, null),
                issuer,
                Der.sequence(Der.utcTime(notBefore), Der.utcTime(notAfter)),
                subject,
                subjectPublicKeyInfo,
                extensions
        );
    }

    private static byte[] extension(String oid, boolean critical, byte[] value) {
        if (critical) {
            return Der.sequence(Der.oid(oid), Der.bool(true), Der.octetString(value));
        }
        return Der.sequence(Der.oid(oid), Der.octetString(value));
    }

    private static byte[] algorithmIdentifier(String oid, PrivateKey key) {
        if (SHA256_RSA.equals(oid) || (key != null && "RSA".equalsIgnoreCase(key.getAlgorithm()))) {
            return Der.sequence(Der.oid(SHA256_RSA), Der.nul());
        }
        return Der.sequence(Der.oid(ECDSA_SHA256));
    }

    private static String signatureAlgorithm(PrivateKey key) {
        return "RSA".equalsIgnoreCase(key.getAlgorithm()) ? SHA256_RSA : ECDSA_SHA256;
    }

    private static String signatureAlgorithmName(PrivateKey key) {
        return "RSA".equalsIgnoreCase(key.getAlgorithm()) ? "SHA256withRSA" : "SHA256withECDSA";
    }

    private static X509Certificate parsePemCertificate(String pem) throws Exception {
        List<X509Certificate> certificates = parsePemCertificates(pem);
        if (certificates.isEmpty()) {
            throw SensorEnrollmentException.rejected();
        }
        return certificates.get(0);
    }

    private static String pemCertificatesOnly(String pem) throws Exception {
        SensorCsrVerifier.rejectPrivateKey(pem);
        List<X509Certificate> certificates = parsePemCertificates(pem);
        if (certificates.isEmpty()) {
            throw SensorEnrollmentException.rejected();
        }
        StringBuilder out = new StringBuilder();
        for (X509Certificate certificate : certificates) {
            out.append(pem("CERTIFICATE", certificate.getEncoded()));
        }
        return out.toString();
    }

    private static List<X509Certificate> parsePemCertificates(String pem) throws Exception {
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        List<X509Certificate> certificates = new ArrayList<>();
        String remaining = pem.replace("\r\n", "\n");
        while (true) {
            int begin = remaining.indexOf("-----BEGIN CERTIFICATE-----");
            if (begin < 0) {
                break;
            }
            int end = remaining.indexOf("-----END CERTIFICATE-----", begin);
            if (end < 0) {
                throw SensorEnrollmentException.rejected();
            }
            String block = remaining.substring(begin, end + "-----END CERTIFICATE-----".length());
            certificates.add((X509Certificate) factory.generateCertificate(
                    new java.io.ByteArrayInputStream(block.getBytes(StandardCharsets.US_ASCII))));
            remaining = remaining.substring(end + "-----END CERTIFICATE-----".length());
        }
        return certificates;
    }

    private static X509Certificate parseCertificate(byte[] der) throws Exception {
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        return (X509Certificate) factory.generateCertificate(new java.io.ByteArrayInputStream(der));
    }

    private static byte[] pemBody(String pem, String type) {
        String begin = "-----BEGIN " + type + "-----";
        String end = "-----END " + type + "-----";
        int start = pem.indexOf(begin);
        int stop = pem.indexOf(end);
        if (start < 0 || stop < 0 || stop <= start) {
            throw SensorEnrollmentException.rejected();
        }
        String body = pem.substring(start + begin.length(), stop).replace("\n", "").trim();
        return Base64.getDecoder().decode(body.getBytes(StandardCharsets.US_ASCII));
    }

    static String pem(String type, byte[] der) {
        String body = Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(der);
        return "-----BEGIN " + type + "-----\n" + body + "\n-----END " + type + "-----\n";
    }

    record IssuedSensorCertificate(X509Certificate certificate, String certificatePem, String caBundlePem) {
    }

    private record LoadedCa(X509Certificate certificate, PrivateKey privateKey, String bundlePem) {
    }
}
