package com.platform.core.domain.alert;

import java.io.IOException;
import java.net.Socket;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Enforces an overall wall-clock deadline across socket connect, TLS handshake,
 * writes, and reads by closing tracked sockets from a timer when time runs out.
 */
final class DeliveryDeadline implements AutoCloseable {

    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "alert-notify-deadline");
        thread.setDaemon(true);
        return thread;
    });

    private final long deadlineNanos;
    private final String failureCode;
    private final AtomicReference<Socket> rawSocket = new AtomicReference<>();
    private final AtomicReference<Socket> tlsSocket = new AtomicReference<>();
    private final AtomicBoolean timedOut = new AtomicBoolean();
    private final ScheduledFuture<?> watchdog;

    DeliveryDeadline(Duration timeout, String failureCode) {
        long nanos = Math.max(1L, timeout.toNanos());
        this.deadlineNanos = System.nanoTime() + nanos;
        this.failureCode = failureCode;
        this.watchdog = TIMER.schedule(this::expire, nanos, TimeUnit.NANOSECONDS);
    }

    Socket trackRaw(Socket socket) {
        if (socket != null) {
            rawSocket.set(socket);
            if (timedOut.get()) {
                rawSocket.compareAndSet(socket, null);
                closeQuietly(socket);
                throw new NotifyDeliveryException(failureCode);
            }
        }
        return socket;
    }

    Socket trackTls(Socket socket) {
        if (socket != null) {
            tlsSocket.set(socket);
            if (timedOut.get()) {
                tlsSocket.compareAndSet(socket, null);
                closeQuietly(socket);
                throw new NotifyDeliveryException(failureCode);
            }
        }
        return socket;
    }

    int remainingMillis() {
        if (timedOut.get()) {
            throw new NotifyDeliveryException(failureCode);
        }
        long remainingNs = deadlineNanos - System.nanoTime();
        if (remainingNs <= 0L) {
            expire();
            throw new NotifyDeliveryException(failureCode);
        }
        long millis = (remainingNs + 999_999L) / 1_000_000L;
        return (int) Math.min(Integer.MAX_VALUE, Math.max(1L, millis));
    }

    boolean isExpired() {
        return timedOut.get() || System.nanoTime() >= deadlineNanos;
    }

    private void expire() {
        timedOut.set(true);
        // Close raw TCP socket first so TLS shutdown does not block on close_notify.
        closeQuietly(rawSocket.getAndSet(null));
        closeQuietly(tlsSocket.getAndSet(null));
    }

    @Override
    public void close() {
        watchdog.cancel(false);
        closeQuietly(tlsSocket.getAndSet(null));
        closeQuietly(rawSocket.getAndSet(null));
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // Delivery outcome is handled by the caller.
            }
        }
    }
}
