"""GOV04 writer-owned synthetic controls. No restricted QA catalogue fixtures."""
import copy
import hashlib
import json
import multiprocessing
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from tests.engineering_orchestrator.test_stage_governance import plan, authority, result
from tools.engineering_orchestrator import stage_governance as g
from tools.engineering_orchestrator.engine import OrchestratorEngine
from tools.engineering_orchestrator.store import OrchestratorStore, StoreError


def tree_plan():
    p=plan()
    for name,parent in [('child','T1'),('leaf','child')]:
        t=copy.deepcopy(p['tests'][0]);t.update(id=name,parent=parent);p['tests'].append(t)
    return g.freeze_plan(p)


def receipt(p,root,test_id='T1',status='PASS',attempt=1,observations=None):
    r=result(p,root,status,attempt);r['test_id']=test_id
    if observations is not None:r['observations']=copy.deepcopy(observations)
    path=f'{test_id}-{attempt}-{status}.json'
    raw=json.dumps(dict({k:v for k,v in r.items() if k!='artifacts'},evidence_class='LOCAL_TEST'),sort_keys=True).encode()
    (root/path).write_bytes(raw)
    r['artifacts']=[dict(path=path,sha256=hashlib.sha256(raw).hexdigest(),evidence_class='LOCAL_TEST')]
    return r


def evaluated_plan():
    p=plan();p['tests'][0]['evaluation']={
        'assertions':[{'id':'latency','comparator':'le','expected':10,'unit':'ms'},
                      {'id':'identity','comparator':'eq','expected':'fixture-1','unit':'id'}],
        'execution_profile':{'os':'synthetic-linux','architecture':'fixture'},
        'artifacts':[{'id':'binary','sha256':hashlib.sha256(b'fixture-binary').hexdigest()}],
        'diagnostics':['trace'],'required_defect_checks':['D-1']}
    return g.freeze_plan(p)


def observations(root):
    (root/'binary').write_bytes(b'fixture-binary');(root/'trace').write_text('synthetic diagnostic\n')
    return {'assertions':[{'id':'latency','status':'PASS','observed':10,'unit':'ms'},
                          {'id':'identity','status':'PASS','observed':'fixture-1','unit':'id'}],
            'execution_profile':{'os':'synthetic-linux','architecture':'fixture'},
            'artifacts':[{'id':'binary','path':'binary','sha256':hashlib.sha256(b'fixture-binary').hexdigest()}],
            'diagnostics':[{'id':'trace','path':'trace','sha256':hashlib.sha256((root/'trace').read_bytes()).hexdigest()}],
            'defects':[{'id':'D-1','status':'RESOLVED'}]}


def competing_commit(directory,owner,paused,release,ready,out):
    try:
        store=OrchestratorStore(directory);engine=OrchestratorEngine(store)
        original=store._atomic_write_json
        if owner=='A':
            def slow(path,payload):
                paused.set()
                if not release.wait(10):raise RuntimeError('coordination timeout')
                original(path,payload)
            store._atomic_write_json=slow
        ready.set()
        engine.govern('assign',{'task_id':owner,'owner':'codex','paths':['fixture']})
        out.put((owner,'committed'))
    except StoreError:
        out.put((owner,'conflict'))
    except Exception as exc:
        out.put((owner,type(exc).__name__+':'+str(exc)))


class GOV04Descendants(unittest.TestCase):
    def check_tree(self,leaf_status=None):
        p=tree_plan()
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);rows=[receipt(p,root,x) for x in ['T1','child']]
            if leaf_status:rows.append(receipt(p,root,'leaf',leaf_status))
            return g.reconcile(p,rows,root)
    def test_failed_nested_child_blocks_both_ancestors(self):
        a=self.check_tree('FAIL');self.assertEqual(a['states'],{'T1':'FAIL','child':'FAIL','leaf':'FAIL'})
        self.assertEqual((a['Total'],a['Pass'],a['Fail'],a['Pending']),(3,0,3,0))
    def test_missing_nested_child_blocks_both_ancestors(self):
        a=self.check_tree();self.assertEqual(a['Pass'],0);self.assertEqual(a['Pending'],3)
    def test_pending_nested_child_blocks_both_ancestors(self):
        self.assertEqual(self.check_tree('PENDING')['Pass'],0)
    def test_complete_tree_and_wrapper_inventory(self):
        a=self.check_tree('PASS');self.assertEqual(a['Pass'],3)
        self.assertEqual(a['wrappers'],['T1','child']);self.assertEqual(a['leaves'],['leaf'])
    def test_excluded_child_separate_from_success(self):
        p=plan();c=copy.deepcopy(p['tests'][0]);c.update(id='excluded',parent='T1',applicability='NOT_APPLICABLE_WITH_EVIDENCE',applicability_evidence='synthetic-ruling');p['tests'].append(c);p=g.freeze_plan(p)
        with tempfile.TemporaryDirectory() as d:
            a=g.reconcile(p,[receipt(p,Path(d))],Path(d));self.assertEqual(a['Pass'],1);self.assertEqual(a['exclusions'],['excluded'])
            self.assertTrue(g.traceability(p,authority(p)))


class GOV04Lineage(unittest.TestCase):
    def test_attempt_two_without_predecessor_is_pending(self):
        p=g.freeze_plan(plan())
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);a=g.reconcile(p,[receipt(p,root,attempt=2)],root)
            self.assertEqual(a['Pass'],0);self.assertTrue(any('lineage' in x for x in a['issues']))
    def test_gap_before_third_attempt_is_pending(self):
        p=g.freeze_plan(plan())
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);a=g.reconcile(p,[receipt(p,root,status='FAIL'),receipt(p,root,attempt=3)],root);self.assertEqual(a['Pass'],0)
    def test_failure_then_success_preserves_history(self):
        p=g.freeze_plan(plan())
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);a=g.reconcile(p,[receipt(p,root,status='FAIL'),receipt(p,root,attempt=2)],root)
            self.assertEqual((a['Total'],a['Pass'],a['historical_failures'],a['repetitions']),(1,1,1,1))
    def test_interruption_then_completed_retry(self):
        p=g.freeze_plan(plan())
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);r=receipt(p,root,status='PENDING');r.update(executed=False,exit_code=None)
            a=g.reconcile(p,[r,receipt(p,root,attempt=2)],root);self.assertEqual(a['Pass'],1)
            self.assertEqual(a['attempt_history']['T1'][0]['status'],'PENDING')
    def test_contradictory_duplicate_attempt_rejected(self):
        p=g.freeze_plan(plan())
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);a=g.reconcile(p,[receipt(p,root),receipt(p,root,status='FAIL')],root);self.assertEqual(a['Pass'],0)
    def test_scope_changed_retry_keeps_admission_hold(self):
        p=g.freeze_plan(plan())
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);r=receipt(p,root,status='FAIL');r['definition_digest']='f'*64
            a=g.assess_admission(p,[r,receipt(p,root,attempt=2)],root,authority(p),p['source'],[]);self.assertEqual(a['decision'],'HOLD')


class GOV04Requirements(unittest.TestCase):
    def test_new_authoritative_mandatory_clause_detected(self):
        p=g.freeze_plan(plan());a=authority(p);r=copy.deepcopy(a['requirements'][0]);r['id']='REQ-NEW-002';a['requirements'].append(r)
        issues=g.traceability(p,a);self.assertTrue(any('REQ-NEW-002' in x for x in issues))
    def test_other_profile_clause_not_implicitly_required(self):
        p=g.freeze_plan(plan());a=authority(p);r=copy.deepcopy(a['requirements'][0]);r.update(id='REQ-OTHER',profiles=['OTHER']);a['requirements'].append(r)
        self.assertEqual(g.traceability(p,a),[])
    def test_malformed_applicability_cannot_be_ignored(self):
        p=g.freeze_plan(plan());a=authority(p);a['requirements'].append({'id':'REQ-NEW'})
        self.assertTrue(g.traceability(p,a))
    def test_authority_change_keeps_old_frozen_plan_unchanged(self):
        p=g.freeze_plan(plan());before=copy.deepcopy(p);a=authority(p);r=copy.deepcopy(a['requirements'][0]);r['id']='REQ-NEW';a['requirements'].append(r)
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);v=g.assess_admission(p,[receipt(p,root)],root,a,p['source'],[])
            self.assertEqual(v['decision'],'HOLD');self.assertEqual(p,before)


class GOV04OwnershipStore(unittest.TestCase):
    def test_reserved_assignment_namespace_before_governance(self):
        with tempfile.TemporaryDirectory() as d:
            e=OrchestratorEngine(OrchestratorStore(d))
            with self.assertRaises(ValueError):e.init_task(task_id='alien',title='fixture',lane_id='assignment:protected',path_prefixes=['fixture'])
            self.assertFalse((Path(d)/'bundle.json').exists())
    def test_legacy_initialization_remains_compatible(self):
        with tempfile.TemporaryDirectory() as d:
            e=OrchestratorEngine(OrchestratorStore(d));e.init_task(task_id='old',title='fixture',lane_id='legacy',path_prefixes=['fixture']);self.assertEqual(e.task.task_id,'old')
    def test_released_scope_reused_with_new_identity(self):
        with tempfile.TemporaryDirectory() as d:
            e=OrchestratorEngine(OrchestratorStore(d));e.govern('assign',dict(task_id='A',owner='codex',paths=['fixture']))
            with self.assertRaises(ValueError):e.govern('assign',dict(task_id='B',owner='cursor-cli',paths=['fixture']))
            e.govern('release',dict(task_id='A',owner='codex',reason='completed'))
            e.govern('assign',dict(task_id='B',owner='cursor-cli',paths=['fixture']))
            with self.assertRaises(ValueError):e.govern('check-write',dict(task_id='A',owner='codex',paths=['fixture/a']))
    def test_competing_processes_cannot_both_commit_same_generation(self):
        ctx=multiprocessing.get_context('spawn')
        with tempfile.TemporaryDirectory() as d:
            paused=ctx.Event();release=ctx.Event();ra=ctx.Event();rb=ctx.Event();out=ctx.Queue()
            a=ctx.Process(target=competing_commit,args=(d,'A',paused,release,ra,out));b=ctx.Process(target=competing_commit,args=(d,'B',paused,release,rb,out))
            try:
                a.start();self.assertTrue(paused.wait(10));b.start();self.assertTrue(rb.wait(10))
                b.join(.4);release.set();a.join(10);b.join(10)
                self.assertFalse(a.is_alive() or b.is_alive());self.assertEqual((a.exitcode,b.exitcode),(0,0))
                outcomes=[out.get(timeout=2),out.get(timeout=2)]
                self.assertEqual(sorted(x[1] for x in outcomes),['committed','conflict'],outcomes)
                e=OrchestratorEngine(OrchestratorStore(d));self.assertEqual(e.generation,1);self.assertEqual(len(e.governance['assignments']),1)
            finally:
                release.set()
                for proc in [a,b]:
                    if proc.is_alive():proc.terminate();proc.join()
                out.close();out.join_thread()
    def test_atomic_replace_failure_preserves_state_and_recovers(self):
        with tempfile.TemporaryDirectory() as d:
            s=OrchestratorStore(d);e=OrchestratorEngine(s);e.govern('assign',dict(task_id='A',owner='codex',paths=['fixture']));before=(Path(d)/'bundle.json').read_bytes()
            with patch('tools.engineering_orchestrator.store.os.replace',side_effect=OSError('synthetic replace fault')):
                with self.assertRaises(OSError):e.govern('release',dict(task_id='A',owner='codex',reason='completed'))
            self.assertEqual((Path(d)/'bundle.json').read_bytes(),before)
            e=OrchestratorEngine(s);e.govern('release',dict(task_id='A',owner='codex',reason='completed'));self.assertEqual(e.generation,2)


class GOV04DeterministicEvidence(unittest.TestCase):
    def run_case(self,mutate=None,status='PASS'):
        p=evaluated_plan()
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);o=observations(root)
            if mutate:mutate(o,root)
            return g.reconcile(p,[receipt(p,root,status=status,observations=o)],root)
    def test_complete_declared_observations_pass(self):self.assertEqual(self.run_case()['Pass'],1)
    def test_missing_assertion_blocks(self):self.assertEqual(self.run_case(lambda o,r:o['assertions'].pop())['Pass'],0)
    def test_measured_limit_exceeded_blocks(self):self.assertEqual(self.run_case(lambda o,r:o['assertions'][0].update(observed=11))['Pass'],0)
    def test_pending_assertion_blocks(self):self.assertEqual(self.run_case(lambda o,r:o['assertions'][0].update(status='PENDING'))['Pass'],0)
    def test_wrong_units_blocks(self):self.assertEqual(self.run_case(lambda o,r:o['assertions'][0].update(unit='seconds'))['Pass'],0)
    def test_duplicate_assertions_blocks(self):self.assertEqual(self.run_case(lambda o,r:o['assertions'].append(copy.deepcopy(o['assertions'][0])))['Pass'],0)
    def test_execution_profile_mismatch_blocks(self):self.assertEqual(self.run_case(lambda o,r:o['execution_profile'].update(os='other'))['Pass'],0)
    def test_missing_binary_blocks(self):self.assertEqual(self.run_case(lambda o,r:(r/'binary').unlink())['Pass'],0)
    def test_wrong_binary_digest_blocks(self):self.assertEqual(self.run_case(lambda o,r:(r/'binary').write_bytes(b'wrong'))['Pass'],0)
    def test_missing_diagnostic_blocks(self):self.assertEqual(self.run_case(lambda o,r:o['diagnostics'].clear())['Pass'],0)
    def test_open_defect_blocks(self):self.assertEqual(self.run_case(lambda o,r:o['defects'][0].update(status='OPEN'))['Pass'],0)
    def test_explicit_failed_assertion_remains_failure(self):self.assertEqual(self.run_case(lambda o,r:o['assertions'][0].update(status='FAIL',observed=11),status='FAIL')['Fail'],1)
    def test_prepared_receipt_not_execution(self):
        p=g.freeze_plan(plan())
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);r=receipt(p,root);r['executed']=False;self.assertEqual(g.reconcile(p,[r],root)['Pass'],0)
    def test_legacy_receipts_cannot_satisfy_new_evaluation(self):
        p=evaluated_plan()
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);self.assertEqual(g.reconcile(p,[receipt(p,root)],root)['Pass'],0)


class GOV04MasterBoundary(unittest.TestCase):
    def test_bound_request_and_untrusted_external_approval_stays_manual(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);e=OrchestratorEngine(OrchestratorStore(root/'store'));e.govern('propose',plan());e.govern('freeze',{'plan_id':'fixture-S00'});p=e.governance['plans']['fixture-S00']
            e.govern('record-run',dict(plan_id=p['plan_id'],run_id='run',results=[receipt(p,root)]),artifact_root=root)
            e.govern('assess',dict(plan_id=p['plan_id'],authority=authority(p),source=p['source'],predecessors=[]),artifact_root=root)
            before=(root/'store/bundle.json').read_bytes()
            request=e.govern('master-request',{'plan_id':p['plan_id']},artifact_root=root)
            self.assertEqual((root/'store/bundle.json').read_bytes(),before)
            external={'receipt_id':'external-1','issuer':'claimed-master','decision':'APPROVE','request_digest':request['request_digest']}
            r=e.govern('external-receipt',dict(plan_id=p['plan_id'],record=external),artifact_root=root)
            self.assertFalse(r['formal_admission']);self.assertEqual(r['decision'],'MANUAL_MASTER_REQUIRED')
            self.assertEqual(e.governance['plans'][p['plan_id']]['state'],'FROZEN_PENDING_ADMISSION')
            e=OrchestratorEngine(e.store);self.assertEqual(len(e.governance['receipts']),1)
    def test_external_receipt_wrong_binding_and_replay_rejected(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);e=OrchestratorEngine(OrchestratorStore(root/'s'));e.govern('propose',plan());e.govern('freeze',{'plan_id':'fixture-S00'});p=e.governance['plans']['fixture-S00']
            e.govern('assess',dict(plan_id=p['plan_id'],authority=authority(p),source=p['source'],predecessors=[]),artifact_root=root)
            request=e.govern('master-request',{'plan_id':p['plan_id']},artifact_root=root)
            r={'receipt_id':'one','issuer':'claimed','decision':'APPROVE','request_digest':'0'*64}
            with self.assertRaises(ValueError):e.govern('external-receipt',dict(plan_id=p['plan_id'],record=r),artifact_root=root)
            r['request_digest']=request['request_digest'];v=e.govern('external-receipt',dict(plan_id=p['plan_id'],record=r),artifact_root=root);self.assertEqual(v['decision'],'HOLD')
            with self.assertRaises(ValueError):e.govern('external-receipt',dict(plan_id=p['plan_id'],record=r),artifact_root=root)
