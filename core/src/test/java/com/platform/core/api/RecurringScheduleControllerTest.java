package com.platform.core.api;

import com.platform.core.api.error.ApiExceptionHandler;
import com.platform.core.domain.recurring.SensorRecurringAssignmentService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class RecurringScheduleControllerTest {
    @Test void browserIcmpReplacementMapsBoundedNonSecretPlan() throws Exception {
        var service = mock(SensorRecurringAssignmentService.class);
        var tenant = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
        when(service.replaceAssignments(eq(tenant), eq("sensor-1"), eq(0L), anyList()))
                .thenReturn(new SensorRecurringAssignmentService.AssignmentView(List.of(), 1, "a".repeat(64), 0, null, null));
        var mvc = MockMvcBuilders.standaloneSetup(new RecurringScheduleController(service))
                .setControllerAdvice(new ApiExceptionHandler()).build();
        mvc.perform(put("/api/v1/tenants/"+tenant+"/sensors/sensor-1/recurring-assignments")
                .contentType(MediaType.APPLICATION_JSON).content("""
                  {"expectedGeneration":0,"assignments":[{
                    "assignmentId":"icmp-1","entityId":"018f0e0a-0000-7000-8000-0000000000e1",
                    "monitorDefinitionId":"icmp-availability","schedulingClass":"LIVENESS",
                    "executionClass":"NETWORK_POLL","cadenceMs":60000,"freshnessMs":90000,
                    "phaseVersion":1,"executionTimeoutMs":3000,"protocol":"ICMP","credentialProfileRef":"",
                    "icmp":{"target":"127.0.0.1","ipVersion":4,"samples":2,"timeoutMs":1000}}]}
                  """))
                .andExpect(status().isOk()).andExpect(jsonPath("$.desiredGeneration").value(1));
        @SuppressWarnings("unchecked") ArgumentCaptor<List<SensorRecurringAssignmentService.AssignmentInput>> capture = ArgumentCaptor.forClass(List.class);
        verify(service).replaceAssignments(eq(tenant),eq("sensor-1"),eq(0L),capture.capture());
        var item = capture.getValue().getFirst(); assertEquals("ICMP",item.protocol());
        assertEquals(2,item.icmp().samples()); assertNull(item.snmp()); assertEquals("",item.credentialProfileRef());
    }
}
