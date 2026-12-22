package com.platform.core.ingestion.typed;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.ingestion.IngestionException;
import com.platform.core.ingestion.IngestionValidator;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.icmp.IcmpObservationDecoder;
import org.springframework.http.HttpStatus;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Set;
import java.util.UUID;

/** Bounded admission of the existing Sensor wire contracts; no source claim grants authority. */
public final class TypedEvidenceDecoder {
    private final ObjectMapper mapper;
    private static final Set<String> FLOW = Set.of("NETFLOW_V5_PACKET", "NETFLOW_V9_PACKET", "IPFIX_PACKET", "SFLOW_V5_PACKET");
    public TypedEvidenceDecoder(ObjectMapper mapper) {
        this.mapper = mapper.copy().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }
    public static boolean supports(String type) {
        return "icmp_observation_v1".equals(type) || "SYSLOG_EVENT".equals(type) || FLOW.contains(type);
    }
    public JsonNode payload(JsonNode node) {
        try {
            if (node.isTextual()) {
                String value = node.textValue();
                if (value.length() > IngestionValidator.MAX_RECORD_BYTES * 2) throw invalid("Typed payload exceeds byte bound");
                byte[] bytes = value.stripLeading().startsWith("{") ? value.getBytes(StandardCharsets.UTF_8) : Base64.getDecoder().decode(value);
                if (bytes.length > IngestionValidator.MAX_RECORD_BYTES) throw invalid("Typed payload exceeds byte bound");
                try (var parser = mapper.createParser(bytes)) {
                    JsonNode parsed = mapper.readTree(parser);
                    if (parser.nextToken() != null) throw invalid("Trailing typed payload data");
                    node = parsed;
                }
            }
            if (node == null || !node.isObject() || mapper.writeValueAsBytes(node).length > IngestionValidator.MAX_RECORD_BYTES)
                throw invalid("Typed payload must be a bounded object");
            boundedDepth(node,0);
            return node;
        } catch (IngestionException e) { throw e; }
        catch (Exception e) { throw new IngestionException(HttpStatus.BAD_REQUEST,"ERR_MALFORMED_RECORD_PAYLOAD","Malformed typed payload JSON"); }
    }
    public CanonicalTypedObservation decode(String type, String recordClass, JsonNode input, SensorScope scope, String sequenceId) {
        JsonNode env = payload(input);
        if (!supports(type)) throw invalid("Unsupported typed record");
        if (env.has("value") || env.has("metric_id") || env.has("observations")) throw invalid("Typed evidence cannot masquerade as numeric telemetry");
        String entity, tenant, sensor, protocol, quality, status;
        Instant time;
        if ("icmp_observation_v1".equals(type)) {
            if (!"METRIC".equals(recordClass)) throw invalid("ICMP spool class mismatch");
            try {
                var decoded = new IcmpObservationDecoder(mapper).decode(env);
                entity=decoded.entityId(); tenant=decoded.tenantId(); sensor=decoded.sensorId();
                protocol=decoded.protocol(); quality=decoded.quality().name(); status=decoded.status(); time=decoded.collectedAt();
            } catch (RuntimeException e) { throw invalid("Invalid ICMP evidence"); }
        } else if (FLOW.contains(type)) {
            if (!"FLOW".equals(recordClass)) throw invalid("Flow spool class mismatch");
            fields(env, Set.of("schemaVersion","protocol","sensorId","tenantId","exporterEntityId","receivedAt","recordCount","packet"));
            version(env,"schemaVersion");
            protocol=text(env,"protocol");
            String expected=switch(type) {case "NETFLOW_V5_PACKET" -> "NETFLOW_V5"; case "NETFLOW_V9_PACKET" -> "NETFLOW_V9"; case "IPFIX_PACKET" -> "IPFIX"; default -> "SFLOW_V5";};
            if (!expected.equals(protocol)) throw invalid("Flow protocol/type mismatch");
            sensor=text(env,"sensorId");tenant=text(env,"tenantId");entity=text(env,"exporterEntityId");time=timestamp(env,"receivedAt");
            JsonNode packet=env.path("packet");
            if (!packet.isObject() || !env.path("recordCount").isIntegralNumber() || !env.path("recordCount").canConvertToInt() || env.path("recordCount").intValue()<0)
                throw invalid("Malformed Flow packet/count");
            validateFlow(type,packet,env.path("recordCount").intValue(),sensor);
            quality=(packet.path("MissingPackets").asLong()>0 || packet.path("MissingDatagrams").asLong()>0) ? "PARTIAL" : "UNKNOWN";
            if ("NETFLOW_V9_PACKET".equals(type)) for(JsonNode set:packet.path("Sets")) if(set.path("Status").asInt(-1)!=0) quality="PARTIAL";
            status="EVIDENCE_RECEIVED";
        } else {
            if (!"SYSLOG".equals(recordClass)) throw invalid("Syslog spool class mismatch");
            fields(env,Set.of("schemaVersion","receivedAt","eventTime","source","protocol","format","quality","statusCode","payloadSchemaVersion","payload"));
            version(env,"schemaVersion");version(env,"payloadSchemaVersion");
            protocol=text(env,"protocol");if(!"SYSLOG".equals(protocol)) throw invalid("Syslog protocol mismatch");
            JsonNode source=env.path("source");
            fields(source,Set.of("sensorId","tenantId","entityId","transport","sourceAddress"));
            sensor=text(source,"sensorId");tenant=text(source,"tenantId");entity=text(source,"entityId");
            String transport=text(source,"transport"), address=text(source,"sourceAddress");
            if (!Set.of("UDP","TCP","TLS").contains(transport) || address.length()>512) throw invalid("Invalid Syslog source provenance");
            time=timestamp(env,"receivedAt");quality=text(env,"quality");
            if (!Set.of("GOOD","PARTIAL").contains(quality)) throw invalid("Invalid Syslog quality");
            status=env.path("statusCode").asText("");if(status.isBlank()) status="PARSED";
            JsonNode event=env.path("payload");version(event,"schemaVersion");
            if (!quality.equals(text(event,"quality")) || !text(env,"format").equals(text(event,"format"))
                    || !time.equals(timestamp(event,"receivedAt")) || !transport.equals(text(event.path("source"),"transport"))
                    || !address.equals(text(event.path("source"),"address"))) throw invalid("Contradictory Syslog provenance");
            for(String key:new String[]{"facility","severity"}) if(!event.path(key).isIntegralNumber()) throw invalid("Invalid Syslog priority");
            if(event.path("facility").asInt()<0 || event.path("facility").asInt()>23 || event.path("severity").asInt()<0 || event.path("severity").asInt()>7) throw invalid("Invalid Syslog priority");
            if(env.hasNonNull("eventTime")) { timestamp(env,"eventTime"); if(!env.get("eventTime").equals(event.get("eventTime"))) throw invalid("Contradictory Syslog event time"); }
            else if(event.hasNonNull("eventTime")) throw invalid("Missing Syslog event time provenance");
        }
        if (!scope.tenantId().toString().equalsIgnoreCase(tenant) || !scope.sensorId().equals(sensor))
            throw new IngestionException(HttpStatus.FORBIDDEN,"ERR_TYPED_SOURCE_SCOPE_MISMATCH","Typed source does not match authenticated Sensor scope");
        if (entity.length()!=36) throw invalid("Invalid typed entity identity");
        if (!scope.isEntityAllowed(entity)) throw new IngestionException(HttpStatus.FORBIDDEN,"ERR_ENTITY_SCOPE_UNAUTHORIZED","Typed source entity is not authorized");
        try {
            return new CanonicalTypedObservation(CanonicalTypedObservation.KIND,1,scope.tenantId().toString(),scope.sensorId(),UUID.fromString(entity).toString(),sequenceId,time,type,protocol,quality,status,mapper.writeValueAsString(env));
        } catch (Exception e) { throw invalid("Typed evidence could not be canonicalized"); }
    }
    private static void validateFlow(String type,JsonNode packet,int count,String sensor) {
        JsonNode rows;
        switch(type) {
            case "NETFLOW_V5_PACKET" -> {
                rows=packet.path("Records");
                if(integer(packet.path("Header"),"Version",5,5)!=5 || integer(packet.path("Header"),"Count",1,30)!=count || !rows.isArray() || rows.size()!=count || count<1 || count>30)
                    throw invalid("Invalid NetFlow v5 geometry");
                for(JsonNode row:rows) {unsigned(row,"DPkts",32);unsigned(row,"DOctets",32);}
                if(!sensor.equals(text(packet.path("Transport"),"sensorId"))) throw invalid("Flow transport Sensor mismatch");
            }
            case "NETFLOW_V9_PACKET" -> {
                rows=packet.path("Sets");if(!rows.isArray()) throw invalid("Missing NetFlow v9 data sets");
                long actual=0;
                for(JsonNode set:rows) {
                    int status=integer(set,"Status",0,3);
                    integer(set,"Count",0,65535);integer(set,"TemplateID",256,65535);
                    actual+=set.path("Count").asInt();
                    if(status==0) {
                        JsonNode layout=set.path("Layout");
                        if(!layout.path("fields").isArray() || layout.path("fields").isEmpty() || layout.path("width").asInt()<=0) throw invalid("Missing NetFlow schema provenance");
                        integer(layout,"kind",0,1);integer(layout,"scopeCount",0,layout.path("fields").size());
                        int width=0;for(JsonNode field:layout.path("fields")) {integer(field,"Type",0,65535);int length=integer(field,"Length",1,65535);width=Math.addExact(width,length);}
                        if(width!=layout.path("width").asInt()) throw invalid("Contradictory NetFlow schema width");
                        try { if(Base64.getDecoder().decode(text(set,"Raw")).length!=(long)width*set.path("Count").asInt())throw invalid("Invalid NetFlow raw rows"); }
                        catch(IllegalArgumentException e){throw invalid("Invalid NetFlow raw rows");}
                    } else if(set.path("Count").asInt()!=0) throw invalid("Unresolved templates cannot declare decoded records");
                }
                if(actual!=count)throw invalid("NetFlow row count mismatch");
            }
            case "IPFIX_PACKET" -> {
                rows=packet.path("DataSets");if(!rows.isArray()) throw invalid("Missing IPFIX data sets");
                long actual=0;for(JsonNode set:rows) { if(!set.isObject() || set.path("TemplateID").asInt()<256 || !set.path("Records").isArray())throw invalid("Invalid IPFIX data set");actual+=set.path("Records").size();for(JsonNode row:set.path("Records"))if(!row.path("Fields").isArray() || row.path("Fields").isEmpty())throw invalid("Missing IPFIX field provenance");}
                if(actual!=count)throw invalid("IPFIX row count mismatch");
                if(!packet.path("Key").path("ObservationDomainID").equals(packet.path("ObservationDomainID")))throw invalid("IPFIX observation domain mismatch");
            }
            default -> {
                JsonNode datagram=packet.path("Datagram");rows=datagram.path("Samples");
                if(!datagram.isObject() || !rows.isArray() || rows.size()!=count || !packet.path("Epoch").isIntegralNumber())throw invalid("Invalid sFlow observation");
                unsigned(packet,"Epoch",64);text(packet,"Status");
            }
        }
    }
    public void validateStored(CanonicalTypedObservation obs) {
        var scope=new SensorScope(obs.sensorId(),UUID.fromString(obs.tenantId()),null,Set.of(UUID.fromString(obs.entityId())),false);
        String cls="icmp_observation_v1".equals(obs.recordType()) ? "METRIC" : "SYSLOG_EVENT".equals(obs.recordType()) ? "SYSLOG" : "FLOW";
        var decoded=decode(obs.recordType(),cls,payload(mapper.getNodeFactory().textNode(obs.payloadJson())),scope,obs.sequenceId());
        if(!decoded.equals(obs))throw invalid("Canonical typed metadata contradicts source evidence");
    }
    private static String text(JsonNode node,String key) {
        JsonNode value=node.path(key);if(!value.isTextual() || value.textValue().isBlank() || value.textValue().length()>512)throw invalid("Missing or invalid typed field: "+key);return value.textValue();
    }
    private static Instant timestamp(JsonNode node,String key) {try{return Instant.parse(text(node,key));}catch(RuntimeException e){throw invalid("Invalid typed source timestamp");}}
    private static void version(JsonNode node,String key) {if(!node.path(key).isIntegralNumber() || !node.path(key).canConvertToInt() || node.path(key).asInt()!=1)throw invalid("Unsupported typed schema");}
    private static void fields(JsonNode node,Set<String> allowed) {if(!node.isObject())throw invalid("Typed object required");node.fieldNames().forEachRemaining(key->{if(!allowed.contains(key))throw invalid("Unknown typed envelope field: "+key);});}
    private static int integer(JsonNode node,String field,int min,int max) {
        var value=node.path(field);
        if(!value.isIntegralNumber() || !value.canConvertToInt() || value.intValue()<min || value.intValue()>max)throw invalid("Invalid typed integer: "+field);
        return value.intValue();
    }
    private static void unsigned(JsonNode node,String field,int bits) {
        var value=node.path(field);
        if(!value.isIntegralNumber() || value.bigIntegerValue().signum()<0 || value.bigIntegerValue().bitLength()>bits)throw invalid("Invalid unsigned source field: "+field);
    }
    private static void boundedDepth(JsonNode node,int depth) {
        if(depth>32)throw invalid("Typed evidence nesting exceeds bound");
        if(node.isContainerNode()) for(JsonNode child:node) boundedDepth(child,depth+1);
    }
    private static IngestionException invalid(String message) {return new IngestionException(HttpStatus.BAD_REQUEST,"ERR_TYPED_EVIDENCE_INVALID",message);}
}
