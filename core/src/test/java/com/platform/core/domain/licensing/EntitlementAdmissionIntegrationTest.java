package com.platform.core.domain.licensing;
import com.platform.core.domain.DomainException;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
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
  pg.jdbc().update("INSERT INTO platform.licence_trust_key VALUES (?,'fixture-only','fixture-issuer','issuer.grant',?,1,false,now()-interval '1 hour',now()+interval '1 hour',false,'isolated-engineering-fixture')",f.deployment,f.keys.getPublic().getEncoded());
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
}
