"""GOV04 authority-change baseline regression, frozen synthetic control."""
import copy
from pathlib import Path
import tempfile
import unittest
from tests.engineering_orchestrator.test_stage_governance import plan, authority, result
from tools.engineering_orchestrator.engine import OrchestratorEngine
from tools.engineering_orchestrator.store import OrchestratorStore


class GOV04AuthorityRevision(unittest.TestCase):
    def test_historical_fixture_admission_cannot_bypass_new_mandatory_requirement(self):
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);e=OrchestratorEngine(OrchestratorStore(root/'store'));e.govern('propose',plan());e.govern('freeze',dict(plan_id='fixture-S00'));p=e.governance['plans']['fixture-S00']
            e.govern('record-run',dict(plan_id=p['plan_id'],run_id='run',results=[result(p,root)]),artifact_root=root)
            inputs=dict(plan_id=p['plan_id'],authority=authority(p),source=p['source'],predecessors=[])
            e.govern('assess',inputs,artifact_root=root);e.govern('fixture-admit',dict(plan_id=p['plan_id'],writer='codex',reviewer='antigravity',master_receipt='SYNTHETIC_ONLY'),artifact_root=root)
            newer=copy.deepcopy(inputs);extra=copy.deepcopy(newer['authority']['requirements'][0]);extra['id']='REQ-NEW';newer['authority']['requirements'].append(extra)
            self.assertEqual(e.govern('assess',newer,artifact_root=root)['decision'],'HOLD')
            before=(root/'store/bundle.json').read_bytes()
            with self.assertRaises(ValueError):e.govern('baseline',dict(plan_id=p['plan_id'],baseline_id='stale',paths=['fixture'],evidence=['run']),artifact_root=root)
            self.assertEqual((root/'store/bundle.json').read_bytes(),before)
