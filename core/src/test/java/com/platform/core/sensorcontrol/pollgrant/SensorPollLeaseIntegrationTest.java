package com.platform.core.sensorcontrol.pollgrant;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import java.sql.*;
import java.time.Instant;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
/** Controlled actual PostgreSQL gate; compiled only during source-only campaign. */
@Tag("postgres")
class SensorPollLeaseIntegrationTest {
 SensorPollGrantBindingIntegrationTest fixture;
 com.platform.core.support.PostgresTestSupport pg;
 UUID tenant,entity,grant,incarnation;String sensor,otherSensor;
 @AfterEach void stop(){if(fixture!=null)fixture.stop();}
 SensorPollLeaseRepository leases;Instant due;
 @BeforeEach void leaseSchema()throws Exception{
  fixture=new SensorPollGrantBindingIntegrationTest();fixture.start();pg=fixture.pg;
  tenant=fixture.tenant;entity=fixture.entity;grant=fixture.grant;incarnation=fixture.incarnation;sensor=fixture.sensor;otherSensor=fixture.otherSensor;
  if(pg.jdbc().queryForObject("SELECT to_regclass('platform.sensor_poll_execution_lease')",String.class)==null){try(var c=pg.dataSource().getConnection()){try(var script=new ClassPathResource("db/migrations/V031__sensor_poll_execution_leases.sql").getInputStream();var statement=c.createStatement()){statement.execute(new String(script.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8));}}}
  fixture.insert(incarnation);leases=new SensorPollLeaseRepository(pg.namedJdbc(),new SensorPollGrantRepository(pg.namedJdbc()));due=pg.jdbc().queryForObject("SELECT clock_timestamp()",Timestamp.class).toInstant();
 }
 SensorPollLease row(){return new SensorPollLease(UUID.randomUUID(),tenant,sensor,entity,"icmp-availability","ICMP",grant,UUID.randomUUID(),UUID.randomUUID(),1,due,due.plusSeconds(5),"HELD");}
 @Test void persistedLeaseSurvivesRepositoryRestartAndIsScoped(){var row=row();pg.tx().executeWithoutResult(s->{leases.lockTenant(tenant);leases.insert(row);});var restarted=new SensorPollLeaseRepository(pg.namedJdbc(),new SensorPollGrantRepository(pg.namedJdbc()));pg.tx().executeWithoutResult(s->{restarted.lockTenant(tenant);assertEquals(row,restarted.find(tenant,sensor,row.leaseId()).orElseThrow());assertTrue(restarted.find(tenant,otherSensor,row.leaseId()).isEmpty());});}
 @Test void recurringCredentialAuditActionIsAdmittedWithoutRemovingHistoricalActions(){String definition=pg.jdbc().queryForObject("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conrelid='platform.credential_profile_audit'::regclass AND conname='credential_profile_audit_action_check'",String.class);for(String action:java.util.List.of("CREATE","ROTATE","REVOKE","RESOLVE_DISCOVERY","RESOLVE_RECURRING"))assertTrue(definition.contains(action));}
 @Test void ownershipCannotBeRewrittenOrGrantWindowExtended(){var row=row();pg.tx().executeWithoutResult(s->{leases.lockTenant(tenant);leases.insert(row);});assertThrows(DataAccessException.class,()->pg.jdbc().update("UPDATE platform.sensor_poll_execution_lease SET owner_token=? WHERE lease_id=?",UUID.randomUUID(),row.leaseId()));assertThrows(DataAccessException.class,()->pg.jdbc().update("UPDATE platform.sensor_poll_execution_lease SET expires_at=NOW()+INTERVAL '1 day' WHERE lease_id=?",row.leaseId()));}
 @Test void competingConnectionCannotBypassTenantCustody()throws Exception{try(var owner=pg.dataSource().getConnection();var contender=pg.dataSource().getConnection()){owner.setAutoCommit(false);contender.setAutoCommit(false);try(var p=owner.prepareStatement("SELECT tenant_id FROM platform.tenant WHERE tenant_id=? FOR UPDATE")){p.setObject(1,tenant);p.executeQuery().close();}try(var statement=contender.createStatement()){statement.execute("SET LOCAL lock_timeout='250ms'");}assertThrows(SQLException.class,()->{try(var p=contender.prepareStatement("SELECT tenant_id FROM platform.tenant WHERE tenant_id=? FOR UPDATE")){p.setObject(1,tenant);p.executeQuery();}});owner.rollback();contender.rollback();}}
}
