// WO-E2 Core hop probe — POC / NOT_CERTIFIED
// Compiles against product IngestionValidator at de25af59. No keys. Network none after bootstrap.
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.core.ingestion.IngestionException;
import com.platform.core.ingestion.IngestionValidator;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.dto.TelemetryBatchRequest;

import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

public final class CoreRecordSizeProbe {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final UUID TENANT = UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID ENTITY = UUID.fromString("00000000-0000-4000-8000-000000000010");
    private static final SensorScope SCOPE = new SensorScope("sensor-envelope-bound-1", TENANT, null, Set.of(ENTITY), false);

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

    private static void runCase(IngestionValidator v, String name, byte[] rawBody, TelemetryBatchRequest req) {
        try {
            v.validateBatchBounds(req, rawBody, SCOPE);
            System.out.println("CASE name=" + name + " outcome=ACCEPT");
        } catch (IngestionException ex) {
            System.out.println("CASE name=" + name + " outcome=REJECT code=" + ex.getCode() + " status=" + ex.getStatus());
        } catch (Throwable t) {
            System.out.println("CASE name=" + name + " outcome=ERROR type=" + t.getClass().getSimpleName() + " msg=" + t.getMessage());
        }
    }

    private static void runSized(IngestionValidator v, String name, JsonNode record) throws Exception {
        List<JsonNode> records = List.of(record);
        String sum = nodeChecksum(records);
        ObjectNode root = batchRoot(records, sum);
        byte[] raw = JSON.writeValueAsBytes(root);
        TelemetryBatchRequest req = JSON.readValue(raw, TelemetryBatchRequest.class);
        System.out.println("RESERIALIZED name=" + name + " record_bytes=" + reserializedSize(record) + " body_bytes=" + raw.length);
        runCase(v, name, raw, req);
    }

    public static void main(String[] args) throws Exception {
        System.out.println("PRODUCT_PIN=de25af591b50813aff31f8fd2465034cf59d570c");
        System.out.println("MAX_RECORD_BYTES=" + IngestionValidator.MAX_RECORD_BYTES);
        System.out.println("MAX_BATCH_BYTES=" + IngestionValidator.MAX_BATCH_BYTES);
        System.out.println("MAX_RECORDS=" + IngestionValidator.MAX_RECORDS);

        IngestionValidator validator = new IngestionValidator(JSON, resolver());

        int gate = IngestionValidator.MAX_RECORD_BYTES;
        ObjectNode below = recordAtSize(1, gate - 1);
        ObjectNode equal = recordAtSize(1, gate);
        ObjectNode above = recordAtSize(1, gate + 1);
        System.out.println("RESERIALIZED below=" + reserializedSize(below) + " equal=" + reserializedSize(equal) + " above=" + reserializedSize(above));

        runSized(validator, "record_just_below_524288", below);
        runSized(validator, "record_equal_524288", equal);
        runSized(validator, "record_above_524288", above);

        // Body gates: equal body length passes size check; +1 rejects.
        List<JsonNode> one = List.of(baseRecord(1, "x"));
        String sum = nodeChecksum(one);
        ObjectNode rootTiny = batchRoot(one, sum);
        byte[] tinyRaw = JSON.writeValueAsBytes(rootTiny);
        TelemetryBatchRequest tinyReq = JSON.readValue(tinyRaw, TelemetryBatchRequest.class);
        byte[] bodyEqual = new byte[IngestionValidator.MAX_BATCH_BYTES];
        System.arraycopy(tinyRaw, 0, bodyEqual, 0, Math.min(tinyRaw.length, bodyEqual.length));
        // Body length gate uses rawBody.length only; supply exact-size buffer
        runCase(validator, "body_equal_2097152", bodyEqual, tinyReq);
        byte[] bodyAbove = new byte[IngestionValidator.MAX_BATCH_BYTES + 1];
        runCase(validator, "body_above_2097152", bodyAbove, tinyReq);

        List<JsonNode> thousand = new ArrayList<>(1000);
        for (int i = 1; i <= 1000; i++) thousand.add(baseRecord(i, "r"));
        String sum1000 = nodeChecksum(thousand);
        ObjectNode root1000 = batchRoot(thousand, sum1000);
        byte[] raw1000 = JSON.writeValueAsBytes(root1000);
        TelemetryBatchRequest req1000 = JSON.readValue(raw1000, TelemetryBatchRequest.class);
        System.out.println("RECORDS_1000 body_bytes=" + raw1000.length);
        runCase(validator, "records_1000", raw1000, req1000);

        List<JsonNode> thousandOne = new ArrayList<>(1001);
        for (int i = 1; i <= 1001; i++) thousandOne.add(baseRecord(i, "r"));
        String sum1001 = nodeChecksum(thousandOne);
        ObjectNode root1001 = batchRoot(thousandOne, sum1001);
        byte[] raw1001 = JSON.writeValueAsBytes(root1001);
        TelemetryBatchRequest req1001 = JSON.readValue(raw1001, TelemetryBatchRequest.class);
        runCase(validator, "records_1001", raw1001, req1001);

        System.out.println("CORE_HOP_PROBE_DONE");
    }
}
