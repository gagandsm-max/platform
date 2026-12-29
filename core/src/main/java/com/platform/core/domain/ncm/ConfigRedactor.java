package com.platform.core.domain.ncm;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Best-effort redaction of secrets in device configurations before they leave Core.
 * A matching line keeps its text up to the secret keyword; the rest becomes a keyed digest.
 */
public final class ConfigRedactor {

    private static final Pattern KEYWORD = Pattern.compile(
            "(?i)(?<![A-Za-z])(encrypted-password|plain-text-password|secret|password|passwd|community|psksecret|psk"
                    + "|pre-shared-key|passphrase|private-key|key-string|authentication-key|auth-password"
                    + "|priv-password|key)(?![A-Za-z-])");
    private static final Pattern SNMP_USER = Pattern.compile("(?i)^(\\s*snmp-server\\s+user)\\b.*");
    private static final Pattern HASH = Pattern.compile("\\$(1|5|6|8|9|14|y)\\$[^\\s\"';]+");

    private ConfigRedactor() {
    }

    public static List<String> redact(List<String> lines, Function<String, String> tag) {
        List<String> out = new ArrayList<>(lines.size());
        boolean inPrivateKey = false;
        for (String line : lines) {
            boolean begins = line.contains("-----BEGIN") && line.contains("PRIVATE KEY");
            if (inPrivateKey || begins) {
                out.add("<redacted:" + tag.apply(line) + ">");
                inPrivateKey = !(line.contains("-----END") && line.contains("PRIVATE KEY"));
                continue;
            }
            out.add(redactLine(line, tag));
        }
        return out;
    }

    private static String redactLine(String line, Function<String, String> tag) {
        Matcher user = SNMP_USER.matcher(line);
        if (user.matches()) {
            return user.group(1) + " <redacted:" + tag.apply(line) + ">";
        }
        Matcher keyword = KEYWORD.matcher(line);
        while (keyword.find()) {
            if (!line.substring(keyword.end()).isBlank()) {
                return line.substring(0, keyword.end()) + " <redacted:" + tag.apply(line) + ">";
            }
        }
        Matcher hash = HASH.matcher(line);
        return hash.find() ? line.substring(0, hash.start()) + "<redacted:" + tag.apply(line) + ">" : line;
    }
}
