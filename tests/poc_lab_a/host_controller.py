"""Prepared host stdlib controller; no entry point and no Stage B authority.

Only consumes an already admitted guard Session. Test predicates execute in a
pinned, socket-free, offline disposable container. The prepared runner calls this
module, but its live CLI remains disabled pending exact-head review and Stage B GO.
"""
import json
import os
from pathlib import Path
import subprocess
import time
import uuid

from clients import Blocked, require_session
from guard import OWNER, RUN, require_run
from runtime import compose_profile_args

IMAGE = "node@sha256:8f693eaa7e0a8e71560c9a82b55fd54c2ae920a2ba5d2cde28bac7d1c01c9ba5"
MODES = {"ready", "initial-ready", "unhealthy", "default-passwords", "transport-ready", "wave1-config", "wave1-ports", "wave1-tls", "wave1-deploy", "identity-api", "product-ready", "product-unhealthy", "ingress-case"}
REPO = Path(__file__).resolve().parents[2]
SUPPORTED = {"POC-DEP-02", "POC-SEC-05"}


def argv(repo, name, run):
    require_run(run)
    repo = Path(repo).resolve()
    if repo.is_relative_to("/home/gagan/nms") or repo.is_relative_to("/home/gagan/amrudai-evidence/runtime"):
        raise Blocked("protected toolchain source mount")
    return ["docker", "run", "--rm", "--interactive", "--name", name,
            "--label", OWNER + "=poc-lab", "--label", RUN + "=" + run,
            "--label", "com.docker.compose.project=poc-lab",
            "--label", "poc.lab.role=assertions", "--network", "none",
            "--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges:true",
            "--user", str(os.getuid()) + ":" + str(os.getgid()), "--cpus", "1",
            "--memory", "256m", "--pids-limit", "64", "--tmpfs", "/tmp:rw,size=32m,mode=1777",
            "--volume", str(repo) + ":/src:ro", "--workdir", "/src/tests/poc_lab_a",
            "--env", "PYTHONDONTWRITEBYTECODE=1", IMAGE, "python3", "container_assertions.py"]


def remove_helper(session, name, run):
    """Bounded failure cleanup of this invocation's exact positively owned helper."""
    require_session(session)
    inspected = subprocess.run(["docker", "container", "inspect", "--format", "{{json .Config.Labels}}", name],
                               capture_output=True, timeout=10)
    if inspected.returncode:
        # Absence is checked separately: an inspect error alone is not cleanup.
        listed = subprocess.run(["docker", "ps", "-aq", "--filter", "name=^/" + name + "$"],
                                capture_output=True, timeout=10)
        if listed.returncode or listed.stdout.strip():
            raise Blocked("assertion helper custody unresolved")
        return
    labels = json.loads(inspected.stdout)
    if not isinstance(labels, dict) or any(labels.get(key) != value for key, value in
            ((OWNER, "poc-lab"), (RUN, run), ("com.docker.compose.project", "poc-lab"), ("poc.lab.role", "assertions"))):
        raise Blocked("assertion helper ownership mismatch; resource untouched")
    require_session(session)
    removed = subprocess.run(["docker", "container", "rm", "--force", name], capture_output=True, timeout=10)
    if removed.returncode:
        raise Blocked("assertion helper cleanup failed")


def assert_in_container(session, mode, payload, *, transport_ca=None, timeout_seconds=30):
    require_session(session)
    if mode not in MODES:
        raise Blocked("unsupported container assertion")
    if type(timeout_seconds) not in (int, float) or not 0 < timeout_seconds <= 30:
        raise Blocked("bounded assertion deadline required")
    run = session.run
    binding = getattr(session, "source_binding", None)
    if binding is not None:
        binding.verify()
        if binding.harness_root != REPO:
            raise Blocked("assertion source differs from pinned harness")
    name = "poc-lab-" + run + "-assert-" + uuid.uuid4().hex[:12]
    data = json.dumps({"mode": mode, "payload": payload}).encode()
    if len(data) > 2 * 1024 * 1024:
        raise Blocked("assertion input exceeds bound")
    result = None
    try:
        command = argv(REPO, name, run)
        if mode in {'product-ready','product-unhealthy'}:
            from api_wave import require_product
            helper=require_product(session,'DEP02')
            command[command.index(IMAGE):command.index(IMAGE)]=['--volume',str(helper)+':/poc/product-compose-readiness.sh:ro']
        if mode in {"wave1-config", "wave1-ports", "wave1-deploy"}:
            command[-1] = "wave1_assertions.py"
        if mode in {"transport-ready", "wave1-tls", "identity-api", "ingress-case"}:
            # This path is only for the first-session composition with an exact
            # bound source and an already admitted, live canonical guard lease.
            if binding is None or transport_ca is None:
                raise Blocked("contained transport requires bound first-session sources and CA")
            ca = Path(transport_ca)
            if ca.resolve() != getattr(session, "private_root", Path("/invalid")) / "certs/ca.crt":
                raise Blocked("transport CA must be the admitted run's canonical CA")
            from clients import private_file
            private_file(ca)
            network = session.config.get("networks", {}).get("platform_net", {}).get("name")
            if not isinstance(network, str) or not network.startswith("poc-lab-" + run + "-"):
                raise Blocked("fixed run-owned bridge network required")
            rows = [r for r in session.backend.inventory() if r.get("kind") == "network" and r.get("name") == network]
            if len(rows) != 1 or any(rows[0].get("labels", {}).get(key) != value for key, value in
                    ((OWNER, "poc-lab"), (RUN, run), ("com.docker.compose.project", "poc-lab"))):
                raise Blocked("transport network ownership not positively established")
            consumers = rows[0].get("consumers")
            if not isinstance(consumers, list) or any(any(c.get("labels", {}).get(key) != value for key, value in
                    ((OWNER, "poc-lab"), (RUN, run), ("com.docker.compose.project", "poc-lab"))) for c in consumers):
                raise Blocked("transport network has foreign or unknown consumers")
            command[command.index("--network") + 1] = network
            command[command.index(IMAGE):command.index(IMAGE)] = ["--volume", str(ca) + ":/poc/ca.crt:ro"]
            command[-1] = "container_capture.py"
            if mode=='ingress-case':
                from ingress_contract import CASES
                if not isinstance(payload,dict) or set(payload)!={'case'} or payload['case'] not in CASES:raise Blocked('fixed ingress case required')
                stem,negative=CASES[payload['case']]
                mounts=[('certs/sensor-net.crt','positive.crt'),('certs/sensor-net.key','positive.key'),
                        ('certs/'+negative+'.crt','negative.crt'),('certs/'+negative+'.key','negative.key'),
                        ('ingress/'+stem+'-positive.json','positive.json'),('ingress/'+stem+'-negative.json','negative.json')]
                for relative,target in mounts:
                    path=session.private_root/relative
                    private_file(path)
                    if path.resolve()!=path or not 0<path.stat().st_size<=256*1024:raise Blocked('ingress input escaped root or size bound')
                    command[command.index(IMAGE):command.index(IMAGE)]=['--volume',str(path)+':/poc/'+target+':ro']
                command[-1]='ingress_capture.py'
            if mode=='identity-api':
                logins=session.private_root/'identity/logins.json'
                private_file(logins)
                if logins.resolve()!=logins:raise Blocked('identity file escaped private root')
                command[command.index(IMAGE):command.index(IMAGE)]=['--volume',str(logins)+':/poc/logins.json:ro']
                command[-1]='api_capture.py'
            if mode == "wave1-tls":
                for identity_name,target in (("sensor-net.crt","sensor.crt"),("sensor-net.key","sensor.key")):
                    identity = session.private_root / "certs" / identity_name
                    private_file(identity)
                    if identity.resolve() != identity:
                        raise Blocked("client identity escaped canonical private root")
                    command[command.index(IMAGE):command.index(IMAGE)] = ["--volume", str(identity) + ":/poc/" + target + ":ro"]
                command[-1] = "wave1_capture.py"
        elif transport_ca is not None:
            raise Blocked("CA mount is exclusive to the contained transport mode")
        result = subprocess.run(command, input=data, capture_output=True, timeout=timeout_seconds)
    finally:
        # Also resolves orphaning on timeout/interrupt; lock is still held here.
        remove_helper(session, name, run)
    require_session(session)
    if len(result.stdout) > 16384 or len(result.stderr) > 16384:
        raise Blocked("assertion output exceeds bound; suppressed")
    try:
        parsed = json.loads(result.stdout)
        if result.returncode not in (0, 1) or parsed.get("assertion") not in ("PASS", "FAIL"):
            raise ValueError()
        if (parsed["assertion"] == "PASS") != (result.returncode == 0):
            raise ValueError()
        # No arbitrary output, raw private values or child stderr reaches receipts.
        actual = parsed.get("actual", {})
        if mode=='ingress-case':
            from ingress_contract import validate_actual
            if result.returncode==0:return 0,validate_actual(actual)
            if actual:raise ValueError()
            return result.returncode,{}
        if mode=='identity-api':
            from api_contract import validate_actual
            if result.returncode==0:return 0,validate_actual(actual)
            if actual:raise ValueError()
            return result.returncode,{}
        allowed = {"ready", "ui_tls_ready", "unhealthy_observed", "unhealthy_predicate_exit", "default_password_marker_occurrences",
                   "bootstrap_enabled", "bootstrap_present", "bootstrap_mechanism_observed", "environment_sources", "lab_env_examined",
                   "loopback_bindings", "port80_listener_count", "ui_tls_positive", "core_tls_positive", "old_tls_peer_alerts", "plaintext_refused_endpoints",
                   "elapsed_ms", "cache_warm_confirmed", "warm_300s_bound_met"}
        if not isinstance(actual, dict) or set(actual) - allowed or any(type(v) not in (bool, int) for v in actual.values()):
            raise ValueError()
        if result.returncode == 0:
            if mode in ("ready", "initial-ready", "product-ready") and (set(actual) != {"ready"} or actual["ready"] is not True):
                raise ValueError()
            if mode == "transport-ready" and (set(actual) != {"ui_tls_ready"} or actual["ui_tls_ready"] is not True):
                raise ValueError()
            if mode == "default-passwords" and (set(actual) != {"default_password_marker_occurrences"}
                    or type(actual["default_password_marker_occurrences"]) is not int
                    or actual["default_password_marker_occurrences"] != 0):
                raise ValueError()
            if mode in {"unhealthy","product-unhealthy"} and (set(actual) != {"unhealthy_observed", "unhealthy_predicate_exit"}
                    or actual["unhealthy_observed"] is not True
                    or type(actual["unhealthy_predicate_exit"]) is not int or actual["unhealthy_predicate_exit"] == 0):
                raise ValueError()
            if mode == "wave1-config" and (set(actual) != {"default_password_marker_occurrences","bootstrap_enabled","bootstrap_present","bootstrap_mechanism_observed","environment_sources","lab_env_examined"}
                    or type(actual["default_password_marker_occurrences"]) is not int or actual["default_password_marker_occurrences"] != 0
                    or type(actual["environment_sources"]) is not int or actual["environment_sources"] != 4
                    or actual["lab_env_examined"] is not True
                    or any(type(actual[k]) is not bool for k in ("bootstrap_enabled","bootstrap_present","bootstrap_mechanism_observed"))):
                raise ValueError()
            if mode == "wave1-ports" and (set(actual) != {"loopback_bindings","port80_listener_count"}
                    or type(actual["loopback_bindings"]) is not int or actual["loopback_bindings"]<2
                    or type(actual["port80_listener_count"]) is not int or actual["port80_listener_count"]!=0):
                raise ValueError()
            if mode == "wave1-tls" and (set(actual)!={"ui_tls_positive","core_tls_positive","old_tls_peer_alerts","plaintext_refused_endpoints"}
                    or actual["ui_tls_positive"] is not True or actual["core_tls_positive"] is not True
                    or type(actual["old_tls_peer_alerts"]) is not int or actual["old_tls_peer_alerts"]!=4
                    or type(actual["plaintext_refused_endpoints"]) is not int or actual["plaintext_refused_endpoints"]!=2):
                raise ValueError()
            if mode == "wave1-deploy" and (set(actual)!={"elapsed_ms","cache_warm_confirmed","warm_300s_bound_met"}
                    or type(actual["elapsed_ms"]) is not int or actual["elapsed_ms"]<0
                    or any(type(actual[k]) is not bool for k in ("cache_warm_confirmed","warm_300s_bound_met"))):
                raise ValueError()
    except (ValueError, TypeError, AttributeError):
        raise Blocked("assertion protocol failed; private output suppressed") from None
    return result.returncode, actual


def observe(session, timeout_seconds=10):
    """Capture Docker metadata only; product predicates live in the child."""
    require_session(session)
    template = ('{"Service":{{json .Service}},"State":{{json .State}},'
                '"Health":{{json .Health}},"ExitCode":{{json .ExitCode}}}')
    status = subprocess.run(["docker", "compose", "-p", "poc-lab", *compose_profile_args(session.config), "-f", "-",
                             "ps", "--all", "--format", template],
                            input=json.dumps(session.config).encode(), capture_output=True, timeout=timeout_seconds)
    # No command stderr is exported: it can include expanded private config.
    if len(status.stdout) > 1024 * 1024:
        raise Blocked("Docker status exceeds observation bound")
    return {"raw": status.stdout.decode(), "command_exit": status.returncode,
            "required": [name for name, definition in session.config["services"].items() if definition.get("healthcheck")],
            "completed": [name for name in ("clickhouse-migrate", "pki-permissions", "identity-seed") if name in session.config["services"]]}


def wait_for(session, mode, seconds):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        payload = observe(session, timeout_seconds=max(.001, min(10, deadline-time.monotonic())))
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            break
        code, actual = assert_in_container(session, mode, payload, timeout_seconds=min(30, remaining))
        if code == 0:
            if time.monotonic() > deadline:
                raise AssertionError("readiness succeeded after the deadline")
            return actual
        time.sleep(min(1, max(0, deadline - time.monotonic())))
    raise AssertionError("container assertion did not succeed before the deadline")


def run_case(session, test_id):
    require_session(session)
    if test_id not in SUPPORTED:
        raise Blocked("container-separated adapter not implemented")
    if not (REPO / "tests/helpers/compose-readiness.sh").is_file():
        raise Blocked("candidate lacks reviewed DEP02 helper dependency #456")
    wait_for(session, "ready", 300)
    if test_id == "POC-SEC-05":
        code, actual = assert_in_container(session, "default-passwords", {"config": session.config})
        if code:
            raise AssertionError("container rejected password configuration")
        return actual
    try:
        session.act("force-unhealthy", "valkey")
        actual = wait_for(session, "unhealthy", 60)
    finally:
        if session.saved_valkey_healthcheck is not None:
            session.act("restore-health", "valkey")
        wait_for(session, "ready", 120)
    return {**actual, "restored_ready": True}
