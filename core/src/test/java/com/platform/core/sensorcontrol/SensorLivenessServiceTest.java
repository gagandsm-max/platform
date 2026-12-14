package com.platform.core.sensorcontrol;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class SensorLivenessServiceTest {
    static final Instant NOW=Instant.parse("2026-12-14T00:00:00Z");
    static final UUID TENANT=UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");
    @SuppressWarnings("unchecked") ValueOperations<String,String> ops(StringRedisTemplate redis){
        ValueOperations<String,String> ops=mock(ValueOperations.class);when(redis.opsForValue()).thenReturn(ops);return ops;
    }
    SensorLivenessService service(StringRedisTemplate redis){return new SensorLivenessService(redis,Clock.fixed(NOW,ZoneOffset.UTC));}

    @Test void exactFreshBoundaryStaleAndFutureAreDistinct(){
        var redis=mock(StringRedisTemplate.class);var ops=ops(redis);
        when(ops.multiGet(anyCollection())).thenReturn(List.of(
                Long.toString(NOW.minusSeconds(60).toEpochMilli()),
                Long.toString(NOW.minusSeconds(60).minusMillis(1).toEpochMilli()),
                Long.toString(NOW.plusMillis(1).toEpochMilli())));
        var result=service(redis).assess(TENANT,List.of("fresh","stale","future"));
        assertEquals("ONLINE",result.get("fresh").livenessStatus());
        assertEquals("STALE",result.get("stale").livenessStatus());
        assertEquals(NOW.minusSeconds(60).minusMillis(1),result.get("stale").lastSeenAt());
        assertEquals(SensorLivenessService.Contact.unknown(),result.get("future"));
    }

    @Test void missingCorruptOrUnrepresentableValuesNeverBecomeOnline(){
        var redis=mock(StringRedisTemplate.class);var ops=ops(redis);
        when(ops.multiGet(anyCollection())).thenReturn(Arrays.asList(null,"not-a-time","-1","9007199254740992"));
        assertTrue(service(redis).assess(TENANT,List.of("missing","bad","negative","unsafe")).values().stream().allMatch(c->c.lastSeenAt()==null&&c.livenessStatus().equals("UNKNOWN")));
    }

    @Test void cacheFailureDoesNotInventContactOrThrowIntoHeartbeat(){
        var redis=mock(StringRedisTemplate.class);var ops=ops(redis);
        when(ops.multiGet(anyCollection())).thenThrow(new DataAccessResourceFailureException("synthetic private detail"));
        assertEquals("UNKNOWN",service(redis).assess(TENANT,List.of("sensor-1")).get("sensor-1").livenessStatus());
        when(redis.execute(any(RedisScript.class),anyList(),any(Object[].class))).thenThrow(new DataAccessResourceFailureException("synthetic private detail"));
        assertFalse(service(redis).recordAuthenticatedContact(TENANT,"sensor-1",NOW));
    }

    @Test void malformedIdentityAndFutureOrTooOldWritesAreRejectedBeforeCache(){
        var redis=mock(StringRedisTemplate.class);var service=service(redis);
        assertFalse(service.recordAuthenticatedContact(TENANT,"../invalid",NOW));
        assertFalse(service.recordAuthenticatedContact(TENANT,"sensor-1",NOW.plusMillis(1)));
        assertFalse(service.recordAuthenticatedContact(TENANT,"sensor-1",NOW.minusSeconds(181)));
        assertFalse(service.recordAuthenticatedContact(null,"sensor-1",NOW));verifyNoInteractions(redis);
    }

    @Test @SuppressWarnings("unchecked") void writesUseExactTenantSensorAndBoundedServerReceipt(){
        var redis=mock(StringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class),anyList(),any(Object[].class))).thenAnswer(call->{
            List<String> keys=call.getArgument(1);Object[] args=(Object[])call.getRawArguments()[2];
            assertEquals(List.of("platform:sensor-contact:v1:"+TENANT+":sensor-1"),keys);
            assertEquals(Long.toString(NOW.toEpochMilli()),args[0]);assertEquals("180000",args[1]);return 1L;
        });
        assertTrue(service(redis).recordAuthenticatedContact(TENANT,"sensor-1",NOW));
    }

    @Test void boundedBatchAndTenantNamespaceNeverFallBackToEnrollmentTime(){
        var redis=mock(StringRedisTemplate.class);var ops=ops(redis);var service=service(redis);
        when(ops.multiGet(anyCollection())).thenAnswer(call->{
            Collection<String> keys=call.getArgument(0);assertTrue(keys.stream().allMatch(k->k.startsWith("platform:sensor-contact:v1:"+TENANT+":")));
            return Arrays.asList((String)null);
        });
        assertEquals(SensorLivenessService.Contact.unknown(),service.assess(TENANT,List.of("sensor-1")).get("sensor-1"));
        assertThrows(IllegalArgumentException.class,()->service.assess(TENANT,Collections.nCopies(201,"sensor-1")));
    }

    @Test @SuppressWarnings("unchecked") void slowCacheDoesNotBlockControlAndTheWriteQueueIsBounded() throws Exception {
        var redis=mock(StringRedisTemplate.class);var entered=new CountDownLatch(1);var release=new CountDownLatch(1);
        when(redis.execute(any(RedisScript.class),anyList(),any(Object[].class))).thenAnswer(call->{entered.countDown();release.await(5,TimeUnit.SECONDS);return 1L;});
        var service=service(redis);
        try{
            assertTrue(service.enqueueAuthenticatedContact(TENANT,"sensor-1",NOW));
            assertTrue(entered.await(1,TimeUnit.SECONDS)); // enqueue already returned while cache is blocked
            for(int i=0;i<16;i++)assertTrue(service.enqueueAuthenticatedContact(TENANT,"queued-"+i,NOW));
            assertFalse(service.enqueueAuthenticatedContact(TENANT,"overflow",NOW));
        }finally{release.countDown();service.close();}
    }
}
