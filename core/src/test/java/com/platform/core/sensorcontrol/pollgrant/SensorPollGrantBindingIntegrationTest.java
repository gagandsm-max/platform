package com.platform.core.sensorcontrol.pollgrant;
import com.platform.core.support.PostgresTestSupport;
import org.junit.jupiter.api.*;
import org.springframework.dao.DataAccessException;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
/** Controlled PostgreSQL gate only: never run as source-only qualification. */
@Tag("postgres")
class SensorPollGrantBindingIntegrationTest {
 PostgresTestSupport pg;final UUID tenant=UUID.randomUUID(),entity=UUID.randomUUID(),endpoint=UUID.randomUUID(),grant=UUID.randomUUID(),incarnation=UUID.randomUUID(),otherIncarnation=UUID.randomUUID();
 final String sensor="bound-"+UUID.randomUUID(),otherSensor="other-"+UUID.randomUUID();
 @BeforeEach void start() throws Exception {
  pg=new PostgresTestSupport();pg.start();pg.migrate();
  pg.jdbc().update("INSERT INTO platform.tenant(tenant_id,name,mode,status,timezone,created_at,updated_at) VALUES (?,?,'SINGLE','ACTIVE','UTC',NOW(),NOW())",tenant,"bound-fixture");
  for(String id:List.of(sensor,otherSensor)) pg.jdbc().update("INSERT INTO platform.sensor(sensor_id,tenant_id,role,status,allow_all_tenant_entities,created_at,updated_at) VALUES (?,?,'NETWORK','ACTIVE',TRUE,NOW(),NOW())",id,tenant);
  pg.jdbc().update("INSERT INTO platform.entity(entity_id,tenant_id,entity_type,display_name,lifecycle_state,first_seen_at,last_seen_at,created_by,created_at,updated_at) VALUES (?,?,'NETWORK_DEVICE','bound-fixture','ACTIVE',NOW(),NOW(),'fixture',NOW(),NOW())",entity,tenant);
  pg.jdbc().update("INSERT INTO platform.entity_management_endpoint(endpoint_id,tenant_id,entity_id,address_type,address,state,source,is_primary,created_by,created_at,updated_by,updated_at) VALUES (?,?,?,'IPV4','192.0.2.1','ACTIVE','MANUAL',TRUE,'fixture',NOW(),'fixture',NOW())",endpoint,tenant,entity);
  pg.jdbc().update("INSERT INTO platform.sensor_poll_grant(grant_id,tenant_id,sensor_id,entity_id,endpoint_id,grant_generation,assignment_generation,protocol,issued_address_type,issued_address,profile_plan_id,profile_plan_version,issued_at,window_start,window_end,issued_by,status,updated_at) VALUES (?,?,?,?,?,1,2,'ICMP','IPV4','192.0.2.1','icmp-availability',?,NOW(),NOW()-INTERVAL '1 minute',NOW()+INTERVAL '1 minute','fixture','ISSUED',NOW())",grant,tenant,sensor,entity,endpoint,"a".repeat(64));
  for(var item:Map.of(incarnation,sensor,otherIncarnation,otherSensor).entrySet()) pg.jdbc().update("INSERT INTO platform.sensor_execution_incarnation(incarnation_id,tenant_id,sensor_id,incarnation_generation,status,activated_at,created_at,updated_at) VALUES (?,?,?,3,'ACTIVE',NOW(),NOW(),NOW())",item.getKey(),tenant,item.getValue());
 }
 @AfterEach void stop() {if(pg!=null)pg.stop();}
 void insert(UUID identity){pg.jdbc().update("INSERT INTO platform.sensor_poll_grant_execution_binding(grant_id,tenant_id,sensor_id,incarnation_id,incarnation_generation,assignment_id,assignment_generation,plan_checksum) VALUES (?,?,?,?,3,'assignment-1',2,?)",grant,tenant,sensor,identity,"a".repeat(64));}
 @Test void exactBindingIsImmutableAndLegacyIsNotBackfilled(){
  assertEquals(0,pg.jdbc().queryForObject("SELECT COUNT(*) FROM platform.sensor_poll_grant_execution_binding WHERE grant_id=?",Integer.class,grant));
  insert(incarnation);
  assertThrows(DataAccessException.class,()->pg.jdbc().update("UPDATE platform.sensor_poll_grant_execution_binding SET assignment_generation=3 WHERE grant_id=?",grant));
 }
 @Test void existingForeignSensorIncarnationCannotBindSameGrant(){assertThrows(DataAccessException.class,()->insert(otherIncarnation));}
}
