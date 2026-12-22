package com.platform.core.security.http;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.platform.core.domain.DomainException;
import com.platform.core.logging.CoreSupportabilityEventCodes;
import com.platform.core.logging.SupportabilityMdcKeys;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.lang.reflect.InvocationTargetException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * GW-DEF-001 / GW-DEF-002: already-committed responses must not be rewritten and must not
 * silently swallow the failure without structured diagnostics.
 */
class BrowserApiGatewayFilterCommittedResponseTest {

    private static final UUID TENANT = UUID.fromString("018f0e0a-0000-7000-8000-0000000000a1");

    private RequestMappingHandlerMapping handlerMapping;
    private RequestMappingHandlerAdapter handlerAdapter;
    private HandlerExceptionResolver exceptionResolver;
    private BrowserApiGatewayFilter filter;
    private Logger logger;
    private ListAppender<ILoggingEvent> appender;
    private Level previousLevel;

    @BeforeEach
    void setUp() {
        handlerMapping = mock(RequestMappingHandlerMapping.class);
        handlerAdapter = mock(RequestMappingHandlerAdapter.class);
        exceptionResolver = mock(HandlerExceptionResolver.class);
        filter = new BrowserApiGatewayFilter(
                mock(BrowserAccessTokenAuthenticator.class),
                mock(AuthorizationRouteMapper.class),
                mock(SecurityErrorResponseWriter.class),
                mock(SecurityAuditEmitter.class),
                handlerMapping,
                handlerAdapter,
                exceptionResolver);

        logger = (Logger) LoggerFactory.getLogger(BrowserApiGatewayFilter.class);
        appender = new ListAppender<>();
        appender.start();
        previousLevel = logger.getLevel();
        logger.setLevel(Level.ERROR);
        logger.addAppender(appender);
        MDC.clear();
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
        logger.setLevel(previousLevel);
        appender.stop();
        MDC.clear();
    }

    @Test
    void committedResponseSkipsExceptionResolverAndEmitsStructuredFailure() throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        Object handler = new Object();
        when(response.isCommitted()).thenReturn(true);
        when(handlerMapping.getHandler(any())).thenReturn(new HandlerExecutionChain(handler));
        DomainException domain = new DomainException(
                "DATABASE_UNAVAILABLE", "Telemetry store temporarily unavailable");
        when(handlerAdapter.handle(any(), eq(response), eq(handler)))
                .thenThrow(new ServletException("Browser monitoring dispatch failed", domain));

        invokeDispatch(request, response);

        verify(exceptionResolver, never()).resolveException(any(), any(), any(), any());
        assertEquals(1, appender.list.size());
        ILoggingEvent event = appender.list.get(0);
        assertEquals(
                CoreSupportabilityEventCodes.UNHANDLED_API_FAILURE,
                event.getMDCPropertyMap().get(SupportabilityMdcKeys.EVENT_CODE));
        String message = event.getFormattedMessage();
        assertTrue(message.contains("failureClass=DomainException"), message);
        assertTrue(message.toLowerCase().contains("committed"), message);
        assertFalse(message.contains("Telemetry store temporarily unavailable"), message);
    }

    @Test
    void handlerLookupFailureUsesSameCommittedGuard() throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        when(response.isCommitted()).thenReturn(true);
        when(handlerMapping.getHandler(any())).thenThrow(new IllegalStateException("mapping-boom"));

        invokeDispatch(request, response);

        verify(exceptionResolver, never()).resolveException(any(), any(), any(), any());
        assertEquals(1, appender.list.size());
        assertEquals(
                CoreSupportabilityEventCodes.UNHANDLED_API_FAILURE,
                appender.list.get(0).getMDCPropertyMap().get(SupportabilityMdcKeys.EVENT_CODE));
    }

    @Test
    void uncommittedUnresolvedFailureLogsAndRethrows() throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse response = mock(HttpServletResponse.class);
        Object handler = new Object();
        when(response.isCommitted()).thenReturn(false);
        when(handlerMapping.getHandler(any())).thenReturn(new HandlerExecutionChain(handler));
        RuntimeException boom = new RuntimeException("synthetic-unresolved");
        when(handlerAdapter.handle(any(), eq(response), eq(handler))).thenThrow(boom);
        when(exceptionResolver.resolveException(any(), eq(response), eq(handler), eq(boom))).thenReturn(null);

        ServletException thrown = assertThrows(ServletException.class, () -> invokeDispatch(request, response));
        assertInstanceOf(RuntimeException.class, thrown.getCause());
        assertEquals(1, appender.list.size());
        assertEquals(
                CoreSupportabilityEventCodes.UNHANDLED_API_FAILURE,
                appender.list.get(0).getMDCPropertyMap().get(SupportabilityMdcKeys.EVENT_CODE));
    }

    private void invokeDispatch(HttpServletRequest request, HttpServletResponse response) throws Exception {
        try {
            ReflectionTestUtils.invokeMethod(
                    filter, "dispatch", request, response, "/api/v1/tenants/" + TENANT);
        } catch (RuntimeException ex) {
            if (ex.getCause() instanceof InvocationTargetException ite
                    && ite.getCause() instanceof ServletException servletException) {
                throw servletException;
            }
            if (ex.getCause() instanceof ServletException servletException) {
                throw servletException;
            }
            throw ex;
        }
    }
}
