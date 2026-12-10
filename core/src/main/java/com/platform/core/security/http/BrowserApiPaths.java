package com.platform.core.security.http;

/**
 * Exact browser monitoring reads. This is not a general proxy.
 */
public final class BrowserApiPaths {

    private static final String UUID =
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";
    private static final java.util.regex.Pattern ME = java.util.regex.Pattern.compile("^/api/v1/me$");
    private static final java.util.regex.Pattern TENANT = java.util.regex.Pattern.compile(
            "^/api/v1/tenants(?:/" + UUID + ")?$");
    private static final java.util.regex.Pattern ENTITY = java.util.regex.Pattern.compile(
            "^/api/v1/tenants/" + UUID + "/entities(?:/" + UUID + "(?:/metric-observations)?)?$");
    private static final java.util.regex.Pattern HEALTH_QUERY = java.util.regex.Pattern.compile(
            "^/api/v1/tenants/" + UUID + "/query/health:(?:summary|grid)$");
    private static final java.util.regex.Pattern ALERTS = java.util.regex.Pattern.compile(
            "^/api/v1/tenants/" + UUID + "/alerts(?:/" + UUID + ")?$");

    private BrowserApiPaths() {
    }

    /**
     * @return the Core path to forward, including a safe query string, or null when the request is not allowlisted
     */
    public static String target(String method, String requestUri, String query) {
        if (!"GET".equals(method) || requestUri == null || !safeQuery(query)) {
            return null;
        }
        if (requestUri.contains("%") || requestUri.contains("\\") || requestUri.contains("//") || requestUri.contains("..")) {
            return null;
        }
        if (!requestUri.startsWith("/browser/")) {
            return null;
        }
        String path = requestUri.substring("/browser".length());
        if (!coreRead(method, path, query)) {
            return null;
        }
        if (query == null || query.isEmpty()) {
            return path;
        }
        return path + "?" + query;
    }

    /**
     * Allowlisted Core monitoring read after the browser prefix has been removed.
     * Used to keep an already authorized server forward out of the bearer and default-deny chains.
     */
    public static boolean coreRead(String method, String path, String query) {
        if (!"GET".equals(method) || path == null || !safeQuery(query)) {
            return false;
        }
        if (path.contains("%") || path.contains("\\") || path.contains("//") || path.contains("..")) {
            return false;
        }
        return ME.matcher(path).matches()
                || TENANT.matcher(path).matches()
                || ENTITY.matcher(path).matches()
                || HEALTH_QUERY.matcher(path).matches()
                || ALERTS.matcher(path).matches();
    }

    private static boolean safeQuery(String query) {
        if (query == null || query.isEmpty()) {
            return true;
        }
        if (query.length() > 2048) {
            return false;
        }
        for (int index = 0; index < query.length(); index++) {
            char character = query.charAt(index);
            if (character <= 0x20 || character == 0x7f || character == '\\' || character == '<' || character == '>'
                    || character == '"' || character == '\'') {
                return false;
            }
        }
        return true;
    }
}
