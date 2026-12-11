package com.platform.core.ingestion;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.dto.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
class TypedEvidenceIngestionTest {
 static final String TENANT="11111111-1111-1111-1111-111111111111", ENTITY="22222222-2222-2222-2222-222222222222";
 final ObjectMapper mapper=new ObjectMapper().findAndRegisterModules();
 final SensorScope scope=new SensorScope("sensor-net-01",UUID.fromString(TENANT),null,Set.of(UUID.fromString(ENTITY)),false);
 ObjectNode flow() throws Exception { return (ObjectNode)mapper.readTree("""
 {"schemaVersion":1,"protocol":"NETFLOW_V5","sensorId":"sensor-net-01","tenantId":"11111111-1111-1111-1111-111111111111","exporterEntityId":"22222222-2222-2222-2222-222222222222","receivedAt":"2026-12-07T00:00:00Z","recordCount":1,"packet":{"Header":{"Version":5,"Count":1},"Records":[{"DPkts":1,"DOctets":4294967295}],"Transport":{"sensorId":"sensor-net-01","receivedAt":"2026-12-07T00:00:00Z"},"Exporter":{"exporterEntityId":"22222222-2222-2222-2222-222222222222"},"StreamID":"exporter-scope"}}
 """); }
 TelemetryObservationBatch extract(String cls,String type,JsonNode payload) {
  var record=mapper.createObjectNode().put("sequence",1).put("class",cls).put("type",type);record.set("payload",payload);
  var batch=new TelemetryBatchRequest(1,scope.sensorId(),"boot-1","batch-1",1,1,"checksum",List.of(record));
  return new IngestionValidator(mapper,null).extractCanonicalObservations(batch,scope);
 }
 @Test void typedFlowIsAcceptedWithoutNumericMasquerade() throws Exception {
  var batch=extract("FLOW","NETFLOW_V5_PACKET",flow());
  assertEquals(1,batch.size());assertTrue(batch.numericObservations().isEmpty());assertTrue(batch.counterObservations().isEmpty());
 }
 ObjectNode icmp() throws Exception {return (ObjectNode)mapper.readTree("""
 {"schemaVersion":1,"batchId":"icmp-fixture","recordType":"icmp_observation_v1","collectedAt":"2026-12-07T00:00:00Z","sensorId":"sensor-net-01","tenantId":"11111111-1111-1111-1111-111111111111","entityId":"22222222-2222-2222-2222-222222222222","job":{"jobId":"job","assignmentKey":"assignment","assignmentVersion":18446744073709551615,"attempt":1},"protocol":"ICMP","protocolVersion":"4","operation":"ECHO","status":"COLLECTED_WITH_LOSS","quality":"PARTIAL","protocolSchemaVersion":1,"protocolPayload":{"schemaVersion":1,"target":"192.0.2.1","ipVersion":4,"source":"SENSOR_PING_SOCKET","startedAt":"2026-12-06T23:59:59Z","completedAt":"2026-12-07T00:00:00Z","requestedSamples":2,"received":1,"packetLossPct":50.0,"minRttMicros":100,"avgRttMicros":100,"maxRttMicros":100,"samples":[{"sequence":1,"success":true,"rttMicros":100},{"sequence":2,"success":false,"errorCode":"ICMP_TIMEOUT"}]}}
 """);}
 ObjectNode syslog() throws Exception {return (ObjectNode)mapper.readTree("""
 {"schemaVersion":1,"receivedAt":"2026-12-07T00:00:00Z","source":{"sensorId":"sensor-net-01","tenantId":"11111111-1111-1111-1111-111111111111","entityId":"22222222-2222-2222-2222-222222222222","transport":"UDP","sourceAddress":"192.0.2.10:514"},"protocol":"SYSLOG","format":"RFC3164","quality":"PARTIAL","payloadSchemaVersion":1,"payload":{"schemaVersion":1,"receivedAt":"2026-12-07T00:00:00Z","timestampQuality":"UNRESOLVED_RFC3164_YEAR_TIMEZONE","source":{"transport":"UDP","address":"192.0.2.10:514"},"facility":1,"severity":5,"hostname":"untrusted-message-host","message":"untrusted text is evidence","rawEvidence":"<13>original bytes","format":"RFC3164","quality":"PARTIAL"}}
 """);}
 @Test void partialIcmpPreservesSamplesLossAndUnsignedAssignmentProvenance() throws Exception {
  var batch=extract("METRIC","icmp_observation_v1",icmp());var obs=batch.typedObservations().getFirst();
  assertEquals("PARTIAL",obs.quality());assertEquals("COLLECTED_WITH_LOSS",obs.status());
  var payload=mapper.readTree(obs.payloadJson());assertEquals("18446744073709551615",payload.path("job").path("assignmentVersion").asText());
  assertEquals(2,payload.path("protocolPayload").path("samples").size());assertEquals(50,payload.path("protocolPayload").path("packetLossPct").asDouble());
  assertFalse(obs.payloadJson().contains("DEVICE_DOWN"));assertEquals(icmp(),payload);
 }
 @Test void syslogPreservesRawEvidenceAndUsesBoundEntityInsteadOfHostname() throws Exception {
  var obs=extract("SYSLOG","SYSLOG_EVENT",syslog()).typedObservations().getFirst();assertEquals(ENTITY,obs.entityId());assertEquals(syslog(),mapper.readTree(obs.payloadJson()));
  assertEquals("telemetry.log.v1",obs.topic());assertEquals("PARTIAL",obs.quality());
 }
 @Test void rejectsContradictoryTenantSensorEntityAndSpoolClass() throws Exception {
  for(String field:List.of("tenantId","sensorId","exporterEntityId")) {var f=flow();f.put(field,"33333333-3333-3333-3333-333333333333");assertThrows(IngestionException.class,()->extract("FLOW","NETFLOW_V5_PACKET",f));}
  assertThrows(IngestionException.class,()->extract("METRIC","NETFLOW_V5_PACKET",flow()));
 }
 @Test void rejectsMalformedFlowCountsAndNumericMasquerade() throws Exception {
  var f=flow();f.put("recordCount",2);assertThrows(IngestionException.class,()->extract("FLOW","NETFLOW_V5_PACKET",f));
  var numeric=flow();numeric.put("value",0);assertThrows(IngestionException.class,()->extract("FLOW","NETFLOW_V5_PACKET",numeric));
 }
 @Test void rejectsSyslogSourceContradictionAndUnboundPayload() throws Exception {
  var f=syslog();((ObjectNode)f.path("source")).remove("entityId");assertThrows(IngestionException.class,()->extract("SYSLOG","SYSLOG_EVENT",f));
  var other=syslog();((ObjectNode)other.path("payload").path("source")).put("address","198.51.100.1:514");assertThrows(IngestionException.class,()->extract("SYSLOG","SYSLOG_EVENT",other));
 }
 @Test void rejectsDuplicateTrailingOversizeAndDeepEncodedPayloads() throws Exception {
  String duplicate=mapper.writeValueAsString(flow()).replace("\"schemaVersion\":1","\"schemaVersion\":1,\"schemaVersion\":1");
  for(String json:List.of(duplicate,mapper.writeValueAsString(flow())+"{}","{\"pad\":\""+"x".repeat(600000)+"\"}")) {
   var encoded=mapper.getNodeFactory().textNode(Base64.getEncoder().encodeToString(json.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
   assertThrows(IngestionException.class,()->extract("FLOW","NETFLOW_V5_PACKET",encoded));
  }
 }
 @Test void encodedSensorSpoolPayloadRoundTripsWithoutPrecisionLoss() throws Exception {
  var original=flow();var encoded=mapper.getNodeFactory().textNode(Base64.getEncoder().encodeToString(mapper.writeValueAsBytes(original)));
  var first=extract("FLOW","NETFLOW_V5_PACKET",encoded).typedObservations().getFirst();
  assertEquals(original,mapper.readTree(first.payloadJson()));assertEquals(first,extract("FLOW","NETFLOW_V5_PACKET",encoded).typedObservations().getFirst());
 }
 @Test void ipfixPreservesTemplateDomainRawCounterBytesAndUnsignedEpoch() throws Exception {
  var env=flow();env.put("protocol","IPFIX");
  env.set("packet",mapper.readTree("""
  {"Key":{"ObservationDomainID":7,"Epoch":18446744073709551615,"ExporterBinding":"binding","Source":"192.0.2.1:2055","Collector":"192.0.2.2:2055"},"ObservationDomainID":7,"ReceivedAt":"2026-12-07T00:00:00Z","TemplatesApplied":1,"DataSets":[{"TemplateID":256,"Options":false,"ScopeCount":0,"Records":[{"Fields":[{"ElementID":1,"Length":8,"Enterprise":false,"EnterpriseNumber":0,"Value":"//////////8="}]}]}]}
  """));
  var obs=extract("FLOW","IPFIX_PACKET",env).typedObservations().getFirst();assertEquals(env,mapper.readTree(obs.payloadJson()));
  assertTrue(obs.payloadJson().contains("18446744073709551615"));assertTrue(obs.payloadJson().contains("//////////8="));
  ((ObjectNode)env.path("packet")).put("ObservationDomainID",8);assertThrows(IngestionException.class,()->extract("FLOW","IPFIX_PACKET",env));
 }
 @Test void netflowV9PreservesTemplateMissAndRawSchemaWithoutFabricatingTraffic() throws Exception {
  var env=flow();env.put("protocol","NETFLOW_V9");env.put("recordCount",0);
  env.set("packet",mapper.readTree("""
  {"Key":{"SourceID":7},"MissingPackets":2,"Sets":[{"TemplateID":256,"Status":1,"Count":0,"Layout":null,"Raw":null}]}
  """));
  var obs=extract("FLOW","NETFLOW_V9_PACKET",env).typedObservations().getFirst();assertEquals("PARTIAL",obs.quality());assertEquals(env,mapper.readTree(obs.payloadJson()));
  env.put("recordCount",1);((ObjectNode)env.path("packet").path("Sets").get(0)).put("Count",1);assertThrows(IngestionException.class,()->extract("FLOW","NETFLOW_V9_PACKET",env));
  env.set("packet",mapper.readTree("""
  {"Key":{"SourceID":7},"MissingPackets":0,"Sets":[{"TemplateID":256,"Status":0,"Count":1,"Layout":{"kind":0,"scopeCount":0,"width":8,"fields":[{"Type":1,"Length":8}]},"Raw":"//////////8="}]}
  """));
  var decoded=extract("FLOW","NETFLOW_V9_PACKET",env).typedObservations().getFirst();assertEquals(env,mapper.readTree(decoded.payloadJson()));
  ((ObjectNode)env.path("packet").path("Sets").get(0)).set("Layout",mapper.createObjectNode());assertThrows(IngestionException.class,()->extract("FLOW","NETFLOW_V9_PACKET",env));
 }
 @Test void sflowPreservesCounterVersusSampleNamespaceDropAndSamplingEvidence() throws Exception {
  var env=flow();env.put("protocol","SFLOW_V5");
  env.set("packet",mapper.readTree("""
  {"Epoch":1,"Status":"SEQUENCE_GAP","MissingDatagrams":2,"Datagram":{"Samples":[{"Format":2,"SamplingRate":0,"Drops":4,"Records":[{"Enterprise":0,"Format":1,"Opaque":"AQID"}]}]}}
  """));
  var obs=extract("FLOW","SFLOW_V5_PACKET",env).typedObservations().getFirst();assertEquals("PARTIAL",obs.quality());assertEquals(env,mapper.readTree(obs.payloadJson()));assertTrue(obs.payloadJson().contains("SamplingRate"));
 }
 @Test void actualGoSinkSpoolBytesAreAcceptedAndRemainLossless() throws Exception {
  for(String family:List.of("flow","icmp","syslog","flow-boundary","syslog-boundary")) {
   try(var input=getClass().getResourceAsStream("/typed-evidence/"+family+"-go-spool.json")) {
    assertNotNull(input,"actual Go-produced wire fixture is required");String record=new String(input.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8).strip();
    String checksum=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(record.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    String json="{\"schemaVersion\":1,\"sensorId\":\"sensor-net-01\",\"bootEpoch\":\"go-wire\",\"batchId\":\"go-wire-"+family+"\",\"firstSequence\":1,\"lastSequence\":1,\"checksum\":\""+checksum+"\",\"records\":["+record+"]}";
    var request=mapper.readValue(json,TelemetryBatchRequest.class);var accepted=new IngestionValidator(mapper,null).validateAndExtract(json.getBytes(java.nio.charset.StandardCharsets.UTF_8),request,scope);
    assertEquals(1,accepted.typedObservations().size());assertEquals(0,accepted.numericObservations().size());assertEquals(0,accepted.counterObservations().size());
    var original=mapper.readTree(Base64.getDecoder().decode(request.records().getFirst().path("payload").textValue()));
    assertEquals(original,mapper.readTree(accepted.typedObservations().getFirst().payloadJson()));
   }
  }
 }
 @Test void preexistingOversizeSpoolRecordsRemainRejectedWithoutAuthorityReservation() throws Exception {
  try(var input=getClass().getResourceAsStream("/typed-evidence/flow-boundary-go-spool.json")) {
   assertNotNull(input);var record=(ObjectNode)mapper.readTree(input);record.put("id",record.path("id").asText()+"x".repeat(128));
   byte[] wire=mapper.writeValueAsBytes(record);assertTrue(wire.length>IngestionValidator.MAX_RECORD_BYTES);
   String checksum=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(wire));
   String json="{\"schemaVersion\":1,\"sensorId\":\"sensor-net-01\",\"bootEpoch\":\"go-wire\",\"batchId\":\"oversize\",\"firstSequence\":1,\"lastSequence\":1,\"checksum\":\""+checksum+"\",\"records\":["+new String(wire,java.nio.charset.StandardCharsets.UTF_8)+"]}";
   var request=mapper.readValue(json,TelemetryBatchRequest.class);
   assertThrows(IngestionException.class,()->new IngestionValidator(mapper,null).validateAndExtract(json.getBytes(java.nio.charset.StandardCharsets.UTF_8),request,scope));
  }
 }
 @Test void quarantineIsNeverAdmittedAsCustomerEvidence() throws Exception {
  assertThrows(IngestionException.class,()->extract("OPERATIONAL","FLOW_QUARANTINE_UNBOUND",flow()));
  assertThrows(IngestionException.class,()->extract("OPERATIONAL","SYSLOG_QUARANTINE_AMBIGUOUS",syslog()));
 }
}
