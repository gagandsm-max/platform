"""Live checks only: callers must already hold the admitted guard session."""
import json
from pathlib import Path
import re
import socket
import ssl
import subprocess
import time
import warnings

from clients import Blocked, require_session
from readiness import check


def status(session, timeout=5):
    require_session(session)
    template = ('{"Service":{{json .Service}},"State":{{json .State}},'
                '"Health":{{json .Health}},"ExitCode":{{json .ExitCode}}}')
    try:
        result = subprocess.run(['docker','compose','-p','poc-lab','--profile','dev','-f','-',
                                 'ps','--all','--format',template],
                                input=json.dumps(session.config).encode(), capture_output=True, timeout=timeout)
        return result.stdout.decode(), result.returncode
    except subprocess.TimeoutExpired:
        return '', 124


def inventory(session):
    services = session.config['services']
    required = tuple(name for name, definition in services.items() if definition.get('healthcheck'))
    completed = tuple(name for name in ('clickhouse-migrate','pki-permissions','identity-seed') if name in services)
    return required, completed


def wait_ready(session, seconds=300):
    required, completed = inventory(session)
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        raw, code = status(session, timeout=max(.1,min(5,deadline-time.monotonic())))
        try:
            check(raw, code, required, completed)
            return {'ready_services':len(required),'completed_services':len(completed)}
        except (ValueError, TypeError):
            time.sleep(min(1,max(0,deadline-time.monotonic())))
    raise AssertionError('required services did not become ready before the deadline')


def bootstrap_exit(raw, command_exit, repo):
    try:
        rows = json.loads(raw) if raw.strip().startswith('[') else [json.loads(line) for line in raw.splitlines() if line.strip()]
        structured = '\n'.join('|'.join(str(row.get(field,'')) for field in ('Service','State','Health','ExitCode')) for row in rows)
    except (ValueError,TypeError):
        structured = ''
    # Source only the pure helper, never the full deployment/bootstrap script.
    result = subprocess.run(['bash','-c','source "$1" && platform_assert_compose_ready "$2" "$3"',
                             'readiness',str(repo/'tests/helpers/compose-readiness.sh'),
                             str(command_exit),structured],capture_output=True,timeout=5)
    return result.returncode


def sec05(session, private_root):
    require_session(session)
    wait_ready(session)
    # Inspect the same in-memory config used by the guard, never print its values.
    count = json.dumps(session.config).count('change_in_prod')
    if count:
        raise AssertionError('effective lab configuration contains development-password markers')
    return {'default_password_marker_occurrences':0,'services':len(session.config['services'])}


def dep02(session, private_root):
    require_session(session)
    repo = Path(__file__).resolve().parents[2]
    source = (repo/'tests/run-all-tests.sh').read_text()
    if re.search(r"grep\s+-v\s+['\"]?healthy", source):
        raise AssertionError('bootstrap readiness still uses the substring exclusion predicate')
    before = wait_ready(session)
    required, completed = inventory(session)
    raw, code = status(session)
    if bootstrap_exit(raw,code,repo) != 0:
        raise AssertionError('actual bootstrap predicate rejected the healthy positive control')
    # These two fixture controls cover failed and empty status independently of
    # the real unhealthy control below; neither is represented as a live fault.
    for raw, code in (('',0),('',17)):
        try: check(raw,code,required,completed)
        except ValueError: pass
        else: raise AssertionError('readiness accepted empty or failed status')
        if bootstrap_exit(raw,code,repo) == 0:
            raise AssertionError('actual bootstrap predicate accepted empty or failed status')
    observed = False
    try:
        session.act('force-unhealthy','valkey')
        deadline = time.monotonic()+60
        while time.monotonic()<deadline:
            raw, code = status(session)
            if code==0:
                rows = [json.loads(line) for line in raw.splitlines() if line.strip()]
                if any(row.get('Service')=='valkey' and row.get('Health')=='unhealthy' for row in rows):
                    observed = True
                    if bootstrap_exit(raw,code,repo) == 0:
                        raise AssertionError('actual bootstrap predicate accepted the unhealthy service')
                    try: check(raw,code,required,completed)
                    except ValueError: break
                    raise AssertionError('readiness accepted an actually unhealthy service')
            time.sleep(1)
        if not observed:
            raise Blocked('the real Docker unhealthy state was not observed; no negative-control credit')
    finally:
        if session.saved_valkey_healthcheck is not None:
            session.act('restore-health','valkey')
        wait_ready(session,120)
        raw, code = status(session)
        if bootstrap_exit(raw,code,repo) != 0:
            raise AssertionError('actual bootstrap predicate rejected the restored positive control')
    return {**before,'unhealthy_observed':True,'unhealthy_predicate_exit':1,'restored_ready':True}


def sec01(session, private_root):
    require_session(session)
    wait_ready(session)
    root=Path(private_root)
    context=ssl.create_default_context(cafile=str(root/'certs/ca.crt'))
    context.minimum_version=ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(str(root/'certs/sensor-net.crt'),str(root/'certs/sensor-net.key'))
    outcomes=[]
    for port in (33000,38443):
        with socket.create_connection(('localhost',port),timeout=5) as connection:
            with context.wrap_socket(connection,server_hostname='localhost') as tls:
                if tls.version() not in ('TLSv1.2','TLSv1.3'):
                    raise AssertionError('positive TLS control did not negotiate at least TLS1.2')
                positive=tls.version()
        for version in (ssl.TLSVersion.TLSv1,ssl.TLSVersion.TLSv1_1):
            with warnings.catch_warnings():
                warnings.simplefilter('ignore',DeprecationWarning)
                old=ssl.create_default_context(cafile=str(root/'certs/ca.crt'))
                old.minimum_version=old.maximum_version=version
                old.set_ciphers('ALL:@SECLEVEL=0')
                old.load_cert_chain(str(root/'certs/sensor-net.crt'),str(root/'certs/sensor-net.key'))
            try:
                with socket.create_connection(('localhost',port),timeout=5) as connection:
                    with old.wrap_socket(connection,server_hostname='localhost'):
                        raise AssertionError('endpoint accepted TLS below1.2')
            except ssl.SSLError as error:
                # A local "no ciphers/protocols" error proves no server policy.
                if 'ALERT' not in (error.reason or ''):
                    raise Blocked('legacy TLS client could not obtain a server rejection alert') from None
                outcomes.append({'port':port,'minimum_positive':positive,'old_version':version.name,
                                 'server_alert':error.reason})
        try:
            with socket.create_connection(('localhost',port),timeout=5) as plain:
                plain.sendall(b'GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n')
                response=plain.recv(512)
                if response.startswith(b'HTTP/') and not re.match(rb'HTTP/1\.[01] 4[0-9][0-9](?: |\r)',response):
                    raise AssertionError('plaintext HTTP was served rather than refused')
        except (ConnectionResetError,ConnectionAbortedError):
            pass
    try:
        with socket.create_connection(('localhost',80),timeout=1):
            raise Blocked('host port80 has a listener; identify ownership without touching the foreign service')
    except ConnectionRefusedError:
        pass
    return {'tls_controls':outcomes,'plaintext_refused':True,'port80_listener':False}


CHECKS={'POC-DEP-02':dep02,'POC-SEC-01':sec01,'POC-SEC-05':sec05}
