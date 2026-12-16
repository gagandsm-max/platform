package com.platform.core.sensorcontrol;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/** Reconstructable transport-contact display only; never admission or device health. */
@Service
public class SensorLivenessService {
    private static final Logger log=LoggerFactory.getLogger(SensorLivenessService.class);
    private static final Duration FRESH=Duration.ofSeconds(60);
    private static final Duration RETENTION=Duration.ofSeconds(180);
    private static final long MAX_SAFE_MILLIS=9_007_199_254_740_991L;
    private static final DefaultRedisScript<Long> ADVANCE=new DefaultRedisScript<>("""
            local previous=tonumber(redis.call('GET',KEYS[1]))
            local incoming=tonumber(ARGV[1])
            if previous and previous>=incoming then return 0 end
            redis.call('PSETEX',KEYS[1],ARGV[2],ARGV[1])
            return 1
            """,Long.class);
    public record Contact(Instant lastSeenAt,String livenessStatus) {
        public static Contact unknown(){return new Contact(null,"UNKNOWN");}
    }
    private final StringRedisTemplate redis;
    private final Clock clock;
    private final ThreadPoolExecutor writer=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16),task->{Thread t=new Thread(task,"sensor-contact-writer");t.setDaemon(true);return t;},
            new ThreadPoolExecutor.AbortPolicy());

    @Autowired public SensorLivenessService(StringRedisTemplate redis,ObjectProvider<Clock> clocks){
        this(redis,clocks.getIfAvailable(Clock::systemUTC));
    }
    public SensorLivenessService(StringRedisTemplate redis,Clock clock){
        this.redis=Objects.requireNonNull(redis);this.clock=Objects.requireNonNull(clock);
    }

    /** Optional display I/O must not delay authenticated control or polling work. */
    public boolean enqueueAuthenticatedContact(UUID tenant,String sensor,Instant receivedAt){
        if(!valid(tenant,sensor)||receivedAt==null)return false;
        String correlation=MDC.get("correlation_id");
        try{
            writer.execute(()->{
                try{
                    if(correlation!=null)MDC.put("correlation_id",correlation);
                    recordAuthenticatedContact(tenant,sensor,receivedAt);
                }finally{MDC.remove("correlation_id");}
            });return true;
        }catch(RejectedExecutionException full){
            log.warn("eventCode=SENSOR_LIVENESS_OBSERVATION_DROPPED");return false;
        }
    }

    @PreDestroy public void close(){
        writer.shutdownNow();
        try{writer.awaitTermination(1,TimeUnit.SECONDS);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
    }

    /** Caller must first resolve current enrolled mTLS authority; never pass body claims. */
    public boolean recordAuthenticatedContact(UUID tenant,String sensor,Instant receivedAt){
        if(!valid(tenant,sensor)||receivedAt==null)return false;
        Instant now=clock.instant();
        if(receivedAt.isAfter(now)||receivedAt.isBefore(now.minus(RETENTION)))return false;
        final long millis;
        try{millis=receivedAt.toEpochMilli();}catch(ArithmeticException badTime){return false;}
        if(millis<0||millis>MAX_SAFE_MILLIS)return false;
        try{
            // Atomic maximum: an older delayed request cannot overwrite a newer contact.
            return Long.valueOf(1).equals(redis.execute(ADVANCE,List.of(key(tenant,sensor)),
                    Long.toString(millis),Long.toString(RETENTION.toMillis())));
        }catch(DataAccessException unavailable){
            log.warn("eventCode=SENSOR_LIVENESS_STORE_UNAVAILABLE operation=write");return false;
        }
    }

    public Map<String,Contact> assess(UUID tenant,Collection<String> sensorIds){
        if(sensorIds==null||sensorIds.isEmpty())return Map.of();
        if(sensorIds.size()>200)throw new IllegalArgumentException("Sensor contact batch exceeds200");
        Map<String,Contact> result=new LinkedHashMap<>();List<String> selected=new ArrayList<>();
        for(String sensor:sensorIds){
            if(sensor==null)continue;
            result.put(sensor,Contact.unknown());if(valid(tenant,sensor))selected.add(sensor);
        }
        if(selected.isEmpty())return Map.copyOf(result);
        try{
            List<String> values=redis.opsForValue().multiGet(selected.stream().map(s->key(tenant,s)).toList());
            if(values==null||values.size()!=selected.size())return Map.copyOf(result);
            Instant now=clock.instant();
            for(int i=0;i<selected.size();i++)result.put(selected.get(i),parse(values.get(i),now));
        }catch(DataAccessException unavailable){
            log.warn("eventCode=SENSOR_LIVENESS_STORE_UNAVAILABLE operation=read");
        }
        return Map.copyOf(result);
    }

    private static Contact parse(String raw,Instant now){
        if(raw==null||!raw.matches("[0-9]{1,16}"))return Contact.unknown();
        try{
            long millis=Long.parseLong(raw);
            if(millis>MAX_SAFE_MILLIS)return Contact.unknown();
            Instant seen=Instant.ofEpochMilli(millis);
            if(seen.isAfter(now))return Contact.unknown();
            return new Contact(seen,Duration.between(seen,now).compareTo(FRESH)<=0?"ONLINE":"STALE");
        }catch(RuntimeException badValue){return Contact.unknown();}
    }
    private static boolean valid(UUID tenant,String sensor){
        return tenant!=null&&sensor!=null&&sensor.matches("[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}");
    }
    private static String key(UUID tenant,String sensor){return "platform:sensor-contact:v1:"+tenant+":"+sensor;}
}
