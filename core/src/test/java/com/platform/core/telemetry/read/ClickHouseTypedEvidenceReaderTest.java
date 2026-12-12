package com.platform.core.telemetry.read;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.ingestion.typed.TypedEvidenceDecoder;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;

class ClickHouseTypedEvidenceReaderTest {
 final ObjectMapper mapper=new ObjectMapper().findAndRegisterModules();
 final UUID tenant=UUID.fromString("11111111-1111-1111-1111-111111111111"),entity=UUID.fromString("22222222-2222-2222-2222-222222222222");
 TypedEvidenceQuery query(){return new TypedEvidenceQuery(tenant,entity,TypedEvidenceQuery.Family.FLOW,Instant.parse("2026-12-06T23:59:59Z"),Instant.parse("2026-12-07T00:00:01Z"),10);}
 String row() throws Exception {
  var payload=mapper.readTree("""
  {"schemaVersion":1,"protocol":"NETFLOW_V5","sensorId":"sensor","tenantId":"11111111-1111-1111-1111-111111111111","exporterEntityId":"22222222-2222-2222-2222-222222222222","receivedAt":"2026-12-07T00:00:00Z","recordCount":1,"packet":{"Header":{"Version":5,"Count":1},"Records":[{"DPkts":1,"DOctets":4294967295}],"Transport":{"sensorId":"sensor"}}}
  """);
  var obs=new TypedEvidenceDecoder(mapper).decode("NETFLOW_V5_PACKET","FLOW",payload,new SensorScope("sensor",tenant,null,Set.of(entity),false),"sequence-1");
  var row=mapper.createObjectNode().put("tenant_id",obs.tenantId()).put("entity_id",obs.entityId()).put("sensor_id",obs.sensorId()).put("sequence_id",obs.sequenceId()).put("ts","2026-12-07 00:00:00.000000000").put("record_type",obs.recordType()).put("source_protocol",obs.sourceProtocol()).put("quality",obs.quality()).put("status",obs.status()).put("payload_json",obs.payloadJson());
  return mapper.writeValueAsString(row);
 }
 ClickHouseTypedEvidenceReader reader(String base,Duration duration){return new ClickHouseTypedEvidenceReader(base,"Basic fixture",HttpClient.newHttpClient(),mapper,duration);}
 @Test void canonicalReadbackPreservesRawEvidenceAndRejectsForeignOrDuplicateRows() throws Exception {
  var reader=reader("http://127.0.0.1:1",Duration.ofSeconds(1));var row=row();var records=reader.parse(row,query());assertEquals(1,records.size());assertTrue(records.getFirst().payloadJson().contains("4294967295"));
  assertThrows(RuntimeException.class,()->reader.parse(row+"\n"+row,query()));
  assertThrows(RuntimeException.class,()->reader.parse(row+"{}",query()));
  assertThrows(RuntimeException.class,()->reader.parse(row.replace(tenant.toString(),"33333333-3333-3333-3333-333333333333"),query()));
  assertThrows(RuntimeException.class,()->reader.parse(row+"\nCode:241 unexpected",query()));
 }
 @Test void actualHttpQueryUsesCanonicalViewAndBoundParameters() throws Exception {
  String row=row();var requests=new ArrayList<String>();var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
  server.createContext("/",exchange->{try{requests.add(exchange.getRequestURI()+" "+new String(exchange.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));byte[] bytes=row.getBytes(StandardCharsets.UTF_8);exchange.sendResponseHeaders(200,bytes.length);exchange.getResponseBody().write(bytes);}finally{exchange.close();}});server.start();
  try{assertEquals(1,reader("http://127.0.0.1:"+server.getAddress().getPort(),Duration.ofSeconds(2)).read(query()).size());assertTrue(requests.getFirst().contains("FROM platform.flow_evidence WHERE"));assertFalse(requests.getFirst().contains("_raw"));assertTrue(requests.getFirst().contains("{tenant_id:UUID}"));assertTrue(requests.getFirst().contains("param_tenant_id="+tenant));}finally{server.stop(0);}
 }
 @Test void slowBodyAfterHeadersCannotOutliveAbsoluteReadDeadline() throws Exception {
  var started=new CountDownLatch(1);var release=new CountDownLatch(1);var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
  server.createContext("/",exchange->{try{exchange.getRequestBody().readAllBytes();exchange.sendResponseHeaders(200,0);exchange.getResponseBody().write('{');exchange.getResponseBody().flush();started.countDown();release.await(2,TimeUnit.SECONDS);}catch(Exception ignored){}finally{exchange.close();}});server.start();
  try{var reader=reader("http://127.0.0.1:"+server.getAddress().getPort(),Duration.ofMillis(200));long start=System.nanoTime();assertThrows(RuntimeException.class,()->reader.read(query()));assertTrue(started.await(1,TimeUnit.SECONDS));assertTrue(Duration.ofNanos(System.nanoTime()-start).compareTo(Duration.ofSeconds(2))<0);}finally{release.countDown();server.stop(0);}
 }
 @Test void queryRejectsUnboundedWindowLimitAndMissingScope() {
  assertThrows(RuntimeException.class,()->new TypedEvidenceQuery(null,entity,TypedEvidenceQuery.Family.FLOW,Instant.EPOCH,Instant.EPOCH.plusSeconds(1),1));
  assertThrows(RuntimeException.class,()->new TypedEvidenceQuery(tenant,entity,TypedEvidenceQuery.Family.FLOW,Instant.EPOCH,Instant.EPOCH.plusSeconds(86401),1));
  assertThrows(RuntimeException.class,()->new TypedEvidenceQuery(tenant,entity,TypedEvidenceQuery.Family.FLOW,Instant.EPOCH,Instant.EPOCH.plusSeconds(1),101));
 }
}
