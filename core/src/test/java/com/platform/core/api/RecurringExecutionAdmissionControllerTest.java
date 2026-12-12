package com.platform.core.api;
import com.platform.core.domain.recurring.SensorRecurringAssignmentService;
import com.platform.core.sensorcontrol.pollgrant.SensorPollExecutionService;
import com.platform.core.domain.DomainException;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;
class RecurringExecutionAdmissionControllerTest {
    @Test void statusPreservesActualCustodyAndNeverGrantsExecution() {
        var assignments=mock(SensorRecurringAssignmentService.class);var execution=mock(SensorPollExecutionService.class);var tenant=UUID.randomUUID();
        when(execution.admissionStatus(tenant,"sensor-1")).thenReturn(Map.of("state","CORE_LEASE_REQUIRED","provider","POSTGRESQL","unresolvedPriorExecutionCustody",2));
        var result=new RecurringExecutionAdmissionController(assignments,execution).get(tenant,"sensor-1");
        assertEquals(false,result.get("executionAdmissionAuthorized"));assertEquals(2,result.get("unresolvedPriorExecutionCustody"));
        var order=inOrder(assignments,execution);order.verify(assignments).getAssignments(tenant,"sensor-1");order.verify(execution).admissionStatus(tenant,"sensor-1");
    }
    @Test void unknownTenantSensorNeverQueriesLeaseStatus() {
        var assignments=mock(SensorRecurringAssignmentService.class);var execution=mock(SensorPollExecutionService.class);var tenant=UUID.randomUUID();
        when(assignments.getAssignments(tenant,"foreign")).thenThrow(new DomainException("SENSOR_NOT_FOUND","missing"));
        assertThrows(DomainException.class,()->new RecurringExecutionAdmissionController(assignments,execution).get(tenant,"foreign"));verifyNoInteractions(execution);
    }
}
