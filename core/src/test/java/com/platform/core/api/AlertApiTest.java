package com.platform.core.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.api.dto.AlertDtos.AlertResponse;
import com.platform.core.api.error.ApiExceptionHandler;
import com.platform.core.domain.DomainException;
import com.platform.core.domain.alert.AlertCurrent;
import com.platform.core.domain.alert.AlertReadService;
import com.platform.core.logging.CorrelationIdFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.format.datetime.standard.DateTimeFormatterRegistrar;
import org.springframework.format.support.DefaultFormattingConversionService;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AlertApiTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    private static final UUID ALERT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000c1");
    private static final UUID ENTITY = UUID.fromString("018f0e0a-0000-7000-8000-0000000000e1");

    private MockMvc mockMvc;
    private AlertReadService alerts;

    @BeforeEach
    void setUp() {
        alerts = mock(AlertReadService.class);
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        MappingJackson2HttpMessageConverter converter = new MappingJackson2HttpMessageConverter(mapper);
        DefaultFormattingConversionService conversionService = new DefaultFormattingConversionService();
        DateTimeFormatterRegistrar registrar = new DateTimeFormatterRegistrar();
        registrar.setUseIsoFormat(true);
        registrar.registerFormatters(conversionService);
        mockMvc = MockMvcBuilders.standaloneSetup(new AlertController(alerts))
                .addFilters(new CorrelationIdFilter())
                .setControllerAdvice(new ApiExceptionHandler())
                .setConversionService(conversionService)
                .setMessageConverters(converter)
                .build();
    }

    @Test
    void listReturnsAuthorizedPageAndKeepsSeveritySeparateFromSemanticState() throws Exception {
        AlertCurrent row = sample();
        when(alerts.list(eq(TENANT), eq(1), isNull(), eq("NEW"), eq("CRITICAL"), eq(ENTITY), isNull()))
                .thenReturn(new PageResult<>(List.of(row), 1, 50, 1, false));

        mockMvc.perform(get("/api/v1/tenants/" + TENANT + "/alerts")
                        .param("state", "NEW")
                        .param("severity", "CRITICAL")
                        .param("entity", ENTITY.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].alertId").value(ALERT.toString()))
                .andExpect(jsonPath("$.items[0].lifecycleState").value("NEW"))
                .andExpect(jsonPath("$.items[0].severity").value("CRITICAL"))
                .andExpect(jsonPath("$.items[0].semanticState").value("DOWN"))
                .andExpect(jsonPath("$.items[0].confidence").value("HIGH"))
                .andExpect(jsonPath("$.total").value(1))
                .andExpect(jsonPath("$.hasMore").value(false));
    }

    @Test
    void getReturnsOneAlert() throws Exception {
        when(alerts.get(TENANT, ALERT)).thenReturn(sample());

        mockMvc.perform(get("/api/v1/tenants/" + TENANT + "/alerts/" + ALERT))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.alertId").value(ALERT.toString()))
                .andExpect(jsonPath("$.entityId").value(ENTITY.toString()));
    }

    @Test
    void missingAlertIsNotFound() throws Exception {
        when(alerts.get(TENANT, ALERT)).thenThrow(new DomainException("ALERT_NOT_FOUND", "Alert not found"));

        mockMvc.perform(get("/api/v1/tenants/" + TENANT + "/alerts/" + ALERT))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ALERT_NOT_FOUND"));
    }

    @Test
    void invalidStateIsRejected() throws Exception {
        when(alerts.list(eq(TENANT), eq(1), isNull(), eq("BROKEN"), isNull(), isNull(), isNull()))
                .thenThrow(new DomainException("VALIDATION_FAILED", "state is not a supported alert lifecycle state"));

        mockMvc.perform(get("/api/v1/tenants/" + TENANT + "/alerts").param("state", "BROKEN"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
    }

    private static AlertCurrent sample() {
        return new AlertCurrent(
                ALERT,
                TENANT,
                "policy:entity:down",
                ENTITY,
                UUID.fromString("018f0e0a-0000-7000-8000-0000000000f1"),
                1,
                "DOWN",
                "CRITICAL",
                "HIGH",
                "NEW",
                null,
                null,
                null,
                List.of(),
                1,
                Instant.parse("2026-12-27T00:00:00Z"),
                Instant.parse("2026-12-27T00:05:00Z"),
                "evidence-1",
                null
        );
    }
}
