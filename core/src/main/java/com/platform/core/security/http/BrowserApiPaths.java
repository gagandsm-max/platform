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
            "^/api/v1/tenants/" + UUID + "/entities(?:/" + UUID + "(?:/(?:metric-observations|typed-evidence))?)?$");
    private static final java.util.regex.Pattern HEALTH_QUERY = java.util.regex.Pattern.compile(
            "^/api/v1/tenants/" + UUID + "/query/health:(?:summary|grid)$");
    private static final java.util.regex.Pattern ALERTS = java.util.regex.Pattern.compile(
            "^/api/v1/tenants/" + UUID + "/alerts(?:/" + UUID + ")?$");

    private static final java.util.regex.Pattern DISCOVERY = java.util.regex.Pattern.compile(
            "^/api/v1/tenants/" + UUID + "/discovery(?:/requests)?(?:/" + UUID + "(?:/(?:candidates|evidence))?)?$");
    private static final java.util.regex.Pattern ONBOARDING = java.util.regex.Pattern.compile(
            "^/api/v1/tenants/" + UUID + "/onboarding/candidates(?:/" + UUID + ")?$");
    private static final java.util.regex.Pattern RECURRING = java.util.regex.Pattern.compile(
            "^/api/v1/tenants/" + UUID + "/sensors/[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}/recurring-assignments$");

    private static final java.util.regex.Pattern CREDENTIAL = java.util.regex.Pattern.compile(
            "^/api/v1/tenants/" + UUID + "/credential-profiles(?:/" + UUID + ")?$");

    private BrowserApiPaths() {
    }

    /**
     * @return the Core path to forward, including a safe query string, or null when the request is not allowlisted
     */
    public static String target(String method, String requestUri, String query) {
        if (requestUri == null || !safeQuery(query)) {
            return null;
        }
        if (requestUri.contains("%") || requestUri.contains("\\") || requestUri.contains("//") || requestUri.contains("..")) {
            return null;
        }
        if (!requestUri.startsWith("/browser/")) {
            return null;
        }
        String path = requestUri.substring("/browser".length());
        if (!coreRead(method, path, query) && !coreWrite(method, path, query)) {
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
        if(path.matches("^/api/v1/tenants/"+UUID+"/(?:operations|onboarding/bulk-decisions)/"+UUID+"$"))
            return query==null||query.isEmpty();
        return ME.matcher(path).matches()
                || TENANT.matcher(path).matches()
                || ENTITY.matcher(path).matches()
                || path.matches("^/api/v1/tenants/"+UUID+"/entities/"+UUID+"/management-endpoints(?:/primary)?$")
                || HEALTH_QUERY.matcher(path).matches()
                || ALERTS.matcher(path).matches()
                || DISCOVERY.matcher(path).matches()
                || ONBOARDING.matcher(path).matches()
                || path.matches("^/api/v1/tenants/"+UUID+"/agents(?:/[a-zA-Z0-9][a-zA-Z0-9._-]{0,127})?$")
                || path.matches("^/api/v1/tenants/"+UUID+"/sensors(?:/[a-zA-Z0-9][a-zA-Z0-9._-]{0,127})?$")
                || path.matches("^/api/v1/tenants/"+UUID+"/sensors/[a-zA-Z0-9][a-zA-Z0-9._-]{0,127}/recurring-assignments/execution-admission$")
                || RECURRING.matcher(path).matches()
                || path.matches("^/api/v1/tenants/"+UUID+"/sites(?:/"+UUID+")?$")
                || CREDENTIAL.matcher(path).matches()
                || path.matches("^/api/v1/tenants/"+UUID+"/licence$")
                || path.matches("^/api/v1/tenants/"+UUID+"/monitoring-profiles/"+UUID+"/versions/[1-9][0-9]{0,9}$")
                || OperationalApiPaths.matches(method,path);
    }

    // Browser mutations still pass the browser session's CSRF filter and the
    // same tenant permission mapper as direct bearer requests.
    public static boolean coreWrite(String method, String path, String query) {
        if (path == null || query != null && !query.isEmpty()) return false;
        if (path.contains("%") || path.contains("\\") || path.contains("//") || path.contains("..")) return false;
        if (OperationalApiPaths.matches(method,path)) return true;
        if ("POST".equals(method) && path.matches("^/api/v1/tenants/"+UUID+"/licence(?::reconcile)?$")) return true;
        if ("PUT".equals(method) && path.matches("^/api/v1/tenants/"+UUID+"/monitoring-profiles/"+UUID+"/versions/[1-9][0-9]{0,9}$")) return true;
        String root = "^/api/v1/tenants/" + UUID;
        return "POST".equals(method) && (path.matches(root + "/discovery/requests$")
                || path.matches(root + "/discovery/"+UUID+"/cancel$")
                || path.matches(root + "/onboarding/candidates/" + UUID + ":(?:decide|activate)$")
                || path.matches(root + "/onboarding/candidates:bulk-decide$")
                || path.matches(root + "/(?:operations|onboarding/bulk-decisions)/"+UUID+":cancel$")
                || path.matches(root + "/credential-profiles$")
                || path.matches(root + "/credential-profiles/" + UUID + ":(?:rotate|revoke)$"))
                || "PUT".equals(method) && RECURRING.matcher(path).matches();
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
