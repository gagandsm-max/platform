"""Real upload collector dispatch under the existing467 lease, no CLI."""
from pathlib import Path
from clients import Blocked,require_session
from wave1_host import attest,container_id,read
from host_controller import assert_in_container
from ingress_contract import CASES
import hashlib

def collect_ingress_wave(session,private_root,case_ids):
    require_session(session)
    if not isinstance(case_ids,(tuple,list)) or not case_ids or set(case_ids)-set(CASES) or len(set(case_ids))!=len(case_ids):raise Blocked('distinct fixed ingress cases required')
    attest(session)
    if Path(private_root).resolve()!=session.private_root:raise Blocked('canonical private root required')
    results=[]
    for case in case_ids:
        code,actual=assert_in_container(session,'ingress-case',{'case':case},transport_ca=Path(private_root)/'certs/ca.crt')
        if code:raise Blocked('actual ingress controls did not qualify')
        if actual['peer_alert_code'] not in (0,1 if case=='POC-ENR-02' else 2 if case=='POC-ENR-03' else 0):raise Blocked('wrong-case negative receipt')
        core=container_id(session,'core');logs=read(session,['docker','logs','--tail','1500',core])
        if container_id(session,'core')!=core:raise Blocked('Core changed during log capture')
        results.append({'test_id':case,'capture_state':'CAPTURED','actual':actual,'core_log_sha256':hashlib.sha256(logs).hexdigest(),
          'missing_controls':['actual_positive_upload_persisted','zero_persistence_for_rejected_identity','protected_database_snapshots',
                              'certificate_chain_expiry_identity_proof','Core_rejection_log_verification','outer_case_receipt_and_closure'],
          'parent_case_outcome':'NOT_RUN'})
    attest(session)
    return results
