"""Synthetic GOV-02..10 acceptance; never the owner-controlled catalogue."""
import copy
import hashlib
import json
from pathlib import Path
import tempfile
import unittest

from tools.engineering_orchestrator import stage_governance as g
from tools.engineering_orchestrator.engine import OrchestratorEngine
from tools.engineering_orchestrator.store import OrchestratorStore, StoreError


def plan():
    return dict(plan_id='fixture-S00', version=1, stage='S00', phase='P1',
                profile='SYNTHETIC_FIXTURE', owner='master',
                source=dict(commit='a'*40, tree='b'*40), dependencies=[],
                config_digest='c'*64, dependency_digest='d'*64,
                requirements=[dict(id='REQ-FIX-001', document='fixture.md',
                                   build='BUILD-FIX', phase='P1', profiles=['SYNTHETIC_FIXTURE'])],
                tests=[dict(id='T1', parent=None, requirements=['REQ-FIX-001'],
                            acceptance='observed fixture equality', applicability='REQUIRED',
                            applicability_evidence='', environment='stdlib-fixture',
                            evidence_class='LOCAL_TEST', definition_digest='e'*64,
                            paths=['fixture/a.py'], dependencies=['stdlib'])],
                state='PROPOSED', digest='')


def frozen():
    return g.freeze_plan(plan())


def authority(p):
    return dict(requirements=copy.deepcopy(p['requirements']), applicability={})


def result(p, root, status='PASS', attempt=1):
    r=dict(test_id='T1', attempt=attempt, status=status, executed=True,
           exit_code=0 if status=='PASS' else 1, command=['fixture', 'T1'],
           environment='stdlib-fixture', source=p['source'], plan_digest=p['digest'],
           profile=p['profile'], config_digest=p['config_digest'],
           dependency_digest=p['dependency_digest'], definition_digest='e'*64)
    payload=dict(r, evidence_class='LOCAL_TEST')
    path=f'result-{attempt}-{status}.json'
    raw=json.dumps(payload, sort_keys=True).encode()
    (root/path).write_bytes(raw)
    return dict(r, artifacts=[dict(path=path, sha256=hashlib.sha256(raw).hexdigest(),
                                  evidence_class='LOCAL_TEST')])


class GOV02Plan(unittest.TestCase):
    def test_valid_freeze_and_digest(self):
        p=frozen(); self.assertEqual(p['state'],'FROZEN_PENDING_ADMISSION')
        self.assertEqual(p['digest'],g.plan_digest(p)); g.validate_plan(p)
    def test_missing_and_unknown(self):
        for key in plan():
            p=plan(); del p[key]
            with self.subTest(key=key), self.assertRaises(ValueError): g.validate_plan(p)
        p=plan(); p['trust']='authenticated'
        with self.assertRaises(ValueError): g.validate_plan(p)
    def test_duplicate_and_zero_ids(self):
        for tests in ([], [plan()['tests'][0]]*2):
            p=plan(); p['tests']=tests
            with self.assertRaises(ValueError): g.freeze_plan(p)
    def test_invalid_parent_cycle_and_requirement(self):
        for field,value in [('parent','T1'),('requirements',['UNKNOWN']),('applicability','GUESS')]:
            p=plan(); p['tests'][0][field]=value
            with self.subTest(field=field), self.assertRaises(ValueError): g.freeze_plan(p)
    def test_frozen_tampering_and_supersession(self):
        p=frozen(); p['tests'][0]['acceptance']='weakened'
        with self.assertRaises(ValueError): g.validate_plan(p)
        with self.assertRaises(ValueError): g.freeze_plan(frozen())


class GOV03Accounting(unittest.TestCase):
    def test_missing_and_zero_exit_are_pending(self):
        p=frozen()
        self.assertEqual(g.reconcile(p, [], Path('.'))['Pending'],1)
        with tempfile.TemporaryDirectory() as d:
            r=result(p,Path(d)); r['executed']=False
            self.assertEqual(g.reconcile(p,[r],Path(d))['Pass'],0)
    def test_duplicate_and_unexpected_fail_closed(self):
        p=frozen()
        with tempfile.TemporaryDirectory() as d:
            r=result(p,Path(d))
            for rows in ([r,r],[dict(r,test_id='alien')]):
                report=g.reconcile(p,rows,Path(d))
                self.assertTrue(report['issues']); self.assertEqual(report['Pass'],0)
    def test_history_repetitions_and_fail_preserved(self):
        p=frozen()
        with tempfile.TemporaryDirectory() as d:
            rows=[result(p,Path(d),'FAIL',1), result(p,Path(d),'PASS',2)]
            a=g.reconcile(p,rows,Path(d))
            self.assertEqual((a['Total'],a['Pass'],a['Fail'],a['Pending']),(1,1,0,0))
            self.assertEqual(a['repetitions'],1); self.assertEqual(a['historical_failures'],1)
    def test_all_execution_states_and_legacy_rejected(self):
        p=frozen()
        with tempfile.TemporaryDirectory() as d:
            for status in ['FAIL','PENDING','NOT_RUN','BLOCKED']:
                r=result(p,Path(d),status)
                report=g.reconcile(p,[r],Path(d))
                self.assertEqual(report['Fail'] if status=='FAIL' else report['Pending'],1)
            r=result(p,Path(d)); r['status']='SKIPPED'
            self.assertTrue(g.reconcile(p,[r],Path(d))['issues'])
    def test_parents_subtests_not_repetitions(self):
        p=plan(); sub=copy.deepcopy(p['tests'][0]); sub.update(id='T1/sub',parent='T1')
        p['tests'].append(sub); p=g.freeze_plan(p)
        report=g.reconcile(p,[],Path('.'))
        self.assertEqual((report['parents'],report['subtests'],report['repetitions']),(1,1,0))


class GOV04Evidence(unittest.TestCase):
    def test_valid_and_missing_artifacts(self):
        p=frozen()
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); r=result(p,root)
            self.assertEqual(g.reconcile(p,[r],root)['Pass'],1)
            (root/r['artifacts'][0]['path']).unlink()
            self.assertEqual(g.reconcile(p,[r],root)['Pending'],1)
    def test_wrong_digest_and_payload_binding(self):
        p=frozen()
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); r=result(p,root)
            r['artifacts'][0]['sha256']='0'*64
            self.assertTrue(g.reconcile(p,[r],root)['issues'])
            r=result(p,root); r['command']=['fabricated']
            self.assertTrue(g.reconcile(p,[r],root)['issues'])
    def test_each_execution_binding(self):
        p=frozen()
        with tempfile.TemporaryDirectory() as d:
            for key in ['source','plan_digest','profile','config_digest','dependency_digest',
                        'definition_digest','environment','executed','exit_code']:
                r=result(p,Path(d)); r[key]=None
                with self.subTest(key=key):
                    self.assertEqual(g.reconcile(p,[r],Path(d))['Pass'],0)
    def test_traversal_symlink_and_non_json(self):
        p=frozen()
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); r=result(p,root)
            for path in ['../escape','/tmp/escape']:
                r['artifacts'][0]['path']=path
                self.assertTrue(g.reconcile(p,[r],root)['issues'])
            r=result(p,root); target=root/'link'; target.symlink_to('/etc/hostname')
            r['artifacts'][0]['path']='link'
            self.assertTrue(g.reconcile(p,[r],root)['issues'])


class GOV05Traceability(unittest.TestCase):
    def test_supplied_authority_and_unknown_mapping(self):
        p=frozen(); self.assertEqual(g.traceability(p,authority(p)),[])
        self.assertTrue(g.traceability(p,dict(requirements=[],applicability={})))
        a=authority(p); a['requirements'][0]['build']='different'
        self.assertTrue(g.traceability(p,a))
    def test_exclusions_require_matching_authority(self):
        p=plan(); p['tests'][0].update(applicability='NOT_APPLICABLE_WITH_EVIDENCE',
                                     applicability_evidence='Master fixture ruling 1')
        p=g.freeze_plan(p); a=authority(p)
        self.assertTrue(g.traceability(p,a))
        a['applicability']['T1']={'decision':'NOT_APPLICABLE_WITH_EVIDENCE',
                                 'evidence':'Master fixture ruling 1'}
        self.assertEqual(g.traceability(p,a),[])
        report=g.reconcile(p,[],Path('.'))
        self.assertEqual(report['Total'],0); self.assertEqual(report['exclusions'],['T1'])


class GOV06Admission(unittest.TestCase):
    def test_complete_still_manual_no_actor_auth(self):
        p=frozen()
        with tempfile.TemporaryDirectory() as d:
            report=g.assess_admission(p,[result(p,Path(d))],Path(d),authority(p),p['source'],[])
            self.assertEqual(report['decision'],'MANUAL_MASTER_REQUIRED')
            self.assertFalse(report['formal_admission']); self.assertEqual(report['issues'],[])
    def test_missing_plan_results_dependencies_source_and_mapping(self):
        p=plan(); p['dependencies']=['previous']; p=g.freeze_plan(p)
        with tempfile.TemporaryDirectory() as d:
            r=result(p,Path(d))
            for rows,source,deps,a in [([],p['source'],[],authority(p)),
                    ([r],dict(commit='f'*40,tree='b'*40),['previous'],authority(p)),
                    ([r],p['source'],[],authority(p)),
                    ([r],p['source'],['previous'],dict(requirements=[],applicability={}))]:
                report=g.assess_admission(p,rows,Path(d),a,source,deps)
                self.assertEqual(report['decision'],'HOLD')
    def test_proposed_cannot_advance_and_real_fixture_rejected(self):
        with self.assertRaises(ValueError): g.assess_admission(plan(),[],Path('.'),{}, {},[])
        p=plan(); p['profile']='REAL'; p['requirements'][0]['profiles']=['REAL']; p=g.freeze_plan(p)
        with self.assertRaises(ValueError): g.fixture_admit(p,{'decision':'MANUAL_MASTER_REQUIRED'},'master')


class GOV07Baseline(unittest.TestCase):
    def test_protected_overlap_and_exact_exception(self):
        b=g.fixture_baseline('B1',frozen(),['fixture'],['receipt'])
        with self.assertRaises(ValueError): g.check_protected([b],'other',['fixture/a.py'],[])
        e=dict(baseline_id='B1',task_id='repair',paths=['fixture/a.py'],
               regressions=['T1'],reason='material defect',master_receipt='manual-fixture-1',
               scope='SYNTHETIC_FIXTURE',active=True)
        g.check_protected([b],'repair',['fixture/a.py'],[e])
        with self.assertRaises(ValueError): g.check_protected([b],'repair',['fixture/b.py'],[e])
        e['active']=False
        with self.assertRaises(ValueError): g.check_protected([b],'repair',['fixture/a.py'],[e])
    def test_baseline_does_not_invent_real_acceptance(self):
        p=plan(); p['profile']='REAL'; p['requirements'][0]['profiles']=['REAL']; p=g.freeze_plan(p)
        with self.assertRaises(ValueError): g.fixture_baseline('B1',p,['fixture'],['receipt'])
        with self.assertRaises(ValueError): g.fixture_baseline('B1',frozen(),['fixture'],[])


class GOV08OwnershipStore(unittest.TestCase):
    def test_overlap_duplicate_release_recovery_cas(self):
        with tempfile.TemporaryDirectory() as d:
            engine=OrchestratorEngine(OrchestratorStore(d)); stale=OrchestratorEngine(engine.store)
            engine.govern('assign',dict(task_id='A',owner='codex',paths=['fixture']))
            with self.assertRaises(StoreError): stale.govern('assign',dict(task_id='B',owner='cursor-cli',paths=['other']))
            for task,paths in [('A',['other']),('B',['fixture/a'])]:
                with self.assertRaises(ValueError): engine.govern('assign',dict(task_id=task,owner='cursor-cli',paths=paths))
            engine.govern('release',dict(task_id='A',owner='codex',reason='cancelled'))
            engine=OrchestratorEngine(engine.store)
            engine.govern('assign',dict(task_id='B',owner='cursor-cli',paths=['fixture/a']))
            self.assertEqual(engine.governance['assignments']['A']['state'],'CANCELLED')
    def test_journal_store_compatibility_and_failed_mutation(self):
        with tempfile.TemporaryDirectory() as d:
            engine=OrchestratorEngine(OrchestratorStore(d)); engine.init_task(task_id='task',title='fixture')
            engine.govern('propose',plan())
            before=(Path(d)/'bundle.json').read_bytes()
            with self.assertRaises(ValueError): engine.govern('propose',plan())
            self.assertEqual((Path(d)/'bundle.json').read_bytes(),before)
            loaded=OrchestratorEngine(engine.store)
            self.assertEqual(loaded.task.task_id,'task'); self.assertEqual(len(loaded.governance['history']),1)


class GOV09Reuse(unittest.TestCase):
    def test_qualified_unchanged_and_all_invalidation_reasons(self):
        old=dict(source={'commit':'a'*40,'tree':'b'*40}, paths={'fixture/a.py':'e'*40},
                 config_digest='c'*64,dependency_digest='d'*64,definition_digest='e'*64,
                 profile='SYNTHETIC_FIXTURE',environment='stdlib', evidence_class='LOCAL_TEST')
        new=copy.deepcopy(old); new['source']['commit']='f'*40
        self.assertEqual(g.assess_reuse(old,new)['decision'],'QUALIFIED_UNCHANGED_SCOPE')
        for key in ['paths','config_digest','dependency_digest','definition_digest','profile','environment']:
            changed=copy.deepcopy(new); changed[key]={} if key=='paths' else 'changed'
            self.assertEqual(g.assess_reuse(old,changed)['decision'],'REEXECUTE')
        old['evidence_class']='CI'; new['evidence_class']='CI'
        self.assertEqual(g.assess_reuse(old,new)['decision'],'REEXECUTE')
        self.assertEqual(g.assess_reuse({}, {})['decision'],'REEXECUTE')


class GOV10Workflow(unittest.TestCase):
    def test_persisted_workflow_and_deterministic_report(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); engine=OrchestratorEngine(OrchestratorStore(root/'store'))
            engine.govern('propose',plan()); engine.govern('freeze',dict(plan_id='fixture-S00'))
            p=engine.governance['plans']['fixture-S00']
            engine.govern('record-run',dict(plan_id=p['plan_id'],run_id='run1',results=[result(p,root)]))
            payload=dict(plan_id=p['plan_id'],authority=authority(p),source=p['source'],predecessors=[])
            assessed=engine.govern('assess',payload,artifact_root=root)
            self.assertEqual(assessed['decision'],'MANUAL_MASTER_REQUIRED')
            engine.govern('fixture-admit',dict(writer='codex',reviewer='antigravity',plan_id=p['plan_id'],master_receipt='fixture-Master-1'),artifact_root=root)
            engine.govern('baseline',dict(plan_id=p['plan_id'],baseline_id='B1',paths=['fixture'],evidence=['run1']),artifact_root=root)
            with self.assertRaises(ValueError): engine.govern('assign',dict(task_id='intruder',owner='codex',paths=['fixture/a.py']))
            first=engine.govern('report',{},artifact_root=root)
            engine=OrchestratorEngine(engine.store)
            self.assertEqual(first,engine.govern('report',{},artifact_root=root))
            self.assertFalse(first['formal_admission'])


class GOV10BoundaryRegression(unittest.TestCase):
    def setup_fixture(self, root):
        engine=OrchestratorEngine(OrchestratorStore(root/'store'))
        engine.govern('propose',plan()); engine.govern('freeze',dict(plan_id='fixture-S00'))
        p=engine.governance['plans']['fixture-S00']
        engine.govern('record-run',dict(plan_id=p['plan_id'],run_id='run1',results=[result(p,root)]))
        engine.govern('assess',dict(plan_id=p['plan_id'],authority=authority(p),source=p['source'],predecessors=[]),artifact_root=root)
        engine.govern('fixture-admit',dict(writer='codex',reviewer='antigravity',plan_id=p['plan_id'],master_receipt='Master-fixture-1'),artifact_root=root)
        engine.govern('baseline',dict(plan_id=p['plan_id'],baseline_id='B1',paths=['fixture'],evidence=['run1']),artifact_root=root)
        return engine

    def test_legacy_init_and_lane_cannot_bypass_protection(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); engine=self.setup_fixture(root)
            with self.assertRaises(ValueError):
                engine.init_task(task_id='intruder',title='bad',lane_id='bad',path_prefixes=['fixture/a.py'])
            engine.init_task(task_id='intruder',title='clean')
            with self.assertRaises(ValueError): engine.claim_lane('bad',['fixture/a.py'])

    def test_assignment_lane_identity_cannot_be_stolen(self):
        with tempfile.TemporaryDirectory() as d:
            engine=OrchestratorEngine(OrchestratorStore(d))
            engine.govern('assign',dict(task_id='A',owner='codex',paths=['fixture']))
            with self.assertRaises(ValueError):
                engine.init_task(task_id='intruder',title='bad',lane_id='assignment:A',path_prefixes=['other'])

    def test_real_manual_receipt_records_pending_only(self):
        with tempfile.TemporaryDirectory() as d:
            engine=OrchestratorEngine(OrchestratorStore(d)); p=plan()
            p['profile']='REAL'; p['requirements'][0]['profiles']=['REAL']
            engine.govern('propose',p); engine.govern('freeze',dict(plan_id=p['plan_id']))
            engine.govern('manual-receipt',dict(plan_id=p['plan_id'],receipt='Master review pointer',decision='PENDING'))
            self.assertEqual(engine.governance['plans'][p['plan_id']]['state'],'FROZEN_PENDING_ADMISSION')
            with self.assertRaises(ValueError):
                engine.govern('manual-receipt',dict(plan_id=p['plan_id'],receipt='actor:Master',decision='ADMITTED'))

    def test_corrected_execution_cannot_erase_duplicate_attempt(self):
        with tempfile.TemporaryDirectory() as d:
            p=frozen(); root=Path(d); r=result(p,root); later=result(p,root,attempt=2)
            report=g.reconcile(p,[r,r,later],root)
            self.assertEqual(report['Pass'],0); self.assertTrue(report['issues'])

    def test_repeated_arguments_are_legitimate(self):
        with tempfile.TemporaryDirectory() as d:
            p=frozen(); root=Path(d); r=result(p,root)
            r['command']=['fixture','x','x']; raw=json.dumps(dict({k:v for k,v in r.items() if k!='artifacts'},evidence_class='LOCAL_TEST')).encode()
            (root/r['artifacts'][0]['path']).write_bytes(raw)
            r['artifacts'][0]['sha256']=hashlib.sha256(raw).hexdigest()
            self.assertEqual(g.reconcile(p,[r],root)['Pass'],1)

    def test_definition_impact_lists_affected_regression(self):
        p=frozen()
        self.assertEqual(g.regression_impact(p,['fixture/a.py'],[])['required_tests'],['T1'])
        self.assertEqual(g.regression_impact(p,['other.py'],[])['required_tests'],[])
        self.assertEqual(g.regression_impact(p,[],['stdlib'])['required_tests'],['T1'])
        self.assertEqual(g.regression_impact(p,[],[],impact_known=False)['required_tests'],['T1'])

    def test_unknown_reuse_digests_never_qualified(self):
        metadata=dict(source=plan()['source'],paths={'fixture/a.py':'unknown'},
                      config_digest='unknown',dependency_digest='unknown',definition_digest='unknown',
                      profile='SYNTHETIC_FIXTURE',environment='stdlib',evidence_class='LOCAL_TEST')
        self.assertEqual(g.assess_reuse(metadata,metadata)['decision'],'REEXECUTE')

    def test_lifecycle_exception_revoke_and_atomic_failure(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); engine=self.setup_fixture(root)
            exception=dict(exception_id='X',baseline_id='B1',task_id='repair',paths=['fixture/a.py'],
                           regressions=['T1'],reason='verified fixture defect',master_receipt='Master-fixture-2')
            engine.govern('exception',exception)
            engine.govern('assign',dict(task_id='repair',owner='codex',paths=['fixture/a.py']))
            engine.govern('release',dict(task_id='repair',owner='codex',reason='completed'))
            engine.govern('revoke-exception',dict(exception_id='X'))
            with self.assertRaises(ValueError):
                engine.govern('assign',dict(task_id='other',owner='cursor-cli',paths=['fixture/a.py']))
            self.assertFalse(engine.governance['exceptions']['X']['active'])

    def test_replace_plan_and_baseline_preserves_history(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); engine=self.setup_fixture(root)
            p=plan(); p['plan_id']='fixture-S00-v2'; p['version']=2
            engine.govern('propose',p)
            engine.govern('freeze',dict(plan_id=p['plan_id']))
            p=engine.governance['plans'][p['plan_id']]
            engine.govern('record-run',dict(plan_id=p['plan_id'],run_id='run2',results=[result(p,root)]))
            engine.govern('assess',dict(plan_id=p['plan_id'],authority=authority(p),source=p['source'],predecessors=[]),artifact_root=root)
            engine.govern('fixture-admit',dict(writer='codex',reviewer='antigravity',plan_id=p['plan_id'],master_receipt='Master fixture replacement'),artifact_root=root)
            engine.govern('baseline',dict(plan_id=p['plan_id'],baseline_id='B2',paths=['fixture'],evidence=['run2']),artifact_root=root)
            engine.govern('replace-baseline',dict(baseline_id='B1',replacement_id='B2',master_receipt='Master fixture replacement',reviewer='antigravity'))
            engine.govern('supersede',dict(plan_id='fixture-S00',replacement_id=p['plan_id']))
            self.assertEqual(engine.governance['baselines']['B1']['superseded_by'],'B2')
            self.assertIn('run1',engine.governance['runs'])
            self.assertEqual(engine.governance['plans']['fixture-S00']['state'],'SUPERSEDED')

    def test_mutated_artifact_blocks_late_admission(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); engine=OrchestratorEngine(OrchestratorStore(root/'store'))
            engine.govern('propose',plan()); engine.govern('freeze',dict(plan_id='fixture-S00'))
            p=engine.governance['plans'][ 'fixture-S00']; r=result(p,root)
            engine.govern('record-run',dict(plan_id=p['plan_id'],run_id='r',results=[r]))
            engine.govern('assess',dict(plan_id=p['plan_id'],authority=authority(p),source=p['source'],predecessors=[]),artifact_root=root)
            (root/r['artifacts'][0]['path']).write_text('changed')
            with self.assertRaises(ValueError): engine.govern('fixture-admit',dict(writer='codex',reviewer='antigravity',plan_id=p['plan_id'],master_receipt='Master'),artifact_root=root)

    def test_corrupt_governance_history_fails_closed(self):
        with tempfile.TemporaryDirectory() as d:
            engine=OrchestratorEngine(OrchestratorStore(d)); engine.govern('propose',plan())
            path=Path(d)/'bundle.json'; data=json.loads(path.read_text()); data['governance']['history'][0]['action']='forged'
            path.write_text(json.dumps(data))
            with self.assertRaises(ValueError): OrchestratorEngine(engine.store)

    def test_cli_nonmutating_reports_and_incomplete_exit(self):
        from tools.engineering_orchestrator.cli import main
        import contextlib,io
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); store=root/'store'; payload=root/'input.json'; payload.write_text(json.dumps(plan()))
            def cli(action, data):
                payload.write_text(json.dumps(data))
                with contextlib.redirect_stdout(io.StringIO()):
                    return main(['stage',action,'--store',str(store),'--input',str(payload),'--artifact-root',str(root)])
            self.assertEqual(cli('propose',plan()),0)
            self.assertEqual(cli('freeze',dict(plan_id='fixture-S00')),0)
            p=OrchestratorEngine(OrchestratorStore(store)).governance['plans']['fixture-S00']
            before=(store/'bundle.json').read_bytes()
            self.assertEqual(cli('report',{}),0); self.assertEqual((store/'bundle.json').read_bytes(),before)
            self.assertEqual(cli('assess',dict(plan_id=p['plan_id'],authority=authority(p),source=p['source'],predecessors=[])),2)


class GOV04SourceAndCustody(unittest.TestCase):
    def test_real_git_source_and_blob_identity(self):
        import subprocess
        with tempfile.TemporaryDirectory() as d:
            root=Path(d)
            def git(*args):
                return subprocess.check_output(['git',*args],cwd=root,text=True,stderr=subprocess.DEVNULL).strip()
            git('init','-q'); git('config','user.name','Synthetic'); git('config','user.email','fixture@example.invalid')
            (root/'test.py').write_text('print(1)\n'); git('add','test.py'); git('commit','-qm','fixture')
            snapshot=g.inspect_source(root,['test.py'])
            self.assertEqual(snapshot['source'],dict(commit=git('rev-parse','HEAD'),tree=git('rev-parse','HEAD^{tree}')))
            self.assertEqual(snapshot['paths']['test.py'],git('rev-parse','HEAD:test.py'))
            (root/'test.py').write_text('dirty')
            with self.assertRaises(ValueError): g.inspect_source(root,['test.py'])
    def test_absent_git_and_traversal_fail_closed(self):
        with tempfile.TemporaryDirectory() as d:
            with self.assertRaises(ValueError): g.inspect_source(Path(d),['test.py'])
            with self.assertRaises(ValueError): g.inspect_source(Path(d),['../escape'])
    def test_governance_projection_tampering_is_detected(self):
        with tempfile.TemporaryDirectory() as d:
            engine=OrchestratorEngine(OrchestratorStore(d)); engine.govern('assign',dict(task_id='A',owner='codex',paths=['fixture']))
            path=Path(d)/'bundle.json'; data=json.loads(path.read_text()); data['governance']['assignments']['A']['owner']='cursor-cli'
            path.write_text(json.dumps(data))
            with self.assertRaises(ValueError): OrchestratorEngine(engine.store)
    def test_duplicate_json_keys_are_not_evidence(self):
        with self.assertRaises(ValueError): g.load_json_bytes(b'{"executed":false,"executed":true}')
    def test_real_assessment_requires_observed_source(self):
        p=plan(); p['profile']='REAL'; p['requirements'][0]['profiles']=['REAL']; p=g.freeze_plan(p)
        with tempfile.TemporaryDirectory() as d:
            root=Path(d)
            report=g.assess_admission(p,[result(p,root)],root,authority(p),p['source'],[])
            self.assertEqual(report['decision'],'HOLD')
            self.assertIn('source identity not observed from Git',report['issues'])


class GOV07CustodyRegression(unittest.TestCase):
    def test_attempt_two_without_predecessor_is_rejected(self):
        # Negative control (Master fixture-correction condition 4): attempt=2 on a new
        # plan without a required predecessor remains rejected. Does not relax GOV-04.
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); helper=GOV10BoundaryRegression(); engine=helper.setup_fixture(root)
            p=plan(); p['plan_id']='fixture-S00-v2-attempt2'; p['version']=2
            engine.govern('propose',p); engine.govern('freeze',dict(plan_id=p['plan_id']))
            p=engine.governance['plans'][p['plan_id']]; r=result(p,root,attempt=2)
            engine.govern('record-run',dict(plan_id=p['plan_id'],run_id='run2',results=[r]))
            engine.govern('assess',dict(plan_id=p['plan_id'],authority=authority(p),source=p['source'],predecessors=[]),artifact_root=root)
            with self.assertRaises(ValueError):
                engine.govern('fixture-admit',dict(writer='codex',reviewer='antigravity',plan_id=p['plan_id'],master_receipt='Master fixture'),artifact_root=root)

    def test_baseline_cannot_reference_incomplete_run_or_late_mutation(self):
        # Master-approved fixture correction (Bible §2.3): fixture-S00-v2 is a new plan
        # with no prior results, so the first execution must be attempt=1 (not attempt=2).
        # All custody assertions below are unchanged.
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); helper=GOV10BoundaryRegression(); engine=helper.setup_fixture(root)
            p=plan(); p['plan_id']='fixture-S00-v2'; p['version']=2
            engine.govern('propose',p); engine.govern('freeze',dict(plan_id=p['plan_id']))
            p=engine.governance['plans'][p['plan_id']]; r=result(p,root,attempt=1)
            engine.govern('record-run',dict(plan_id=p['plan_id'],run_id='run2',results=[r]))
            engine.govern('assess',dict(plan_id=p['plan_id'],authority=authority(p),source=p['source'],predecessors=[]),artifact_root=root)
            engine.govern('fixture-admit',dict(writer='codex',reviewer='antigravity',plan_id=p['plan_id'],master_receipt='Master fixture'),artifact_root=root)
            engine.govern('record-run',dict(plan_id=p['plan_id'],run_id='empty',results=[]))
            with self.assertRaises(ValueError):
                engine.govern('baseline',dict(plan_id=p['plan_id'],baseline_id='bad',paths=['fixture'],evidence=['empty']),artifact_root=root)
            (root/r['artifacts'][0]['path']).write_text('mutated after admission')
            with self.assertRaises(ValueError):
                engine.govern('baseline',dict(plan_id=p['plan_id'],baseline_id='bad2',paths=['fixture'],evidence=['run2']),artifact_root=root)


class GOV06IndependentBoundary(unittest.TestCase):
    def test_fixture_role_contract_positive_and_self_review_rejected(self):
        from project_agents.tools.control_plane import _has_trusted_gate_history
        self.assertFalse(_has_trusted_gate_history(Path('.'),{}))
        with tempfile.TemporaryDirectory() as d:
            root=Path(d); engine=OrchestratorEngine(OrchestratorStore(root/'store'))
            engine.govern('propose',plan()); engine.govern('freeze',dict(plan_id='fixture-S00'))
            p=engine.governance['plans']['fixture-S00']
            engine.govern('record-run',dict(plan_id=p['plan_id'],run_id='r',results=[result(p,root)]))
            engine.govern('assess',dict(plan_id=p['plan_id'],authority=authority(p),source=p['source'],predecessors=[]),artifact_root=root)
            payload=dict(plan_id=p['plan_id'],master_receipt='fixture authority',writer='codex',reviewer='codex')
            with self.assertRaises(ValueError): engine.govern('fixture-admit',payload,artifact_root=root)
            payload['reviewer']='antigravity'
            admitted=engine.govern('fixture-admit',payload,artifact_root=root)
            self.assertEqual(admitted['state'],'ADMITTED')
            self.assertEqual(engine.governance['receipts'][p['plan_id']]['attestation'],'UNATTESTED_FIXTURE')


class GOV08WriteBoundary(unittest.TestCase):
    def test_write_checks_require_active_exact_owner_and_scope(self):
        with tempfile.TemporaryDirectory() as d:
            engine=OrchestratorEngine(OrchestratorStore(d))
            engine.govern('assign',dict(task_id='A',owner='codex',paths=['fixture/a']))
            good=dict(task_id='A',owner='codex',paths=['fixture/a/x.py'])
            self.assertTrue(engine.govern('check-write',good)['allowed'])
            for row in [dict(good,owner='cursor-cli'),dict(good,paths=['fixture/b']),dict(good,task_id='B')]:
                with self.assertRaises(ValueError): engine.govern('check-write',row)
            engine.govern('release',dict(task_id='A',owner='codex',reason='completed'))
            with self.assertRaises(ValueError): engine.govern('check-write',good)
    def test_projection_without_history_rejected(self):
        value=g.empty_governance(); value['assignments']['forged']={'owner':'codex'}
        with self.assertRaises(ValueError): g.validate_governance(value)


class GOV05PublicMetadata(unittest.TestCase):
    def test_public_requirement_and_build_ownership_are_metadata_only(self):
        root=Path(__file__).resolve().parents[2]
        register=(root/'Platform_Master_Build_Sequence_Register_v1.0.md').read_text()
        rtm=(root/'project_documentation/Platform_08_Requirements_Traceability.md').read_text()
        self.assertIn('REQ-INF-013', next(line for line in register.splitlines() if line.startswith('| BUILD-011 |')))
        owner=next(line for line in rtm.splitlines() if line.startswith('| REQ-INF-013 |'))
        document=next(part for part in owner.split('`') if part.startswith('Platform_') and part.endswith('.md'))
        p=plan(); p['requirements']=[dict(id='REQ-INF-013',document=document,build='BUILD-011',phase='P1',profiles=['SYNTHETIC_FIXTURE'])]
        p['tests'][0]['requirements']=['REQ-INF-013']; p=g.freeze_plan(p)
        self.assertEqual(g.traceability(p,authority(p)),[])
        self.assertEqual(p['profile'],'SYNTHETIC_FIXTURE')
        # Source metadata is not native execution, evidence, or actual catalogue adjudication.
        self.assertEqual(g.reconcile(p,[],root)['Pending'],1)


class GOV08RegistryRecovery(unittest.TestCase):
    def test_lane_projection_cannot_diverge_from_assignment(self):
        with tempfile.TemporaryDirectory() as d:
            engine=OrchestratorEngine(OrchestratorStore(d)); engine.govern('assign',dict(task_id='A',owner='codex',paths=['fixture']))
            path=Path(d)/'bundle.json'; data=json.loads(path.read_text())
            data['lanes'][0]['active']=False; path.write_text(json.dumps(data))
            with self.assertRaises(ValueError): OrchestratorEngine(engine.store)
    def test_circular_plan_dependencies_do_not_freeze(self):
        with tempfile.TemporaryDirectory() as d:
            engine=OrchestratorEngine(OrchestratorStore(d)); a=plan(); a['dependencies']=['B']
            b=plan(); b.update(plan_id='B',stage='S01',dependencies=[a['plan_id']])
            engine.govern('propose',a); engine.govern('propose',b)
            with self.assertRaises(ValueError): engine.govern('freeze',dict(plan_id=a['plan_id']))


class GOV05MalformedAuthority(unittest.TestCase):
    def test_malformed_authority_remains_unresolved(self):
        p=frozen()
        for metadata in [None, {'requirements':None}, {'requirements':[{'id':[]}]}]:
            with self.subTest(metadata=metadata):
                self.assertTrue(g.traceability(p,metadata))
    def test_unknown_reuse_class_remains_conservative(self):
        item=dict(source=plan()['source'],paths={'fixture/a.py':'e'*40},
                  config_digest='c'*64,dependency_digest='d'*64,definition_digest='e'*64,
                  profile='SYNTHETIC_FIXTURE',environment='stdlib',evidence_class='INVENTED')
        self.assertEqual(g.assess_reuse(item,item)['decision'],'REEXECUTE')
