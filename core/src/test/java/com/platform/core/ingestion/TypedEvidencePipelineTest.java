package com.platform.core.ingestion;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.core.ingestion.dto.*;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.ingestion.replay.*;
import com.sun.net.httpserver.HttpServer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.KafkaOperations;
import org.springframework.kafka.support.Acknowledgment;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TypedEvidencePipelineTest {
 final TypedEvidenceIngestionTest fixtures=new TypedEvidenceIngestionTest();
 final ObjectMapper mapper=fixtures.mapper;
 final java.util.concurrent.atomic.AtomicInteger transactions=new java.util.concurrent.atomic.AtomicInteger();
 record Sent(String topic,String key,String value){}
 TelemetryBatchRequest batch() throws Exception {
  List<JsonNode> records=new ArrayList<>();int seq=1;
  for(var item:List.of(new Object[]{"FLOW","NETFLOW_V5_PACKET",fixtures.flow()},new Object[]{"METRIC","icmp_observation_v1",fixtures.icmp()},new Object[]{"SYSLOG","SYSLOG_EVENT",fixtures.syslog()})) {
   var record=mapper.createObjectNode().put("sequence",seq++).put("class",(String)item[0]).put("type",(String)item[1]);record.set("payload",(JsonNode)item[2]);records.add(record);
  }
  var digest=MessageDigest.getInstance("SHA-256");for(var record:records)digest.update(mapper.writeValueAsBytes(record));
  return new TelemetryBatchRequest(1,fixtures.scope.sensorId(),"boot-fixture","batch-fixture",1,3,HexFormat.of().formatHex(digest.digest()),records);
 }
 @SuppressWarnings("unchecked")
 KafkaTelemetryProducer producer(List<Sent> sent,boolean fail) {
  KafkaTemplate<String,String> template=mock(KafkaTemplate.class);KafkaOperations<String,String> ops=mock(KafkaOperations.class);
  when(template.isTransactional()).thenReturn(true);
  when(ops.send(anyString(),anyString(),anyString())).thenAnswer(call->{
   sent.add(new Sent(call.getArgument(0),call.getArgument(1),call.getArgument(2)));
   return fail?CompletableFuture.failedFuture(new IllegalStateException("synthetic commit/send failure")):CompletableFuture.completedFuture(null);
  });
  when(template.executeInTransaction(any())).thenAnswer(call->{transactions.incrementAndGet();KafkaOperations.OperationsCallback<String,String,Object> callback=call.getArgument(0);return callback.doInOperations(ops);});
  return new KafkaTelemetryProducer(template,mapper,new IngestionMetrics(),2);
 }
 TelemetryWatermarkStore store() {
  var store=mock(TelemetryWatermarkStore.class);
  when(store.reserveBatch(any(),anyString(),anyString(),anyLong(),anyLong(),anyString(),anyString())).thenReturn(ReplayReservation.reserved(0));
  when(store.claimPublisherLease(any(),anyString(),anyString(),anyLong(),anyLong(),anyString(),anyString())).thenReturn(PublisherClaimResult.claimed(UUID.randomUUID(),1));return store;
 }
 SensorIngestionService service(TelemetryWatermarkStore store,KafkaTelemetryProducer producer) {
  var authority=mock(SensorAuthorityResolver.class);when(authority.resolve(any())).thenReturn(fixtures.scope);
  return new SensorIngestionService(new IngestionValidator(mapper,authority),authority,store,producer,new IngestionMetrics());
 }
 @Test void admittedTypedBatchTraversesExistingAckTransactionKafkaAndActualHttpWriter() throws Exception {
  var sent=new ArrayList<Sent>();var store=store();var service=service(store,producer(sent,false));var request=batch();
  var ack=service.ingestTelemetry(mapper.writeValueAsBytes(request),request,request.batchId(),mock(X509Certificate.class));
  assertEquals(3,ack.acceptedThroughSequence());assertEquals(3,sent.size());
  assertEquals(Set.of("telemetry.flow.v1","telemetry.event.v1","telemetry.log.v1"),new HashSet<>(sent.stream().map(Sent::topic).toList()));
  verify(store).finalizeReservedBatch(any(),anyString(),anyString(),eq(1L),eq(3L),anyString(),anyString(),any(),eq(1L));
  var bodies=new ArrayList<JsonNode>();var queries=new ArrayList<String>();
  var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
  server.createContext("/",exchange->{try {queries.add(exchange.getRequestURI().getRawQuery());bodies.add(mapper.readTree(exchange.getRequestBody().readAllBytes()));exchange.sendResponseHeaders(200,-1);}finally{exchange.close();}});server.start();
  try {
   var writer=new ClickHouseClient("127.0.0.1",server.getAddress().getPort(),"fixture","fixture",mapper,new IngestionMetrics());
   var consumer=new ClickHouseTelemetryConsumer(writer,mapper,new IngestionMetrics(),1,0);
   for(var record:sent) {var offsetAck=mock(Acknowledgment.class);consumer.consume(new ConsumerRecord<>(record.topic(),0,1,record.key(),record.value()),offsetAck);verify(offsetAck).acknowledge();}
   assertEquals(3,bodies.size());assertTrue(queries.stream().anyMatch(q->q.contains("icmp_observation_raw")));assertTrue(queries.stream().anyMatch(q->q.contains("flow_evidence_raw")));assertTrue(queries.stream().anyMatch(q->q.contains("syslog_event_raw")));
   for(int i=0;i<bodies.size();i++) {var stored=bodies.get(i);var canonical=mapper.readTree(sent.get(i).value());assertEquals(canonical.path("payloadJson").asText(),stored.path("payload_json").asText());assertEquals(canonical.path("sequenceId").asText(),stored.path("sequence_id").asText());assertFalse(stored.has("value"));}
  } finally {server.stop(0);}
  when(store.reserveBatch(any(),anyString(),anyString(),anyLong(),anyLong(),anyString(),anyString())).thenReturn(ReplayReservation.alreadyAcked(3));
  assertEquals(3,service.ingestTelemetry(mapper.writeValueAsBytes(request),request,request.batchId(),mock(X509Certificate.class)).acceptedThroughSequence());assertEquals(3,sent.size());
 }
 @Test void publicationFailureReleasesLeaseWithoutFinalizingOrReturningAck() throws Exception {
  var store=store();var request=batch();var service=service(store,producer(new ArrayList<>(),true));
  assertThrows(IngestionException.class,()->service.ingestTelemetry(mapper.writeValueAsBytes(request),request,request.batchId(),mock(X509Certificate.class)));
  verify(store,never()).finalizeReservedBatch(any(),anyString(),anyString(),anyLong(),anyLong(),anyString(),anyString(),any(),anyLong());
  verify(store).releasePublisherLease(any(),anyString(),anyString(),anyLong(),anyLong(),anyString(),anyString(),any(),anyLong());
 }
 @Test void malformedMixedSourceRecordRejectsWholeBatchBeforeReservationOrPublication() throws Exception {
  var store=store();var request=batch();((ObjectNode)request.records().get(1).path("payload")).put("value",0);
  var digest=MessageDigest.getInstance("SHA-256");for(var record:request.records())digest.update(mapper.writeValueAsBytes(record));
  request=new TelemetryBatchRequest(request.schemaVersion(),request.sensorId(),request.bootEpoch(),request.batchId(),request.firstSequence(),request.lastSequence(),HexFormat.of().formatHex(digest.digest()),request.records());
  var badRequest=request;
  var service=service(store,producer(new ArrayList<>(),false));
  assertThrows(IngestionException.class,()->service.ingestTelemetry(mapper.writeValueAsBytes(badRequest),badRequest,badRequest.batchId(),mock(X509Certificate.class)));verifyNoInteractions(store);
 }
 @Test void typedPoisonOrPersistenceFailureDoesNotAcknowledgeOffset() throws Exception {
  var obs=fixtures.extract("FLOW","NETFLOW_V5_PACKET",fixtures.flow()).typedObservations().getFirst();var writer=mock(ClickHouseClient.class);var consumer=new ClickHouseTelemetryConsumer(writer,mapper,new IngestionMetrics(),1,0);var ack=mock(Acknowledgment.class);
  assertThrows(IngestionException.class,()->consumer.consume(new ConsumerRecord<>("telemetry.log.v1",0,1,"key",mapper.writeValueAsString(obs)),ack));verifyNoInteractions(writer);verifyNoInteractions(ack);
  assertThrows(IngestionException.class,()->consumer.consume(new ConsumerRecord<>("telemetry.flow.v1",0,1,"key","{\"value\":1}"),ack));verifyNoInteractions(writer);verifyNoInteractions(ack);
  assertThrows(IngestionException.class,()->consumer.consume(new ConsumerRecord<>(obs.topic(),0,1,"wrong-sequence",mapper.writeValueAsString(obs)),ack));verifyNoInteractions(writer);
  doThrow(new IllegalStateException("synthetic persistence failure")).when(writer).insertTypedBatch(anyList());
  assertThrows(RuntimeException.class,()->consumer.consume(new ConsumerRecord<>(obs.topic(),0,1,obs.sequenceId(),mapper.writeValueAsString(obs)),ack));verifyNoInteractions(ack);
  verify(writer).insertTypedBatch(anyList());
 }
 @Test void numericCounter64AndTypedEvidenceShareOneTransactionWithoutPrecisionLoss() throws Exception {
  var sent=new ArrayList<Sent>();var producer=producer(sent,false);var typed=fixtures.extract("FLOW","NETFLOW_V5_PACKET",fixtures.flow()).typedObservations().getFirst();
  var numeric=new CanonicalObservation(fixtures.TENANT,fixtures.ENTITY,"cpu","sensor-net-01",java.time.Instant.EPOCH,1.5,1,0,"numeric-seq","snmp");
  var counter=new CanonicalCounterObservation(fixtures.TENANT,fixtures.ENTITY,"ifHCInOctets","sensor-net-01",java.time.Instant.EPOCH,new java.math.BigInteger("18446744073709551615"),1,0,"counter-seq","snmp");
  producer.publishBatchTransactionally(new TelemetryObservationBatch(List.of(numeric),List.of(counter),List.of(typed)));
  assertEquals(1,transactions.get());assertEquals(3,sent.size());assertEquals(2,sent.stream().filter(record->record.topic().equals("telemetry.numeric.v1")).count());
  var exact=sent.stream().map(record->{try{return mapper.readTree(record.value());}catch(Exception e){throw new RuntimeException(e);}}).filter(node->node.has("counterValue")).findFirst().orElseThrow();
  assertEquals("18446744073709551615",exact.path("counterValue").textValue());assertFalse(exact.has("value"));
 }
 @Test void fullInsertBodyRemainsBoundedAfterSuccessfulHeaders() throws Exception {
  var released=new java.util.concurrent.CountDownLatch(1);var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
  server.createContext("/",exchange->{try{exchange.getRequestBody().readAllBytes();exchange.sendResponseHeaders(200,0);exchange.getResponseBody().flush();released.await(15,java.util.concurrent.TimeUnit.SECONDS);}catch(Exception ignored){}finally{exchange.close();}});server.start();
  try {var writer=new ClickHouseClient("127.0.0.1",server.getAddress().getPort(),"fixture","fixture",mapper,new IngestionMetrics());var obs=fixtures.extract("FLOW","NETFLOW_V5_PACKET",fixtures.flow()).typedObservations().getFirst();long start=System.nanoTime();assertThrows(Exception.class,()->writer.insertTypedBatch(List.of(obs)));assertTrue(java.time.Duration.ofNanos(System.nanoTime()-start).compareTo(java.time.Duration.ofSeconds(14))<0);}finally{released.countDown();server.stop(0);}
 }
 @Test void clickHouse200WithTrailingExceptionFailsClosed() throws Exception {
  var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.createContext("/",exchange->{try{exchange.getRequestBody().readAllBytes();byte[] error="Code:241. DB::Exception: synthetic".getBytes(StandardCharsets.UTF_8);exchange.sendResponseHeaders(200,error.length);exchange.getResponseBody().write(error);}finally{exchange.close();}});server.start();
  try {var writer=new ClickHouseClient("127.0.0.1",server.getAddress().getPort(),"fixture","fixture",mapper,new IngestionMetrics());var obs=fixtures.extract("FLOW","NETFLOW_V5_PACKET",fixtures.flow()).typedObservations().getFirst();assertThrows(Exception.class,()->writer.insertTypedBatch(List.of(obs)));}finally{server.stop(0);}
 }
}
