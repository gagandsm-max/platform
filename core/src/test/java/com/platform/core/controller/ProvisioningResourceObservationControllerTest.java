package com.platform.core.controller;

import com.platform.core.domain.DomainException;
import com.platform.core.domain.provisioningprofile.ProvisioningResourceBudgetService;
import com.platform.core.domain.provisioningprofile.QualifiedWorkloadModelService.SchedulerObservation;
import com.platform.core.ingestion.IngestionException;
import com.platform.core.ingestion.authority.*;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import java.math.BigDecimal;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Direct controller unit boundaries; no claim of TLS handshake or database qualification. */
class ProvisioningResourceObservationControllerTest {
    final SensorAuthorityResolver resolver=mock(SensorAuthorityResolver.class);
    final ProvisioningResourceBudgetService budgets=mock(ProvisioningResourceBudgetService.class);
    final ProvisioningResourceObservationController controller=new ProvisioningResourceObservationController(resolver,budgets);
    final X509Certificate certificate=mock(X509Certificate.class);
    final ResolvedSensorAuthority authority=new ResolvedSensorAuthority(new SensorScope("actual-sensor",UUID.randomUUID(),null,Set.of(),false),UUID.randomUUID(),"a".repeat(64));
    final Instant observed=Instant.parse("2026-12-08T00:00:00Z"),until=observed.plusSeconds(60);
    MockHttpServletRequest authenticated(){var request=new MockHttpServletRequest();request.setAttribute("jakarta.servlet.request.X509Certificate",new X509Certificate[]{certificate});doReturn(authority).when(resolver).resolveAuthority(certificate);return request;}
    ProvisioningResourceObservationController.Observation storage(){return new ProvisioningResourceObservationController.Observation("SENSOR_STORAGE","actual-volume",100L,50L,null,null,observed,until);}
    ProvisioningResourceObservationController.Observation capacity(){return new ProvisioningResourceObservationController.Observation("SENSOR_CAPACITY",null,null,null,"measured-model",null,observed,until,2L,"recurring-checksum",3L,"control-checksum",new SchedulerObservation("RUNNING",1,0,1,1,2,10));}
    @Test void missingWrongTypeAndEmptyCertificateChainReturn401BeforeProviders(){
        var requests=new ArrayList<MockHttpServletRequest>();requests.add(new MockHttpServletRequest());
        var wrong=new MockHttpServletRequest();wrong.setAttribute("jakarta.servlet.request.X509Certificate","asserted-certificate");requests.add(wrong);
        var empty=new MockHttpServletRequest();empty.setAttribute("jakarta.servlet.request.X509Certificate",new X509Certificate[]{});requests.add(empty);
        for(var request:requests){var result=controller.record(storage(),request);assertEquals(401,result.getStatusCode().value());assertEquals(Map.of("code","ERR_AUTH_CLIENT_CERT_REQUIRED"),result.getBody());assertEquals("no-store",result.getHeaders().getCacheControl());}
        verifyNoInteractions(resolver,budgets);
    }
    @Test void storageUsesOnlyResolvedAuthorityAndReturnsNonCacheable204(){var request=authenticated();request.addHeader("X-Tenant-Id",UUID.randomUUID().toString());request.addHeader("X-Sensor-Id","forged-sensor");var result=controller.record(storage(),request);assertEquals(204,result.getStatusCode().value());assertNull(result.getBody());assertEquals("no-store",result.getHeaders().getCacheControl());verify(resolver).resolveAuthority(certificate);verify(budgets).recordSensorStorage(same(authority),eq("actual-volume"),eq(100L),eq(50L),eq(observed),eq(until));verifyNoMoreInteractions(budgets);}
    @Test void capacityCannotSupplyTenantSensorOrCapacityEnvelope(){
        var result=controller.record(capacity(),authenticated());assertEquals(204,result.getStatusCode().value());assertEquals("no-store",result.getHeaders().getCacheControl());
        verify(budgets).recordMeasuredSensorCapacity(same(authority),eq("measured-model"),eq(2L),eq("recurring-checksum"),eq(3L),eq("control-checksum"),eq(capacity().scheduler()),eq(observed),eq(until));
        var componentNames=Arrays.stream(ProvisioningResourceObservationController.Observation.class.getRecordComponents()).map(java.lang.reflect.RecordComponent::getName).toList();
        assertFalse(componentNames.contains("tenantId"));assertFalse(componentNames.contains("sensorId"));assertFalse(componentNames.contains("capacity"));
    }
    @Test void executionObservationRejectsSelfSelectedEnvelopeOrMissingUsage(){
        var input=capacity();
        var invalid=List.of(
            new ProvisioningResourceObservationController.Observation(input.kind(),"foreign-envelope",null,null,input.modelVersion(),input.usedUnits(),observed,until),
            new ProvisioningResourceObservationController.Observation(input.kind(),null,100L,null,input.modelVersion(),input.usedUnits(),observed,until),
            new ProvisioningResourceObservationController.Observation(input.kind(),null,null,1L,input.modelVersion(),input.usedUnits(),observed,until),
            new ProvisioningResourceObservationController.Observation(input.kind(),null,null,null,input.modelVersion(),null,observed,until));
        for(var item:invalid)assertEquals("VALIDATION_FAILED",assertThrows(DomainException.class,()->controller.record(item,authenticated())).getCode());verifyNoInteractions(budgets);
    }
    @Test void malformedStorageCannotMixExecutionFieldsOrOmitByteMeasurements(){
        var invalid=List.of(
            new ProvisioningResourceObservationController.Observation("SENSOR_STORAGE","volume",null,1L,null,null,observed,until),
            new ProvisioningResourceObservationController.Observation("SENSOR_STORAGE","volume",100L,null,null,null,observed,until),
            new ProvisioningResourceObservationController.Observation("SENSOR_STORAGE","volume",100L,1L,"model",null,observed,until),
            new ProvisioningResourceObservationController.Observation("SENSOR_STORAGE","volume",100L,1L,null,BigDecimal.ONE,observed,until));
        for(var item:invalid)assertEquals("VALIDATION_FAILED",assertThrows(DomainException.class,()->controller.record(item,authenticated())).getCode());verifyNoInteractions(budgets);
    }
    @Test void legacySelfDeclaredExecutionUnitsAreRefused(){
        var legacy=new ProvisioningResourceObservationController.Observation("SENSOR_CAPACITY",null,null,null,"measured-model",BigDecimal.ONE,observed,until);
        assertEquals("VALIDATION_FAILED",assertThrows(DomainException.class,()->controller.record(legacy,authenticated())).getCode());
        verifyNoInteractions(budgets);
    }
    @Test void storageCannotSmuggleExecutionFences(){
        var mixed=new ProvisioningResourceObservationController.Observation("SENSOR_STORAGE","volume",100L,1L,null,null,observed,until,0L,"",1L,"checksum",capacity().scheduler());
        assertEquals("VALIDATION_FAILED",assertThrows(DomainException.class,()->controller.record(mixed,authenticated())).getCode());
        verifyNoInteractions(budgets);
    }
    @Test void unknownAndMissingKindAreDenied(){for(String kind:Arrays.asList("CORE_STORAGE","sensor_storage","UNRECOGNIZED",null)){var input=new ProvisioningResourceObservationController.Observation(kind,"volume",100L,1L,null,null,observed,until);assertEquals("VALIDATION_FAILED",assertThrows(DomainException.class,()->controller.record(input,authenticated())).getCode());}verifyNoInteractions(budgets);}
    @Test void nullObservationIsValidationFailureWithoutCallingResolver(){assertEquals("VALIDATION_FAILED",assertThrows(DomainException.class,()->controller.record(null,authenticated())).getCode());verifyNoInteractions(resolver,budgets);}
    @Test void resolverRefusalPreservesActualStatusAndStableCode(){for(var status:List.of(HttpStatus.UNAUTHORIZED,HttpStatus.FORBIDDEN,HttpStatus.SERVICE_UNAVAILABLE)){var request=authenticated();when(resolver.resolveAuthority(certificate)).thenThrow(new IngestionException(status,"ERR_AUTH_SENSOR_REVOKED","refused"));var result=controller.record(storage(),request);assertEquals(status,result.getStatusCode());assertEquals(Map.of("code","ERR_AUTH_SENSOR_REVOKED"),result.getBody());assertEquals("no-store",result.getHeaders().getCacheControl());}verifyNoInteractions(budgets);}
    @Test void authoritativeBudgetFailureIsNeverReturnedAsSuccessfulObservation(){var request=authenticated();var failure=new DomainException("CAPACITY_MEASUREMENT_INVALID","contradictory actual measurement");doThrow(failure).when(budgets).recordSensorStorage(any(),anyString(),anyLong(),anyLong(),any(),any());assertSame(failure,assertThrows(DomainException.class,()->controller.record(storage(),request)));}
}
