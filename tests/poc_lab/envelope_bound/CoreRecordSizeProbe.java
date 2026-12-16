// WO-E2 Core hop probe — POC / NOT_CERTIFIED
// SIZE-GATE ONLY for manufactured boundary cases.
// Optional GO_BYTES_DIR feeds real Go spool/upload bytes into validateAndExtract.
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.core.ingestion.IngestionException;
import com.platform.core.ingestion.IngestionValidator;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.dto.TelemetryBatchRequest;
import com.platform.core.ingestion.dto.TelemetryObservationBatch;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public final class CoreRecordSizeProbe {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final UUID TENANT = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID ENTITY = UUID.fromString("00000000-0000-4000-8000-000000000010");
    private static final SensorScope SCOPE = new SensorScope("sensor-envelope-bound-1", TENANT, null, Set.of(ENTITY), false);
    private static int failures = 0;

    private static SensorAuthorityResolver resolver() {
        return clientCert -> SCOPE;
    }

    private static ObjectNode baseRecord(long seq, String pad) {
        ObjectNode n = JSON.createObjectNode();
        n.put("sequence", seq);
        n.put("type", "SNMP_OBSERVATION_BATCH");
        ObjectNode payload = n.putObject("payload");
        payload.put("tenantId", TENANT.toString());
        payload.put("entityId", ENTITY.toString());
        payload.put("collectedAt", "2026-12-15T12:00:00Z");
        payload.put("protocol", "SNMP");
        payload.put("pad", pad == null ? "" : pad);
        ObjectNode pp = payload.putObject("protocolPayload");
        ArrayNode obs = pp.putArray("observations");
        ObjectNode o = obs.addObject();
        o.put("oid", ".1.3.6.1.2.1.1.3.0");
        o.put("status", "VALUE");
        ObjectNode v = o.putObject("value");
        v.put("unsigned", 1);
        return n;
    }

    private static int reserializedSize(JsonNode record) throws Exception {
        return JSON.writeValueAsBytes(record).length;
    }

    private static String nodeChecksum(List<JsonNode> records) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (JsonNode node : records) {
            digest.update(JSON.writeValueAsBytes(node));
        }
        byte[] hash = digest.digest();
        StringBuilder sb = new StringBuilder(hash.length * 2);
        for (byte b : hash) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static ObjectNode recordAtSize(long seq, int target) throws Exception {
        String pad = "x".repeat(Math.max(0, target));
        int lo = 0, hi = pad.length();
        ObjectNode exact = null;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            ObjectNode cand = baseRecord(seq, pad.substring(0, mid));
            int s = reserializedSize(cand);
            if (s == target) {
                exact = cand;
                break;
            }
            if (s < target) lo = mid + 1;
            else hi = mid - 1;
        }
        if (exact != null) return exact;
        for (int len = Math.max(0, lo - 8); len <= Math.min(pad.length(), lo + 8); len++) {
            ObjectNode cand = baseRecord(seq, pad.substring(0, len));
            if (reserializedSize(cand) == target) return cand;
        }
        throw new IllegalStateException("cannot hit exact reserialized size " + target);
    }

    private static ObjectNode batchRoot(List<JsonNode> records, String checksum) {
        ObjectNode root = JSON.createObjectNode();
        root.put("schemaVersion", 1);
        root.put("sensorId", "sensor-envelope-bound-1");
        root.put("bootEpoch", "epoch-1");
        root.put("batchId", "batch-core-hop");
        root.put("firstSequence", 1);
        root.put("lastSequence", records.size());
        root.put("checksum", checksum);
        ArrayNode arr = root.putArray("records");
        for (JsonNode r : records) arr.add(r);
        return root;
    }

    private static void fail(String msg) {
        failures++;
        System.out.println("ASSERT_FAIL " + msg);
    }

    /**
     * SIZE-GATE ONLY path. When WO_E2_DISABLE_VALIDATE_BATCH_BOUNDS=1, skips the gate
     * (Codex single-line fault at validateBatchBounds). Expected REJECT cases must then
     * fail assertions → nonzero process exit.
     */
    private static void runCaseExpect(
            IngestionValidator v,
            String name,
            byte[] rawBody,
            TelemetryBatchRequest req,
            String expectedOutcome,
            String expectedCode
    ) {
        boolean disableGate = "1".equals(System.getenv("WO_E2_DISABLE_VALIDATE_BATCH_BOUNDS"));
        try {
            if (disableGate) {
                System.out.println("MUTANT_DISABLE_VALIDATE_BATCH_BOUNDS=1 case=" + name);
                // Gate removed: treat as synthetic ACCEPT for size-gate discrimination.
                if ("ACCEPT".equals(expectedOutcome)) {
                    System.out.println("CASE label=SIZE-GATE-ONLY name=" + name + " outcome=ACCEPT (mutant-passthrough)");
                } else {
                    fail("mutant expected REJECT for " + name + " but gate disabled yielded no rejection");
                    System.out.println("CASE label=SIZE-GATE-ONLY name=" + name + " outcome=ACCEPT code=NONE (FALSE_GREEN_WITHOUT_ASSERT)");
                }
                return;
            }
            v.validateBatchBounds(req, rawBody, SCOPE);
            if (!"ACCEPT".equals(expectedOutcome)) {
                fail("name=" + name + " expected REJECT code=" + expectedCode + " got ACCEPT");
                System.out.println("CASE label=SIZE-GATE-ONLY name=" + name + " outcome=ACCEPT expected=REJECT");
                return;
            }
            System.out.println("CASE label=SIZE-GATE-ONLY name=" + name + " outcome=ACCEPT");
        } catch (IngestionException ex) {
            if (!"REJECT".equals(expectedOutcome)) {
                fail("name=" + name + " expected ACCEPT got REJECT code=" + ex.getCode());
                System.out.println("CASE label=SIZE-GATE-ONLY name=" + name + " outcome=REJECT code=" + ex.getCode() + " status=" + ex.getStatus());
                return;
            }
            if (expectedCode == null || !expectedCode.equals(ex.getCode())) {
                fail("name=" + name + " expected code=" + expectedCode + " got=" + ex.getCode());
            }
            System.out.println("CASE label=SIZE-GATE-ONLY name=" + name + " outcome=REJECT code=" + ex.getCode() + " status=" + ex.getStatus());
        } catch (Throwable t) {
            fail("name=" + name + " unexpected " + t.getClass().getSimpleName() + " msg=" + t.getMessage());
            System.out.println("CASE label=SIZE-GATE-ONLY name=" + name + " outcome=ERROR type=" + t.getClass().getSimpleName());
        }
    }

    private static void runSizedExpect(IngestionValidator v, String name, JsonNode record, String outcome, String code) throws Exception {
        List<JsonNode> records = List.of(record);
        String sum = nodeChecksum(records);
        ObjectNode root = batchRoot(records, sum);
        byte[] raw = JSON.writeValueAsBytes(root);
        TelemetryBatchRequest req = JSON.readValue(raw, TelemetryBatchRequest.class);
        System.out.println("RESERIALIZED name=" + name + " record_bytes=" + reserializedSize(record) + " body_bytes=" + raw.length);
        runCaseExpect(v, name, raw, req, outcome, code);
    }

    private static boolean goTransportRequired() {
        return "1".equals(System.getenv("GO_TRANSPORT_REQUIRED"));
    }

    private static void tryValidateAndExtractGoBytes(IngestionValidator v) throws Exception {
        boolean required = goTransportRequired();
        String dir = System.getenv("GO_BYTES_DIR");
        if (dir == null || dir.isBlank()) {
            if (required) {
                fail("GO_TRANSPORT required but GO_BYTES_DIR unset");
            } else {
                System.out.println("GO_TRANSPORT label=NOT_PROVEN reason=GO_BYTES_DIR_unset");
            }
            return;
        }
        Path batchPath = Path.of(dir, "go_upload_batch_snmp_numeric.json");
        if (!Files.isRegularFile(batchPath)) {
            if (required) {
                fail("GO_TRANSPORT required but missing_go_upload_batch path=" + batchPath);
            } else {
                System.out.println("GO_TRANSPORT label=NOT_PROVEN reason=missing_go_upload_batch path=" + batchPath);
            }
            return;
        }
        byte[] raw = Files.readAllBytes(batchPath);
        String digest = sha256Hex(raw);
        System.out.println("GO_TRANSPORT batch_bytes=" + raw.length + " sha256=" + digest);

        if (required) {
            String expectDigest = System.getenv("REQUIRED_GO_BATCH_SHA256");
            String expectBytesEnv = System.getenv("REQUIRED_GO_BATCH_BYTES");
            int expectBytes = expectBytesEnv == null || expectBytesEnv.isBlank() ? -1 : Integer.parseInt(expectBytesEnv);
            if (expectDigest == null || !expectDigest.equals(digest)) {
                fail("GO_TRANSPORT digest mismatch expected=" + expectDigest + " got=" + digest);
            }
            if (expectBytes >= 0 && raw.length != expectBytes) {
                fail("GO_TRANSPORT length mismatch expected=" + expectBytes + " got=" + raw.length);
            }
        }

        TelemetryBatchRequest req;
        try {
            req = JSON.readValue(raw, TelemetryBatchRequest.class);
        } catch (Exception e) {
            if (required) {
                fail("GO_TRANSPORT batch_parse_failed msg=" + e.getMessage());
            } else {
                System.out.println("GO_TRANSPORT label=NOT_PROVEN reason=batch_parse_failed msg=" + e.getMessage());
            }
            return;
        }

        // Positive oracle: ACCEPT + nonzero observations when required.
        try {
            TelemetryObservationBatch obs = v.validateAndExtract(raw, req, SCOPE);
            int n = obs == null ? 0 : (obs.numericObservations().size() + obs.counterObservations().size());
            System.out.println("GO_TRANSPORT label=validateAndExtract outcome=ACCEPT observations=" + n);
            if (required && n <= 0) {
                fail("GO_TRANSPORT ACCEPT with zero extracted observations");
            }
        } catch (IngestionException ex) {
            System.out.println("GO_TRANSPORT label=validateAndExtract outcome=REJECT code=" + ex.getCode() + " status=" + ex.getStatus() + " msg=" + ex.getMessage());
            if (required) {
                fail("GO_TRANSPORT expected ACCEPT got REJECT code=" + ex.getCode());
            }
        } catch (Throwable t) {
            fail("GO_TRANSPORT unexpected " + t.getClass().getSimpleName() + " " + t.getMessage());
            System.out.println("GO_TRANSPORT label=validateAndExtract outcome=ERROR type=" + t.getClass().getSimpleName());
        }

        if (!required) {
            return;
        }

        // PARSER_ONLY control: incomplete DTO / non-body parse path. Honest label — not a checksum proof.
        try {
            TelemetryBatchRequest incompleteReq = JSON.readValue("{\"schemaVersion\":1}", TelemetryBatchRequest.class);
            v.validateAndExtract(raw, incompleteReq, SCOPE);
            fail("GO_TRANSPORT_NEG parser_only incomplete DTO expected REJECT but ACCEPT");
        } catch (IngestionException ex) {
            if (!"ERR_SENSOR_ID_REQUIRED".equals(ex.getCode())) {
                fail("GO_TRANSPORT_NEG parser_only expected code=ERR_SENSOR_ID_REQUIRED got=" + ex.getCode());
            }
            System.out.println("GO_TRANSPORT_NEG label=PARSER_ONLY outcome=REJECT code=" + ex.getCode());
        } catch (Exception e) {
            fail("GO_TRANSPORT_NEG parser_only unexpected " + e.getClass().getSimpleName() + " " + e.getMessage());
        }

        // CHECKSUM_ONLY: valid JSON whose checksum field alone differs → ERR_CHECKSUM_MISMATCH.
        ObjectNode checksumOnlyRoot = (ObjectNode) JSON.readTree(raw);
        String goodChecksum = checksumOnlyRoot.path("checksum").asText();
        String badChecksum = "0000000000000000000000000000000000000000000000000000000000000000";
        if (badChecksum.equals(goodChecksum)) {
            badChecksum = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";
        }
        checksumOnlyRoot.put("checksum", badChecksum);
        byte[] checksumOnlyRaw = JSON.writeValueAsBytes(checksumOnlyRoot);
        TelemetryBatchRequest checksumOnlyReq = JSON.readValue(checksumOnlyRaw, TelemetryBatchRequest.class);
        try {
            TelemetryObservationBatch obs = v.validateAndExtract(checksumOnlyRaw, checksumOnlyReq, SCOPE);
            int n = obs == null ? 0 : (obs.numericObservations().size() + obs.counterObservations().size());
            fail("GO_TRANSPORT_NEG checksum_only expected REJECT got ACCEPT observations=" + n);
        } catch (IngestionException ex) {
            if (!"ERR_CHECKSUM_MISMATCH".equals(ex.getCode())) {
                fail("GO_TRANSPORT_NEG checksum_only expected code=ERR_CHECKSUM_MISMATCH got=" + ex.getCode());
            }
            System.out.println("GO_TRANSPORT_NEG label=CHECKSUM_ONLY outcome=REJECT code=" + ex.getCode());
        } catch (Exception e) {
            fail("GO_TRANSPORT_NEG checksum_only unexpected " + e.getClass().getSimpleName() + " " + e.getMessage());
        }

        // AUTHORITY_ONLY: valid checksum bytes, foreign entity scope → ERR_ENTITY_SCOPE_UNAUTHORIZED.
        SensorScope foreign = new SensorScope("sensor-envelope-bound-1", TENANT, null, Set.of(), false);
        IngestionValidator foreignValidator = new IngestionValidator(JSON, clientCert -> foreign);
        try {
            TelemetryObservationBatch obs = foreignValidator.validateAndExtract(raw, req, foreign);
            int n = obs == null ? 0 : (obs.numericObservations().size() + obs.counterObservations().size());
            fail("GO_TRANSPORT_NEG authority_only expected REJECT got ACCEPT observations=" + n);
        } catch (IngestionException ex) {
            if (!"ERR_ENTITY_SCOPE_UNAUTHORIZED".equals(ex.getCode())) {
                fail("GO_TRANSPORT_NEG authority_only expected code=ERR_ENTITY_SCOPE_UNAUTHORIZED got=" + ex.getCode());
            }
            System.out.println("GO_TRANSPORT_NEG label=AUTHORITY_ONLY outcome=REJECT code=" + ex.getCode());
        } catch (Exception e) {
            fail("GO_TRANSPORT_NEG authority_only unexpected " + e.getClass().getSimpleName() + " " + e.getMessage());
        }
    }

    private static String sha256Hex(byte[] bytes) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] hash = digest.digest(bytes);
        StringBuilder sb = new StringBuilder(hash.length * 2);
        for (byte b : hash) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        System.out.println("PRODUCT_PIN=de25af591b50813aff31f8fd2465034cf59d570c");
        System.out.println("LABEL=SIZE-GATE-ONLY");
        System.out.println("MAX_RECORD_BYTES=" + IngestionValidator.MAX_RECORD_BYTES);
        System.out.println("MAX_BATCH_BYTES=" + IngestionValidator.MAX_BATCH_BYTES);
        System.out.println("MAX_RECORDS=" + IngestionValidator.MAX_RECORDS);
        System.out.println("MUTANT_DISABLE_VALIDATE_BATCH_BOUNDS=" + System.getenv("WO_E2_DISABLE_VALIDATE_BATCH_BOUNDS"));

        IngestionValidator validator = new IngestionValidator(JSON, resolver());

        int gate = IngestionValidator.MAX_RECORD_BYTES;
        ObjectNode below = recordAtSize(1, gate - 1);
        ObjectNode equal = recordAtSize(1, gate);
        ObjectNode above = recordAtSize(1, gate + 1);
        System.out.println("RESERIALIZED below=" + reserializedSize(below) + " equal=" + reserializedSize(equal) + " above=" + reserializedSize(above));

        runSizedExpect(validator, "record_just_below_524288", below, "ACCEPT", null);
        runSizedExpect(validator, "record_equal_524288", equal, "ACCEPT", null);
        runSizedExpect(validator, "record_above_524288", above, "REJECT", "ERR_RECORD_TOO_LARGE");

        List<JsonNode> one = List.of(baseRecord(1, "x"));
        String sum = nodeChecksum(one);
        ObjectNode rootTiny = batchRoot(one, sum);
        byte[] tinyRaw = JSON.writeValueAsBytes(rootTiny);
        TelemetryBatchRequest tinyReq = JSON.readValue(tinyRaw, TelemetryBatchRequest.class);
        byte[] bodyEqual = new byte[IngestionValidator.MAX_BATCH_BYTES];
        System.arraycopy(tinyRaw, 0, bodyEqual, 0, Math.min(tinyRaw.length, bodyEqual.length));
        runCaseExpect(validator, "body_equal_2097152", bodyEqual, tinyReq, "ACCEPT", null);
        byte[] bodyAbove = new byte[IngestionValidator.MAX_BATCH_BYTES + 1];
        runCaseExpect(validator, "body_above_2097152", bodyAbove, tinyReq, "REJECT", "ERR_BATCH_TOO_LARGE");

        List<JsonNode> thousand = new ArrayList<>(1000);
        for (int i = 1; i <= 1000; i++) thousand.add(baseRecord(i, "r"));
        String sum1000 = nodeChecksum(thousand);
        ObjectNode root1000 = batchRoot(thousand, sum1000);
        byte[] raw1000 = JSON.writeValueAsBytes(root1000);
        TelemetryBatchRequest req1000 = JSON.readValue(raw1000, TelemetryBatchRequest.class);
        System.out.println("RECORDS_1000 body_bytes=" + raw1000.length);
        runCaseExpect(validator, "records_1000", raw1000, req1000, "ACCEPT", null);

        List<JsonNode> thousandOne = new ArrayList<>(1001);
        for (int i = 1; i <= 1001; i++) thousandOne.add(baseRecord(i, "r"));
        String sum1001 = nodeChecksum(thousandOne);
        ObjectNode root1001 = batchRoot(thousandOne, sum1001);
        byte[] raw1001 = JSON.writeValueAsBytes(root1001);
        TelemetryBatchRequest req1001 = JSON.readValue(raw1001, TelemetryBatchRequest.class);
        runCaseExpect(validator, "records_1001", raw1001, req1001, "REJECT", "ERR_RECORDS_LIMIT_EXCEEDED");

        tryValidateAndExtractGoBytes(validator);

        System.out.println("CORE_HOP_PROBE_DONE failures=" + failures);
        if (failures > 0) {
            System.out.println("PROBE_EXIT nonzero failures=" + failures);
            System.exit(1);
        }
    }
}
