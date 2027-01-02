package com.platform.core.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.api.error.ApiExceptionHandler;
import com.platform.core.telemetry.read.ClickHouseFlowReader;
import com.platform.core.telemetry.read.FlowQuery;
import com.platform.core.telemetry.read.FlowQueryService;
import com.platform.core.telemetry.read.FlowTalkerRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.format.datetime.standard.DateTimeFormatterRegistrar;
import org.springframework.format.support.DefaultFormattingConversionService;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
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
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        DefaultFormattingConversionService conversionService = new DefaultFormattingConversionService();
        DateTimeFormatterRegistrar registrar = new DateTimeFormatterRegistrar();
        registrar.setUseIsoFormat(true);
        registrar.registerFormatters(conversionService);
        mockMvc = MockMvcBuilders.standaloneSetup(new FlowQueryController(new FlowQueryService(reader)))
                .setControllerAdvice(new ApiExceptionHandler())
                .setConversionService(conversionService)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    @Test
    void topTalkersReturnsObservedItemsFromFinalView() throws Exception {
        when(reader.readTopTalkers(any(FlowQuery.class))).thenReturn(new ClickHouseFlowReader.FlowPage(
                List.of(new FlowTalkerRow(
                        "198.51.100.10", "198.51.100.10", null, null, null, null,
                        "18446744073709551615", "10", "1")),
                false
        ));

        mockMvc.perform(get("/api/v1/tenants/{tenantId}/flows/top-talkers", TENANT)
                        .param("from", "2026-12-28T09:00:00Z")
                        .param("to", "2026-12-28T10:00:00Z")
                        .param("dimension", "source")
                        .param("metric", "bytes")
                        .param("limit", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.sourceView").value("platform.flow_record"))
                .andExpect(jsonPath("$.counterClass").value("observed"))
                .andExpect(jsonPath("$.items[0].key").value("198.51.100.10"))
                .andExpect(jsonPath("$.items[0].observedBytes").value("18446744073709551615"));
    }

    @Test
    void emptyWindowReturnsEmptyItems() throws Exception {
        when(reader.readTopTalkers(any(FlowQuery.class))).thenReturn(
                new ClickHouseFlowReader.FlowPage(List.of(), false));

        mockMvc.perform(get("/api/v1/tenants/{tenantId}/flows/top-talkers", TENANT)
                        .param("from", "2026-12-28T09:00:00Z")
                        .param("to", "2026-12-28T10:00:00Z"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.truncated").value(false));
    }

    @Test
    void invalidWindowAndExcessLimitRejected() throws Exception {
        mockMvc.perform(get("/api/v1/tenants/{tenantId}/flows/top-talkers", TENANT)
                        .param("from", "2026-12-28T10:00:00Z")
                        .param("to", "2026-12-28T09:00:00Z"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        mockMvc.perform(get("/api/v1/tenants/{tenantId}/flows/top-talkers", TENANT)
                        .param("from", "2026-12-28T09:00:00Z")
                        .param("to", "2026-12-28T10:00:00Z")
                        .param("limit", "101"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("QUERY_LIMIT_EXCEEDED"));
    }
}
