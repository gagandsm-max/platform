package com.platform.core.security.http;

/** Method-specific operational workflow surface shared by bearer authorization and browser routing. */
final class OperationalApiPaths {
    private static final String ID="[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";
    private static final String VERSION="[1-9][0-9]{0,9}";
    private static final String ROOT="/api/v1/tenants/"+ID;
    private OperationalApiPaths() {}
    static boolean matches(String method,String path) {
        if(path==null || !path.startsWith("/api/v1/tenants/")) return false;
        String expression=switch(method) {
            case "GET" -> "(?:/operational-intelligence/(?:status|value-summary)|/alerts(?:/"+ID+"(?:/events)?)?|/alert-policies(?:/"+ID+"(?:/versions(?:/"+VERSION+")?)?)?|/maintenance-windows|/suppression-rules|/incidents(?:/"+ID+"(?:/(?:events|rca|flight-recorder))?)?|/rca/"+ID+"/revisions(?:/"+VERSION+")?|/query/topology:graph|/services(?:/"+ID+"(?:/impact)?)?|/report-definitions(?:/"+ID+")?|/report-obligations|/report-runs(?:/"+ID+"(?:/artifact)?)?)";
            case "POST" -> "(?:/operational-intelligence:run|/report-runs/"+ID+"/artifact:revoke|/alerts/"+ID+":(?:acknowledge|assign|note|resolve|close|mute)|/alerts:bulk-action|/alert-policies|/alert-policies:evaluate|/alert-policies/"+ID+"(?::(?:advance|evaluate)|/versions(?:/"+VERSION+":validate)?)|/maintenance-windows(?::preview|/"+ID+":(?:cancel|end-early))?|/suppression-rules(?:/"+ID+":(?:enable|disable))?|/incidents(?::correlate|/"+ID+"(?::(?:acknowledge|assign|priority|note|link-alert|unlink-alert|resolve|close|merge|split|reopen)|/rca:evaluate|/flight-recorder:pin))?|/rca/"+ID+"(?::rerun|/revisions/"+VERSION+":feedback)|/topology/edges(?:/"+ID+":deactivate)?|/services|/report-definitions|/report-obligations(?:/"+ID+":(?:pause|resume|cancel))?|/report-runs(?:/"+ID+":cancel)?)";
            case "PATCH" -> "/(?:maintenance-windows|report-definitions|report-obligations)/"+ID;
            case "DELETE" -> "/alerts/"+ID+"/mute";
            default -> null;
        };
        return expression!=null && path.matches(ROOT+expression);
    }
    static boolean family(String remainder) {
        return remainder.startsWith("/operational-intelligence") || remainder.matches("/(?:alerts|alert-policies|maintenance-windows|suppression-rules|incidents|rca|topology|services|report-definitions|report-obligations|report-runs)(?:[/:].*)?") || remainder.startsWith("/query/topology");
    }
}
