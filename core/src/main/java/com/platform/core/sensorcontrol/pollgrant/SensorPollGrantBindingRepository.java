package com.platform.core.sensorcontrol.pollgrant;

import com.platform.core.domain.recurring.RecurringAssignment;
import com.platform.core.sensorcontrol.SensorControlException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import java.util.*;

/** Uses existing PostgreSQL custody; creates no independent transaction or execution owner. */
public class SensorPollGrantBindingRepository {
    public record Binding(UUID grantId, UUID tenantId, String sensorId, UUID incarnationId,
            long incarnationGeneration, String assignmentId, long assignmentGeneration, String planChecksum) {}
    private final NamedParameterJdbcTemplate jdbc;
    private final SensorPollGrantRepository grants;
    public SensorPollGrantBindingRepository(NamedParameterJdbcTemplate jdbc, SensorPollGrantRepository grants) {
        this.jdbc=Objects.requireNonNull(jdbc);this.grants=Objects.requireNonNull(grants);
    }
    public void lockTenant(UUID tenantId) {
        grants.requireHeldCallerTransaction("boundGrantTenant");
        var rows=jdbc.query("SELECT tenant_id FROM platform.tenant WHERE tenant_id=:tenant FOR SHARE",
                Map.of("tenant",tenantId),(rs,n)->rs.getObject("tenant_id",UUID.class));
        if(rows.size()!=1) throw denied();
    }
    public Optional<Binding> findForShare(UUID tenantId,String sensorId,UUID grantId) {
        grants.requireHeldCallerTransaction("boundGrantBinding");
        return jdbc.query("""
                SELECT * FROM platform.sensor_poll_grant_execution_binding
                WHERE tenant_id=:tenant AND sensor_id=:sensor AND grant_id=:grant FOR SHARE
                """,Map.of("tenant",tenantId,"sensor",sensorId,"grant",grantId),(rs,n)->new Binding(
                    rs.getObject("grant_id",UUID.class),rs.getObject("tenant_id",UUID.class),rs.getString("sensor_id"),
                    rs.getObject("incarnation_id",UUID.class),rs.getLong("incarnation_generation"),
                    rs.getString("assignment_id"),rs.getLong("assignment_generation"),rs.getString("plan_checksum")))
                .stream().findFirst();
    }
    /** Explicit trusted Core lifecycle call only; never an upsert or legacy backfill. */
    public void insertBinding(Binding binding) {
        grants.requireHeldCallerTransaction("bindIssuedGrant");
        int changed=jdbc.update("""
                INSERT INTO platform.sensor_poll_grant_execution_binding
                    (grant_id,tenant_id,sensor_id,incarnation_id,incarnation_generation,
                     assignment_id,assignment_generation,plan_checksum)
                VALUES (:grant,:tenant,:sensor,:incarnation,:incarnationGeneration,:assignment,:generation,:checksum)
                """,Map.of("grant",binding.grantId(),"tenant",binding.tenantId(),"sensor",binding.sensorId(),
                    "incarnation",binding.incarnationId(),"incarnationGeneration",binding.incarnationGeneration(),
                    "assignment",binding.assignmentId(),"generation",binding.assignmentGeneration(),"checksum",binding.planChecksum()));
        if(changed!=1) throw denied();
    }

    /** Exact mutable desired state and assignment are held until the caller transaction releases. */
    public Optional<RecurringAssignment> lockCurrentAssignment(Binding binding) {
        grants.requireHeldCallerTransaction("boundGrantAssignment");
        return jdbc.query("""
                SELECT a.* FROM platform.sensor_recurring_state s
                JOIN platform.sensor_recurring_assignment a USING (tenant_id,sensor_id)
                WHERE s.tenant_id=:tenant AND s.sensor_id=:sensor AND a.assignment_id=:assignment
                  AND s.desired_generation=:generation AND s.desired_checksum=:checksum
                FOR SHARE OF s,a
                """,Map.of("tenant",binding.tenantId(),"sensor",binding.sensorId(),"assignment",binding.assignmentId(),
                    "generation",binding.assignmentGeneration(),"checksum",binding.planChecksum()),(rs,n)->new RecurringAssignment(
                    rs.getObject("tenant_id",UUID.class),rs.getString("sensor_id"),rs.getString("assignment_id"),
                    rs.getString("entity_id"),rs.getString("monitor_definition_id"),rs.getString("scheduling_class"),
                    rs.getString("execution_class"),rs.getLong("cadence_ms"),rs.getLong("freshness_ms"),
                    rs.getInt("phase_version"),rs.getLong("execution_timeout_ms"),rs.getString("credential_profile_ref"),
                    rs.getString("protocol"),rs.getString("protocol_params_json"),rs.getString("assigned_by"),
                    rs.getTimestamp("assigned_at").toInstant())).stream().findFirst();
    }
    public boolean lockActiveEntity(UUID tenantId,UUID entityId) {
        grants.requireHeldCallerTransaction("boundGrantEntity");
        return jdbc.query("""
                SELECT entity_id FROM platform.entity WHERE tenant_id=:tenant AND entity_id=:entity
                AND lifecycle_state='ACTIVE' FOR SHARE
                """,Map.of("tenant",tenantId,"entity",entityId),(rs,n)->rs.getObject("entity_id",UUID.class)).size()==1;
    }
    private static SensorControlException denied() {
        return new SensorControlException("ERR_BOUND_POLL_GRANT_UNAVAILABLE","Bound poll grant is unavailable");
    }
}
