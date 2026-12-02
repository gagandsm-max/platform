"""Additional GOV04 edge predicates frozen before execution."""
import copy
import multiprocessing
from pathlib import Path
import tempfile
import unittest
from tests.engineering_orchestrator.test_governance_functional_closure import receipt, evaluated_plan, observations, tree_plan
from tests.engineering_orchestrator.test_stage_governance import plan
from tools.engineering_orchestrator import stage_governance as g
from tools.engineering_orchestrator.engine import OrchestratorEngine
from tools.engineering_orchestrator.store import OrchestratorStore


def hold_store_lock(directory,ready):
    with OrchestratorStore(directory)._mutation_lock():
        ready.send('LOCKED')
        ready.recv()


class GOV04EvidenceEdges(unittest.TestCase):
    def test_excluded_root_does_not_skip_required_subtree_accounting(self):
        p=tree_plan();p['state']='PROPOSED';p['digest']='';p['tests'][0].update(applicability='NOT_APPLICABLE_WITH_EVIDENCE',applicability_evidence='synthetic exclusion');p=g.freeze_plan(p)
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);v=g.reconcile(p,[receipt(p,root,'child')],root)
            self.assertEqual(v['Pass'],0);self.assertEqual(v['Pending'],2);self.assertEqual(v['states']['child'],'PENDING')
    def test_setup_exit_failure_without_observed_failed_assertion_is_incomplete(self):
        p=evaluated_plan()
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);o=observations(root)
            for a in o['assertions']:a['status']='PENDING'
            v=g.reconcile(p,[receipt(p,root,status='FAIL',observations=o)],root)
            self.assertEqual((v['Fail'],v['Pending']),(0,1))
    def test_assertion_failure_with_remaining_pending_is_verified_failure(self):
        p=evaluated_plan()
        with tempfile.TemporaryDirectory() as d:
            root=Path(d);o=observations(root);o['assertions'][0].update(status='FAIL',observed=11);o['assertions'][1]['status']='PENDING'
            self.assertEqual(g.reconcile(p,[receipt(p,root,status='FAIL',observations=o)],root)['Fail'],1)
    def test_process_death_releases_store_lock_without_inode_replacement(self):
        ctx=multiprocessing.get_context('spawn')
        with tempfile.TemporaryDirectory() as d:
            receive,send=ctx.Pipe();child=ctx.Process(target=hold_store_lock,args=(d,send))
            try:
                child.start();self.assertTrue(receive.poll(10));self.assertEqual(receive.recv(),'LOCKED');inode=(Path(d)/'.bundle.lock').stat().st_ino
                child.terminate();child.join(10);self.assertFalse(child.is_alive())
                e=OrchestratorEngine(OrchestratorStore(d));e.init_task(task_id='recovered',title='fixture');self.assertEqual(e.generation,1);self.assertEqual((Path(d)/'.bundle.lock').stat().st_ino,inode)
            finally:
                if child.is_alive():child.terminate();child.join()
                receive.close();send.close()
