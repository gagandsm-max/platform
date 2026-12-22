package com.platform.core.domain.onboarding;

import com.platform.core.domain.discovery.DiscoveryCandidate;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/** Prefer observed durable identifiers; addresses are fallback scoped observations only. */
public final class DiscoveryCandidateIdentity {
    private DiscoveryCandidateIdentity() {}
    public static String sourceRef(DiscoveryCandidate candidate) {
        Map<String,Object> attributes = candidate.attributes() == null ? Map.of() : candidate.attributes();
        for (String key : new String[]{"serial_number", "serialNumber", "chassis_id", "chassisId"}) {
            Object raw = attributes.get(key);
            if (raw instanceof String value && !value.trim().isEmpty() && value.codePointCount(0,value.length()) <= 256 && value.chars().noneMatch(Character::isISOControl))
                return "identity:" + key.replace("serialNumber", "serial_number").replace("chassisId", "chassis_id") + ":" + value.trim();
        }
        return "site:" + (candidate.siteId() == null ? "none" : candidate.siteId()) + "|address:" + candidate.targetAddress().trim().toLowerCase(java.util.Locale.ROOT);
    }
    public static String dedupeKey(String sourceRef) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(("v1|NETWORK_DISCOVERY|" + sourceRef).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
