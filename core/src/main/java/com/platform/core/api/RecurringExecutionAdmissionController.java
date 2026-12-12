package com.platform.core.api;
import com.platform.core.domain.recurring.SensorRecurringAssignmentService;
import com.platform.core.sensorcontrol.pollgrant.SensorPollExecutionService;
import org.springframework.web.bind.annotation.*;
import java.util.Map;
import java.util.UUID;
/** Read-only admission requirements and unresolved custody; never grants execution. */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/sensors/{sensorId}/recurring-assignments/execution-admission")
public class RecurringExecutionAdmissionController {
    private final SensorRecurringAssignmentService assignments;
    private final SensorPollExecutionService execution;
    public RecurringExecutionAdmissionController(SensorRecurringAssignmentService assignments,SensorPollExecutionService execution){this.assignments=assignments;this.execution=execution;}
    @GetMapping public Map<String,Object> get(@PathVariable UUID tenantId,@PathVariable String sensorId) {
        assignments.getAssignments(tenantId,sensorId);
        var result=new java.util.LinkedHashMap<>(execution.admissionStatus(tenantId,sensorId));
        result.put("executionAdmissionAuthorized",false);
        return Map.copyOf(result);
    }
}
