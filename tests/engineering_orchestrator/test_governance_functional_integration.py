"""Supplemental frozen GOV04 engineering controls; stdlib only."""
import contextlib
import copy
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from tests.engineering_orchestrator.test_governance_functional_closure import tree_plan, receipt, evaluated_plan, observations
from tests.engineering_orchestrator.test_stage_governance import plan, authority
from tools.engineering_orchestrator import stage_governance as g
from tools.engineering_orchestrator.cli import main
from tools.engineering_orchestrator.engine import OrchestratorEngine
from tools.engineering_orchestrator.store import OrchestratorStore


class GOV04IntegratedControls(unittest.TestCase):
    def test_excluded_parent_cannot_hide_required_descendant(self):
        p=plan();p['tests'][0].update(applicability='NOT_APPLICABLE_WITH_EVIDENCE',applicability_evidence='synthetic parent exclusion')
        c=copy.deepcopy(p['tests'][0]);c.update(id='child',parent='T1',applicability='REQUIRED',applicability_evidence='');p['tests'].append(c);p=g.freeze_plan(p)
        a=authority(p);a['applicability']['T1']={'decision':'NOT_APPLICABLE_WITH_EVIDENCE','evidence':'synthetic parent exclusion'}
        self.assertTrue(g.traceability(p,a))
    def test_incomplete_master_request_cli_is_hold(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);e=OrchestratorEngine(OrchestratorStore(root/'store'));e.govern('propose',plan());e.govern('freeze',{'plan_id':'fixture-S00'});p=e.governance['plans']['fixture-S00'];e.govern('assess',dict(plan_id=p['plan_id'],authority=authority(p),source=p['source'],predecessors=[]),artifact_root=root)
            file=root/'request.json';file.write_text(json.dumps({'plan_id':p['plan_id']}));out=io.StringIO()
            with contextlib.redirect_stdout(out):code=main(['stage','master-request','--store',str(root/'store'),'--artifact-root',str(root),'--input',str(file)])
            self.assertEqual(code,2);self.assertEqual(json.loads(out.getvalue())['decision'],'HOLD')
    def test_retry_identity_is_bounded_by_actual_inventory(self):
        p=g.freeze_plan(plan())
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);a=g.reconcile(p,[receipt(p,root,attempt=100000)],root);self.assertEqual(a['Pending'],1)
    def test_tampered_observation_envelope_blocks(self):
        p=evaluated_plan()
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);r=receipt(p,root,observations=observations(root));r['observations']['assertions'][0]['observed']=9
            self.assertEqual(g.reconcile(p,[r],root)['Pass'],0)
    def test_observation_symlink_rejected(self):
        p=evaluated_plan()
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);o=observations(root);(root/'link').symlink_to(root/'binary');o['artifacts'][0]['path']='link'
            self.assertEqual(g.reconcile(p,[receipt(p,root,observations=o)],root)['Pass'],0)
    def test_nonfinite_and_bool_numeric_observations_rejected(self):
        p=evaluated_plan()
        with tempfile.TemporaryDirectory() as d:
            root=Path(d)
            for v in [True,float('nan'),float('inf')]:
                with self.subTest(value=str(v)):
                    o=observations(root);o['assertions'][0]['observed']=v
                    self.assertEqual(g.reconcile(p,[receipt(p,root,observations=o)],root)['Pass'],0)
    def test_file_sync_failure_releases_store_lock_and_preserves_bundle(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);s=OrchestratorStore(root);e=OrchestratorEngine(s);e.init_task(task_id='legacy',title='fixture');before=(root/'bundle.json').read_bytes()
            with patch('tools.engineering_orchestrator.store.os.fsync',side_effect=OSError('synthetic fsync fault')):
                with self.assertRaises(OSError):e.persist()
            self.assertEqual((root/'bundle.json').read_bytes(),before);self.assertFalse(list(root.glob('*.tmp')))
            e=OrchestratorEngine(s);e.persist();self.assertEqual(e.generation,2)
    def test_store_lock_symlink_refused(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);foreign=root/'foreign';foreign.write_text('unchanged');(root/'.bundle.lock').symlink_to(foreign)
            e=OrchestratorEngine(OrchestratorStore(root))
            with self.assertRaises(OSError):e.init_task(task_id='A',title='fixture')
            self.assertEqual(foreign.read_text(),'unchanged');self.assertFalse((root/'bundle.json').exists())
    def test_integrated_nested_retry_requirement_and_evidence_workflow(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);e=OrchestratorEngine(OrchestratorStore(root/'store'));p=tree_plan();p['state']='PROPOSED';p['digest']='';e.govern('propose',p);e.govern('freeze',{'plan_id':p['plan_id']});p=e.governance['plans'][p['plan_id']]
            def record(run,rows):return e.govern('record-run',dict(plan_id=p['plan_id'],run_id=run,results=rows),artifact_root=root)
            first=record('failed',[receipt(p,root,x,status='FAIL' if x=='leaf' else 'PASS') for x in ['T1','child','leaf']]);self.assertEqual(first['Pass'],0)
            corrected=record('corrected',[receipt(p,root,'leaf',attempt=2)]);self.assertEqual((corrected['Pass'],corrected['historical_failures'],corrected['repetitions']),(3,1,1))
            inputs=dict(plan_id=p['plan_id'],authority=authority(p),source=p['source'],predecessors=[])
            self.assertEqual(e.govern('assess',inputs,artifact_root=root)['decision'],'MANUAL_MASTER_REQUIRED')
            request=e.govern('master-request',{'plan_id':p['plan_id']},artifact_root=root)
            (root/'leaf-2-PASS.json').unlink()
            with self.assertRaises(ValueError):e.govern('external-receipt',dict(plan_id=p['plan_id'],record=dict(receipt_id='stale',issuer='claimed',decision='APPROVE',request_digest=request['request_digest'])),artifact_root=root)
            # Restoring the same evidence bytes recovers the same bounded assessment.
            receipt(p,root,'leaf',attempt=2)
            newer=copy.deepcopy(inputs);r=copy.deepcopy(newer['authority']['requirements'][0]);r['id']='REQ-NEW';newer['authority']['requirements'].append(r)
            self.assertEqual(e.govern('assess',newer,artifact_root=root)['decision'],'HOLD')
            e.govern('assess',inputs,artifact_root=root)
            e.govern('fixture-admit',dict(plan_id=p['plan_id'],writer='codex',reviewer='antigravity',master_receipt='LOGICAL_FIXTURE_ONLY'),artifact_root=root)
            e.govern('baseline',dict(plan_id=p['plan_id'],baseline_id='B',paths=['fixture'],evidence=['failed','corrected']),artifact_root=root)
            with self.assertRaises(ValueError):e.govern('assign',dict(task_id='unrelated',owner='cursor-cli',paths=['fixture']))
            exception=dict(exception_id='fix',baseline_id='B',task_id='repair',paths=['fixture/a.py'],regressions=['T1','child','leaf'],reason='synthetic verified defect',master_receipt='FIXTURE_ONLY')
            bad=dict(exception,regressions=['T1'])
            with self.assertRaises(ValueError):e.govern('exception',bad)
            e.govern('exception',exception);e.govern('assign',dict(task_id='repair',owner='codex',paths=['fixture/a.py']))
            self.assertTrue(e.govern('check-write',dict(task_id='repair',owner='codex',paths=['fixture/a.py']))['allowed'])
            e.govern('release',dict(task_id='repair',owner='codex',reason='completed'))
            old=dict(source=p['source'],paths={'fixture/a.py':'e'*40},config_digest=p['config_digest'],dependency_digest=p['dependency_digest'],definition_digest='e'*64,profile=p['profile'],environment='stdlib-fixture',evidence_class='LOCAL_TEST')
            self.assertEqual(e.govern('reuse',dict(old=old,new=old))['decision'],'QUALIFIED_UNCHANGED_SCOPE')
            before=(root/'store/bundle.json').read_bytes();a=e.govern('report',{},artifact_root=root);b=e.govern('report',{},artifact_root=root);self.assertEqual(a,b);self.assertEqual((root/'store/bundle.json').read_bytes(),before);self.assertFalse(a['formal_admission'])
            restored=OrchestratorEngine(e.store);self.assertEqual(restored.govern('report',{},artifact_root=root),a)
