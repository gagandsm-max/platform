package com.platform.core.security.http;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.boot.web.servlet.ServletContextInitializer;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProviderBuilder;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.ClientRegistrations;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.DefaultOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.web.HttpSessionOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.http.HttpStatus;
import org.springframework.security.web.authentication.logout.HttpStatusReturningLogoutSuccessHandler;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;
import org.springframework.security.web.access.intercept.AuthorizationFilter;

/**
 * Same-origin browser session. Bearer {@code /api/**} remains on its own stateless chain.
 * Access and refresh tokens stay in the server session; the browser receives only the session
 * cookie and a non-authorizing CSRF cookie.
 */
@Configuration
@EnableConfigurationProperties(BrowserSessionProperties.class)
@ConditionalOnProperty(prefix = "platform.security.browser-session", name = "enabled", havingValue = "true")
public class BrowserSessionConfiguration {

    @Bean
    @ConditionalOnProperty(prefix = "platform.security.browser-session", name = "discovery", havingValue = "true", matchIfMissing = true)
    ClientRegistrationRepository browserClientRegistrationRepository(
            BrowserSessionProperties properties,
            OidcResourceServerProperties oidc
    ) {
        properties.validate(oidc);
        ClientRegistration.Builder builder;
        if (oidc.hasInternalBase()) {
            // P2-A': browser authz stays on public issuer; Core token/JWKS/userinfo use compose DNS.
            String issuer = trimSlash(oidc.getIssuerUri());
            String internal = trimSlash(oidc.getInternalBaseUri());
            String jwk = oidc.hasInternalJwks()
                    ? oidc.getJwkSetUri()
                    : internal + "/protocol/openid-connect/certs";
            builder = ClientRegistration.withRegistrationId(BrowserOidcClients.REGISTRATION_ID)
                    .clientId(properties.getClientId())
                    .clientSecret(properties.getClientSecret())
                    .authorizationUri(issuer + "/protocol/openid-connect/auth")
                    .tokenUri(internal + "/protocol/openid-connect/token")
                    .userInfoUri(internal + "/protocol/openid-connect/userinfo")
                    .jwkSetUri(jwk)
                    .issuerUri(issuer);
        } else {
            builder = ClientRegistrations.fromIssuerLocation(oidc.getIssuerUri())
                    .registrationId(BrowserOidcClients.REGISTRATION_ID)
                    .clientId(properties.getClientId())
                    .clientSecret(properties.getClientSecret());
        }
        return new InMemoryClientRegistrationRepository(BrowserOidcClients.configure(builder).build());
    }

    private static String trimSlash(String uri) {
        if (uri == null || uri.isBlank()) {
            return "";
        }
        return uri.endsWith("/") ? uri.substring(0, uri.length() - 1) : uri;
    }

    @Bean
    OAuth2AuthorizedClientRepository browserAuthorizedClientRepository() {
        return new HttpSessionOAuth2AuthorizedClientRepository();
    }

    @Bean
    OAuth2AuthorizedClientManager browserAuthorizedClientManager(
            ClientRegistrationRepository registrations,
            OAuth2AuthorizedClientRepository authorizedClients
    ) {
        DefaultOAuth2AuthorizedClientManager manager = new DefaultOAuth2AuthorizedClientManager(
                registrations, authorizedClients);
        manager.setAuthorizedClientProvider(OAuth2AuthorizedClientProviderBuilder.builder()
                .authorizationCode()
                .refreshToken()
                .build());
        return manager;
    }

    @Bean
    BrowserAccessTokenAuthenticator browserAccessTokenAuthenticator(
            OAuth2AuthorizedClientManager authorizedClientManager,
            JwtDecoder jwtDecoder,
            PlatformJwtAuthenticationConverter authenticationConverter,
            SecurityErrorResponseWriter errorWriter
    ) {
        return new BrowserAccessTokenAuthenticator(
                authorizedClientManager, jwtDecoder, authenticationConverter, errorWriter);
    }

    @Bean
    BrowserApiGatewayFilter browserApiGatewayFilter(
            BrowserAccessTokenAuthenticator authenticator,
            AuthorizationRouteMapper routeMapper,
            SecurityErrorResponseWriter errorWriter,
            SecurityAuditEmitter auditEmitter,
            @Qualifier("requestMappingHandlerMapping")
            org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping handlerMapping,
            org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter handlerAdapter,
            @Qualifier("handlerExceptionResolver")
            org.springframework.web.servlet.HandlerExceptionResolver exceptionResolver
    ) {
        return new BrowserApiGatewayFilter(
                authenticator,
                routeMapper,
                errorWriter,
                auditEmitter,
                handlerMapping,
                handlerAdapter,
                exceptionResolver);
    }

    @Bean
    FilterRegistrationBean<BrowserApiGatewayFilter> disableBrowserGatewayRegistration(
            BrowserApiGatewayFilter filter
    ) {
        FilterRegistrationBean<BrowserApiGatewayFilter> registration = new FilterRegistrationBean<>(filter);
        registration.setEnabled(false);
        return registration;
    }

    @Bean
    ServletContextInitializer browserSessionCookies(BrowserSessionProperties properties) {
        return servletContext -> {
            var cookie = servletContext.getSessionCookieConfig();
            cookie.setName("PLATFORM_BROWSER_SESSION");
            cookie.setHttpOnly(true);
            cookie.setSecure(properties.isCookieSecure());
            cookie.setPath("/");
            cookie.setAttribute("SameSite", "Lax");
            servletContext.setSessionTimeout(properties.getSessionTimeoutMinutes());
        };
    }

    @Bean
    @Order(3)
    SecurityFilterChain browserSessionSecurityFilterChain(
            HttpSecurity http,
            ClientRegistrationRepository registrations,
            OAuth2AuthorizedClientRepository authorizedClients,
            JwtDecoder jwtDecoder,
            PlatformJwtAuthenticationConverter authenticationConverter,
            BrowserAccessTokenAuthenticator authenticator,
            BrowserApiGatewayFilter gateway,
            BrowserSessionProperties properties,
            SecurityErrorResponseWriter errorWriter,
            SecurityAuditEmitter auditEmitter
    ) throws Exception {
        CookieCsrfTokenRepository csrf = CookieCsrfTokenRepository.withHttpOnlyFalse();
        csrf.setCookiePath("/");
        // Non-deferred handler so SPA logout receives an XSRF-TOKEN cookie on session reads.
        org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler csrfRequestHandler =
                new org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler();
        http.securityMatcher(BrowserSessionConfiguration::browserRequest)
                .csrf(csrfSpec -> csrfSpec
                        .csrfTokenRepository(csrf)
                        .csrfTokenRequestHandler(csrfRequestHandler))
                .cors(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
                .anonymous(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/browser/login", "/oauth2/authorization/**", "/login/oauth2/code/**").permitAll()
                        .requestMatchers(HttpMethod.GET, "/browser/session").permitAll()
                        .anyRequest().authenticated())
                .oauth2Login(oauth -> oauth
                        .clientRegistrationRepository(registrations)
                        .authorizedClientRepository(authorizedClients)
                        .authorizationEndpoint(endpoint -> endpoint.authorizationRequestResolver(
                                BrowserOidcClients.authorizationRequestResolver(registrations)))
                        .successHandler(new BrowserSessionLoginSuccessHandler(
                                authorizedClients,
                                jwtDecoder,
                                authenticationConverter,
                                authenticator,
                                auditEmitter,
                                properties.getPostLoginPath()))
                        .failureHandler((request, response, exception) -> {
                            auditEmitter.authenticationFailure("AUTH_REQUIRED");
                            authenticator.reject(request, response);
                        }))
                .logout(logout -> logout
                        .logoutRequestMatcher(new AntPathRequestMatcher("/browser/logout", "POST"))
                        .invalidateHttpSession(true)
                        .clearAuthentication(true)
                        .deleteCookies("PLATFORM_BROWSER_SESSION")
                        .logoutSuccessHandler(new HttpStatusReturningLogoutSuccessHandler(HttpStatus.NO_CONTENT)))
                .exceptionHandling(ex -> ex.authenticationEntryPoint(
                        (request, response, authException) ->
                                errorWriter.writeUnauthorized(request, response, "AUTH_REQUIRED")))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .addFilterAfter(gateway, AuthorizationFilter.class);
        return http.build();
    }

    private static boolean browserRequest(HttpServletRequest request) {
        if (request.getDispatcherType() != DispatcherType.REQUEST) {
            return false;
        }
        String uri = request.getRequestURI();
        return uri != null && (uri.startsWith("/browser/")
                || uri.startsWith("/oauth2/authorization/")
                || uri.startsWith("/login/oauth2/code/"));
    }
}
