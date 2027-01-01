package com.platform.core.sensorcontrol.enrollment;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.KeyPair;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SensorCertificateSignerTest {

    @TempDir
    Path directory;

    @Test
    void rsaCaSignsProvenP256RequestAndOmitsPrivateKey() throws Exception {
        EnrollmentTestPki.IssuedCa ca = EnrollmentTestPki.rsaCa(directory);
        SensorCertificateSigner signer = new SensorCertificateSigner(
                ca.certificatePath().toString(), ca.privateKeyPath().toString(), "");
        KeyPair sensor = EnrollmentTestPki.sensorKey();
        SensorCsrVerifier.VerifiedCsr csr = SensorCsrVerifier.verify(EnrollmentTestPki.csrPem(sensor));
        SensorCertificateSigner.IssuedSensorCertificate issued = signer.issue("sensor-test-01", csr.subjectPublicKeyInfo());

        X509Certificate certificate = parse(issued.certificatePem());
        certificate.verify(ca.certificate().getPublicKey());
        assertEquals(sensor.getPublic(), certificate.getPublicKey());
        assertEquals("CN=sensor-test-01", certificate.getSubjectX500Principal().getName());
        assertTrue(certificate.getExtendedKeyUsage().contains("1.3.6.1.5.5.7.3.2"));
        assertFalse(issued.certificatePem().contains("PRIVATE KEY"));
        assertFalse(issued.caBundlePem().contains("PRIVATE KEY"));
        assertTrue(issued.caBundlePem().contains("BEGIN CERTIFICATE"));
    }

    @Test
    void ecCaSignsProvenRequest() throws Exception {
        EnrollmentTestPki.IssuedCa ca = EnrollmentTestPki.ecCa(directory);
        SensorCertificateSigner signer = new SensorCertificateSigner(
                ca.certificatePath().toString(), ca.privateKeyPath().toString(), ca.certificatePath().toString());
        KeyPair sensor = EnrollmentTestPki.sensorKey();
        SensorCsrVerifier.VerifiedCsr csr = SensorCsrVerifier.verify(EnrollmentTestPki.csrPem(sensor));
        SensorCertificateSigner.IssuedSensorCertificate issued = signer.issue("sensor-test-02", csr.subjectPublicKeyInfo());
        parse(issued.certificatePem()).verify(ca.certificate().getPublicKey());
    }

    @Test
    void tamperedCsrIsRejected() throws Exception {
        KeyPair sensor = EnrollmentTestPki.sensorKey();
        String csr = EnrollmentTestPki.csrPem(sensor);
        String tampered = csr.replace('A', 'B');
        SensorEnrollmentException ex = assertThrows(SensorEnrollmentException.class, () -> SensorCsrVerifier.verify(tampered));
        assertEquals(SensorEnrollmentException.REQUEST_INVALID, ex.code());
    }

    @Test
    void sensorGeneratedCsrIsAccepted() {
        String csr = """
                -----BEGIN CERTIFICATE REQUEST-----
                MIG6MGICAQAwADBZMBMGByqGSM49AgEGCCqGSM49AwEHA0IABMSizneNLrLHNQM9
                L0q++hFQxHEWMEijgrpoDkNBxWoXea9N8ZByZ/sSGnwpBrEx7vtZTiohjxFCr45Y
                QdI33RigADAKBggqhkjOPQQDAgNIADBFAiAJpOELj68YBUFzT9KX1OtuDrTNeWPJ
                QQFQH6hqlRfIIAIhAPV7Suc2UdLOX9e7eYFI5MIMXvOfUKDFXywQBWQfbm7n
                -----END CERTIFICATE REQUEST-----
                """;
        SensorCsrVerifier.VerifiedCsr verified = SensorCsrVerifier.verify(csr);
        assertEquals("EC", verified.publicKey().getAlgorithm());
    }

    @Test
    void privateKeyInRequestIsRejected() {
        SensorEnrollmentException ex = assertThrows(
                SensorEnrollmentException.class,
                () -> SensorCsrVerifier.verify("-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----\n"));
        assertEquals(SensorEnrollmentException.REQUEST_INVALID, ex.code());
        assertFalse(ex.getMessage().contains("PRIVATE"));
    }

    @Test
    void worldReadableCaKeyIsRejected() throws Exception {
        EnrollmentTestPki.IssuedCa ca = EnrollmentTestPki.rsaCa(directory);
        Files.setPosixFilePermissions(ca.privateKeyPath(), Set.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.GROUP_READ));
        SensorCertificateSigner signer = new SensorCertificateSigner(
                ca.certificatePath().toString(), ca.privateKeyPath().toString(), "");
        KeyPair sensor = EnrollmentTestPki.sensorKey();
        SensorCsrVerifier.VerifiedCsr csr = SensorCsrVerifier.verify(EnrollmentTestPki.csrPem(sensor));
        SensorEnrollmentException ex = assertThrows(
                SensorEnrollmentException.class,
                () -> signer.issue("sensor-test-03", csr.subjectPublicKeyInfo()));
        assertEquals(SensorEnrollmentException.REJECTED, ex.code());
    }

    @Test
    void missingCaConfigurationFailsClosed() {
        SensorCertificateSigner signer = new SensorCertificateSigner("", "", "");
        assertFalse(signer.configured());
    }

    private static X509Certificate parse(String pem) throws Exception {
        CertificateFactory factory = CertificateFactory.getInstance("X.509");
        return (X509Certificate) factory.generateCertificate(
                new java.io.ByteArrayInputStream(pem.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
    }
}
