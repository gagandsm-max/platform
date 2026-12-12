# Browser session and Keycloak architecture

Campaigns CUR-AUTHENTICATED-UI-CLOSURE-09, CUR-AUTHENTICATION-EXECUTION-10 and CUR-LIVE-IDENTITY-CLOSURE-11.
This note describes committed source and selected deployment. It is not certification.

## Boundary

A conditional security chain at order 3 handles `/browser/`, `/oauth2/authorization/`, and `/login/oauth2/code/` when `platform.security.browser-session.enabled` is true. The bearer chain stays on `/api/**`. CSRF stays disabled on the bearer chain.

The browser chain uses authorization-code + PKCE (forced for the confidential client), state and nonce. Access and refresh tokens stay in `HttpSessionOAuth2AuthorizedClientRepository`. Cookie `PLATFORM_BROWSER_SESSION` is HttpOnly, Secure by default, SameSite Lax.

The monitoring gateway authorize with `AuthorizationRouteMapper` then dispatches through `RequestMappingHandlerAdapter`. `TenantController.get` is not a second authorization check.

## Keycloak (OSS-010)

Selected distribution: Keycloak **26.8.2**, image

`quay.io/keycloak/keycloak:26.8.2@sha256:7e66a96e4739239070aeaf72e4c5decf0f7f682cfc725b9f7ea2b336eaba38b3`

Isolated deployment: `compose.keycloak.yaml` + `deploy/docker/keycloak/`.
Separate PostgreSQL credentials. Synthetic realm `platform`. Audience `platform-core-api`.
Issuer for local qualification: `https://auth.platform.test:28445/realms/platform`.

Keycloak authenticates. Platform directory grants authorize.

## Not yet executed in this campaign while Codex holds the runtime lease

Live Keycloak pull/start, Chromium login, VERT-023, IdP outage recovery against a running stack.
