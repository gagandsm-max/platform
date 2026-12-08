package com.platform.core.domain.onboarding;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.DomainException;
import com.platform.core.persistence.OnboardingRepository;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.*;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
/** PostgreSQL transaction visibility/rollback obligations, NOT_RUN without runtime admission. */
@Tag("postgres")
class ProvisioningRepositoryIntegrationTest {
 static PostgresTestSupport pg;UUID tenant,entity,candidate;String sensor;ProvisioningRepository repository;OnboardingCandidate c;
 @BeforeAll static void start() throws Exception {pg=new PostgresTestSupport();pg.start();pg.migrate();}
 @AfterAll static void stop(){if(pg!=null)pg.stop();}
 @BeforeEach void setup(){tenant=UUID.randomUUID();entity=UUID.randomUUID();candidate=UUID.randomUUID();sensor="sensor-"+UUID.randomUUID();repository=new ProvisioningRepository(pg.namedJdbc(),new ObjectMapper());
  pg.jdbc().update("INSERT INTO platform.tenant VALUES (?,'Preflight fixture','SINGLE','ACTIVE','UTC',now(),now())",tenant);
  pg.jdbc().update("INSERT INTO platform.entity(entity_id,tenant_id,entity_type,display_name,lifecycle_state,first_seen_at,last_seen_at,created_at,updated_at) VALUES(?,?,'NETWORK_DEVICE','router','DISCOVERED',now(),now(),now(),now())",entity,tenant);
  pg.jdbc().update("INSERT INTO platform.entity_management_endpoint VALUES (?, ?, ?, 'IPV4','192.0.2.1','ACTIVE','DISCOVERY',true,'reviewer',now(),'reviewer',now())",UUID.randomUUID(),tenant,entity);
  pg.jdbc().update("INSERT INTO platform.onboarding_candidate(candidate_id,tenant_id,source_type,source_ref,dedupe_key,discovery_candidate_id,target_address,entity_id,lifecycle_state,identity_conflict_state,revision,first_seen_at,last_seen_at) VALUES (?,?,'NETWORK_DISCOVERY','serial-1','key',?,'192.0.2.1',?,'PROVISIONING','NONE',2,now(),now())",candidate,tenant,UUID.randomUUID(),entity);
  pg.jdbc().update("INSERT INTO platform.sensor(sensor_id,tenant_id,role,status,created_at,updated_at) VALUES (?,?,'NETWORK','ACTIVE',now(),now())",sensor,tenant);
  pg.jdbc().update("INSERT INTO platform.sensor_recurring_state VALUES (?,?,0,NULL,0,NULL,NULL,'reviewer',now())",tenant,sensor);
  c=new OnboardingRepository(pg.namedJdbc()).find(tenant,candidate,false).orElseThrow();
 }
 @Test void failedCanonicalInstallationRollsBackEntityAndDesiredAssignment(){
  assertThrows(DomainException.class,()->pg.tx().executeWithoutResult(status->{
   repository.stageEntity(c);
   assertEquals("ACTIVE",pg.jdbc().queryForObject("SELECT lifecycle_state FROM platform.entity WHERE entity_id=?",String.class,entity));
   pg.jdbc().update("UPDATE platform.sensor_recurring_state SET desired_generation=1,desired_checksum=? WHERE tenant_id=? AND sensor_id=?","a".repeat(64),tenant,sensor);
   throw new DomainException("PREFLIGHT_ASSIGNMENT_UNVERIFIED","Fixture install failed");
  }));
  assertEquals("DISCOVERED",pg.jdbc().queryForObject("SELECT lifecycle_state FROM platform.entity WHERE entity_id=?",String.class,entity));
  assertEquals(0L,pg.jdbc().queryForObject("SELECT desired_generation FROM platform.sensor_recurring_state WHERE tenant_id=? AND sensor_id=?",Long.class,tenant,sensor));
  assertEquals("PROVISIONING",new OnboardingRepository(pg.namedJdbc()).find(tenant,candidate,false).orElseThrow().lifecycleState());
 }
 @Test void missingActualPlanCannotCommitStagedActivation(){var selection=new ProvisioningAuthority.Selection(UUID.randomUUID(),1,sensor,null);var reservation=new ProvisioningAuthority.Reservation(tenant,entity,sensor,1,List.of());assertThrows(DomainException.class,()->pg.tx().executeWithoutResult(status->{repository.stageEntity(c);repository.activate(c,selection,reservation);}));assertEquals("DISCOVERED",pg.jdbc().queryForObject("SELECT lifecycle_state FROM platform.entity WHERE entity_id=?",String.class,entity));}
 @Test void deniedAttemptIsTenantBoundDurableAndIdempotentlyReadable(){var input=new ProvisioningPreflightService.Request(2,"Missing authoritative entitlement",new ProvisioningAuthority.Selection(UUID.randomUUID(),1,sensor,null));var result=new ProvisioningPreflightService.Result(UUID.randomUUID(),candidate,2,"PREFLIGHT",List.of("PROVISIONING_AUTHORITY_UNAVAILABLE"));pg.tx().executeWithoutResult(status->repository.save(tenant,c,input,"key",repository.hash(candidate,input),"reviewer",result,null));assertEquals(result,repository.find(tenant,"key").orElseThrow().result());assertTrue(repository.find(UUID.randomUUID(),"key").isEmpty());assertEquals("DISCOVERED",pg.jdbc().queryForObject("SELECT lifecycle_state FROM platform.entity WHERE entity_id=?",String.class,entity));}
}
