package com.platform.core.domain.onboarding;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.recurring.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import java.util.*;

/** Adds one approved entity's immutable profile plan through the existing sole assignment authority.
 * No replacement of unrelated assignments, separate transaction, outbound work or second scheduler. */
@Service
public class ProvisioningAssignmentInstaller {
    private final SensorRecurringAssignmentService recurring;
    public ProvisioningAssignmentInstaller(SensorRecurringAssignmentService recurring){this.recurring=recurring;}
    @Transactional(value="transactionManager",propagation=Propagation.MANDATORY)
    public void install(OnboardingCandidate candidate,ProvisioningAuthority.Selection selection,
            ProvisioningDevicePreflightService.Verified proof,List<SensorRecurringAssignmentService.AssignmentInput> planned) {
        var current=recurring.getAssignments(candidate.tenantId(),selection.sensorId());
        if(current.desiredGeneration()!=proof.currentGeneration())throw new DomainException("STALE_VERSION","Sensor desired state changed after preflight");
        var merged=merge(candidate,current.assignments(),planned);
        var installed=recurring.replaceAssignments(candidate.tenantId(),selection.sensorId(),proof.currentGeneration(),merged);
        if(installed.desiredGeneration()!=proof.installedGeneration())
            throw new DomainException("PREFLIGHT_ASSIGNMENT_UNVERIFIED","Actual installed generation differs from reservation");
    }
    static List<SensorRecurringAssignmentService.AssignmentInput> merge(OnboardingCandidate candidate,List<RecurringAssignment> current,List<SensorRecurringAssignmentService.AssignmentInput> planned) {
        if(planned==null||planned.isEmpty())throw new DomainException("VALIDATION_FAILED","Monitoring profile must install a nonempty plan");
        var merged=new ArrayList<SensorRecurringAssignmentService.AssignmentInput>();
        var ids=new HashSet<String>();
        for(var old:current) {
            // A pending entity cannot already hold an admitted plan. Never erase or silently adopt it.
            if(candidate.entityId().toString().equals(old.entityId()))throw new DomainException("PREFLIGHT_ASSIGNMENT_CONFLICT","Entity already has a monitoring assignment");
            ids.add(old.assignmentId());
            merged.add(new SensorRecurringAssignmentService.AssignmentInput(old.assignmentId(),old.entityId(),old.monitorDefinitionId(),old.schedulingClass(),old.executionClass(),old.cadenceMs(),old.freshnessMs(),old.phaseVersion(),old.executionTimeoutMs(),old.credentialProfileRef(),old.protocol(),null,old.protocolParamsJson(),null));
        }
        for(var next:planned) {
            if(next==null||!candidate.entityId().toString().equals(next.entityId())||next.assignmentId()==null||!ids.add(next.assignmentId()))
                throw new DomainException("PREFLIGHT_ASSIGNMENT_CONFLICT","Profile assignments must be distinct and belong to the approved entity");
            merged.add(next);
        }
        if(merged.size()>RecurringScheduleBounds.MAX_ASSIGNMENTS)throw new DomainException("PREFLIGHT_SENSOR_CAPACITY_UNVERIFIED","Sensor assignment bound exceeded");
        return List.copyOf(merged);
    }
}
