"""Profile controls are mocked; no actual Docker/lab operation."""
import sys
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'poc_lab'))
from types import SimpleNamespace
from unittest.mock import Mock,patch
import tempfile
import unittest
import host_controller as host
import runtime

class IdentityReadiness(unittest.TestCase):
    def config(self,identity=True):
        services={'core':{'healthcheck':{'test':['CMD','true']}}}
        if identity:
            services.update({name:{'profiles':['identity'],'healthcheck':{'test':['CMD','true']}} for name in ('keycloak','keycloak-postgres','keycloak-proxy')})
            services['identity-seed']={'profiles':['identity']}
        return {'services':services}

    def test_identity_observer_selects_both_profiles_and_preserves_required_services(self):
        session=SimpleNamespace(config=self.config())
        with patch.object(host,'require_session'),patch.object(host.subprocess,'run',return_value=Mock(stdout=b'[]',returncode=0)) as run:
            observed=host.observe(session)
            args=run.call_args.args[0]
            self.assertEqual(['dev','identity'],[args[i+1] for i,a in enumerate(args) if a=='--profile'])
            self.assertIn('keycloak-proxy',observed['required']);self.assertIn('identity-seed',observed['completed'])

    def test_start_and_observe_have_same_identity_profiles_under_live_lease(self):
        with tempfile.NamedTemporaryFile() as lease_file:
            backend=runtime.Docker();backend.approved=True;backend.lease=SimpleNamespace(fd=lease_file.fileno(),path=Path(lease_file.name))
            with patch.object(runtime.subprocess,'run',return_value=Mock(returncode=0,stdout=b'')) as run:
                backend.mutate(self.config(),['up','-d'])
                args=run.call_args.args[0]
                self.assertEqual(['dev','identity'],[args[i+1] for i,a in enumerate(args) if a=='--profile'])
                self.assertEqual(['up','-d'],args[-2:])

    def test_dev_only_stays_dev_and_does_not_enable_arbitrary_profiles(self):
        config=self.config(False);config['services']['other']={'profiles':['ha','scale','security']}
        with patch.object(host,'require_session'),patch.object(host.subprocess,'run',return_value=Mock(stdout=b'[]',returncode=0)) as run:
            host.observe(SimpleNamespace(config=config))
            args=run.call_args.args[0]
            self.assertEqual(['dev'],[args[i+1] for i,a in enumerate(args) if a=='--profile'])
