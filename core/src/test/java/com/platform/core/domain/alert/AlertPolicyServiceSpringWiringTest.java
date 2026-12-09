package com.platform.core.domain.alert;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.persistence.AlertPolicyRepository;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.time.Clock;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class AlertPolicyServiceSpringWiringTest {
    @Test
    void selectsProductionConstructorWithoutInjectingTestClock() {
        try (var context = new AnnotationConfigApplicationContext()) {
            var beans = context.getDefaultListableBeanFactory();
            beans.registerSingleton("tenantService", mock(TenantService.class));
            beans.registerSingleton("alertPolicyRepository", mock(AlertPolicyRepository.class));
            beans.registerSingleton("objectMapper", new ObjectMapper());
            context.register(AlertPolicyService.class);
            context.refresh();

            assertNotNull(context.getBean(AlertPolicyService.class));
            assertTrue(context.getBeansOfType(Clock.class).isEmpty());
        }
    }
}
