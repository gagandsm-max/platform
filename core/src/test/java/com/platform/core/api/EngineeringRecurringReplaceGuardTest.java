package com.platform.core.api;

import com.platform.core.api.error.ApiExceptionHandler;
import com.platform.core.domain.recurring.SensorRecurringAssignmentService;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.*;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.web.method.HandlerMethod;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import java.net.URI;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.*;

/** MVC component controls, not a running Core or a lab admission. */
class EngineeringRecurringReplaceGuardTest {
    static final UUID TENANT=UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    static final String PATH="/api/v1/tenants/"+TENANT+"/sensors/sensor-1/recurring-assignments";
    static final String BODY="{\"expectedGeneration\":0,\"assignments\":[]}";
    AnnotationConfigWebApplicationContext context; MockMvc mvc;
    SensorRecurringAssignmentService service; NamedParameterJdbcTemplate database;
    boolean engineeringBuild(){
        try {return com.platform.core.domain.licensing.EffectiveGrantVerifier.class.getField("TYPE").get(null).toString().contains("engineering");}
        catch(ReflectiveOperationException e){throw new AssertionError(e);}
    }
    @TestConfiguration @EnableWebMvc @ComponentScan(basePackages="com.platform.core.engineering")
    static class Config {
        @Bean SensorRecurringAssignmentService recurring(){return mock(SensorRecurringAssignmentService.class);}
        @Bean RecurringScheduleController controller(SensorRecurringAssignmentService service){return new RecurringScheduleController(service);}
        @Bean ApiExceptionHandler errors(){return new ApiExceptionHandler();}
        @Bean OtherController other(){return new OtherController();}
    }
    @TestComponent @RestController static class OtherController {@PutMapping("/unrelated") String replace(){return "unchanged";}}
    @BeforeEach void setup(){
        context=new AnnotationConfigWebApplicationContext();context.setServletContext(new MockServletContext());context.register(Config.class);context.refresh();
        service=context.getBean(SensorRecurringAssignmentService.class);database=mock(NamedParameterJdbcTemplate.class);
        when(service.replaceAssignments(any(),anyString(),anyLong(),anyList())).thenAnswer(call->{database.update("fixture mutation",Map.of());return view(1);});
        when(service.getAssignments(TENANT,"sensor-1")).thenReturn(view(0));mvc=webAppContextSetup(context).build();
    }
    static SensorRecurringAssignmentService.AssignmentView view(long generation){return new SensorRecurringAssignmentService.AssignmentView(List.of(),generation,"a".repeat(64),0,null,null);}
    @AfterEach void close(){context.close();}
    @Test void unguardedControllerPositiveControlActuallyMutatesServiceAndDatabase() throws Exception {
        standaloneSetup(new RecurringScheduleController(service)).setControllerAdvice(new ApiExceptionHandler()).build()
            .perform(put(PATH).contentType("application/json").content(BODY)).andExpect(status().isOk());
        verify(service).replaceAssignments(TENANT,"sensor-1",0L,List.of());verify(database).update("fixture mutation",Map.of());
    }
    @Test void directReplacementIsDeniedOnlyInEngineering() throws Exception {assertReplacement(PATH);}
    void assertReplacement(String uri) throws Exception {
        var result=mvc.perform(put(URI.create(uri)).contentType("application/json").content(BODY)).andExpect(r->{
            var handler=assertInstanceOf(HandlerMethod.class,r.getHandler());
            assertEquals(RecurringScheduleController.class,handler.getBeanType());assertEquals("replace",handler.getMethod().getName());
        });
        if(engineeringBuild()){
            result.andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("SCOPE_NOT_AUTHORIZED"));
            verifyNoInteractions(service,database);
        }else{
            result.andExpect(status().isOk()).andExpect(jsonPath("$.desiredGeneration").value(1));
            verify(service).replaceAssignments(TENANT,"sensor-1",0L,List.of());verify(database).update("fixture mutation",Map.of());
        }
    }
    @Test void matrixAndPercentEncodingResolveToTheProtectedHandler() throws Exception {
        assertReplacement(PATH.replace("recurring-assignments","recurring-%61ssignments;fixture=1"));
    }
    @Test void resolvedAliasesCannotEvadeTheHandlerGuard() throws Exception {
        // Register aliases to the SAME production method: no claim that the default router accepts these spellings.
        var mapping=context.getBean(RequestMappingHandlerMapping.class);
        var method=Arrays.stream(RecurringScheduleController.class.getDeclaredMethods()).filter(m->m.getName().equals("replace")).findFirst().orElseThrow();
        String[] aliases={PATH+"/",PATH.replace("recurring-assignments","RECURRING-ASSIGNMENTS"),PATH.replace("/recurring-assignments","//recurring-assignments")};
        for(String alias:aliases){
            mapping.registerMapping(RequestMappingInfo.paths(alias.replace(TENANT.toString(),"{tenantId}").replace("sensor-1","{sensorId}")).methods(RequestMethod.PUT).options(mapping.getBuilderConfiguration()).build(),context.getBean(RecurringScheduleController.class),method);
            assertReplacement(alias);clearInvocations(service,database);
        }
    }
    @Test void overrideHeaderCannotChangeAResolvedPutHandler() throws Exception {
        var result=mvc.perform(put(PATH).header("X-HTTP-Method-Override","GET").contentType("application/json").content(BODY));
        result.andExpect(status().is(engineeringBuild()?403:200));
        if(engineeringBuild())verifyNoInteractions(service,database);else verify(service).replaceAssignments(TENANT,"sensor-1",0L,List.of());
    }
    @Test void evenAMethodOverrideResolvedToReplacementCannotEvadeTheGuard() throws Exception {
        var mapping=context.getBean(RequestMappingHandlerMapping.class);
        var method=Arrays.stream(RecurringScheduleController.class.getDeclaredMethods()).filter(m->m.getName().equals("replace")).findFirst().orElseThrow();
        mapping.registerMapping(RequestMappingInfo.paths("/override/{tenantId}/{sensorId}").methods(RequestMethod.POST).options(mapping.getBuilderConfiguration()).build(),context.getBean(RecurringScheduleController.class),method);
        mvc.perform(post("/override/"+TENANT+"/sensor-1").header("X-HTTP-Method-Override","PUT").contentType("application/json").content(BODY))
            .andExpect(status().is(engineeringBuild()?403:200));
        if(engineeringBuild())verifyNoInteractions(service,database);else verify(service).replaceAssignments(TENANT,"sensor-1",0L,List.of());
    }
    @Test void denialClassExistsOnlyInTheEngineeringBuild(){
        assertEquals(engineeringBuild(),getClass().getResource("/com/platform/core/engineering/EngineeringRecurringReplaceGuard.class")!=null);
    }
    @Test void getAndUnrelatedReplaceRemainUnchanged() throws Exception {
        mvc.perform(get(PATH)).andExpect(status().isOk()).andExpect(jsonPath("$.desiredGeneration").value(0));
        mvc.perform(put("/unrelated")).andExpect(status().isOk()).andExpect(content().string("unchanged"));
        verify(service).getAssignments(TENANT,"sensor-1");verifyNoMoreInteractions(service);verifyNoInteractions(database);
    }
    @Test void releaseValidationErrorRemainsUnchanged() throws Exception {
        mvc.perform(put(PATH).contentType("application/json").content("{}"))
            .andExpect(status().is(engineeringBuild()?403:400)).andExpect(jsonPath("$.code").value(engineeringBuild()?"SCOPE_NOT_AUTHORIZED":"VALIDATION_FAILED"));
        verifyNoInteractions(service,database);
    }
}
