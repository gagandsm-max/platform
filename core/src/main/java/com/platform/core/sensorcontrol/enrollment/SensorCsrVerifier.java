package com.platform.core.sensorcontrol.enrollment;

import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.Locale;

/**
 * Verifies a Sensor PKCS#10 request and returns the proven public key encoding.
 * The Sensor private key is never accepted.
 */
final class SensorCsrVerifier {

    static final int MAX_CSR_CHARS = 8192;
    private static final String ECDSA_SHA256 = "1.2.840.10045.4.3.2";
    private static final String EC_PUBLIC_KEY = "1.2.840.10045.2.1";
    private static final String P256 = "1.2.840.10045.3.1.7";

    private SensorCsrVerifier() {
    }

    static VerifiedCsr verify(String csrPem) {
        if (csrPem == null || csrPem.isBlank() || csrPem.length() > MAX_CSR_CHARS) {
            throw invalid();
        }
        rejectPrivateKey(csrPem);
        byte[] der = decodeSinglePem(csrPem, "CERTIFICATE REQUEST");
        try {
            Der.Reader outer = new Der.Reader(der);
            Der.Tlv request = outer.read();
            outer.expectEnd();
            if (request.tag() != 0x30) {
                throw invalid();
            }
            Der.Reader body = new Der.Reader(request.value());
            Der.Tlv info = body.read();
            Der.Tlv algorithm = body.read();
            Der.Tlv signature = body.read();
            body.expectEnd();
            if (info.tag() != 0x30 || algorithm.tag() != 0x30 || signature.tag() != 0x03) {
                throw invalid();
            }
            requireEcdsaSha256(algorithm.value());
            byte[] spki = readRequestInfo(info.value());
            PublicKey publicKey = publicKey(spki);
            requireP256(publicKey);
            byte[] signatureBytes = bitStringBytes(signature.value());
            Signature verifier = Signature.getInstance("SHA256withECDSA");
            verifier.initVerify(publicKey);
            verifier.update(info.encoded());
            if (!verifier.verify(signatureBytes)) {
                throw invalid();
            }
            return new VerifiedCsr(publicKey, spki);
        } catch (SensorEnrollmentException ex) {
            throw ex;
        } catch (Exception ex) {
            throw invalid();
        }
    }

    static void rejectPrivateKey(String text) {
        String upper = text.toUpperCase(Locale.ROOT);
        if (upper.contains("BEGIN PRIVATE KEY")
                || upper.contains("BEGIN EC PRIVATE KEY")
                || upper.contains("BEGIN RSA PRIVATE KEY")
                || upper.contains("BEGIN ENCRYPTED PRIVATE KEY")) {
            throw invalid();
        }
    }

    private static byte[] readRequestInfo(byte[] info) throws Exception {
        Der.Reader reader = new Der.Reader(info);
        Der.Tlv version = reader.read();
        if (version.tag() != 0x02 || version.value().length != 1 || version.value()[0] != 0) {
            throw invalid();
        }
        Der.Tlv subject = reader.read();
        if (subject.tag() != 0x30 || subject.value().length != 0) {
            throw invalid();
        }
        Der.Tlv spki = reader.read();
        if (spki.tag() != 0x30) {
            throw invalid();
        }
        if (reader.hasRemaining()) {
            Der.Tlv attributes = reader.read();
            if (attributes.tag() != 0xa0) {
                throw invalid();
            }
        }
        reader.expectEnd();
        return spki.encoded();
    }

    private static void requireEcdsaSha256(byte[] algorithm) {
        Der.Reader reader = new Der.Reader(algorithm);
        Der.Tlv oid = reader.read();
        if (oid.tag() != 0x06 || !ECDSA_SHA256.equals(readOid(oid.value()))) {
            throw invalid();
        }
        if (reader.hasRemaining()) {
            Der.Tlv params = reader.read();
            if (params.tag() != 0x05 || params.value().length != 0) {
                throw invalid();
            }
        }
        reader.expectEnd();
    }

    private static PublicKey publicKey(byte[] spki) throws Exception {
        Der.Reader reader = new Der.Reader(spki);
        Der.Tlv sequence = reader.read();
        reader.expectEnd();
        if (sequence.tag() != 0x30) {
            throw invalid();
        }
        Der.Reader body = new Der.Reader(sequence.value());
        Der.Tlv algorithm = body.read();
        Der.Tlv bits = body.read();
        body.expectEnd();
        if (algorithm.tag() != 0x30 || bits.tag() != 0x03) {
            throw invalid();
        }
        Der.Reader alg = new Der.Reader(algorithm.value());
        Der.Tlv keyOid = alg.read();
        Der.Tlv curve = alg.read();
        alg.expectEnd();
        if (keyOid.tag() != 0x06 || !EC_PUBLIC_KEY.equals(readOid(keyOid.value()))) {
            throw invalid();
        }
        if (curve.tag() != 0x06 || !P256.equals(readOid(curve.value()))) {
            throw invalid();
        }
        bitStringBytes(bits.value());
        return KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(spki));
    }

    private static void requireP256(PublicKey publicKey) throws Exception {
        if (!(publicKey instanceof ECPublicKey ec)) {
            throw invalid();
        }
        ECGenParameterSpec p256 = new ECGenParameterSpec("secp256r1");
        var params = java.security.AlgorithmParameters.getInstance("EC");
        params.init(p256);
        var expected = params.getParameterSpec(java.security.spec.ECParameterSpec.class);
        if (!expected.getCurve().equals(ec.getParams().getCurve())
                || !expected.getGenerator().equals(ec.getParams().getGenerator())
                || !expected.getOrder().equals(ec.getParams().getOrder())
                || expected.getCofactor() != ec.getParams().getCofactor()) {
            throw invalid();
        }
    }

    private static byte[] bitStringBytes(byte[] value) {
        if (value.length < 2 || value[0] != 0) {
            throw invalid();
        }
        byte[] out = new byte[value.length - 1];
        System.arraycopy(value, 1, out, 0, out.length);
        return out;
    }

    static String readOid(byte[] value) {
        if (value.length == 0) {
            throw invalid();
        }
        StringBuilder out = new StringBuilder();
        int first = value[0] & 0xff;
        out.append(first / 40).append('.').append(first % 40);
        long current = 0;
        boolean open = false;
        for (int i = 1; i < value.length; i++) {
            int b = value[i] & 0xff;
            current = (current << 7) | (b & 0x7f);
            open = true;
            if ((b & 0x80) == 0) {
                out.append('.').append(current);
                current = 0;
                open = false;
            }
        }
        if (open) {
            throw invalid();
        }
        return out.toString();
    }

    static byte[] decodeSinglePem(String pem, String expectedType) {
        String normalized = pem.replace("\r\n", "\n").trim();
        String begin = "-----BEGIN " + expectedType + "-----";
        String end = "-----END " + expectedType + "-----";
        if (!normalized.startsWith(begin) || !normalized.endsWith(end)) {
            throw invalid();
        }
        String body = normalized.substring(begin.length(), normalized.length() - end.length())
                .replace("\n", "")
                .trim();
        if (body.isEmpty() || normalized.indexOf("-----BEGIN ", 1) >= 0) {
            throw invalid();
        }
        try {
            return Base64.getDecoder().decode(body.getBytes(StandardCharsets.US_ASCII));
        } catch (IllegalArgumentException ex) {
            throw invalid();
        }
    }

    private static SensorEnrollmentException invalid() {
        return SensorEnrollmentException.requestInvalid();
    }

    record VerifiedCsr(PublicKey publicKey, byte[] subjectPublicKeyInfo) {
    }
}
