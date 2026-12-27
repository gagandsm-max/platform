package com.platform.core.domain.licensing.engineering;

import com.platform.core.domain.DomainException;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.*;

/**
 * API-R2-04 on the A1b engineering artifact: the frozen 3,061-byte golden. The codec is #484's, so
 * this passes with and without the A1b hooks; the failing controls are the mutations below.
 */
class ApprovedPlanSetGoldenTest {
    private static final String GOLDEN_SHA256 = "49523230317887ed1ab6e8e8a6ad32432f401b6169b51e52e431def10960a3e0";

    private static byte[] golden() throws IOException {
        try (var in = ApprovedPlanSetGoldenTest.class.getResourceAsStream("/a1b/approved-plan-set-golden.json")) {
            return in.readAllBytes();
        }
    }

    private static String sha256(byte[] bytes) throws NoSuchAlgorithmException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static void refused(String json) {
        var ex = assertThrows(DomainException.class, () -> ApprovedPlanSetCanonicalCodec
                .fromCanonicalUtf8Bytes(json.getBytes(StandardCharsets.UTF_8)));
        assertEquals("ENG_EXPORT_INVALID", ex.getCode());
    }

    @Test
    void goldenBytesParseAndReEncodeExactly() throws Exception {
        byte[] bytes = golden();
        assertEquals(3061, bytes.length);
        assertEquals(GOLDEN_SHA256, sha256(bytes));
        var parsed = ApprovedPlanSetCanonicalCodec.fromCanonicalUtf8Bytes(bytes);
        assertArrayEquals(bytes, parsed.canonicalBytes());
        assertEquals(GOLDEN_SHA256, parsed.canonicalSha256());
    }

    @Test
    void mutatedGoldenIsRefused() throws Exception {
        String json = new String(golden(), StandardCharsets.UTF_8);
        String schema = "\"schema\":\"POC_APPROVED_PLAN_SET_V1\"";
        assertTrue(json.contains(schema));
        assertTrue(json.contains("12:34:56.78912Z"));
        refused(json + " {}");
        refused(json.replace(schema, schema + "," + schema));
        refused(json.replace(schema, schema + ",\"zzz\":1"));
        refused(json.replace("," + schema, ""));
        refused(json.replace("12:34:56.78912Z", "12:34:56.7891201Z"));
    }
}
