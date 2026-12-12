package com.platform.core.domain.discovery;
import com.platform.core.persistence.*;
import com.platform.core.domain.tenant.*;
import com.platform.core.domain.DomainException;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
/** PostgreSQL execution obligation; authored source is not compilation or executed evidence. */
@Tag("postgres")
class DiscoveryLeaseRepositoryIntegrationTest {
 static PostgresTestSupport pg;DiscoveryRepository repository;DiscoveryService service;UUID tenant,id;
 @BeforeAll static void start() throws Exception {pg=new PostgresTestSupport();pg.start();pg.migrate();}
 @AfterAll static void stop(){if(pg!=null)pg.stop();}
 @BeforeEach void setup(){repository=new DiscoveryRepository(pg.namedJdbc());var tenants=new TenantService(new TenantRepository(pg.namedJdbc()));tenant=tenants.create("Discovery lease fixture",TenantMode.SINGLE,TenantStatus.ACTIVE,"UTC").tenantId();service=new DiscoveryService(repository,tenants);id=pg.tx().execute(status->service.createDiscovery(tenant,"scan",List.of("192.0.2.1"),List.of(DiscoveryMethod.ICMP),null,null,null,161,1000,0,UUID.randomUUID().toString(),"corr","reviewer")).requestId();pg.tx().executeWithoutResult(status->service.assignSensorFirstPlacementFromControlPlane(tenant,id,"sensor"));}
 @Test
 void claimUsesTimestampArithmeticAndPreservesExecutionBudget() {
  Instant startedAt=Instant.parse("2026-12-09T12:00:00Z");
  var claim=pg.tx().execute(status->repository.claimAssignedRequestForSensor(tenant,"sensor",startedAt)).orElseThrow();
  assertEquals(startedAt,claim.request().startedAt());
  // One target, one method, 1000ms, zero retries plus the existing 30000ms reserve.
  assertEquals(startedAt.plusSeconds(31),claim.leaseExpiresAt());
  assertTrue(pg.tx().execute(status->repository.claimAssignedRequestForSensor(tenant,"sensor",startedAt)).isEmpty());
 }
 @Test void exclusiveClaimAndExpiredRecoveryAdvanceGeneration(){var first=pg.tx().execute(status->service.fetchTaskForSensor(tenant,"sensor")).orElseThrow();assertTrue(first.leaseExpiresAt().isAfter(Instant.now()));assertTrue(pg.tx().execute(status->service.fetchTaskForSensor(tenant,"sensor")).isEmpty());pg.jdbc().update("UPDATE platform.discovery_request SET lease_expires_at=now()-interval '1 second' WHERE request_id=?",id);var recovered=pg.tx().execute(status->service.fetchTaskForSensor(tenant,"sensor")).orElseThrow();assertEquals(first.assignmentVersion()+1,recovered.assignmentVersion());assertTrue(pg.tx().execute(status->service.fetchTaskForSensor(UUID.randomUUID(),"sensor")).isEmpty());}
 @Test void expiredSameGenerationCannotPersistResultOrRenew(){var task=pg.tx().execute(status->service.fetchTaskForSensor(tenant,"sensor")).orElseThrow();pg.jdbc().update("UPDATE platform.discovery_request SET lease_expires_at=now()-interval '1 second' WHERE request_id=?",id);assertEquals("STALE_EVIDENCE_RECORDED",pg.tx().execute(status->service.ingestResultsFromSensor(tenant,"sensor",id,task.assignmentVersion(),List.of(),"COMPLETED",null)).custodyDisposition());assertThrows(DomainException.class,()->pg.tx().execute(status->service.renewLease(tenant,"sensor",id,task.assignmentVersion())));assertEquals(0,pg.jdbc().queryForObject("SELECT count(*) FROM platform.discovery_evidence WHERE request_id=?",Integer.class,id));assertTrue(repository.findResultHash(tenant,id).isEmpty());}
 @Test void exactCommittedReplaySurvivesExpiryButChangedPayloadIsRejected(){var task=pg.tx().execute(status->service.fetchTaskForSensor(tenant,"sensor")).orElseThrow();assertFalse(pg.tx().execute(status->service.ingestResultsFromSensor(tenant,"sensor",id,task.assignmentVersion(),List.of(),"COMPLETED",null)).replay());pg.jdbc().update("UPDATE platform.discovery_request SET lease_expires_at=now()-interval '1 second' WHERE request_id=?",id);assertTrue(pg.tx().execute(status->service.ingestResultsFromSensor(tenant,"sensor",id,task.assignmentVersion(),List.of(),"COMPLETED",null)).replay());assertEquals("IDEMPOTENCY_CONFLICT",assertThrows(DomainException.class,()->pg.tx().execute(status->service.ingestResultsFromSensor(tenant,"sensor",id,task.assignmentVersion(),List.of(),"FAILED","changed"))).getCode());}
 @Test void concurrentClaimHasOneWinner() throws Exception {var barrier=new java.util.concurrent.CyclicBarrier(2);var pool=java.util.concurrent.Executors.newFixedThreadPool(2);try{var a=pool.submit(()->{barrier.await();return pg.tx().execute(status->service.fetchTaskForSensor(tenant,"sensor")).isPresent();});var b=pool.submit(()->{barrier.await();return pg.tx().execute(status->service.fetchTaskForSensor(tenant,"sensor")).isPresent();});assertNotEquals(a.get(20,java.util.concurrent.TimeUnit.SECONDS),b.get(20,java.util.concurrent.TimeUnit.SECONDS));}finally{pool.shutdownNow();}}
 @Test void expiredLeaseCanBeReassignedButLiveLeaseCannot(){var task=pg.tx().execute(status->service.fetchTaskForSensor(tenant,"sensor")).orElseThrow();assertThrows(DomainException.class,()->pg.tx().execute(status->service.assignSensorFromControlPlane(tenant,id,"replacement")));pg.jdbc().update("UPDATE platform.discovery_request SET lease_expires_at=now()-interval '1 second' WHERE request_id=?",id);pg.tx().executeWithoutResult(status->service.assignSensorFromControlPlane(tenant,id,"replacement"));var replacement=pg.tx().execute(status->service.fetchTaskForSensor(tenant,"replacement")).orElseThrow();assertEquals(task.assignmentVersion()+1,replacement.assignmentVersion());assertEquals("STALE_EVIDENCE_RECORDED",pg.tx().execute(status->service.ingestResultsFromSensor(tenant,"sensor",id,task.assignmentVersion(),List.of(),"COMPLETED",null)).custodyDisposition());}
 @Test void staleReceiptIsImmutableAndCannotMutateReplacementRequest(){var task=pg.tx().execute(status->service.fetchTaskForSensor(tenant,"sensor")).orElseThrow();pg.jdbc().update("UPDATE platform.discovery_request SET lease_expires_at=now()-interval '1 second' WHERE request_id=?",id);pg.tx().executeWithoutResult(status->service.assignSensorFromControlPlane(tenant,id,"replacement"));var receipt=pg.tx().execute(status->service.ingestResultsFromSensor(tenant,"sensor",id,task.assignmentVersion(),List.of(),"COMPLETED",null));assertEquals("STALE_EVIDENCE_RECORDED",receipt.custodyDisposition());var replay=pg.tx().execute(status->service.ingestResultsFromSensor(tenant,"sensor",id,task.assignmentVersion(),List.of(),"COMPLETED",null));assertEquals(receipt.receiptId(),replay.receiptId());assertTrue(replay.replay());assertThrows(DomainException.class,()->pg.tx().execute(status->service.ingestResultsFromSensor(tenant,"sensor",id,task.assignmentVersion(),List.of(),"FAILED","different")));assertEquals("replacement",service.getRequest(tenant,id).assignedSensorId());assertEquals(DiscoveryStatus.ASSIGNED,service.getRequest(tenant,id).status());assertEquals(1,pg.jdbc().queryForObject("SELECT count(*) FROM platform.discovery_result_receipt WHERE request_id=?",Integer.class,id));assertTrue(repository.findResultHash(tenant,id).isEmpty());}
 @Test void databaseAuthorityClockAdvancesWithinOneTransaction(){
  pg.tx().executeWithoutResult(status->{var transactionStart=pg.jdbc().queryForObject("SELECT now()",java.sql.Timestamp.class).toInstant();pg.jdbc().execute("SELECT pg_sleep(0.02)");assertTrue(repository.currentTime().isAfter(transactionStart));});
 }
 @Test void staleCallerTimestampCannotRenewAlreadyExpiredLease(){
  var task=pg.tx().execute(status->service.fetchTaskForSensor(tenant,"sensor")).orElseThrow();
  pg.jdbc().update("UPDATE platform.discovery_request SET lease_expires_at=clock_timestamp()-interval '1 second' WHERE request_id=?",id);
  assertTrue(pg.tx().execute(status->repository.renewLease(tenant,"sensor",id,task.assignmentVersion(),repository.currentTime().minusSeconds(60))).isEmpty());
  assertTrue(pg.jdbc().queryForObject("SELECT lease_expires_at<clock_timestamp() FROM platform.discovery_request WHERE request_id=?",Boolean.class,id));
 }
 @Test void commitBoundaryExpiryRollsBackEvidenceCandidatesStatusAndReceipt(){
  var task=pg.tx().execute(status->service.fetchTaskForSensor(tenant,"sensor")).orElseThrow();repository=org.mockito.Mockito.spy(repository);service=new DiscoveryService(repository,new TenantService(new TenantRepository(pg.namedJdbc())));
  var evidence=new DiscoveryService.SensorEvidenceItem("192.0.2.1","ICMP","ECHO","SUCCESS","OBSERVED","ICMP_ECHO_REPLY",Map.of(),Map.of(),1);
  // Actual PostgreSQL writes and Spring commit; only the boundary clock observation is synthetic.
  assertEquals("DISCOVERY_LEASE_EXPIRED",assertThrows(DomainException.class,()->pg.tx().execute(status->{
   var result=service.ingestResultsFromSensor(tenant,"sensor",id,task.assignmentVersion(),List.of(evidence),"COMPLETED",null);
   org.mockito.Mockito.doReturn(task.leaseExpiresAt()).when(repository).currentTime();return result;
  })).getCode());
  assertEquals("RUNNING",pg.jdbc().queryForObject("SELECT status FROM platform.discovery_request WHERE request_id=?",String.class,id));
  assertEquals(0,pg.jdbc().queryForObject("SELECT count(*) FROM platform.discovery_evidence WHERE request_id=?",Integer.class,id));
  assertEquals(0,pg.jdbc().queryForObject("SELECT count(*) FROM platform.discovery_candidate WHERE request_id=?",Integer.class,id));
  assertEquals(0,pg.jdbc().queryForObject("SELECT count(*) FROM platform.discovery_result_receipt WHERE request_id=?",Integer.class,id));
  assertTrue(repository.findResultHash(tenant,id).isEmpty());
 }

}
