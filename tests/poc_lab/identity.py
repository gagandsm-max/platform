"""Private synthetic OIDC configuration; no containers, database or login started."""
import copy
import json
import os
from pathlib import Path
import re
import secrets
import uuid

from guard import OWNER, RUN, PROJECT
from prepare import private_write

ISSUER = "https://localhost:38445/realms/platform"
TENANT = "018f0e0a-0000-7000-8000-000000000001"
PROVIDER = "platform-keycloak-synthetic"
# Explicit existing permissions only, with normal tenant/resource enforcement.
OPERATOR = {
    "tenant.read", "site.read", "site.create", "site.update", "group.read", "group.create", "group.update",
    "tag.read", "tag.create", "entity.read", "entity.create", "entity.update",
    "entity.identifier.read", "entity.identifier.create", "entity.identifier.remove",
    "entity.group.read", "entity.group.assign", "entity.group.remove",
    "entity.tag.read", "entity.tag.assign", "entity.tag.remove", "credential.use", "credential.edit",
    "capability_pack.read", "capability_pack.manage", "health.read", "alerts.read", "alerts.ack",
    "alerts.assign", "alerts.note", "alerts.close", "alerts.mute", "policy.read", "policy.manage",
    "maintenance.manage", "incidents.read", "incidents.manage", "incidents.reopen", "rca.view", "rca.feedback",
    "topology.read", "reports.manage", "reports.run", "reports.download", "discovery.run", "onboarding.review",
    "onboarding.exclusion.reopen", "monitoring.schedule.read", "agent.read", "monitoring.schedule.assign",
    "profile.read", "profile.manage", "profile.assign",
}
VIEWER = {p for p in OPERATOR if p.endswith(".read")} | {"rca.view"}


def bindings(repo):
    directory = repo / "core/src/main/java/com/platform/core/security/authorization"
    permissions = dict(re.findall(r'(\w+)\s*=\s*Permission.of\("([a-z_.]+)"\)',
                                   (directory / "PlatformPermissions.java").read_text()))
    mapping = re.findall(r'Map.entry\(PlatformPermissions.(\w+), ResourceType.(\w+)\)',
                         (directory / "PermissionResourceBindings.java").read_text())
    result = {permissions[key]: resource for key, resource in mapping}
    if not OPERATOR <= result.keys():
        raise ValueError("lab permissions do not match the candidate's normal permission catalog")
    return result


def directory_sql(repo):
    permission_types = bindings(repo)
    statements = ["BEGIN;", "-- Lab-only identity/tenant setup after Core migrations; no inventory, telemetry or commercial admission writes."]
    statements.append("INSERT INTO platform.tenant (tenant_id,name,mode,status,timezone,created_at,updated_at) VALUES "
                      f"('{TENANT}','Synthetic POC lab','SINGLE','ACTIVE','UTC',now(),now()) ON CONFLICT (tenant_id) DO NOTHING;")
    statements.append("INSERT INTO platform.identity_provider_instance (provider_instance_id,provider_type,issuer_uri,audience,status) "
                      f"VALUES ('{PROVIDER}','OIDC','{ISSUER}','platform-core-api','ACTIVE') ON CONFLICT (provider_instance_id) DO NOTHING;")
    for index, role in enumerate(("operator", "denied", "viewer"), 1):
        subject = f"018f0e11-0000-7000-8000-0000000000{0xa9+index:02x}"
        external = f"a1000000-0000-4000-8000-{index:012d}"
        statements.append(f"INSERT INTO platform.platform_subject (subject_id,status) VALUES ('{subject}','ACTIVE') ON CONFLICT (subject_id) DO NOTHING;")
        statements.append("INSERT INTO platform.identity_mapping (provider_type,provider_instance_id,external_subject,subject_id,disabled) "
                          f"VALUES ('OIDC','{PROVIDER}','{external}','{subject}',false) ON CONFLICT (provider_type,provider_instance_id,external_subject) DO NOTHING;")
        if role == "denied":
            continue
        statements.append("INSERT INTO platform.subject_tenant_scope (subject_id,tenant_id,status) "
                          f"VALUES ('{subject}','{TENANT}','ACTIVE') ON CONFLICT (subject_id,tenant_id) DO NOTHING;")
        for permission in sorted(OPERATOR if role == "operator" else VIEWER):
            grant = uuid.uuid5(uuid.NAMESPACE_URL, "poc-lab:" + subject + ":" + permission)
            statements.append("INSERT INTO platform.permission_grant (grant_id,subject_id,tenant_id,permission,resource_type,scope_kind) "
                              f"VALUES ('{grant}','{subject}','{TENANT}','{permission}','{permission_types[permission]}','TENANT_WIDE') "
                              "ON CONFLICT (grant_id) DO NOTHING;")
    return "\n".join(statements + ["COMMIT;", ""])


def prepare_identity(config, run, root, repo, values):
    private = root / "identity"
    private.mkdir(mode=0o700)
    realm = json.loads((repo / "deploy/docker/keycloak/import/platform-realm.json").read_text())
    passwords = {role: secrets.token_hex(24) for role in ("operator", "viewer", "denied")}
    operator = next(u for u in realm["users"] if u["username"] == "synthetic-operator")
    viewer = copy.deepcopy(operator)
    viewer.update(username="synthetic-viewer", id="a1000000-0000-4000-8000-000000000003", realmRoles=[])
    realm["users"].append(viewer)
    for user in realm["users"]:
        role = user["username"].removeprefix("synthetic-")
        if role not in passwords:
            raise ValueError("unexpected synthetic realm user")
        user["credentials"] = [{"type": "password", "value": passwords[role], "temporary": False}]
        user.pop("email", None)
        user["emailVerified"] = False
    for client in realm["clients"]:
        if client["clientId"] != "platform-ui":
            raise ValueError("unexpected synthetic realm client")
        client["secret"] = values["PLATFORM_BROWSER_OIDC_CLIENT_SECRET"]
        client["directAccessGrantsEnabled"] = False
        client["redirectUris"] = ["https://localhost:33000/login/oauth2/code/platform"]
        client["webOrigins"] = ["https://localhost:33000"]
    private_write(private / "platform-realm.json", json.dumps(realm, indent=2) + "\n")
    # Non-root Keycloak needs this synthetic import readable. Parent stays 0700;
    # only this one file is mounted, never the login/password or database files.
    (private / "platform-realm.json").chmod(0o644)
    private_write(private / "logins.json", json.dumps({"issuer": ISSUER, "tenant_id": TENANT,
                  "users": {"synthetic-" + k: v for k, v in passwords.items()}}, indent=2))
    nginx = (repo / "deploy/docker/keycloak/nginx.conf").read_text().replace("auth.platform.test", "localhost").replace("28445", "38445")
    private_write(private / "nginx.conf", nginx)
    # Do not retain OAuth authorization codes in the UI access log.
    ui_nginx = (repo / "ui/nginx.conf").read_text().replace('"$request"', '"$request_method $uri $server_protocol"')
    private_write(private / "ui-nginx.conf", ui_nginx)
    config["services"]["ui"]["volumes"].append({"type": "bind", "source": str(private / "ui-nginx.conf"),
                                               "target": "/etc/nginx/nginx.conf", "read_only": True})
    private_write(private / "directory.sql", directory_sql(repo))
    private_write(private / "pgpass", "postgres:5432:platform:platform_app:" + values["POSTGRES_PASSWORD"] + "\n")
    services = config["services"]
    for name in ("keycloak", "keycloak-postgres", "keycloak-proxy"):
        services[name]["profiles"] = ["dev"]
    services["keycloak"]["command"] = [item.replace("auth.platform.test", "localhost").replace("28445", "38445")
                                           for item in services["keycloak"]["command"]]
    for mount in services["keycloak"]["volumes"]:
        if mount["target"] == "/opt/keycloak/data/import":
            mount.update(source=str(private / "platform-realm.json"), target="/opt/keycloak/data/import/platform-realm.json")
    for mount in services["keycloak-proxy"]["volumes"]:
        if mount["target"] == "/etc/nginx/nginx.conf":
            mount["source"] = str(private / "nginx.conf")
    services["keycloak-proxy"].setdefault("depends_on", {})["pki-permissions"] = {"condition": "service_completed_successfully"}
    core = services["core"]
    core["environment"]["JAVA_TOOL_OPTIONS"] = ""  # JVM prints this variable; never put passwords here.
    core["entrypoint"] = ["java", "@/certs/java.opts", "-XX:+UseContainerSupport", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/platform-core.jar"]
    core["volumes"].append({"type": "bind", "source": str(root / "certs/readers/core/java.opts"), "target": "/certs/java.opts", "read_only": True})
    prefix = PROJECT + "-" + run + "-"
    services["identity-seed"] = {
        "image": services["postgres"]["image"], "container_name": prefix + "identity-seed", "profiles": ["dev"],
        "labels": {OWNER: PROJECT, RUN: run}, "user": f"{os.getuid()}:{os.getgid()}", "read_only": True,
        "cap_drop": ["ALL"], "security_opt": ["no-new-privileges:true"],
        "environment": {"PGPASSFILE": "/run/poc/pgpass"},
        "command": ["psql", "-X", "-h", "postgres", "-U", "platform_app", "-d", "platform", "-v", "ON_ERROR_STOP=1", "-f", "/run/poc/directory.sql"],
        "volumes": [{"type": "bind", "source": str(private / name), "target": "/run/poc/" + name, "read_only": True}
                    for name in ("pgpass", "directory.sql")],
        "depends_on": {"core": {"condition": "service_healthy"}}, "networks": {"platform_net": {}},
        "cpus": 0.1, "mem_limit": "64m", "pids_limit": 32,
        "logging": {"driver": "json-file", "options": {"max-size": "1m", "max-file": "2"}},
    }
    return config
