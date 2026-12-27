"""Wave1 adversarial fixtures; all Docker, TLS and host-port calls are mocked."""
import json
from pathlib import Path
import tempfile
import sys
from types import SimpleNamespace
import unittest
from unittest.mock import Mock, patch
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/"poc_lab"))
from clients import Blocked
from wave1_assertions import evaluate
import wave1_host as host


class Wave1Assertions(unittest.TestCase):
    def env(self):
        return {"config": {"services": {"core": {"environment": {"PLATFORM_SENSOR_CONTROL_DEV_BOOTSTRAP_ENROLLMENT": "true"}}}},
                "environments": {s: ["TEST=synthetic", "PLATFORM_SENSOR_CONTROL_DEV_BOOTSTRAP_ENROLLMENT=true"] for s in ("postgres", "clickhouse", "valkey", "core")},
                "lab_env": "TEST=synthetic\n", "core_logs": json.dumps({"component": "platform-core", "message": "Dev Sensor enrollment bootstrap: enrolled sensorId=sensor-net-01 role=NETWORK"})}

    def test_effective_env_file_and_all_services_must_be_examined_without_echo(self):
        good = evaluate("wave1-config", self.env())
        self.assertEqual(0, good["default_password_marker_occurrences"])
        self.assertTrue(good["bootstrap_enabled"])
        self.assertTrue(good["bootstrap_mechanism_observed"])
        self.assertNotIn("synthetic", json.dumps(good))
        for changed in ({"lab_env": "PASS=change_in_prod"}, {"environments": {}},
                        {"environments": {"core": ["PASS=synthetic"]}}, {"core_logs": ""}):
            args = {**self.env(), **changed}
            if changed.get("core_logs") == "":
                self.assertFalse(evaluate("wave1-config", args)["bootstrap_mechanism_observed"])
            else:
                with self.assertRaises((ValueError, AssertionError)): evaluate("wave1-config", args)

    def test_port_bindings_need_every_actual_container_loopback_and_zero_port80(self):
        payload = {"port_bindings": {"core": {"8443/tcp": [{"HostIp": "127.0.0.1", "HostPort": "38443"}]},
                                     "ui": {"443/tcp": [{"HostIp": "127.0.0.1", "HostPort": "33000"}]}}, "port80_lines": 0}
        self.assertEqual(2, evaluate("wave1-ports", payload)["loopback_bindings"])
        for changed in ({"port_bindings": {}}, {"port80_lines": 1}, {"port80_lines": False},
                        {"port_bindings": {"core": {"8443/tcp": [{"HostIp": "0.0.0.0", "HostPort": "38443"}]}}}):
            with self.assertRaises((ValueError, AssertionError)): evaluate("wave1-ports", {**payload, **changed})


class Wave1Collector(unittest.TestCase):
    def session(self, root):
        from guard import OWNER, RUN
        labels = {OWNER: "poc-lab", RUN: "fixture", "com.docker.compose.project": "poc-lab"}
        session = SimpleNamespace(run="fixture", private_root=root, config={"services": {
            s: {"container_name": "poc-lab-fixture-" + s} for s in ("postgres", "clickhouse", "valkey", "core", "ui")}},
            source_binding=Mock())
        session.source_binding.harness_root = host.REPO
        rows = [{"kind": "container", "id": "id-" + s, "name": "poc-lab-fixture-" + s, "labels": labels} for s in session.config["services"]]
        session.inspect = Mock(return_value=(rows, rows))
        session.act = Mock()
        return session

    def test_no_lease_no_docker_or_file_reads(self):
        with patch.object(host.subprocess, "run") as run:
            with self.assertRaises(Blocked): host.collect_wave(None, Path("/missing"), ("POC-SEC-05",))
            run.assert_not_called()

    def test_config_collector_real_fixed_inspect_paths_but_no_secret_output(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp); (root / "lab.env").write_text("PASS=private-fixture\n"); (root / "lab.env").chmod(0o600)
            session = self.session(root)
            def result(argv, **kwargs):
                if argv[1] == "inspect":
                    return SimpleNamespace(returncode=0, stdout=b'["PASS=private-fixture","PLATFORM_SENSOR_CONTROL_DEV_BOOTSTRAP_ENROLLMENT=true"]', stderr=b"")
                return SimpleNamespace(returncode=0, stdout=b'', stderr=b"")
            with patch.object(host, "require_session"), patch.object(host.subprocess, "run", side_effect=result) as run, patch.object(host, "assert_in_container", return_value=(0, {"default_password_marker_occurrences": 0, "bootstrap_enabled": True, "bootstrap_present": True, "bootstrap_mechanism_observed": False, "environment_sources": 4, "lab_env_examined": True})):
                rows = host.collect_wave(session, root, ("POC-SEC-05", "POC-SEC-06"))
                self.assertEqual(2, len(rows))
                self.assertTrue(all(r["parent_case_outcome"] == "NOT_RUN" for r in rows))
                self.assertNotIn("private-fixture", json.dumps(rows))
                self.assertTrue(any(call.args[0][1] == "inspect" for call in run.call_args_list))
                session.act.assert_not_called()

    def test_missing_or_changing_container_identity_refuses_before_inspect(self):
        with tempfile.TemporaryDirectory() as temp:
            session = self.session(Path(temp)); session.inspect.return_value = ([], [])
            with patch.object(host, "require_session"), patch.object(host.subprocess, "run") as run:
                with self.assertRaises(Blocked): host.inspect_field(session, "core", "environment")
                run.assert_not_called()

    def test_unknown_case_or_duplicate_is_not_silently_omitted(self):
        with patch.object(host, "require_session"):
            for cases in (("POC-PRV-01",), ("POC-SEC-05", "POC-SEC-05")):
                with self.assertRaises(Blocked): host.collect_wave(Mock(), Path("/private"), cases)

class Wave1Transport(unittest.TestCase):
    def test_actual_protocol_controls_have_same_endpoint_positive_and_peer_negative(self):
        import ssl
        import wave1_capture as tls
        def handshake(host,port,ctx):
            if ctx is not None:
                error=ssl.SSLError(1,"fixture");error.reason="TLSV1_ALERT_PROTOCOL_VERSION";raise error
            secure=Mock();secure.__enter__=Mock(return_value=secure);secure.__exit__=Mock(return_value=False)
            secure.version.return_value="TLSv1.3"
            return secure
        raw=Mock();raw.__enter__=Mock(return_value=raw);raw.__exit__=Mock(return_value=False)
        raw.recv.return_value=b"HTTP/1.1 400 Bad Request\r\n\r\nHTTPS required"
        with patch.object(tls,"context",side_effect=lambda old=None:old),patch.object(tls,"handshake",side_effect=handshake) as connect,patch.object(tls.socket,"create_connection",return_value=raw):
            result=tls.evaluate({"mode":"wave1-tls","payload":{}})
            self.assertEqual(4,result["old_tls_peer_alerts"])
            self.assertEqual(2,result["plaintext_refused_endpoints"])
            self.assertEqual(6,connect.call_count)

    def test_local_tls_limit_and_plaintext_auth_denial_are_not_protocol_policy(self):
        import ssl
        import wave1_capture as tls
        secure=Mock();secure.__enter__=Mock(return_value=secure);secure.__exit__=Mock(return_value=False);secure.version.return_value="TLSv1.3"
        error=ssl.SSLError(1,"fixture local failure");error.reason="NO_CIPHERS_AVAILABLE"
        with patch.object(tls,"context"),patch.object(tls,"handshake",side_effect=[secure,error]):
            with self.assertRaises(Blocked):tls.evaluate({"mode":"wave1-tls","payload":{}})
        def peer(host,port,ctx):
            if ctx is not None:
                alert=ssl.SSLError(1,"fixture");alert.reason="TLSV1_ALERT_PROTOCOL_VERSION";raise alert
            return secure
        plain=Mock();plain.__enter__=Mock(return_value=plain);plain.__exit__=Mock(return_value=False)
        plain.recv.return_value=b"HTTP/1.1 401 Unauthorized\r\n\r\n"
        with patch.object(tls,"context",side_effect=lambda old=None:old),patch.object(tls,"handshake",side_effect=peer),patch.object(tls.socket,"create_connection",return_value=plain):
            with self.assertRaises(Blocked):tls.evaluate({"mode":"wave1-tls","payload":{}})

    def test_deploy_cannot_round_late_to300s_or_invent_warm_images(self):
        cache={s:{"confirmed":True,"image_id":"sha256:"+"a"*64} for s in ("postgres","clickhouse","kafka","valkey","core","ui","sensor-net")}
        base={"elapsed_seconds":300,"cache_before":cache,"cache_after":cache,"expected_services":list(cache),"initial_owned_count":0,"ready":True}
        self.assertTrue(evaluate("wave1-deploy",base)["warm_300s_bound_met"])
        self.assertFalse(evaluate("wave1-deploy",{**base,"elapsed_seconds":300.0001})["warm_300s_bound_met"])
        self.assertFalse(evaluate("wave1-deploy",{**base,"cache_before":{}})["cache_warm_confirmed"])
        for update in ({"elapsed_seconds":float("nan")},{"initial_owned_count":False},{"initial_owned_count":1},{"ready":False}):
            with self.assertRaises(ValueError):evaluate("wave1-deploy",{**base,**update})

    def test_unrecognised_collector_refuses_before_admission_even_in_enabled_fixture(self):
        import first_session
        binding=Mock()
        with patch.object(first_session,"LIVE_ENABLED",True),patch.object(first_session,"admitted_session") as session:
            with self.assertRaises(Blocked):first_session.prepared_session(binding,"fixture",Path("/config"),Path("/private"),1,("unknown",))
            session.assert_not_called();binding.verify.assert_not_called()

class Wave1Custody(unittest.TestCase):
    def test_tls_identity_mount_does_not_replace_helper_cleanup_identity(self):
        import host_controller as controller
        from guard import OWNER, RUN
        with tempfile.TemporaryDirectory() as temp:
            root=Path(temp)
            (root/'certs').mkdir()
            for filename in ('ca.crt','sensor-net.crt','sensor-net.key'):
                file=root/'certs'/filename;file.write_text('synthetic');file.chmod(0o600)
            labels={OWNER:'poc-lab',RUN:'fixture','com.docker.compose.project':'poc-lab'}
            session=SimpleNamespace(run='fixture',private_root=root,source_binding=Mock(),
                config={'networks':{'platform_net':{'name':'poc-lab-fixture-net'}}},backend=Mock())
            session.source_binding.harness_root=controller.REPO
            session.backend.inventory.return_value=[{'kind':'network','name':'poc-lab-fixture-net','labels':labels,'consumers':[]}]
            output={'assertion':'PASS','actual':{'ui_tls_positive':True,'core_tls_positive':True,'old_tls_peer_alerts':4,'plaintext_refused_endpoints':2}}
            with patch.object(controller,'require_session'),patch.object(controller,'remove_helper') as cleanup,patch.object(controller.subprocess,'run',return_value=SimpleNamespace(returncode=0,stdout=json.dumps(output).encode(),stderr=b'')) as run:
                controller.assert_in_container(session,'wave1-tls',{},transport_ca=root/'certs/ca.crt')
                argv=run.call_args.args[0]
                self.assertEqual(argv[argv.index('--name')+1],cleanup.call_args.args[1])
                self.assertNotIn('ca.key',' '.join(argv))
                self.assertTrue(any('/poc/sensor.key:ro' in arg for arg in argv))

    def test_image_cache_requires_lease_and_actual_immutable_id(self):
        import runtime
        backend=runtime.Docker()
        with patch.object(runtime.subprocess,'run') as run:
            with self.assertRaises(Exception):backend.image_cache({'services':{'core':{'image':'image:fixture'}}})
            run.assert_not_called()
        backend.approved=True;backend.lease=SimpleNamespace(fd=1)
        with patch.object(runtime.subprocess,'run',return_value=SimpleNamespace(returncode=0,stdout=b'not-an-id\n')):
            self.assertEqual({'core':{'confirmed':False}},backend.image_cache({'services':{'core':{'image':'image:fixture'}}}))
        with patch.object(runtime.subprocess,'run',return_value=SimpleNamespace(returncode=0,stdout=('sha256:'+'a'*64).encode())) as run:
            result=backend.image_cache({'services':{'core':{'image':'image:fixture'},'sensor':{'image':'image:fixture'}}})
            self.assertEqual(1,run.call_count)
            self.assertTrue(result['core']['confirmed']);self.assertEqual(result['core'],result['sensor'])
