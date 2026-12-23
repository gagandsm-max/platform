package com.platform.core.domain.licensing.engineering;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.DomainException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Closed RFC 8259 canonical serializer and strict parser for {@link ApprovedPlanSetExport}
 * matching R3 §4.1–4.3 and R3 Erratum (`7763725801`).
 */
public final class ApprovedPlanSetCanonicalCodec {
    private static final DateTimeFormatter BASE_SECONDS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

    private static final ObjectMapper STRICT_PARSER = new ObjectMapper(
            JsonFactory.builder()
                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .streamReadConstraints(StreamReadConstraints.builder()
                            .maxNestingDepth(16).maxStringLength(131072).build())
                    .build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private static final Set<String> ROOT_KEYS = Set.of(
            "approval_id", "approved_desired_checksum", "approved_generation", "bindings",
            "coexisting_alternatives", "context_revision", "context_sha256", "deployment_id",
            "effective_valid_until", "exclusive_alternatives", "schema", "sensor_id", "tenant_id"
    );
    private static final Set<String> BINDING_KEYS = Set.of(
            "assignment_id", "assignment_key", "binding_id", "cadence_ms", "coexistence_group",
            "credential_profile_ref", "desired_control_checksum", "desired_recurring_checksum",
            "exclusivity_group", "execution_class", "execution_timeout_ms", "freshness_ms",
            "icmp", "multiplicity", "phase_version", "plan_sha256", "profile_id",
            "profile_sha256", "profile_version", "scheduling_class", "snmp"
    );
    private static final Set<String> ASSIGNMENT_KEY_FIELDS = Set.of("entity_id", "monitor_definition_id", "protocol");
    private static final Set<String> SNMP_KEYS = Set.of("limits", "oids", "operation", "port", "target", "timeout_ms", "version");
    private static final Set<String> SNMP_LIMIT_KEYS = Set.of("max_bulk_repetitions", "max_oids", "max_result_bytes", "max_results", "max_walk_entries");
    private static final Set<String> ICMP_KEYS = Set.of("ip_version", "samples", "target", "timeout_ms");
    private static final Set<String> ALT_GROUP_KEYS = Set.of("binding_ids", "group_id");

    private ApprovedPlanSetCanonicalCodec() {}

    public static String formatTimestamp(Instant instant) {
        Instant micros = instant.truncatedTo(ChronoUnit.MICROS);
        String base = BASE_SECONDS.format(micros);
        int micro = micros.getNano() / 1_000;
        if (micro == 0) {
            return base + "Z";
        }
        String frac = String.format("%06d", micro);
        int end = frac.length();
        while (end > 0 && frac.charAt(end - 1) == '0') {
            end--;
        }
        return base + "." + frac.substring(0, end) + "Z";
    }

    public static Instant parseTimestamp(String raw) {
        if (raw == null || !raw.matches("^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,6})?Z$")) {
            throw new DomainException("ENG_EXPORT_INVALID", "Invalid UTC microsecond timestamp: " + raw);
        }
        int dot = raw.indexOf('.');
        if (dot >= 0) {
            String frac = raw.substring(dot + 1, raw.length() - 1);
            if (frac.endsWith("0")) {
                throw new DomainException("ENG_EXPORT_INVALID", "Timestamp fractional part must strip trailing zeros: " + raw);
            }
        }
        return Instant.parse(raw);
    }

    public static byte[] toCanonicalUtf8Bytes(ApprovedPlanSetExport export) {
        if (export == null) {
            throw new DomainException("ENG_EXPORT_INVALID", "export required");
        }
        StringBuilder sb = new StringBuilder(2048);
        sb.append('{');
        kvStr(sb, "approval_id", export.approvalId()).append(',');
        kvStr(sb, "approved_desired_checksum", export.approvedDesiredChecksum()).append(',');
        kvNum(sb, "approved_generation", export.approvedGeneration()).append(',');
        appendKey(sb, "bindings").append('[');
        for (int i = 0; i < export.bindings().size(); i++) {
            if (i > 0) sb.append(',');
            writeBinding(sb, export.bindings().get(i));
        }
        sb.append("],");
        appendKey(sb, "coexisting_alternatives");
        writeGroups(sb, export.coexistingAlternatives());
        sb.append(',');
        kvNum(sb, "context_revision", export.contextRevision()).append(',');
        kvStr(sb, "context_sha256", export.contextSha256()).append(',');
        kvStr(sb, "deployment_id", export.deploymentId().toString()).append(',');
        kvStr(sb, "effective_valid_until", formatTimestamp(export.effectiveValidUntil())).append(',');
        appendKey(sb, "exclusive_alternatives");
        writeGroups(sb, export.exclusiveAlternatives());
        sb.append(',');
        kvStr(sb, "schema", export.schema()).append(',');
        kvStr(sb, "sensor_id", export.sensorId()).append(',');
        kvStr(sb, "tenant_id", export.tenantId().toString());
        sb.append('}');
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public static ApprovedPlanSetExport fromCanonicalUtf8Bytes(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw new DomainException("ENG_EXPORT_INVALID", "Empty export JSON");
        }
        JsonNode root;
        try {
            root = STRICT_PARSER.readTree(bytes);
        } catch (Exception ex) {
            throw new DomainException("ENG_EXPORT_INVALID", "Malformed or duplicate JSON in export: " + ex.getMessage());
        }
        requireKeys(root, ROOT_KEYS, "root");
        List<ExportedBinding> bindings = parseBindings(root.get("bindings"));
        List<ExportedAlternativeGroup> coexisting = parseGroups(root.get("coexisting_alternatives"));
        List<ExportedAlternativeGroup> exclusive = parseGroups(root.get("exclusive_alternatives"));
        return new ApprovedPlanSetExport(
                reqAsciiText(root, "schema"),
                reqAsciiText(root, "approval_id"),
                reqUuid(root, "deployment_id"),
                reqLong(root, "context_revision", 1L, Long.MAX_VALUE),
                reqAsciiText(root, "context_sha256"),
                parseTimestamp(reqAsciiText(root, "effective_valid_until")),
                reqUuid(root, "tenant_id"),
                reqAsciiText(root, "sensor_id"),
                reqLong(root, "approved_generation", 0L, Long.MAX_VALUE),
                reqAsciiText(root, "approved_desired_checksum"),
                bindings,
                exclusive,
                coexisting
        );
    }

    private static List<ExportedBinding> parseBindings(JsonNode arr) {
        if (arr == null || !arr.isArray() || arr.isEmpty()) {
            throw new DomainException("ENG_EXPORT_INVALID", "bindings must be non-empty array");
        }
        List<ExportedBinding> out = new ArrayList<>(arr.size());
        for (JsonNode b : arr) {
            requireKeys(b, BINDING_KEYS, "binding");
            JsonNode ak = b.get("assignment_key");
            requireKeys(ak, ASSIGNMENT_KEY_FIELDS, "assignment_key");
            AssignmentKey key = new AssignmentKey(
                    reqUuid(ak, "entity_id"),
                    reqAsciiText(ak, "monitor_definition_id"),
                    reqAsciiText(ak, "protocol")
            );
            String assignId = optAsciiText(b, "assignment_id");
            SnmpParamsExport snmp = parseSnmp(b.get("snmp"));
            IcmpParamsExport icmp = parseIcmp(b.get("icmp"));
            out.add(new ExportedBinding(
                    reqAsciiText(b, "binding_id"),
                    assignId,
                    key,
                    reqUuid(b, "profile_id"),
                    reqLong(b, "profile_version", 1L, Long.MAX_VALUE),
                    reqAsciiText(b, "profile_sha256"),
                    reqAsciiText(b, "plan_sha256"),
                    reqAsciiText(b, "desired_control_checksum"),
                    reqAsciiText(b, "desired_recurring_checksum"),
                    reqAsciiText(b, "scheduling_class"),
                    reqAsciiText(b, "execution_class"),
                    reqLong(b, "cadence_ms", 1L, Long.MAX_VALUE),
                    reqLong(b, "freshness_ms", 1L, Long.MAX_VALUE),
                    (int) reqLong(b, "phase_version", 1L, Integer.MAX_VALUE),
                    reqLong(b, "execution_timeout_ms", 1L, Long.MAX_VALUE),
                    reqAsciiTextAllowEmpty(b, "credential_profile_ref"),
                    snmp,
                    icmp,
                    (int) reqLong(b, "multiplicity", 1L, 1L),
                    reqAsciiText(b, "exclusivity_group"),
                    reqAsciiText(b, "coexistence_group")
            ));
        }
        return out;
    }

    private static SnmpParamsExport parseSnmp(JsonNode n) {
        if (n == null || n.isNull()) {
            return null;
        }
        requireKeys(n, SNMP_KEYS, "snmp");
        JsonNode lim = n.get("limits");
        requireKeys(lim, SNMP_LIMIT_KEYS, "snmp.limits");
        SnmpLimitsExport limits = new SnmpLimitsExport(
                (int) reqLong(lim, "max_oids", 1L, Integer.MAX_VALUE),
                (int) reqLong(lim, "max_walk_entries", 1L, Integer.MAX_VALUE),
                reqLong(lim, "max_bulk_repetitions", 1L, Long.MAX_VALUE),
                (int) reqLong(lim, "max_results", 1L, Integer.MAX_VALUE),
                (int) reqLong(lim, "max_result_bytes", 1L, Integer.MAX_VALUE)
        );
        JsonNode oidsNode = n.get("oids");
        if (oidsNode == null || !oidsNode.isArray()) {
            throw new DomainException("ENG_EXPORT_INVALID", "snmp.oids must be an array");
        }
        List<String> oids = new ArrayList<>(oidsNode.size());
        for (JsonNode o : oidsNode) {
            if (!o.isTextual()) throw new DomainException("ENG_EXPORT_INVALID", "OID must be string");
            oids.add(verifyPrintableAscii(o.textValue()));
        }
        return new SnmpParamsExport(
                reqAsciiText(n, "target"),
                (int) reqLong(n, "port", 1L, 65535L),
                reqAsciiText(n, "version"),
                reqAsciiText(n, "operation"),
                oids,
                reqLong(n, "timeout_ms", 1L, 60_000L),
                limits
        );
    }

    private static IcmpParamsExport parseIcmp(JsonNode n) {
        if (n == null || n.isNull()) {
            return null;
        }
        requireKeys(n, ICMP_KEYS, "icmp");
        return new IcmpParamsExport(
                reqAsciiText(n, "target"),
                (int) reqLong(n, "ip_version", 4L, 6L),
                (int) reqLong(n, "samples", 1L, 20L),
                reqLong(n, "timeout_ms", 1L, 60_000L)
        );
    }

    private static List<ExportedAlternativeGroup> parseGroups(JsonNode arr) {
        if (arr == null || !arr.isArray()) {
            throw new DomainException("ENG_EXPORT_INVALID", "alternative group list must be array");
        }
        List<ExportedAlternativeGroup> out = new ArrayList<>(arr.size());
        for (JsonNode g : arr) {
            requireKeys(g, ALT_GROUP_KEYS, "alternative_group");
            JsonNode bids = g.get("binding_ids");
            if (bids == null || !bids.isArray()) {
                throw new DomainException("ENG_EXPORT_INVALID", "binding_ids must be array");
            }
            List<String> list = new ArrayList<>(bids.size());
            for (JsonNode b : bids) {
                if (!b.isTextual()) throw new DomainException("ENG_EXPORT_INVALID", "binding_id must be string");
                list.add(verifyPrintableAscii(b.textValue()));
            }
            out.add(new ExportedAlternativeGroup(reqAsciiText(g, "group_id"), list));
        }
        return out;
    }

    private static void writeBinding(StringBuilder sb, ExportedBinding b) {
        sb.append('{');
        kvStrNullable(sb, "assignment_id", b.assignmentId()).append(',');
        appendKey(sb, "assignment_key").append('{');
        kvStr(sb, "entity_id", b.assignmentKey().entityId().toString()).append(',');
        kvStr(sb, "monitor_definition_id", b.assignmentKey().monitorDefinitionId()).append(',');
        kvStr(sb, "protocol", b.assignmentKey().protocol());
        sb.append("},");
        kvStr(sb, "binding_id", b.bindingId()).append(',');
        kvNum(sb, "cadence_ms", b.cadenceMs()).append(',');
        kvStr(sb, "coexistence_group", b.coexistenceGroup()).append(',');
        kvStr(sb, "credential_profile_ref", b.credentialProfileRef()).append(',');
        kvStr(sb, "desired_control_checksum", b.desiredControlChecksum()).append(',');
        kvStr(sb, "desired_recurring_checksum", b.desiredRecurringChecksum()).append(',');
        kvStr(sb, "exclusivity_group", b.exclusivityGroup()).append(',');
        kvStr(sb, "execution_class", b.executionClass()).append(',');
        kvNum(sb, "execution_timeout_ms", b.executionTimeoutMs()).append(',');
        kvNum(sb, "freshness_ms", b.freshnessMs()).append(',');
        appendKey(sb, "icmp");
        writeIcmp(sb, b.icmp());
        sb.append(',');
        kvNum(sb, "multiplicity", b.multiplicity()).append(',');
        kvNum(sb, "phase_version", b.phaseVersion()).append(',');
        kvStr(sb, "plan_sha256", b.planSha256()).append(',');
        kvStr(sb, "profile_id", b.profileId().toString()).append(',');
        kvStr(sb, "profile_sha256", b.profileSha256()).append(',');
        kvNum(sb, "profile_version", b.profileVersion()).append(',');
        kvStr(sb, "scheduling_class", b.schedulingClass()).append(',');
        appendKey(sb, "snmp");
        writeSnmp(sb, b.snmp());
        sb.append('}');
    }

    private static void writeSnmp(StringBuilder sb, SnmpParamsExport s) {
        if (s == null) {
            sb.append("null");
            return;
        }
        sb.append('{');
        appendKey(sb, "limits").append('{');
        kvNum(sb, "max_bulk_repetitions", s.limits().maxBulkRepetitions()).append(',');
        kvNum(sb, "max_oids", s.limits().maxOids()).append(',');
        kvNum(sb, "max_result_bytes", s.limits().maxResultBytes()).append(',');
        kvNum(sb, "max_results", s.limits().maxResults()).append(',');
        kvNum(sb, "max_walk_entries", s.limits().maxWalkEntries());
        sb.append("},");
        appendKey(sb, "oids").append('[');
        for (int i = 0; i < s.oids().size(); i++) {
            if (i > 0) sb.append(',');
            writeJsonString(sb, s.oids().get(i));
        }
        sb.append("],");
        kvStr(sb, "operation", s.operation()).append(',');
        kvNum(sb, "port", s.port()).append(',');
        kvStr(sb, "target", s.target()).append(',');
        kvNum(sb, "timeout_ms", s.timeoutMs()).append(',');
        kvStr(sb, "version", s.version());
        sb.append('}');
    }

    private static void writeIcmp(StringBuilder sb, IcmpParamsExport ic) {
        if (ic == null) {
            sb.append("null");
            return;
        }
        sb.append('{');
        kvNum(sb, "ip_version", ic.ipVersion()).append(',');
        kvNum(sb, "samples", ic.samples()).append(',');
        kvStr(sb, "target", ic.target()).append(',');
        kvNum(sb, "timeout_ms", ic.timeoutMs());
        sb.append('}');
    }

    private static void writeGroups(StringBuilder sb, List<ExportedAlternativeGroup> groups) {
        sb.append('[');
        for (int i = 0; i < groups.size(); i++) {
            if (i > 0) sb.append(',');
            var g = groups.get(i);
            sb.append('{');
            appendKey(sb, "binding_ids").append('[');
            for (int j = 0; j < g.bindingIds().size(); j++) {
                if (j > 0) sb.append(',');
                writeJsonString(sb, g.bindingIds().get(j));
            }
            sb.append("],");
            kvStr(sb, "group_id", g.groupId());
            sb.append('}');
        }
        sb.append(']');
    }

    private static StringBuilder appendKey(StringBuilder sb, String key) {
        writeJsonString(sb, key);
        return sb.append(':');
    }

    private static StringBuilder kvStr(StringBuilder sb, String key, String val) {
        appendKey(sb, key);
        writeJsonString(sb, val);
        return sb;
    }

    private static StringBuilder kvStrNullable(StringBuilder sb, String key, String val) {
        appendKey(sb, key);
        if (val == null) {
            sb.append("null");
        } else {
            writeJsonString(sb, val);
        }
        return sb;
    }

    private static StringBuilder kvNum(StringBuilder sb, String key, long val) {
        appendKey(sb, key);
        return sb.append(val);
    }

    private static void writeJsonString(StringBuilder sb, String val) {
        verifyPrintableAscii(val);
        sb.append('"');
        for (int i = 0; i < val.length(); i++) {
            char c = val.charAt(i);
            if (c == '"' || c == '\\') {
                sb.append('\\').append(c);
            } else {
                sb.append(c);
            }
        }
        sb.append('"');
    }

    private static String verifyPrintableAscii(String s) {
        if (s == null) {
            throw new DomainException("ENG_EXPORT_INVALID", "Null string not allowed");
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                throw new DomainException("ENG_EXPORT_INVALID", "Non-printable or non-ASCII char in export string");
            }
        }
        return s;
    }

    private static void requireKeys(JsonNode node, Set<String> expected, String label) {
        if (node == null || !node.isObject()) {
            throw new DomainException("ENG_EXPORT_INVALID", "Expected JSON object for " + label);
        }
        Set<String> actual = new HashSet<>();
        node.fieldNames().forEachRemaining(actual::add);
        if (!actual.equals(expected)) {
            throw new DomainException("ENG_EXPORT_INVALID", "Closed key set mismatch on " + label);
        }
    }

    private static String reqAsciiText(JsonNode n, String field) {
        String s = reqAsciiTextAllowEmpty(n, field);
        if (s.isBlank()) {
            throw new DomainException("ENG_EXPORT_INVALID", "Blank field: " + field);
        }
        return s;
    }

    private static String reqAsciiTextAllowEmpty(JsonNode n, String field) {
        JsonNode v = n.get(field);
        if (v == null || !v.isTextual()) {
            throw new DomainException("ENG_EXPORT_INVALID", "Missing or non-text field: " + field);
        }
        return verifyPrintableAscii(v.textValue());
    }

    private static String optAsciiText(JsonNode n, String field) {
        JsonNode v = n.get(field);
        if (v == null || v.isNull()) {
            return null;
        }
        if (!v.isTextual()) {
            throw new DomainException("ENG_EXPORT_INVALID", "Non-text nullable field: " + field);
        }
        return verifyPrintableAscii(v.textValue());
    }

    private static UUID reqUuid(JsonNode n, String field) {
        try {
            return UUID.fromString(reqAsciiText(n, field));
        } catch (IllegalArgumentException ex) {
            throw new DomainException("ENG_EXPORT_INVALID", "Invalid UUID field: " + field);
        }
    }

    private static long reqLong(JsonNode n, String field, long min, long max) {
        JsonNode v = n.get(field);
        if (v == null || !v.isIntegralNumber() || !v.canConvertToLong()) {
            throw new DomainException("ENG_EXPORT_INVALID", "Invalid integer field: " + field);
        }
        long val = v.longValue();
        if (val < min || val > max) {
            throw new DomainException("ENG_EXPORT_INVALID", "Integer out of range for " + field);
        }
        return val;
    }
}
