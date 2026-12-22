package com.platform.core.security.http;

import com.platform.core.logging.CoreSupportabilityEventCodes;
import com.platform.core.logging.SupportabilityMdc;
import com.platform.core.security.authorization.AuthorizationDecision;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.io.IOException;
import java.util.Optional;
import java.util.UUID;

/**
 * Authorizes an allowlisted monitoring read with the existing route mapper, then dispatches
 * that Core controller in-process. The browser request never reaches the controller without a grant.
 * Controller DomainExceptions are resolved through {@link HandlerExceptionResolver} so
 * {@code ApiExceptionHandler} mappings (including DATABASE_UNAVAILABLE → 503) apply on this path.
 * Already-committed responses are never rewritten; failures are logged with structured event codes.
 */
final class BrowserApiGatewayFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(BrowserApiGatewayFilter.class);

    private final BrowserAccessTokenAuthenticator authenticator;
    private final AuthorizationRouteMapper routeMapper;
    private final SecurityErrorResponseWriter errorWriter;
    private final SecurityAuditEmitter auditEmitter;
    private final RequestMappingHandlerMapping handlerMapping;
    private final RequestMappingHandlerAdapter handlerAdapter;
    private final HandlerExceptionResolver exceptionResolver;

    BrowserApiGatewayFilter(
            BrowserAccessTokenAuthenticator authenticator,
            AuthorizationRouteMapper routeMapper,
            SecurityErrorResponseWriter errorWriter,
            SecurityAuditEmitter auditEmitter,
            RequestMappingHandlerMapping handlerMapping,
            RequestMappingHandlerAdapter handlerAdapter,
            HandlerExceptionResolver exceptionResolver
    ) {
        this.authenticator = authenticator;
        this.routeMapper = routeMapper;
        this.errorWriter = errorWriter;
        this.auditEmitter = auditEmitter;
        this.handlerMapping = handlerMapping;
        this.handlerAdapter = handlerAdapter;
        this.exceptionResolver = exceptionResolver;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri == null || !uri.startsWith("/browser/api/");
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String target = BrowserApiPaths.target(request.getMethod(), request.getRequestURI(), request.getQueryString());
        if (target == null) {
            errorWriter.writeNotFound(response);
            return;
        }
        PlatformAuthenticationToken token = authenticator.authenticate(request, response);
        if (token == null) {
            authenticator.reject(request, response);
            return;
        }
        String path = target.contains("?") ? target.substring(0, target.indexOf('?')) : target;
        Optional<AuthorizationDecision> decision = routeMapper.evaluate(
                token.principalContext(), request.getMethod(), path);
        UUID actorId = token.resolvedIdentity().platformSubject().subjectId();
        UUID tenantId = tenantId(path);
        if (decision.isEmpty() || !decision.get().allowed()) {
            if (decision.isPresent() && decision.get().denyReason() == AuthorizationDecision.DenyReason.NOT_AUTHENTICATED) {
                authenticator.reject(request, response);
                return;
            }
            String reason = decision.isEmpty() || decision.get().denyReason() == null
                    ? "PERMISSION_DENIED"
                    : decision.get().denyReason().name();
            auditEmitter.authorizationDeny(actorId, tenantId, reason);
            errorWriter.writeNotFound(response);
            return;
        }
        auditEmitter.authorizationAllow(actorId, tenantId, "AUTHORIZATION_ALLOW");
        dispatch(request, response, path);
    }

    private void dispatch(HttpServletRequest request, HttpServletResponse response, String path)
            throws ServletException, IOException {
        HttpServletRequest wrapped = new HttpServletRequestWrapper(request) {
            @Override
            public String getRequestURI() {
                return path;
            }

            @Override
            public String getServletPath() {
                return path;
            }

            @Override
            public String getPathInfo() {
                return null;
            }
        };
        HandlerExecutionChain chain;
        try {
            chain = handlerMapping.getHandler(wrapped);
        } catch (Exception ex) {
            handleDispatchFailure(wrapped, response, null, ex);
            return;
        }
        if (chain == null || chain.getHandler() == null) {
            errorWriter.writeNotFound(response);
            return;
        }
        Object handler = chain.getHandler();
        try {
            handlerAdapter.handle(wrapped, response, handler);
        } catch (Exception ex) {
            handleDispatchFailure(wrapped, response, handler, ex);
        }
    }

    /**
     * Resolves application/handler-lookup failures without rewriting an already committed response.
     */
    private void handleDispatchFailure(
            HttpServletRequest wrapped,
            HttpServletResponse response,
            Object handler,
            Exception ex
    ) throws ServletException {
        Exception resolved = unwrap(ex);
        if (response.isCommitted()) {
            logBoundaryFailure("Browser gateway failure after response committed", resolved);
            return;
        }
        ModelAndView mv = exceptionResolver.resolveException(wrapped, response, handler, resolved);
        if (mv == null && !response.isCommitted()) {
            logBoundaryFailure("Browser gateway unresolved failure", resolved);
            throw new ServletException("Browser monitoring dispatch failed", ex);
        }
    }

    private static void logBoundaryFailure(String message, Exception resolved) {
        final String failureClass = resolved.getClass().getSimpleName();
        SupportabilityMdc.withEventCode(CoreSupportabilityEventCodes.UNHANDLED_API_FAILURE, () ->
                log.error("{} failureClass={}", message, failureClass)
        );
    }

    /**
     * HandlerAdapter may wrap controller DomainExceptions; advice must see the domain cause.
     */
    static Exception unwrap(Exception ex) {
        Throwable current = ex;
        while (current.getCause() instanceof Exception cause
                && cause != current
                && (current instanceof ServletException
                || current.getClass().getName().contains("NestedServletException"))) {
            current = cause;
        }
        return current instanceof Exception exception ? exception : ex;
    }

    private static UUID tenantId(String path) {
        String marker = "/api/v1/tenants/";
        int index = path.indexOf(marker);
        if (index < 0) {
            return null;
        }
        String rest = path.substring(index + marker.length());
        int slash = rest.indexOf('/');
        String candidate = slash < 0 ? rest : rest.substring(0, slash);
        try {
            return UUID.fromString(candidate);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
