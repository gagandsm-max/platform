"""Real fixed read-only collectors under #467's already admitted lease.

No entry point, extra session, lock, mutation, credential output or parent receipt.
Raw effective env/config/log values stay in memory until contained predicates
return allowlisted counts. Every receipt is over sanitized collector output.
"""
import hashlib
import json
import math
from pathlib import Path
import subprocess
import time
from clients import Blocked, require_session, private_file
from host_controller import assert_in_container, observe, REPO
from guard import OWNER, RUN

CASES = {"POC-DEP-01", "POC-SEC-01", "POC-SEC-05", "POC-SEC-06"}
FORMATS = {"environment":"{{json .Config.Env}}", "ports":"{{json .NetworkSettings.Ports}}"}


def attest(session):
    require_session(session)
    binding = getattr(session, "source_binding", None)
    if binding is None or binding.harness_root != REPO:
        raise Blocked("exact467 source binding required")
    binding.verify()


def read(session, argv, timeout=10):
    attest(session)
    try:
        result = subprocess.run(argv, capture_output=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        raise Blocked("bounded read-only collection timed out") from None
    if result.returncode or len(result.stdout) > 512*1024:
        raise Blocked("read-only collection failed or exceeded bound; stderr suppressed")
    attest(session)
    return result.stdout


def container_id(session, service):
    attest(session)
    name = session.config.get("services", {}).get(service, {}).get("container_name")
    _, rows = session.inspect()
    matched = [r for r in rows if r.get("kind") == "container" and r.get("name") == name]
    if len(matched) != 1 or any(matched[0].get("labels", {}).get(k) != v for k,v in
            ((OWNER,"poc-lab"),(RUN,session.run),("com.docker.compose.project","poc-lab"))):
        raise Blocked("actual container identity/labels missing or ambiguous")
    identity = matched[0].get("id")
    if not isinstance(identity, str) or not identity or identity.startswith("-"):
        raise Blocked("actual container ID missing")
    return identity


def inspect_field(session, service, field):
    if field not in FORMATS:
        raise Blocked("fixed inspection field required")
    identity = container_id(session, service)
    raw = read(session,["docker","inspect","--type","container","--format",FORMATS[field],identity])
    if container_id(session,service) != identity:
        raise Blocked("container changed during capture")
    try:
        return json.loads(raw)
    except ValueError:
        raise Blocked("malformed actual Docker JSON") from None


def config_capture(session, private_root):
    if Path(private_root).resolve() != getattr(session,"private_root",None):
        raise Blocked("run-owned private root required")
    path = Path(private_root)/"lab.env"
    private_file(path)
    if path.resolve() != path:
        raise Blocked("env file path escaped the admitted root")
    raw_env = path.read_bytes()
    if not 0 < len(raw_env) <= 128*1024:
        raise Blocked("bounded actual env file required")
    environments = {s:inspect_field(session,s,"environment") for s in ("postgres","clickhouse","valkey","core")}
    core = container_id(session,"core")
    # Fixed bounded log window, never arbitrary container or command.
    logs = read(session,["docker","logs","--tail","1500",core])
    code, actual = assert_in_container(session,"wave1-config",{"environments":environments,
        "lab_env":raw_env.decode(),"config":session.config,"core_logs":logs.decode(errors="replace")})
    if code:
        raise Blocked("contained effective config assertion rejected")
    return actual


def ports_capture(session):
    bindings = {s:inspect_field(session,s,"ports") for s in session.config["services"]}
    raw = read(session,["ss","-H","-ltn","sport = :80"])
    code, actual = assert_in_container(session,"wave1-ports",{"port_bindings":bindings,
                    "port80_lines":len(raw.decode().splitlines())})
    if code:
        raise Blocked("contained published-port assertion rejected")
    return actual


def deployment_capture(session):
    started = getattr(session,"startup_started_monotonic",None)
    if type(started) not in (int,float) or not math.isfinite(started):
        raise Blocked("pre-up startup timer was not captured")
    payload = observe(session)
    code, actual = assert_in_container(session,"initial-ready",payload)
    if code:
        raise Blocked("actual deployment not ready")
    now = time.monotonic()
    ready_at = getattr(session,"first_ready_monotonic",now)
    if type(ready_at) not in (int,float) or not math.isfinite(ready_at) or not started<=ready_at<=now:
        raise Blocked("invalid actual readiness proof timestamp")
    elapsed = ready_at-started
    cache = getattr(session,"startup_image_cache",None)
    after = session.backend.image_cache(session.config)
    code,timing = assert_in_container(session,"wave1-deploy",{"elapsed_seconds":elapsed,"cache_before":cache,
        "cache_after":after,"expected_services":sorted(session.config["services"]),
        "initial_owned_count":getattr(session,"startup_initial_owned_count",None),"ready":actual.get("ready")})
    if code:raise Blocked("contained deployment timing/source precondition failed")
    # Supplementary parser negative only; no actual missing-service run is claimed.
    try:
        rows = json.loads(payload["raw"]) if payload["raw"].strip().startswith("[") else [json.loads(x) for x in payload["raw"].splitlines() if x.strip()]
        absent = {**payload,"raw":json.dumps([r for r in rows if r.get("Service")!="core"])}
        negative, _ = assert_in_container(session,"initial-ready",absent)
        if negative == 0:
            raise Blocked("missing-service observation falsely qualified")
    except (TypeError,ValueError):
        raise Blocked("malformed deployment capture") from None
    return {**actual,**timing,"service_status_json":payload["raw"],"status_command_exit":payload["command_exit"],"missing_service_parser_control":True,
            "missing_service_runtime_control":"NOT_RUN"}


def collect_wave(session, private_root, case_ids):
    require_session(session)
    if not isinstance(case_ids,(tuple,list)) or not case_ids or len(set(case_ids))!=len(case_ids) or set(case_ids)-CASES:
        raise Blocked("distinct fixed wave1 IDs required")
    attest(session)
    results=[]; config=None
    for case in case_ids:
        if case=="POC-DEP-01":
            actual=deployment_capture(session)
            missing=["actual_missing_service_run", "cold_cache_record_if_warm_case_selected"]
        elif case in {"POC-SEC-05","POC-SEC-06"}:
            if config is None:config=config_capture(session,private_root)
            actual=dict(config)
            missing=[] if case=="POC-SEC-05" else ["effective_property_override_proof", "FOUNDER_acknowledgement"]
        else:
            actual=ports_capture(session)
            code,tls=assert_in_container(session,"wave1-tls",{},transport_ca=Path(private_root)/"certs/ca.crt")
            if code:raise Blocked("contained protocol controls did not qualify")
            actual.update(tls); missing=[]
        results.append({"test_id":case,"capture_state":"CAPTURED","actual":actual,
                        "missing_controls":missing,"parent_case_outcome":"NOT_RUN"})
    attest(session)
    return results
