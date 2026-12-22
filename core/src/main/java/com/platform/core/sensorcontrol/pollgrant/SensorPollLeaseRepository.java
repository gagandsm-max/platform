package com.platform.core.sensorcontrol.pollgrant;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
/** Existing PostgreSQL transaction is the sole concurrency authority; no process-local lock. */
public class SensorPollLeaseRepository {
 private final NamedParameterJdbcTemplate jdbc;private final SensorPollGrantRepository grants;
 public SensorPollLeaseRepository(NamedParameterJdbcTemplate jdbc,SensorPollGrantRepository grants){this.jdbc=jdbc;this.grants=grants;}
 public void lockTenant(UUID tenant){grants.requireHeldCallerTransaction("pollLease");if(jdbc.query("SELECT tenant_id FROM platform.tenant WHERE tenant_id=:tenant FOR UPDATE",Map.of("tenant",tenant),(r,n)->r.getObject(1,UUID.class)).size()!=1)throw refused();}
 public void requireTenant(UUID tenant){grants.requireHeldCallerTransaction("pollLeaseObservationTenant");if(jdbc.query("SELECT tenant_id FROM platform.tenant WHERE tenant_id=:tenant",Map.of("tenant",tenant),(r,n)->r.getObject(1,UUID.class)).size()!=1)throw refused();}
 public Instant now(){grants.requireHeldCallerTransaction("pollLeaseClock");return jdbc.queryForObject("SELECT clock_timestamp()",Map.of(),Timestamp.class).toInstant();}
 public Optional<SensorPollLease> latest(UUID tenant,UUID entity,String monitor,String protocol){
  grants.requireHeldCallerTransaction("pollLeaseLatest");return jdbc.query("SELECT * FROM platform.sensor_poll_execution_lease WHERE tenant_id=:tenant AND entity_id=:entity AND monitor_id=:monitor AND protocol=:protocol ORDER BY fence DESC LIMIT 1 FOR UPDATE",Map.of("tenant",tenant,"entity",entity,"monitor",monitor,"protocol",protocol),(r,n)->map(r)).stream().findFirst();
 }
 public Optional<SensorPollLease> find(UUID tenant,String sensor,UUID id){grants.requireHeldCallerTransaction("pollLeaseFind");return jdbc.query("SELECT * FROM platform.sensor_poll_execution_lease WHERE tenant_id=:tenant AND sensor_id=:sensor AND lease_id=:id FOR UPDATE",Map.of("tenant",tenant,"sensor",sensor,"id",id),(r,n)->map(r)).stream().findFirst();}
 public void insert(SensorPollLease x){grants.requireHeldCallerTransaction("pollLeaseInsert");jdbc.update("""
 INSERT INTO platform.sensor_poll_execution_lease(lease_id,tenant_id,sensor_id,entity_id,monitor_id,protocol,grant_id,owner_id,owner_token,fence,slot_due,expires_at,status)
 VALUES(:id,:tenant,:sensor,:entity,:monitor,:protocol,:grant,:owner,:token,:fence,:due,:expiry,:status)
 """,params(x));}
 public void update(SensorPollLease x){grants.requireHeldCallerTransaction("pollLeaseUpdate");if(jdbc.update("UPDATE platform.sensor_poll_execution_lease SET expires_at=:expiry,status=:status WHERE tenant_id=:tenant AND sensor_id=:sensor AND lease_id=:id AND owner_id=:owner AND owner_token=:token AND fence=:fence",params(x))!=1)throw refused();}
 public long countActive(UUID tenant,String sensor){grants.requireHeldCallerTransaction("pollLeaseStatus");return jdbc.queryForObject("SELECT COUNT(*) FROM platform.sensor_poll_execution_lease WHERE tenant_id=:tenant AND sensor_id=:sensor AND status='HELD' AND expires_at>clock_timestamp()",Map.of("tenant",tenant,"sensor",sensor),Long.class);}
 public long countUnconfirmed(UUID tenant,String sensor){grants.requireHeldCallerTransaction("pollLeaseCustodyStatus");return jdbc.queryForObject("SELECT COUNT(*) FROM platform.sensor_poll_execution_lease WHERE tenant_id=:tenant AND sensor_id=:sensor AND status='HELD' AND expires_at<=clock_timestamp()",Map.of("tenant",tenant,"sensor",sensor),Long.class);}
 /** Browser-safe observations: never select owner token, owner identity or grant material. */
 public record Observation(UUID leaseId,UUID entityId,String monitorId,String protocol,long fence,Instant slotDue,Instant expiresAt,String status) {}
 public List<Observation> heldObservations(UUID tenant,String sensor,int limit){
  grants.requireHeldCallerTransaction("pollLeaseObservations");
  if(limit<1 || limit>200)throw new IllegalArgumentException("Invalid observation limit");
  return jdbc.query("SELECT lease_id,entity_id,monitor_id,protocol,fence,slot_due,expires_at,status FROM platform.sensor_poll_execution_lease WHERE tenant_id=:tenant AND sensor_id=:sensor AND status='HELD' ORDER BY expires_at DESC LIMIT :limit",Map.of("tenant",tenant,"sensor",sensor,"limit",limit),
   (r,n)->new Observation(r.getObject("lease_id",UUID.class),r.getObject("entity_id",UUID.class),r.getString("monitor_id"),r.getString("protocol"),r.getLong("fence"),r.getTimestamp("slot_due").toInstant(),r.getTimestamp("expires_at").toInstant(),r.getString("status")));
 }
 private static Map<String,Object> params(SensorPollLease x){Map<String,Object> m=new HashMap<>();m.put("id",x.leaseId());m.put("tenant",x.tenantId());m.put("sensor",x.sensorId());m.put("entity",x.entityId());m.put("monitor",x.monitorId());m.put("protocol",x.protocol());m.put("grant",x.grantId());m.put("owner",x.ownerId());m.put("token",x.token());m.put("fence",x.fence());m.put("due",Timestamp.from(x.slotDue()));m.put("expiry",Timestamp.from(x.expiresAt()));m.put("status",x.status());return m;}
 private static SensorPollLease map(ResultSet r)throws SQLException{return new SensorPollLease(r.getObject("lease_id",UUID.class),r.getObject("tenant_id",UUID.class),r.getString("sensor_id"),r.getObject("entity_id",UUID.class),r.getString("monitor_id"),r.getString("protocol"),r.getObject("grant_id",UUID.class),r.getObject("owner_id",UUID.class),r.getObject("owner_token",UUID.class),r.getLong("fence"),r.getTimestamp("slot_due").toInstant(),r.getTimestamp("expires_at").toInstant(),r.getString("status"));}
 static com.platform.core.sensorcontrol.SensorControlException refused(){return new com.platform.core.sensorcontrol.SensorControlException("ERR_POLL_LEASE_UNAVAILABLE","Poll execution lease unavailable");}
}
