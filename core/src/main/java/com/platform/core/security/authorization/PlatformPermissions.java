package com.platform.core.security.authorization;

/**
 * Small Day-03 foundation for resources already authoritative in Day-02, plus mandatory
 * credential USE / EDIT / REVEAL boundaries (Mother Reference). Not a role catalog.
 */
public final class PlatformPermissions {
    public static final Permission TENANT_READ = Permission.of("tenant.read");
    public static final Permission TENANT_CREATE = Permission.of("tenant.create");
    public static final Permission TENANT_UPDATE = Permission.of("tenant.update");

    public static final Permission SITE_READ = Permission.of("site.read");
    public static final Permission SITE_CREATE = Permission.of("site.create");
    public static final Permission SITE_UPDATE = Permission.of("site.update");

    public static final Permission GROUP_READ = Permission.of("group.read");
    public static final Permission GROUP_CREATE = Permission.of("group.create");
    public static final Permission GROUP_UPDATE = Permission.of("group.update");

    public static final Permission TAG_READ = Permission.of("tag.read");
    public static final Permission TAG_CREATE = Permission.of("tag.create");

    public static final Permission ENTITY_READ = Permission.of("entity.read");
    public static final Permission ENTITY_CREATE = Permission.of("entity.create");
    public static final Permission ENTITY_UPDATE = Permission.of("entity.update");

    public static final Permission ENTITY_IDENTIFIER_READ = Permission.of("entity.identifier.read");
    public static final Permission ENTITY_IDENTIFIER_CREATE = Permission.of("entity.identifier.create");
    public static final Permission ENTITY_IDENTIFIER_REMOVE = Permission.of("entity.identifier.remove");

    public static final Permission ENTITY_GROUP_READ = Permission.of("entity.group.read");
    public static final Permission ENTITY_GROUP_ASSIGN = Permission.of("entity.group.assign");
    public static final Permission ENTITY_GROUP_REMOVE = Permission.of("entity.group.remove");

    public static final Permission ENTITY_TAG_READ = Permission.of("entity.tag.read");
    public static final Permission ENTITY_TAG_ASSIGN = Permission.of("entity.tag.assign");
    public static final Permission ENTITY_TAG_REMOVE = Permission.of("entity.tag.remove");

    public static final Permission CREDENTIAL_USE = Permission.of("credential.use");
    public static final Permission CREDENTIAL_EDIT = Permission.of("credential.edit");
    public static final Permission CREDENTIAL_REVEAL = Permission.of("credential.reveal");

    public static final Permission CAPABILITY_PACK_READ = Permission.of("capability_pack.read");
    public static final Permission CAPABILITY_PACK_MANAGE = Permission.of("capability_pack.manage");

    /** DAF-HLT shared query reads (Platform_17 OP-DAF-HLT-SUMMARY / OP-DAF-HLT-GRID). */
    public static final Permission HEALTH_READ = Permission.of("health.read");

    /** Platform_17 OP-ALERT-LIST/GET (journey 119.4). */
    public static final Permission ALERTS_READ = Permission.of("alerts.read");
    public static final Permission ALERTS_ACK = Permission.of("alerts.ack");
    public static final Permission ALERTS_ASSIGN = Permission.of("alerts.assign");
    public static final Permission ALERTS_NOTE = Permission.of("alerts.note");
    public static final Permission ALERTS_CLOSE = Permission.of("alerts.close");
    public static final Permission ALERTS_MUTE = Permission.of("alerts.mute");

    public static final Permission POLICY_READ = Permission.of("policy.read");
    public static final Permission POLICY_MANAGE = Permission.of("policy.manage");
    public static final Permission MAINTENANCE_MANAGE = Permission.of("maintenance.manage");

    public static final Permission INCIDENTS_READ = Permission.of("incidents.read");
    public static final Permission INCIDENTS_MANAGE = Permission.of("incidents.manage");
    public static final Permission INCIDENTS_REOPEN = Permission.of("incidents.reopen");

    public static final Permission RCA_VIEW = Permission.of("rca.view");
    public static final Permission RCA_FEEDBACK = Permission.of("rca.feedback");

    public static final Permission TOPOLOGY_READ = Permission.of("topology.read");

    public static final Permission REPORTS_MANAGE = Permission.of("reports.manage");
    public static final Permission REPORTS_RUN = Permission.of("reports.run");
    public static final Permission REPORTS_DOWNLOAD = Permission.of("reports.download");

    public static final Permission DISCOVERY_RUN = Permission.of("discovery.run");
    public static final Permission ONBOARDING_REVIEW = Permission.of("onboarding.review");
    public static final Permission EXCLUSION_REOPEN = Permission.of("onboarding.exclusion.reopen");
    public static final Permission MONITORING_SCHEDULE_READ = Permission.of("monitoring.schedule.read");

    public static final Permission AGENT_READ = Permission.of("agent.read");
    public static final Permission MONITORING_SCHEDULE_ASSIGN = Permission.of("monitoring.schedule.assign");

    public static final Permission LICENCE_READ=Permission.of("licence.read");
    public static final Permission LICENCE_MANAGE=Permission.of("licence.manage");
    public static final Permission PROFILE_READ=Permission.of("profile.read");
    public static final Permission PROFILE_MANAGE=Permission.of("profile.manage");
    public static final Permission PROFILE_ASSIGN=Permission.of("profile.assign");

    private PlatformPermissions() {
    }
}
