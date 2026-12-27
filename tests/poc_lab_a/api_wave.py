"""Fixed collectors in the single467 session. No entry point/live switch."""
import hashlib
import time
from pathlib import Path
from clients import Blocked,require_session
from host_controller import assert_in_container,observe,wait_for
from wave1_host import attest,container_id,read

CASES={'POC-SEC-02','POC-ENR-01','POC-DEP-02'}
DEPENDENCIES={
 'DEP02':('tests/helpers/compose-readiness.sh','6d1f10cd9626e7fea7adb7b87da03c4705abcfdf57b277339f6e2447a4c9d42d'),
 'ENR01':('core/src/main/java/com/platform/core/api/SensorInventoryController.java','2eb27a3025fe80712049fb8862c73a848c94fd0b67c7cd853fe5a1cfe60f20f6')}

def require_product(session,case):
    require_session(session);attest(session)
    relative,wanted=DEPENDENCIES[case]
    path=session.source_binding.product_root/relative
    try:
        if path.resolve()!=path or not path.is_file() or hashlib.sha256(path.read_bytes()).hexdigest()!=wanted:
            raise Blocked('reviewed product dependency absent or changed')
    except OSError:raise Blocked('reviewed product dependency absent') from None
    return path

def api_call(session,private_root,action):
    require_session(session);attest(session)
    if not {'keycloak','keycloak-postgres','keycloak-proxy','identity-seed'}.issubset(session.config['services']):
        raise Blocked('prepared identity stack required')
    code,actual=assert_in_container(session,'identity-api',{'action':action,'run':session.run},transport_ca=Path(private_root)/'certs/ca.crt')
    if code:raise Blocked('contained API capture did not qualify')
    if action=='sensor-contact' and 'last_seen_epoch_ms' not in actual:raise Blocked('wrong action output')
    if action=='anonymous-routes' and 'anonymous_denied_routes' not in actual:raise Blocked('wrong action output')
    return actual

def wait_contact(session,private_root,previous):
    deadline=time.monotonic()+60
    while time.monotonic()<deadline:
        actual=api_call(session,private_root,'sensor-contact')
        if time.monotonic()>=deadline:break
        if previous is None or actual['last_seen_epoch_ms']>previous:return actual
        time.sleep(min(1,max(0,deadline-time.monotonic())))
    raise Blocked('new contact not observed within60s')

def dep02(session):
    require_product(session,'DEP02')
    wait_for(session,'product-ready',300)
    observed=None
    try:
        session.act('force-unhealthy','valkey')
        observed=wait_for(session,'product-unhealthy',60)
    finally:
        if session.saved_valkey_healthcheck is not None:session.act('restore-health','valkey')
        wait_for(session,'product-ready',120)
    return {**observed,'restored_ready':True}

def enr01(session,private_root):
    require_product(session,'ENR01')
    observations=[wait_contact(session,private_root,None)]
    for _ in range(2):
        started=time.monotonic()
        session.act('restart','sensor-net')
        actual=wait_contact(session,private_root,observations[-1]['last_seen_epoch_ms'])
        if time.monotonic()-started>60:raise Blocked('Sensor restart/contact readiness late')
        observations.append(actual)
    core=container_id(session,'core')
    logs=read(session,['docker','logs','--tail','1500',core])
    if container_id(session,'core')!=core:raise Blocked('Core changed during log capture')
    # Hash custody only. No invented log message or subject-verification claim.
    return {'contacts':observations,'core_log_sha256':hashlib.sha256(logs).hexdigest(),
            'core_mtls_subject_verified':False}

def collect_api_wave(session,private_root,case_ids):
    require_session(session)
    if not isinstance(case_ids,(list,tuple)) or not case_ids or set(case_ids)-CASES or len(set(case_ids))!=len(case_ids):raise Blocked('fixed distinct API case IDs required')
    attest(session)
    if Path(private_root).resolve()!=session.private_root:raise Blocked('canonical admitted private root required')
    results=[]
    for case in case_ids:
        if case=='POC-SEC-02':
            actual=api_call(session,private_root,'anonymous-routes');missing=['database_state_snapshot_custody','outer_case_receipt_and_closure']
        elif case=='POC-ENR-01':
            actual=enr01(session,private_root);missing=['Core_mTLS_certificate_subject_log','UI_screenshot','start_to_enrolled_initial_timer','outer_case_receipt_and_closure']
        else:
            actual=dep02(session);missing=['outer_case_receipt_and_closure']
        results.append({'test_id':case,'capture_state':'CAPTURED','actual':actual,'missing_controls':missing,'parent_case_outcome':'NOT_RUN'})
    attest(session)
    return results
