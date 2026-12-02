"""End-to-end local CLI demonstration using only disposable synthetic fixtures."""
import contextlib
import hashlib
import io
import json
from pathlib import Path
import tempfile
import unittest

from tools.engineering_orchestrator.cli import main
from tests.engineering_orchestrator.test_stage_governance import authority, plan, result


class GOV10CLIWorkflow(unittest.TestCase):
    def test_complete_synthetic_cli_workflow(self):
        with tempfile.TemporaryDirectory() as temporary:
            root=Path(temporary); store=root/'store'; input_path=root/'input.json'
            def cli(action, payload, expected=0):
                input_path.write_text(json.dumps(payload), encoding='utf-8')
                output=io.StringIO(); error=io.StringIO()
                with contextlib.redirect_stdout(output), contextlib.redirect_stderr(error):
                    code=main(['stage', action, '--store', str(store), '--input', str(input_path),
                               '--artifact-root', str(root)])
                self.assertEqual(code,expected,(action,output.getvalue(),error.getvalue()))
                return json.loads(output.getvalue()) if output.getvalue() else None
            proposed=cli('propose',plan())
            self.assertEqual(proposed['state'],'PROPOSED')
            p=cli('freeze',dict(plan_id=proposed['plan_id']))
            self.assertEqual(p['state'],'FROZEN_PENDING_ADMISSION')
            cli('record-run',dict(plan_id=p['plan_id'],run_id='missing',results=[]),2)
            request=dict(plan_id=p['plan_id'],authority=authority(p),source=p['source'],predecessors=[])
            self.assertEqual(cli('assess',request,2)['decision'],'HOLD')
            # A later complete run preserves the original missing execution record.
            accounting=cli('record-run',dict(plan_id=p['plan_id'],run_id='observed',results=[result(p,root)]))
            self.assertEqual((accounting['Total'],accounting['Pass'],accounting['Fail'],accounting['Pending']),(1,1,0,0))
            assessment=cli('assess',request)
            self.assertEqual(assessment['decision'],'MANUAL_MASTER_REQUIRED')
            self.assertFalse(assessment['formal_admission'])
            cli('fixture-admit',dict(plan_id=p['plan_id'],master_receipt='SYNTHETIC: Master admission',
                                     writer='codex',reviewer='antigravity'))
            cli('baseline',dict(plan_id=p['plan_id'],baseline_id='fixture-baseline',paths=['fixture'],evidence=['observed']))
            cli('assign',dict(task_id='unrelated',owner='codex',paths=['fixture/a.py']),1)
            before=hashlib.sha256((store/'bundle.json').read_bytes()).hexdigest()
            first=cli('report',{}); second=cli('report',{})
            self.assertEqual(first,second); self.assertFalse(first['formal_admission'])
            self.assertEqual(before,hashlib.sha256((store/'bundle.json').read_bytes()).hexdigest())
            saved=json.loads((store/'bundle.json').read_text())
            self.assertIn('missing',saved['governance']['runs'])
            self.assertEqual(len(saved['governance']['baselines']),1)
