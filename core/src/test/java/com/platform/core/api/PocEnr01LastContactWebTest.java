package com.platform.core.api;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.core.controller.SensorIngestionController;
import com.platform.core.domain.discovery.DiscoveryService;
import com.platform.core.domain.discovery.DiscoveryExecutionService;
import com.platform.core.domain.tenant.TenantService;
import com.platform.core.ingestion.SensorIngestionService;
import com.platform.core.ingestion.authority.SensorAuthorityResolver;
import com.platform.core.ingestion.authority.SensorScope;
import com.platform.core.sensorcontrol.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.security.servlet.ManagementWebSecurityAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.web.servlet.MockMvc;
import javax.security.auth.x500.X500Principal;
import java.security.cert.X509Certificate;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** HTTP/controller contract slice, not TLS/Redis durability or workbook VERIFY. */
@SpringBootTest(classes=PocEnr01LastContactWebTest.App.class)
@AutoConfigureMockMvc(addFilters=false)
class PocEnr01LastContactWebTest {
    static final UUID TENANT=UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    static final String SENSOR="synthetic-enr01";
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @MockBean SensorControlRepository sensors;
    @MockBean TenantService tenants;
    @MockBean SensorAuthorityResolver authority;
    @MockBean SensorIngestionService ingestion;
    @MockBean DiscoveryService discovery;
    @MockBean DiscoveryExecutionService execution;
    @MockBean StringRedisTemplate redis;
    X509Certificate cert;
    final Map<String,String> values=new ConcurrentHashMap<>();

    @BeforeEach @SuppressWarnings("unchecked") void fixture() {
        values.clear();cert=mock(X509Certificate.class);
        when(cert.getSubjectX500Principal()).thenReturn(new X500Principal("CN=synthetic-enr01"));
        when(authority.resolve(cert)).thenReturn(new SensorScope(SENSOR,TENANT,null,Set.of(),false));
        var old=Instant.now().minusSeconds(900);
        when(sensors.findPrincipalByTenantAndId(TENANT,SENSOR)).thenReturn(Optional.of(
                new SensorPrincipal(SENSOR,TENANT,null,SensorRole.NETWORK,SensorLifecycleStatus.ACTIVE,false,old,old)));
        ValueOperations<String,String> ops=mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenAnswer(call->values.get(call.getArgument(0)));
        when(ops.multiGet(anyCollection())).thenAnswer(call->((Collection<String>)call.getArgument(0)).stream().map(values::get).toList());
        // Explicit cache stub: models storage only, not evidence of Redis/Lua execution.
        when(redis.execute(any(RedisScript.class),anyList(),any(Object[].class))).thenAnswer(call->{
            List<String> keys=call.getArgument(1);Object[] args=(Object[])call.getRawArguments()[2];
            values.put(keys.get(0),args[0].toString());return 1L;
        });
    }

    String heartbeat() throws Exception {
        String response=mvc.perform(post("/api/v1/sensor/heartbeat")
                .requestAttr("jakarta.servlet.request.X509Certificate",new X509Certificate[]{cert})
                .contentType("application/json").content("{\"sensor_id\":\"ignored-body-claim\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.authenticated").value(true))
                .andExpect(jsonPath("$.sensor_identity").value(SENSOR)).andReturn().getResponse().getContentAsString();
        // Fixture wait for best-effort asynchronous display storage, not a TLS/Redis proof.
        long deadline=System.nanoTime()+java.util.concurrent.TimeUnit.SECONDS.toNanos(1);
        while(values.isEmpty()&&System.nanoTime()<deadline)Thread.sleep(5);
        assertFalse(values.isEmpty(),"authenticated contact did not reach the cache stub");
        return response;
    }

    @Test void authenticatedHeartbeatProducesAnActualFreshLastContactInInventory() throws Exception {
        var received=Instant.parse(mapper.readTree(heartbeat()).path("received_at").asText()).truncatedTo(ChronoUnit.MILLIS);
        var response=mvc.perform(get("/api/v1/tenants/"+TENANT+"/sensors/"+SENSOR))
                .andExpect(status().isOk()).andExpect(jsonPath("$.livenessStatus").value("ONLINE"))
                .andExpect(jsonPath("$.lastSeenAt").isString()).andReturn().getResponse().getContentAsString();
        assertEquals(received,Instant.parse(mapper.readTree(response).path("lastSeenAt").asText()));
        assertFalse(mapper.readTree(response).path("executionCapabilityVerified").asBoolean());
    }

    @Test void activeEnrollmentAloneNeverBecomesFreshContact() throws Exception {
        mvc.perform(get("/api/v1/tenants/"+TENANT+"/sensors/"+SENSOR)).andExpect(status().isOk())
                .andExpect(jsonPath("$.lastSeenAt").doesNotExist())
                .andExpect(jsonPath("$.livenessStatus").value("UNKNOWN"));
    }

    @Test void authenticatedHeartbeatLogIdentifiesTheCertificateSubject() throws Exception {
        Logger logger=(Logger)LoggerFactory.getLogger(SensorIngestionController.class);
        var appender=new ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();appender.start();logger.addAppender(appender);
        try { heartbeat();assertTrue(appender.list.stream().anyMatch(e->e.getFormattedMessage().contains("certificateSubject=CN=synthetic-enr01"))); }
        finally {logger.detachAppender(appender);appender.stop();}
    }

    @Test void absentCertificateOrRejectedAuthorityNeverRefreshesContact() throws Exception {
        mvc.perform(post("/api/v1/sensor/heartbeat")).andExpect(status().isUnauthorized());
        when(authority.resolve(cert)).thenThrow(new com.platform.core.ingestion.IngestionException(
                org.springframework.http.HttpStatus.FORBIDDEN,"ERR_FIXTURE_UNENROLLED","synthetic rejection"));
        mvc.perform(post("/api/v1/sensor/heartbeat")
                .requestAttr("jakarta.servlet.request.X509Certificate",new X509Certificate[]{cert}))
                .andExpect(status().isForbidden());
        assertTrue(values.isEmpty());
    }

    @Test void repeatedInventoryReadsCannotRefreshTheHeartbeat() throws Exception {
        heartbeat();var before=Map.copyOf(values);
        assertEquals(1,before.size());
        for(int i=0;i<3;i++)mvc.perform(get("/api/v1/tenants/"+TENANT+"/sensors/"+SENSOR)).andExpect(status().isOk());
        assertEquals(before,values);
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration(exclude={DataSourceAutoConfiguration.class,KafkaAutoConfiguration.class,SecurityAutoConfiguration.class,UserDetailsServiceAutoConfiguration.class,ManagementWebSecurityAutoConfiguration.class})
    @Import({SensorInventoryController.class,SensorIngestionController.class})
    @ComponentScan(basePackages="com.platform.core.sensorcontrol",useDefaultFilters=false,
            includeFilters=@ComponentScan.Filter(type=FilterType.REGEX,pattern="com\\.platform\\.core\\.sensorcontrol\\.SensorLivenessService"))
    static class App {}
}
