package com.platform.core.api;

import com.platform.core.api.error.ApiExceptionHandler;
import com.platform.core.telemetry.read.ClickHouseFlowReader;
import com.platform.core.telemetry.read.FlowConversationRow;
import com.platform.core.telemetry.read.FlowQuery;
import com.platform.core.telemetry.read.FlowQueryService;
import com.platform.core.telemetry.read.FlowTopTalkerRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class FlowQueryControllerTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");

    private ClickHouseFlowReader reader;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        reader = mock(ClickHouseFlowReader.class);
        FlowQueryService service = new FlowQueryService(reader);
        FlowQueryController controller = new FlowQueryController(service);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    @Test
    void testTopTalkersAndConversationsReturnExpectedShape() throws Exception {
        when(reader.readTopTalkers(any(FlowQuery.class))).thenReturn(new ClickHouseFlowReader.FlowPage<>(
                List.of(new FlowTopTalkerRow("198.51.100.10", 1500L, 1500L, 0L, 10L, 1L, null, null, false, false)),
                false
        ));
        when(reader.readConversations(any(FlowQuery.class))).thenReturn(new ClickHouseFlowReader.FlowPage<>(
                List.of(new FlowConversationRow("198.51.100.10", "203.0.113.20", 51500, 443, 6, "NETFLOW_V5",
                        1500L, 10L, 1L, null, null, false, false)),
                false
        ));

        mockMvc.perform(get("/api/v1/tenants/{tenantId}/flows/top-talkers", TENANT)
                        .param("from", "2026-12-28T09:00:00Z")
                        .param("to", "2026-12-28T10:00:00Z")
                        .param("limit", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceView").value("platform.flow_record"))
                .andExpect(jsonPath("$.items[0].ip").value("198.51.100.10"))
                .andExpect(jsonPath("$.items[0].observedBytes").value(1500));

        mockMvc.perform(get("/api/v1/tenants/{tenantId}/flows/conversations", TENANT)
                        .param("from", "2026-12-28T09:00:00Z")
                        .param("to", "2026-12-28T10:00:00Z")
                        .param("limit", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].srcIp").value("198.51.100.10"))
                .andExpect(jsonPath("$.items[0].dstPort").value(443));
    }

    @Test
    void testInvalidWindowAndExcessLimitRejected() throws Exception {
        mockMvc.perform(get("/api/v1/tenants/{tenantId}/flows/top-talkers", TENANT)
                        .param("from", "2026-12-28T10:00:00Z")
                        .param("to", "2026-12-28T09:00:00Z"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mockMvc.perform(get("/api/v1/tenants/{tenantId}/flows/conversations", TENANT)
                        .param("from", "2026-12-28T09:00:00Z")
                        .param("to", "2026-12-28T10:00:00Z")
                        .param("limit", "101"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("QUERY_LIMIT_EXCEEDED"));
    }
}
