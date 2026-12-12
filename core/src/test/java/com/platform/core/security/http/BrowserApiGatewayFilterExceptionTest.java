package com.platform.core.security.http;

import com.platform.core.domain.DomainException;
import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * CUR18-DEF-001: browser gateway must unwrap DomainException so ApiExceptionHandler can map
 * DATABASE_UNAVAILABLE → HTTP 503 instead of leaking an empty 403/FORBIDDEN to the UI.
 */
class BrowserApiGatewayFilterExceptionTest {

    @Test
    void unwrapExposesDomainExceptionFromServletException() {
        DomainException domain = new DomainException(
                "DATABASE_UNAVAILABLE", "Telemetry store temporarily unavailable");
        ServletException wrapped = new ServletException("Browser monitoring dispatch failed", domain);
        Exception unwrapped = BrowserApiGatewayFilter.unwrap(wrapped);
        assertSame(domain, unwrapped);
        assertEquals("DATABASE_UNAVAILABLE", ((DomainException) unwrapped).getCode());
    }

    @Test
    void unwrapPreservesBareDomainException() {
        DomainException domain = new DomainException("DATABASE_UNAVAILABLE", "down");
        assertSame(domain, BrowserApiGatewayFilter.unwrap(domain));
    }

    @Test
    void unwrapStopsOnNonServletWrapper() {
        RuntimeException root = new RuntimeException("root");
        IllegalStateException wrapped = new IllegalStateException("outer", root);
        Exception unwrapped = BrowserApiGatewayFilter.unwrap(wrapped);
        assertTrue(unwrapped instanceof IllegalStateException);
        assertEquals("outer", unwrapped.getMessage());
    }
}
