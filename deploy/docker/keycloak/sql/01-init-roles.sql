-- Isolated Keycloak database bootstrap.
-- This role set is separate from Core's platform_app credentials.
-- No Core schema objects are created here.

CREATE SCHEMA IF NOT EXISTS keycloak;
GRANT ALL ON SCHEMA keycloak TO keycloak_app;
