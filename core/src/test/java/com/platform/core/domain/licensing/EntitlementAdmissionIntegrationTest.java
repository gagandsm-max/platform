package com.platform.core.domain.licensing;
import com.platform.core.domain.DomainException;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
/** Actual PostgreSQL obligations. NOT_RUN until separately admitted isolated runtime qualification. */
@Tag("postgres")
class EntitlementAdmissionIntegrationTest {
 static PostgresTestSupport pg;LicenceFixtures f;EntitlementAdmissionService service;UUID entity;
 @BeforeAll static void start()throws Exception{pg=new PostgresTestSupport();pg.start();pg.migrate();
  // Root integration centrally registers V035. For this isolated component, apply only if absent.
  if(!Boolean.TRUE.equals(pg.jdbc().queryForObject("SELECT to_regclass('platform.licence_deployment') IS NOT NULL",Boolean.class)))try(var c=pg.dataSource().getConnection()){ScriptUtils.executeSqlScript(c,new ClassPathResource("db/migrations/V035__licence_admission.sql"));}}
 @AfterAll static void stop(){if(pg!=null)pg.stop();}
 @BeforeEach void setup(){f=new LicenceFixtures();entity=UUID.randomUUID();service=new EntitlementAdmissionService(pg.namedJdbc());
  pg.jdbc().update("DELETE FROM platform.licence_state_history");pg.jdbc().update("DELETE FROM platform.licence_usage_reservation");pg.jdbc().update("DELETE FROM platform.licence_profile_binding");pg.jdbc().update("DELETE FROM platform.licence_entitlement");pg.jdbc().update("DELETE FROM platform.licence_artifact");pg.jdbc().update("DELETE FROM platform.licence_trust_key");pg.jdbc().update("DELETE FROM platform.licence_deployment");pg.jdbc().update("DELETE FROM platform.licence_catalogue");
  pg.jdbc().update("INSERT INTO platform.tenant VALUES (?,'Licence fixture','SINGLE','ACTIVE','UTC',now(),now())",f.tenant);
  entity(entity,f.tenant);
  pg.jdbc().update("INSERT INTO platform.licence_deployment VALUES (?,1,?,'1.0.0',?,1,now()+interval '1 hour','isolated-engineering-fixture',true)",f.deployment,"a".repeat(64),EffectiveGrantVerifier.PROFILE);
  pg.jdbc().update("INSERT INTO platform.licence_trust_key VALUES (?,'fixture-only','fixture-issuer','issuer.grant',?,1,?,now()-interval '1 hour',now()+interval '1 hour',false,'isolated-engineering-fixture')",f.deployment,f.keys.getPublic().getEncoded(),EffectiveGrantVerifier.TYPE.equals("application/vnd.amrudai.licence.engineering.grant.v2+jws"));
  pg.jdbc().update("INSERT INTO platform.licence_catalogue VALUES (?,?,'COUNT','CANONICAL_ENTITY_COUNT',1,true,'isolated-engineering-fixture')",LicenceFixtures.MODULE,LicenceFixtures.METER);
  pg.tx().executeWithoutResult(tx->{service.importEffective(f.sign(f.payload(null,1)),"fixture-operator");service.importEffective(f.sign(f.payload(f.tenant,1)),"fixture-operator");});
 }
 void entity(UUID id,UUID tenant){pg.jdbc().update("INSERT INTO platform.entity(entity_id,tenant_id,entity_type,display_name,lifecycle_state,first_seen_at,last_seen_at,created_at,updated_at) VALUES(?,?,'NETWORK_DEVICE','fixture','DISCOVERED',now(),now(),now(),now())",id,tenant);}
 EntitlementAdmissionService.Admission inspect(UUID id){return service.inspect(f.tenant,id,LicenceFixtures.MODULE,LicenceFixtures.METER);}
 @Test void activationIsAtomicAndSameCanonicalEntityCannotDoubleCount(){pg.tx().executeWithoutResult(tx->{var r=service.reserve(inspect(entity),"first","fixture");service.activate(r,"fixture");var second=service.reserve(inspect(entity),"agentless-replay","fixture");assertEquals(r.id(),second.id());service.activate(second,"fixture");});assertEquals(1L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.licence_usage_reservation WHERE state='ACTIVE'",Long.class));}
 @Test void partialProvisioningFailureRollsBackReservationsAndAudit(){assertThrows(IllegalStateException.class,()->pg.tx().executeWithoutResult(tx->{service.reserve(inspect(entity),"failed","fixture");throw new IllegalStateException("assignment failed");}));assertEquals(0L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.licence_usage_reservation",Long.class));assertEquals(0L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.licence_state_history WHERE action='RESERVED'",Long.class));}
 @Test void explicitReleaseFreesReservationWithoutDeletingHistory(){pg.tx().executeWithoutResult(tx->{var r=service.reserve(inspect(entity),"release","fixture");service.release(r,"fixture");});assertEquals("RELEASED",pg.jdbc().queryForObject("SELECT state FROM platform.licence_usage_reservation",String.class));assertEquals(1L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.licence_state_history WHERE action='RELEASED'",Long.class));}
 @Test void concurrentFinalSlotHasExactlyOneWinner()throws Exception{UUID other=UUID.randomUUID();entity(other,f.tenant);var gate=new CountDownLatch(1);var pool=Executors.newFixedThreadPool(2);try{List<Future<Boolean>> results=new ArrayList<>();for(UUID id:List.of(entity,other))results.add(pool.submit(()->{gate.await();try{pg.tx().executeWithoutResult(tx->service.reserve(inspect(id),"concurrent-"+id,"fixture"));return true;}catch(DomainException denied){assertEquals("LICENCE_EXHAUSTED",denied.getCode());return false;}}));gate.countDown();int won=0;for(var result:results)if(result.get(10,TimeUnit.SECONDS))won++;assertEquals(1,won);}finally{pool.shutdown();}assertEquals(1L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.licence_usage_reservation",Long.class));}
 @Test void crossTenantConsumptionDenied(){UUID stranger=UUID.randomUUID();pg.jdbc().update("INSERT INTO platform.tenant VALUES (?,'Other fixture','SINGLE','ACTIVE','UTC',now(),now())",stranger);UUID id=UUID.randomUUID();entity(id,stranger);assertThrows(DomainException.class,()->pg.tx().executeWithoutResult(tx->service.inspect(stranger,id,LicenceFixtures.MODULE,LicenceFixtures.METER)));}
 @Test void replacementInvalidatesPreviouslyInspectedGrant(){var a=pg.tx().execute(tx->inspect(entity));var row=pg.jdbc().queryForMap("SELECT compact_jws,artifact_hash FROM platform.licence_entitlement WHERE tenant_id=?",f.tenant);try{String compact=(String)row.get("compact_jws");var p=(com.fasterxml.jackson.databind.node.ObjectNode)LicenceFixtures.JSON.readTree(Base64.getUrlDecoder().decode(compact.split("\\.")[1]));p.put("scope_grant_revision","2");p.put("predecessor_revision","1");p.put("predecessor_artifact_hash",(String)row.get("artifact_hash"));p.put("artifact_id",UUID.randomUUID().toString());pg.tx().executeWithoutResult(tx->service.importEffective(f.sign(p),"fixture"));assertThrows(DomainException.class,()->pg.tx().executeWithoutResult(tx->service.reserve(a,"stale","fixture")));assertEquals(3L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.licence_artifact",Long.class));}catch(Exception e){throw new RuntimeException(e);}}
 @Test void unapprovedOrUnknownCatalogueMappingDenied(){pg.jdbc().update("UPDATE platform.licence_catalogue SET active=false");assertThrows(DomainException.class,()->pg.tx().executeWithoutResult(tx->inspect(entity)));}
 @Test void unboundProfileNeverInheritsAnArbitraryCountEntitlement(){assertThrows(DomainException.class,()->pg.tx().executeWithoutResult(tx->service.inspectForProfile(f.tenant,entity,UUID.randomUUID(),1)));}
 @Test void expiryAtCommitRollsBackReservedSlot(){assertThrows(DomainException.class,()->pg.tx().executeWithoutResult(tx->{service.reserve(inspect(entity),"commit-expiry","fixture");pg.jdbc().update("UPDATE platform.licence_deployment SET clock_verified_until=clock_timestamp()-interval '1 second' WHERE deployment_id=?",f.deployment);}));assertEquals(0L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.licence_usage_reservation",Long.class));}
 @Test void revocationAtCommitRollsBackActivation(){assertThrows(DomainException.class,()->pg.tx().executeWithoutResult(tx->{var r=service.reserve(inspect(entity),"commit-revocation","fixture");service.activate(r,"fixture");pg.jdbc().update("UPDATE platform.licence_trust_key SET revoked=true WHERE deployment_id=?",f.deployment);}));assertEquals(0L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.licence_usage_reservation",Long.class));}

 void activeUsage(){pg.tx().executeWithoutResult(tx->{var r=service.reserve(inspect(entity),"active-polling","fixture");service.activate(r,"fixture");pg.jdbc().update("UPDATE platform.entity SET lifecycle_state='ACTIVE' WHERE tenant_id=? AND entity_id=?",f.tenant,entity);});}
 void historicalExpiry(java.time.Duration age){
  // Seed a valid formerly-effective signed renewal, retaining original immutable fixture artifacts.
  for(var row:pg.jdbc().queryForList("SELECT licence_id,scope_id,compact_jws,artifact_hash FROM platform.licence_entitlement"))try{
   var p=(com.fasterxml.jackson.databind.node.ObjectNode)LicenceFixtures.JSON.readTree(Base64.getUrlDecoder().decode(((String)row.get("compact_jws")).split("\\.")[1]));
   var expiry=java.time.Instant.now().minus(age).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
   p.put("artifact_id",UUID.randomUUID().toString());p.put("scope_grant_revision","2");p.put("predecessor_revision","1");p.put("predecessor_artifact_hash",(String)row.get("artifact_hash"));p.put("issued_at",expiry.minus(java.time.Duration.ofDays(30)).toString());p.put("not_before",expiry.minus(java.time.Duration.ofDays(29)).toString());p.put("expires_at",expiry.toString());
   String compact=f.sign(p),hash=EffectiveGrantVerifier.sha256(compact);
   pg.jdbc().update("INSERT INTO platform.licence_artifact VALUES (?,?,2,?,'historical-engineering-fixture',now())",hash,row.get("scope_id"),compact);
   pg.jdbc().update("UPDATE platform.licence_entitlement SET accepted_revision=2,artifact_hash=?,compact_jws=?,issued_at=?,valid_from=?,expires_at=?,entitlements=CAST(? AS jsonb) WHERE licence_id=?",hash,compact,java.sql.Timestamp.from(expiry.minus(java.time.Duration.ofDays(30))),java.sql.Timestamp.from(expiry.minus(java.time.Duration.ofDays(29))),java.sql.Timestamp.from(expiry),p.toString(),row.get("licence_id"));
  }catch(Exception ex){throw new IllegalStateException(ex);}
 }
 @Test void actualActiveUsagePollsDuringGraceWhileGrowthDenied(){activeUsage();historicalExpiry(java.time.Duration.ofDays(1));java.time.Instant bound=pg.tx().execute(tx->service.requirePolling(f.tenant,entity));assertNotNull(bound);assertTrue(bound.isAfter(java.time.Instant.now()));assertThrows(DomainException.class,()->pg.tx().execute(tx->inspect(entity)));assertEquals(1L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.licence_usage_reservation WHERE state='ACTIVE'",Long.class));}
 @Test void actualPollingDeniedAfterFifteenDaysWithoutDeletingUsage(){activeUsage();historicalExpiry(java.time.Duration.ofDays(15).plusSeconds(1));var denial=assertThrows(DomainException.class,()->pg.tx().execute(tx->service.requirePolling(f.tenant,entity)));assertEquals("LICENCE_EXPIRED",denial.getCode());assertEquals(1L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.licence_usage_reservation WHERE state='ACTIVE'",Long.class));}
 @Test void successfulRenewalRestoresPollingOnExistingCanonicalUsage(){activeUsage();historicalExpiry(java.time.Duration.ofDays(16));assertThrows(DomainException.class,()->pg.tx().execute(tx->service.requirePolling(f.tenant,entity)));for(var row:pg.jdbc().queryForList("SELECT compact_jws,artifact_hash FROM platform.licence_entitlement"))try{var p=(com.fasterxml.jackson.databind.node.ObjectNode)LicenceFixtures.JSON.readTree(Base64.getUrlDecoder().decode(((String)row.get("compact_jws")).split("\\.")[1]));p.put("artifact_id",UUID.randomUUID().toString());p.put("scope_grant_revision","3");p.put("predecessor_revision","2");p.put("predecessor_artifact_hash",(String)row.get("artifact_hash"));p.put("issued_at",LicenceFixtures.NOW.minusSeconds(1).toString());p.put("not_before",LicenceFixtures.NOW.minusSeconds(1).toString());p.put("expires_at",LicenceFixtures.NOW.plusSeconds(1800).toString());pg.tx().executeWithoutResult(tx->service.importEffective(f.sign(p),"fixture-renewal"));}catch(Exception ex){throw new IllegalStateException(ex);}assertNotNull(pg.tx().execute(tx->service.requirePolling(f.tenant,entity)));assertEquals(1L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.licence_usage_reservation",Long.class));}
 @Test void reservedUsageIsNotPollingAuthority(){pg.tx().executeWithoutResult(tx->{service.reserve(inspect(entity),"reserved-only","fixture");pg.jdbc().update("UPDATE platform.entity SET lifecycle_state='ACTIVE' WHERE tenant_id=? AND entity_id=?",f.tenant,entity);});var denial=assertThrows(DomainException.class,()->pg.tx().execute(tx->service.requirePolling(f.tenant,entity)));assertEquals("LICENCE_ACTIVE_USAGE_REQUIRED",denial.getCode());}
 @Test void pollingBoundIncludesTheExactSigningKeyExpiry(){activeUsage();pg.jdbc().update("UPDATE platform.licence_trust_key SET valid_until=clock_timestamp()+interval '10 minutes' WHERE deployment_id=?",f.deployment);var expected=pg.jdbc().queryForObject("SELECT valid_until FROM platform.licence_trust_key WHERE deployment_id=?",java.sql.Timestamp.class,f.deployment).toInstant();assertEquals(expected,pg.tx().execute(tx->service.requirePolling(f.tenant,entity)));}
 @Test void unconfiguredAuthorityCannotBeAcquiredAsAnAdmission(){pg.jdbc().update("UPDATE platform.licence_deployment SET active=false");assertThrows(DomainException.class,()->pg.tx().executeWithoutResult(tx->service.lockAuthority()));}
 @Test void pollingRechecksRevocationAtCommit(){activeUsage();assertThrows(DomainException.class,()->pg.tx().executeWithoutResult(tx->{service.requirePolling(f.tenant,entity);pg.jdbc().update("UPDATE platform.licence_trust_key SET revoked=true WHERE deployment_id=?",f.deployment);}));}

 EntitlementAdmissionService.Reservation disposableReservation(){return pg.tx().execute(tx->service.reserve(inspect(entity),"disposal-fixture","fixture"));}
 String disposalSensor(){String sensor="disposal-"+UUID.randomUUID();pg.jdbc().update("INSERT INTO platform.sensor(sensor_id,tenant_id,role,status,created_at,updated_at) VALUES (?,?,'NETWORK','ACTIVE',now(),now())",sensor,f.tenant);return sensor;}
 void retainedAssignment(){String sensor=disposalSensor();pg.jdbc().update("INSERT INTO platform.sensor_recurring_assignment VALUES (?,?,'disposal-assignment',?,'fixture-monitor','fixture-schedule','fixture-execution',1000,1000,1,1000,'fixture-credential','ICMP','{}','fixture',now())",f.tenant,sensor,entity.toString());}
 void retainedLease(String status,boolean expired){String sensor=disposalSensor();UUID endpoint=UUID.randomUUID(),grant=UUID.randomUUID(),incarnation=UUID.randomUUID();pg.jdbc().update("INSERT INTO platform.entity_management_endpoint VALUES (?, ?, ?, 'IPV4','192.0.2.11','ACTIVE','DISCOVERY',true,'fixture',now(),'fixture',now())",endpoint,f.tenant,entity);pg.jdbc().update("INSERT INTO platform.sensor_execution_incarnation VALUES (?,?,?,1,'ACTIVE',now(),NULL,now(),now())",incarnation,f.tenant,sensor);pg.jdbc().update("INSERT INTO platform.sensor_poll_grant(grant_id,tenant_id,sensor_id,entity_id,endpoint_id,grant_generation,assignment_generation,protocol,issued_address_type,issued_address,profile_plan_id,profile_plan_version,issued_at,window_start,window_end,issued_by,status,updated_at) VALUES (?,?,?,?,?,1,1,'ICMP','IPV4','192.0.2.11','fixture-plan',?,now()-interval '1 hour',now()-interval '2 hour',now()+interval '1 hour','fixture','ISSUED',now())",grant,f.tenant,sensor,entity,endpoint,"a".repeat(64));pg.jdbc().update("INSERT INTO platform.sensor_poll_grant_execution_binding VALUES (?,?,?,?,1,'fixture-assignment',1,?)",grant,f.tenant,sensor,incarnation,"a".repeat(64));var due=java.time.Instant.now().minusSeconds(3600);var end=java.time.Instant.now().plusSeconds(expired?-600:600);pg.jdbc().update("INSERT INTO platform.sensor_poll_execution_lease VALUES (?,?,?,?,?,'ICMP',?,?,?,1,?,?,?)",UUID.randomUUID(),f.tenant,sensor,entity,"fixture-monitor",grant,UUID.randomUUID(),UUID.randomUUID(),java.sql.Timestamp.from(due),java.sql.Timestamp.from(end),status);}
 @Test void disposalReleaseDoesNotRequireValidTrustOrClock(){var r=disposableReservation();pg.jdbc().update("UPDATE platform.licence_deployment SET active=false,clock_verified_until=clock_timestamp()-interval '1 hour' WHERE deployment_id=?",f.deployment);pg.jdbc().update("UPDATE platform.licence_trust_key SET revoked=true WHERE deployment_id=?",f.deployment);pg.tx().executeWithoutResult(tx->service.release(r,"fixture-disposal"));assertEquals("RELEASED",pg.jdbc().queryForObject("SELECT state FROM platform.licence_usage_reservation WHERE reservation_id=?",String.class,r.id()));}
 @Test void retainedAssignmentPreventsRelease(){var r=disposableReservation();retainedAssignment();var error=assertThrows(DomainException.class,()->pg.tx().executeWithoutResult(tx->service.release(r,"fixture-disposal")));assertEquals("LICENCE_RELEASE_EXECUTION_RETAINED",error.getCode());assertEquals("RESERVED",pg.jdbc().queryForObject("SELECT state FROM platform.licence_usage_reservation WHERE reservation_id=?",String.class,r.id()));}
 @Test void heldExecutionLeasePreventsRelease(){var r=disposableReservation();retainedLease("HELD",false);var error=assertThrows(DomainException.class,()->pg.tx().executeWithoutResult(tx->service.release(r,"fixture-disposal")));assertEquals("LICENCE_RELEASE_EXECUTION_RETAINED",error.getCode());}
 @Test void expiredHeldIsStillUnresolvedCustodyAndPreventsRelease(){var r=disposableReservation();retainedLease("HELD",true);var error=assertThrows(DomainException.class,()->pg.tx().executeWithoutResult(tx->service.release(r,"fixture-disposal")));assertEquals("LICENCE_RELEASE_EXECUTION_RETAINED",error.getCode());assertEquals("RESERVED",pg.jdbc().queryForObject("SELECT state FROM platform.licence_usage_reservation WHERE reservation_id=?",String.class,r.id()));}
 @Test void terminalCompletedLeaseAllowsDisposalOnlyWithoutAnAssignment(){var r=disposableReservation();retainedLease("COMPLETED",true);pg.tx().executeWithoutResult(tx->service.release(r,"fixture-disposal"));assertEquals("RELEASED",pg.jdbc().queryForObject("SELECT state FROM platform.licence_usage_reservation WHERE reservation_id=?",String.class,r.id()));assertEquals(1L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.sensor_poll_execution_lease WHERE tenant_id=? AND entity_id=?",Long.class,f.tenant,entity));}
 @Test void unrelatedTenantCannotReleaseAnotherCanonicalReservation(){var r=disposableReservation();UUID other=UUID.randomUUID(),otherEntity=UUID.randomUUID();pg.jdbc().update("INSERT INTO platform.tenant VALUES (?,'Other disposal fixture','SINGLE','ACTIVE','UTC',now(),now())",other);entity(otherEntity,other);var a=r.admission();var foreign=new EntitlementAdmissionService.Admission(a.deploymentId(),other,otherEntity,a.moduleId(),a.meterKey(),a.deploymentHash(),a.tenantHash(),a.validUntil());assertThrows(DomainException.class,()->pg.tx().executeWithoutResult(tx->service.release(new EntitlementAdmissionService.Reservation(r.id(),foreign,false),"fixture-disposal")));assertEquals("RESERVED",pg.jdbc().queryForObject("SELECT state FROM platform.licence_usage_reservation WHERE reservation_id=?",String.class,r.id()));}
 @Test void repeatedDisposalIsIdempotentWithoutDuplicateReleaseAudit(){var r=disposableReservation();pg.tx().executeWithoutResult(tx->service.release(r,"fixture-disposal"));pg.tx().executeWithoutResult(tx->service.release(r,"fixture-disposal"));assertEquals(1L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.licence_state_history WHERE tenant_id=? AND entity_id=? AND action='RELEASED'",Long.class,f.tenant,entity));}

 @Test void sameTransactionAssignmentAfterReleaseRollsBackDisposal(){var r=disposableReservation();assertThrows(DomainException.class,()->pg.tx().executeWithoutResult(tx->{service.release(r,"fixture-disposal");retainedAssignment();}));assertEquals("RESERVED",pg.jdbc().queryForObject("SELECT state FROM platform.licence_usage_reservation WHERE reservation_id=?",String.class,r.id()));assertEquals(0L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.licence_state_history WHERE tenant_id=? AND entity_id=? AND action='RELEASED'",Long.class,f.tenant,entity));}

 LicenceLifecycleService lifecycle(){return new LicenceLifecycleService(service,pg.namedJdbc(),mock(com.platform.core.domain.provisioningprofile.MonitoringProfileService.class),mock(com.platform.core.domain.provisioningprofile.ProvisioningCapacityService.class),pg.tx().getTransactionManager());}
 String tenantArtifact(){return pg.jdbc().queryForObject("SELECT compact_jws FROM platform.licence_entitlement WHERE tenant_id=?",String.class,f.tenant);}
 com.fasterxml.jackson.databind.node.ObjectNode renewal(String original,long revision)throws Exception{
  var payload=(com.fasterxml.jackson.databind.node.ObjectNode)LicenceFixtures.JSON.readTree(java.util.Base64.getUrlDecoder().decode(original.split("\\.")[1]));
  long old=Long.parseLong(payload.get("scope_grant_revision").asText());
  payload.put("artifact_id",UUID.randomUUID().toString());payload.put("scope_grant_revision",Long.toString(revision));
  payload.put("predecessor_revision",Long.toString(old));payload.put("predecessor_artifact_hash",EffectiveGrantVerifier.sha256(original));return payload;
 }
 @Test void signedReleasedPredecessorAllowsUnreleasedRevisionGaps()throws Exception{
  String old=tenantArtifact(),next=f.sign(renewal(old,4));
  pg.tx().executeWithoutResult(tx->service.importEffective(next,"fixture-renewal"));
  assertEquals(4L,pg.jdbc().queryForObject("SELECT accepted_revision FROM platform.licence_entitlement WHERE tenant_id=?",Long.class,f.tenant));
  assertEquals(3L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.licence_artifact",Long.class));
 }
 @Test void renewalCannotSubstitutePredecessorHash()throws Exception{
  var payload=renewal(tenantArtifact(),4);payload.put("predecessor_artifact_hash","f".repeat(64));
  assertEquals("LICENCE_REVISION_INVALID",assertThrows(DomainException.class,()->pg.tx().executeWithoutResult(tx->service.importEffective(f.sign(payload),"fixture"))).getCode());
  assertEquals(1L,pg.jdbc().queryForObject("SELECT accepted_revision FROM platform.licence_entitlement WHERE tenant_id=?",Long.class,f.tenant));
 }
 @Test void customerRenewalImportsVerifiedTenantGrantAndRetainsHistoricalArtifact()throws Exception{
  var lifecycle=lifecycle();var before=lifecycle.get(f.tenant);String next=f.sign(renewal(tenantArtifact(),2));
  var after=lifecycle.load(f.tenant,next,before.version(),"fixture-browser-actor");assertNotEquals(before.version(),after.version());
  assertEquals(1L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.licence_import_receipt WHERE tenant_id=? AND outcome='ACCEPTED'",Long.class,f.tenant));
  assertEquals(3L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.licence_artifact",Long.class));
 }
 @Test void rejectedSignatureHasDurableReceiptWithoutChangingEffectiveAuthority(){
  var lifecycle=lifecycle();var before=lifecycle.get(f.tenant);
  assertThrows(DomainException.class,()->lifecycle.load(f.tenant,"not.a.valid-signature",before.version(),"fixture-browser-actor"));
  assertEquals(before.version(),lifecycle.get(f.tenant).version());
  assertEquals(1L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.licence_import_receipt WHERE tenant_id=? AND outcome='REJECTED'",Long.class,f.tenant));
  assertEquals(2L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.licence_artifact",Long.class));
 }
 @Test void customerCannotImportDeploymentOrForeignTenantAuthority(){
  var lifecycle=lifecycle();var before=lifecycle.get(f.tenant);
  for(UUID scope:java.util.Arrays.asList(null,UUID.randomUUID()))assertEquals("LICENCE_SCOPE_INVALID",assertThrows(DomainException.class,()->lifecycle.load(f.tenant,f.sign(f.payload(scope,1)),before.version(),"fixture-browser-actor")).getCode());
  assertEquals(before.version(),lifecycle.get(f.tenant).version());
 }
 @Test void staleCustomerVersionCannotReplaceEffectiveGrant()throws Exception{
  var lifecycle=lifecycle();var before=lifecycle.get(f.tenant);String next=f.sign(renewal(tenantArtifact(),2));
  assertEquals("STALE_VERSION",assertThrows(DomainException.class,()->lifecycle.load(f.tenant,next,"f".repeat(64),"fixture-browser-actor")).getCode());
  assertEquals(before.version(),lifecycle.get(f.tenant).version());
 }
 @Test void tenantUsageReadDoesNotAggregateAnotherTenant(){
  activeUsage();var view=lifecycle().get(f.tenant);assertEquals(1L,view.meters().getFirst().used());
  assertEquals(f.tenant,view.tenantId());assertEquals(0L,view.unreconciledEntities());
 }

 @Test void firstReleasedGrantMayFollowNeverReleasedIssuerReservations(){
  // A genuinely unactivated tenant scope has no accepted predecessor, regardless of
  // abandoned issuer-internal numbers. Existing scope must never be reset this way.
  pg.jdbc().update("DELETE FROM platform.licence_entitlement WHERE tenant_id=?",f.tenant);
  pg.jdbc().update("DELETE FROM platform.licence_state_history WHERE tenant_id=?",f.tenant);
  pg.jdbc().update("DELETE FROM platform.licence_artifact WHERE scope_id NOT IN (SELECT scope_id FROM platform.licence_entitlement)");
  var initial=f.payload(f.tenant,1);initial.put("scope_grant_revision","4");
  pg.tx().executeWithoutResult(tx->service.importEffective(f.sign(initial),"fixture-initial-release"));
  assertEquals(4L,pg.jdbc().queryForObject("SELECT accepted_revision FROM platform.licence_entitlement WHERE tenant_id=?",Long.class,f.tenant));
 }
 @Test void lostEffectivePointerCannotResetPreviouslyAcceptedScope(){
  pg.jdbc().update("DELETE FROM platform.licence_entitlement WHERE tenant_id=?",f.tenant);
  var reset=f.payload(f.tenant,1);
  assertEquals("LICENCE_STATE_INCONSISTENT",assertThrows(DomainException.class,()->pg.tx().executeWithoutResult(tx->service.importEffective(f.sign(reset),"fixture-reset-attempt"))).getCode());
  assertEquals(0L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.licence_entitlement WHERE tenant_id=?",Long.class,f.tenant));
  assertEquals(1L,pg.jdbc().queryForObject("SELECT count(*) FROM platform.licence_state_history WHERE tenant_id=? AND action='EFFECTIVE'",Long.class,f.tenant));
 }

}
