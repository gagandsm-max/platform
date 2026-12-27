package com.platform.core.domain.provisioningprofile;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.licensing.engineering.ContextHandle;
import com.platform.core.domain.licensing.engineering.EngineeringContextService;
import com.platform.core.sensorcontrol.desiredstate.SensorControlDesiredConfigValidator;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Engineering capacity authority: the captured C4 of the active approval context, never a measured row.
 *
 * <p>A context lookup after a tenant lock would break the global lock order, so each entrypoint binds the
 * context to its transaction with {@link #beforeTenantLock(UUID)} first. Without that every question is
 * refused. The captured C4 is read and parsed once for each admitted context revision.
 */
public final class EngineeringWorkloadCapacityAuthority implements WorkloadCapacityAuthority {
    private record Admitted(UUID contextUuid, QualifiedWorkloadModelService.Qualified qualified) {}
    private record Binding(EngineeringWorkloadCapacityAuthority owner, ContextHandle handle,
                           QualifiedWorkloadModelService.Qualified qualified) {}

    private final EngineeringContextService contexts;
    private final QualifiedWorkloadModelService models;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AtomicReference<Admitted> admitted = new AtomicReference<>();
    private final AtomicLong loads = new AtomicLong();

    public EngineeringWorkloadCapacityAuthority(EngineeringContextService contexts,
            QualifiedWorkloadModelService models, NamedParameterJdbcTemplate jdbc, ObjectMapper json) {
        this.contexts = Objects.requireNonNull(contexts, "contexts");
        this.models = Objects.requireNonNull(models, "models");
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.json = Objects.requireNonNull(json, "json").copy().findAndRegisterModules()
                .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    /** Takes the context locks before the caller's first tenant lock. Idempotent within a transaction. */
    public void beforeTenantLock(UUID tenantId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            throw deny("WORKLOAD_QUALIFICATION_INVALID");
        }
        ContextHandle bound = bound();
        if (bound != null) {
            if (!bound.tenantId().equals(tenantId)) {
                throw deny("WORKLOAD_QUALIFICATION_INVALID");
            }
            return;
        }
        ContextHandle handle = contexts.beforeTenantLockForMutation(tenantId);
        TransactionSynchronizationManager.bindResource(this, handle);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void suspend() {
                TransactionSynchronizationManager.unbindResource(EngineeringWorkloadCapacityAuthority.this);
            }
            @Override public void resume() {
                TransactionSynchronizationManager.bindResource(EngineeringWorkloadCapacityAuthority.this, handle);
            }
            @Override public void beforeCommit(boolean readOnly) {
                contexts.assertRevisionStillActive(handle, null);
            }
            @Override public void afterCompletion(int status) {
                TransactionSynchronizationManager.unbindResourceIfPossible(EngineeringWorkloadCapacityAuthority.this);
            }
        });
    }

    /**
     * The seam of the selected service copies. Any other authority is refused, so an engineering build
     * cannot admit work through the measured adapter the product constructors still build.
     */
    public static void bindBeforeTenantLock(WorkloadCapacityAuthority authority, UUID tenantId) {
        if (!(authority instanceof EngineeringWorkloadCapacityAuthority engineering)) {
            throw deny("WORKLOAD_QUALIFICATION_INVALID");
        }
        engineering.beforeTenantLock(tenantId);
    }

    /** Number of times captured C4 bytes were read, for the once-per-revision check. */
    public long capturedArtifactLoads() {
        return loads.get();
    }

    @Override
    public WorkloadCapacitySnapshot locked(String modelVersion) {
        ContextHandle handle = bound();
        if (handle == null) {
            throw deny("WORKLOAD_MODEL_UNAVAILABLE");
        }
        var qualified = admit(handle);
        var calibration = qualified.calibration();
        if (!calibration.modelVersion().equals(modelVersion)) {
            throw deny("WORKLOAD_MODEL_UNAVAILABLE");
        }
        Instant limit = handle.clockBounds().effectiveValidUntil();
        Instant until = calibration.validUntil().isBefore(limit) ? calibration.validUntil() : limit;
        if (!until.isAfter(jdbc.queryForObject("SELECT clock_timestamp()", Map.of(), Timestamp.class).toInstant())) {
            throw deny("WORKLOAD_QUALIFICATION_INVALID");
        }
        return new WorkloadCapacitySnapshot(WorkloadCapacitySnapshot.Origin.ENGINEERING_PROVISIONAL,
                calibration.modelVersion(), qualified.artifactSha256(), qualified.approvalReference(),
                calibration.executionCapacity(), until, calibration.controlConfiguration(),
                QualifiedWorkloadModelService.controlChecksum(qualified),
                calibration.plans().stream().map(p -> new WorkloadCapacitySnapshot.PlanDemand(
                        p.planSha256(), p.coreBytes(), p.sensorBytes(), p.sensorUnits())).toList(),
                new Binding(this, handle, qualified));
    }

    @Override
    public WorkloadCapacitySnapshot require(MonitoringProfileService.ProfileDefinition definition) {
        var snapshot = locked(definition.demand().costModelVersion());
        var binding = binding(snapshot);
        String plan = models.planSha256(definition);
        var calibration = binding.qualified().calibration().plans().stream()
                .filter(p -> p.planSha256().equals(plan) && p.monitors().equals(definition.monitors()))
                .findFirst().orElseThrow(() -> deny("WORKLOAD_PLAN_UNQUALIFIED"));
        if (binding.handle().planBindings().stream().noneMatch(b -> b.planSha256().equals(plan))) {
            throw deny("WORKLOAD_PLAN_UNQUALIFIED");
        }
        QualifiedWorkloadModelService.requireDemandAtLeast(definition.demand(), calibration);
        return snapshot;
    }

    @Override
    public String planSha256(MonitoringProfileService.ProfileDefinition definition) {
        return models.planSha256(definition);
    }

    @Override
    public BigDecimal occupancyUnits(WorkloadCapacitySnapshot snapshot, SchedulerObservation observed) {
        var legacy = observed == null ? null : new QualifiedWorkloadModelService.SchedulerObservation(
                observed.state(), observed.activeWorkers(), observed.queueDepth(), observed.trackedAssignments(),
                observed.trackedJobs(), observed.configuredWorkers(), observed.queueCapacity());
        return models.measuredUnits(binding(snapshot).qualified(), legacy);
    }

    @Override
    public void requireCurrentPlanQualification(UUID tenant, String sensor, WorkloadCapacitySnapshot snapshot) {
        var binding = binding(snapshot);
        requireScope(binding.handle(), tenant, sensor);
        models.requireCurrentPlanQualification(tenant, sensor, binding.qualified());
    }

    @Override
    public void requireCurrentCapacityBinding(AdmissionScope scope, WorkloadCapacitySnapshot snapshot) {
        var binding = binding(snapshot);
        requireScope(binding.handle(), scope.tenant(), scope.sensor());
        boolean approved = binding.handle().planBindings().stream().anyMatch(b ->
                b.entityId().equals(scope.entity()) && b.sensorId().equals(scope.sensor())
                        && b.profileId().equals(scope.profileId()) && b.profileVersion() == scope.profileVersion()
                        && b.profileDigestSha256().equals(scope.profileDigest())
                        && b.planSha256().equals(scope.planSha256()));
        if (!approved) {
            throw deny("WORKLOAD_PLAN_UNQUALIFIED");
        }
        models.requireCurrentCapacityBinding(scope.tenant(), scope.sensor(), binding.qualified());
    }

    private ContextHandle bound() {
        return (ContextHandle) TransactionSynchronizationManager.getResource(this);
    }

    private Binding binding(WorkloadCapacitySnapshot snapshot) {
        ContextHandle current = bound();
        if (current == null || snapshot == null
                || snapshot.origin() != WorkloadCapacitySnapshot.Origin.ENGINEERING_PROVISIONAL
                || !(snapshot.binding() instanceof Binding binding) || binding.owner() != this
                || !current.contextUuid().equals(binding.handle().contextUuid())) {
            throw deny("WORKLOAD_QUALIFICATION_INVALID");
        }
        return binding;
    }

    private static void requireScope(ContextHandle handle, UUID tenant, String sensor) {
        if (!handle.tenantId().equals(tenant) || !handle.sensorId().equals(sensor)) {
            throw deny("WORKLOAD_QUALIFICATION_INVALID");
        }
    }

    private QualifiedWorkloadModelService.Qualified admit(ContextHandle handle) {
        Admitted current = admitted.get();
        if (current != null && current.contextUuid().equals(handle.contextUuid())) {
            return current.qualified();
        }
        var rows = jdbc.query("SELECT captured_bytes FROM platform.eng_lab_context_artifact "
                        + "WHERE context_uuid=:context AND artifact_kind='c4_artifact' FOR SHARE",
                Map.of("context", handle.contextUuid()), (rs, n) -> rs.getBytes(1));
        if (rows.size() != 1) {
            throw deny("WORKLOAD_QUALIFICATION_INVALID");
        }
        loads.incrementAndGet();
        var qualified = new QualifiedWorkloadModelService.Qualified(
                parse(rows.get(0)), sha256(rows.get(0)), handle.approvalId());
        String control = QualifiedWorkloadModelService.controlChecksum(qualified);
        if (handle.planBindings().stream().anyMatch(b -> !b.desiredControlChecksum().equals(control))) {
            throw deny("WORKLOAD_CONTROL_UNQUALIFIED");
        }
        admitted.set(new Admitted(handle.contextUuid(), qualified));
        return qualified;
    }

    private QualifiedWorkloadModelService.Calibration parse(byte[] bytes) {
        try {
            JsonNode root = json.readTree(bytes);
            if (!(root instanceof ObjectNode object)) {
                throw deny("WORKLOAD_QUALIFICATION_INVALID");
            }
            // Same normalisation as the context service's export reader.
            if (object.has("valid_until") && !object.has("validUntil")) {
                object.set("validUntil", object.remove("valid_until"));
            }
            object.remove(List.of("resource_observation_valid_until", "resourceObservationValidUntil"));
            var model = json.treeToValue(object, QualifiedWorkloadModelService.Calibration.class);
            var plans = new HashSet<String>();
            if (model.modelVersion() == null || model.modelVersion().isBlank() || model.validUntil() == null
                    || model.executionCapacity() == null || model.executionCapacity().signum() <= 0
                    || model.plans().isEmpty() || model.plans().size() > 512
                    || model.plans().stream().anyMatch(p -> p.planSha256() == null || !plans.add(p.planSha256())
                            || p.sensorUnits() == null || p.sensorUnits().signum() <= 0)) {
                throw deny("WORKLOAD_QUALIFICATION_INVALID");
            }
            SensorControlDesiredConfigValidator.validate(model.controlConfiguration());
            return model;
        } catch (DomainException ex) {
            throw ex;
        } catch (Exception ex) {
            throw deny("WORKLOAD_QUALIFICATION_INVALID");
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static DomainException deny(String code) {
        return QualifiedWorkloadModelService.deny(code);
    }
}
