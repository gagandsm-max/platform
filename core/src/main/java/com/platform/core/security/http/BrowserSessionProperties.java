package com.platform.core.security.http;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Browser OIDC session boundary. Disabled unless a deployment explicitly configures it.
 * The client secret is an environment reference and is never given a source default.
 */
@ConfigurationProperties(prefix = "platform.security.browser-session")
public class BrowserSessionProperties {

    private boolean enabled = false;
    private String clientId = "";
    private String clientSecret = "";
    private String postLoginPath = "/";
    private boolean cookieSecure = true;
    private int sessionTimeoutMinutes = 30;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getClientId() {
        return clientId;
    }

    public void setClientId(String clientId) {
        this.clientId = clientId == null ? "" : clientId.trim();
    }

    public String getClientSecret() {
        return clientSecret;
    }

    public void setClientSecret(String clientSecret) {
        this.clientSecret = clientSecret == null ? "" : clientSecret;
    }

    public String getPostLoginPath() {
        return postLoginPath;
    }

    public void setPostLoginPath(String postLoginPath) {
        this.postLoginPath = postLoginPath == null ? "/" : postLoginPath.trim();
    }

    public boolean isCookieSecure() {
        return cookieSecure;
    }

    public void setCookieSecure(boolean cookieSecure) {
        this.cookieSecure = cookieSecure;
    }

    public int getSessionTimeoutMinutes() {
        return sessionTimeoutMinutes;
    }

    public void setSessionTimeoutMinutes(int sessionTimeoutMinutes) {
        this.sessionTimeoutMinutes = sessionTimeoutMinutes;
    }

    public void validate(OidcResourceServerProperties oidc) {
        if (!enabled) {
            return;
        }
        if (oidc == null || !oidc.isConfigured()) {
            throw new IllegalStateException("Browser session requires the existing OIDC issuer and audience");
        }
        if (clientId.isBlank()) {
            throw new IllegalStateException("Browser session client id is not configured");
        }
        if (clientSecret.isBlank()) {
            throw new IllegalStateException("Browser session client secret is not configured");
        }
        if (sessionTimeoutMinutes < 1 || sessionTimeoutMinutes > 480) {
            throw new IllegalStateException("Browser session timeout must be from 1 to 480 minutes");
        }
    }
}
