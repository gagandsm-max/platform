package com.platform.core.sensorcontrol.enrollment;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-process enrollment rate bound. Not a capacity certification.
 * The numeric default is an implementation bound for this first slice.
 */
@Component
public class SensorEnrollmentRateLimiter {

    static final int MAX_TRACKED_SOURCES = 4096;
    private static final long WINDOW_SECONDS = 60;

    private final int limitPerMinute;
    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

    public SensorEnrollmentRateLimiter(
            @Value("${platform.sensor-enrollment.rate-limit-per-minute:30}") int limitPerMinute
    ) {
        if (limitPerMinute < 1 || limitPerMinute > 600) {
            throw new IllegalArgumentException("enrollment rate limit must be 1..600");
        }
        this.limitPerMinute = limitPerMinute;
    }

    public void check(String source) {
        String key = source == null || source.isBlank() ? "unknown" : source;
        long now = Instant.now().getEpochSecond();
        Window existingWindow = windows.get(key);
        if (existingWindow == null) {
            evict(now);
        }
        Window window = windows.compute(key, (ignored, existing) -> {
            if (existing == null || now - existing.startedAt >= WINDOW_SECONDS) {
                return new Window(now);
            }
            return existing;
        });
        if (window == null) {
            throw SensorEnrollmentException.rateLimited();
        }
        if (window.count.incrementAndGet() > limitPerMinute) {
            throw SensorEnrollmentException.rateLimited();
        }
    }

    private void evict(long now) {
        if (windows.size() < MAX_TRACKED_SOURCES) {
            return;
        }
        Iterator<Map.Entry<String, Window>> iterator = windows.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, Window> entry = iterator.next();
            if (now - entry.getValue().startedAt >= WINDOW_SECONDS) {
                iterator.remove();
            }
        }
        if (windows.size() >= MAX_TRACKED_SOURCES) {
            throw SensorEnrollmentException.rateLimited();
        }
    }

    private static final class Window {
        private final long startedAt;
        private final AtomicInteger count = new AtomicInteger();

        private Window(long startedAt) {
            this.startedAt = startedAt;
        }
    }
}
