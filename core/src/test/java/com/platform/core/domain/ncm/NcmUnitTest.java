package com.platform.core.domain.ncm;

import com.platform.core.domain.DomainException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NcmUnitTest {

    private static final byte[] KEY = "0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.US_ASCII);

    @TempDir
    Path dir;

    private SecretSealer sealer(String name, byte[] content) throws IOException {
        Path file = dir.resolve(name);
        Files.write(file, content);
        return new SecretSealer(file.toString());
    }

    @Test
    void sealedValueOpensOnlyWithSameKeyAndAssociatedData() throws IOException {
        SecretSealer sealer = sealer("raw", KEY);
        byte[] plain = "device-secret".getBytes(StandardCharsets.UTF_8);
        SecretSealer.Sealed sealed = sealer.seal(plain, "record-a");

        assertArrayEquals(plain, sealer.open(sealed, "record-a"));
        assertFalse(new String(sealed.ciphertext(), StandardCharsets.ISO_8859_1).contains("device-secret"));
        assertNotEquals(Base64.getEncoder().encodeToString(sealed.nonce()),
                Base64.getEncoder().encodeToString(sealer.seal(plain, "record-a").nonce()));
        assertEquals("DATA_INTEGRITY_ERROR",
                assertThrows(DomainException.class, () -> sealer.open(sealed, "record-b")).getCode());

        byte[] other = KEY.clone();
        other[0] = 'z';
        assertEquals(SecretSealer.ERR_KEY_UNAVAILABLE, assertThrows(DomainException.class,
                () -> sealer("other", other).open(sealed, "record-a")).getCode());
    }

    @Test
    void base64KeyFileIsAcceptedAndBadKeyFileStopsStartup() throws IOException {
        SecretSealer encoded = sealer("b64", (Base64.getEncoder().encodeToString(KEY) + "\n")
                .getBytes(StandardCharsets.US_ASCII));
        assertArrayEquals(new byte[]{1}, sealer("raw", KEY).open(encoded.seal(new byte[]{1}, "a"), "a"));
        assertThrows(IllegalStateException.class, () -> sealer("short", new byte[16]));
        assertThrows(IllegalStateException.class, () -> new SecretSealer(dir.resolve("absent").toString()));
    }

    @Test
    void withoutKeyEveryOperationFailsClosed() {
        SecretSealer sealer = new SecretSealer("");
        assertEquals(SecretSealer.ERR_KEY_UNAVAILABLE,
                assertThrows(DomainException.class, () -> sealer.seal(new byte[]{1}, "a")).getCode());
        assertThrows(DomainException.class, () -> sealer.redactionTag("x"));
    }

    @Test
    void redactionRemovesSecretsAndKeepsOrdinaryLines() {
        List<String> secrets = List.of(
                "enable secret 9 $9$abcDEF$zzzTOPSECRET1",
                "username admin privilege 15 password 7 TOPSECRET2",
                "snmp-server community TOPSECRET3 RO",
                "tacacs-server key 7 TOPSECRET4",
                " key-string TOPSECRET5",
                "set password ENC TOPSECRET6",
                "set psksecret ENC TOPSECRET7",
                "    encrypted-password \"$6$saltsalt$TOPSECRET8\"; ## SECRET-DATA",
                "admin:$6$saltsalt$TOPSECRET9:19000:0:::",
                "snmp-server user u g v3 auth sha TOPSECRET10 priv aes 128 TOPSECRET11",
                "  wpa-psk ascii 0 TOPSECRET12",
                "-----BEGIN RSA PRIVATE KEY-----",
                "TOPSECRET13",
                "-----END RSA PRIVATE KEY-----");
        for (String line : ConfigRedactor.redact(secrets, value -> "t")) {
            assertFalse(line.contains("TOPSECRET"), line);
        }
        List<String> ordinary = List.of("hostname edge-1", "interface GigabitEthernet0/1", " ip ospf 1 area 0",
                "crypto key-exchange group 14", "no service password-encryption", "monkey business");
        assertEquals(ordinary, ConfigRedactor.redact(ordinary, value -> "t"));
    }

    @Test
    void changedSecretGivesDifferentRedactedLine() throws IOException {
        SecretSealer sealer = sealer("raw", KEY);
        String first = ConfigRedactor.redact(List.of("snmp-server community alpha RO"), sealer::redactionTag).get(0);
        String second = ConfigRedactor.redact(List.of("snmp-server community bravo RO"), sealer::redactionTag).get(0);
        assertNotEquals(first, second);
        assertTrue(first.matches("snmp-server community <redacted:[0-9a-f]{8}>"), first);
    }

    @Test
    void normaliseDropsVolatileLinesAndTrailingSpace() {
        String a = "Building configuration...\r\n! Last configuration change at 10:00\r\nhostname r1  \r\n\r\n\r\n";
        String b = "Building configuration...\n! Last configuration change at 11:00\nhostname r1\n";
        assertEquals("hostname r1\n", NcmVendor.CISCO_IOS.normalise(a));
        assertEquals(NcmVendor.CISCO_IOS.normalise(a), NcmVendor.CISCO_IOS.normalise(b));
        assertEquals("## Last commit: x\n", NcmVendor.LINUX.normalise("## Last commit: x"));
        assertThrows(DomainException.class, () -> NcmVendor.fromId("other"));
    }

    @Test
    void diffRendersUnifiedHunk() {
        String diff = UnifiedDiff.of("a", List.of("1", "2", "3", "4", "5", "6"),
                "b", List.of("1", "2", "3", "x", "5", "6"));
        assertEquals("--- a\n+++ b\n@@ -1,6 +1,6 @@\n 1\n 2\n 3\n-4\n+x\n 5\n 6\n", diff);
        assertEquals("", UnifiedDiff.of("a", List.of("1"), "b", List.of("1")));
        assertEquals("--- a\n+++ b\n@@ -0,0 +1,1 @@\n+1\n", UnifiedDiff.of("a", List.of(), "b", List.of("1")));
    }

    /** Applying the diff of random pairs to the old side must give the new side. */
    @Test
    void diffAppliesForRandomInputs() {
        Random random = new Random(20261227L);
        for (int round = 0; round < 4000; round++) {
            List<String> a = randomLines(random);
            List<String> b = random.nextBoolean() ? mutate(random, a) : randomLines(random);
            assertEquals(b, apply(a, UnifiedDiff.of("a", a, "b", b)), "round " + round);
        }
    }

    @Test
    void diffOfVeryDifferentInputsStaysCorrectAndBounded() {
        List<String> a = new ArrayList<>();
        List<String> b = new ArrayList<>();
        for (int i = 0; i < 5_000; i++) {
            a.add("a" + i);
            b.add("b" + i);
        }
        assertEquals(b, apply(a, UnifiedDiff.of("a", a, "b", b)));
        List<String> tooLong = java.util.Collections.nCopies(UnifiedDiff.MAX_LINES + 1, "x");
        assertEquals("QUERY_LIMIT_EXCEEDED",
                assertThrows(DomainException.class, () -> UnifiedDiff.of("a", tooLong, "b", a)).getCode());
    }

    private static List<String> randomLines(Random random) {
        List<String> lines = new ArrayList<>();
        int count = random.nextInt(30);
        for (int i = 0; i < count; i++) {
            lines.add("l" + random.nextInt(6));
        }
        return lines;
    }

    private static List<String> mutate(Random random, List<String> source) {
        List<String> lines = new ArrayList<>(source);
        for (int i = random.nextInt(4); i >= 0; i--) {
            int at = lines.isEmpty() ? 0 : random.nextInt(lines.size() + 1);
            if (at < lines.size() && random.nextBoolean()) {
                lines.remove(at);
            } else {
                lines.add(at, "m" + random.nextInt(3));
            }
        }
        return lines;
    }

    private static List<String> apply(List<String> a, String diff) {
        if (diff.isEmpty()) {
            return a;
        }
        Pattern header = Pattern.compile("@@ -(\\d+),(\\d+) \\+(\\d+),(\\d+) @@");
        List<String> out = new ArrayList<>();
        int consumed = 0;
        int oldLeft = 0;
        int newLeft = 0;
        List<String> lines = diff.lines().toList();
        for (String line : lines.subList(2, lines.size())) {
            Matcher m = header.matcher(line);
            if (oldLeft == 0 && newLeft == 0 && m.matches()) {
                oldLeft = Integer.parseInt(m.group(2));
                newLeft = Integer.parseInt(m.group(4));
                int start = Integer.parseInt(m.group(1)) - (oldLeft == 0 ? 0 : 1);
                while (consumed < start) {
                    out.add(a.get(consumed++));
                }
                assertEquals(Integer.parseInt(m.group(3)) - (newLeft == 0 ? 0 : 1), out.size(), line);
                continue;
            }
            String text = line.substring(1);
            if (line.charAt(0) != '+') {
                assertEquals(a.get(consumed++), text);
                oldLeft--;
            }
            if (line.charAt(0) != '-') {
                out.add(text);
                newLeft--;
            }
        }
        assertEquals(0, oldLeft);
        assertEquals(0, newLeft);
        while (consumed < a.size()) {
            out.add(a.get(consumed++));
        }
        return out;
    }
}
