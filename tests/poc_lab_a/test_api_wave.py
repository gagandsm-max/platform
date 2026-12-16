"""Offline adversarial fixtures. No actual auth/API/Docker or fault execution."""
import sys
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'poc_lab'))
import unittest
from unittest.mock import Mock,patch
from clients import Blocked
import api_capture as capture
import api_wave as wave

class FakeClient:
    def __init__(self,anonymous=False):
        self.anonymous=anonymous;self.created=False;self.calls=[];self.deny=403
    def api(self,method,path,body=None):
        self.calls.append((method,path,body))
        if self.anonymous:return self.deny,{'code':'AUTH_REQUIRED'}
        if method=='POST':self.created=True;return 201,{'entityId':'018f0e0a-0000-7000-8000-000000000022','tenantId':capture.TENANT,**body}
        if path.endswith('/entities/018f0e0a-0000-7000-8000-000000000022'):
            return 200,{'entityId':'018f0e0a-0000-7000-8000-000000000022','tenantId':capture.TENANT,'displayName':'poc-sec02-fixture-positive','lifecycleState':'DISCOVERED'}
        if path.endswith('/entities'):
            return 200,{'items':[{'entityId':'018f0e0a-0000-7000-8000-000000000022','displayName':'poc-sec02-fixture-positive','lifecycleState':'DISCOVERED'}] if self.created else [],'hasMore':False,'total':int(self.created)}
        if path.endswith('/alerts'):return 200,{'items':[],'hasMore':False,'total':0}
        return 200,{'items':[{'sensorId':'sensor-net-01','tenantId':capture.TENANT,'status':'ACTIVE','livenessStatus':'ONLINE','lastSeenAt':'2026-12-15T08:00:00Z'}],'hasMore':False,'total':1}

class ApiControls(unittest.TestCase):
    def test_sec02_needs_actual_denials_and_authenticated_persisted_create(self):
        auth,anonymous=FakeClient(),FakeClient(True)
        actual=capture.anonymous_routes(auth,anonymous,'fixture','018f0e11-0000-7000-8000-0000000000aa')
        self.assertEqual(4,actual['anonymous_denied_routes']);self.assertTrue(actual['create_persisted'])
        self.assertTrue(any(c[0]=='POST' for c in anonymous.calls))
        self.assertNotIn('password',str(actual).lower())
        for denied in (200,302,404,500):
            anonymous=FakeClient(True);anonymous.deny=denied
            with self.assertRaises(Blocked):capture.anonymous_routes(FakeClient(),anonymous,'fixture','018f0e11-0000-7000-8000-0000000000aa')

    def test_sensor_contact_needs_new_fields_scoped_active_online_and_fresh_time(self):
        client=FakeClient()
        result=capture.sensor_contact(client,1797321620000)
        self.assertEqual(1797321600000,result['last_seen_epoch_ms'])
        for now in (1797321599000,1797321660001):
            with self.assertRaises(Blocked):capture.sensor_contact(client,now)
        with patch.object(client,'api',return_value=(200,{'items':[{'sensorId':'sensor-net-01','tenantId':capture.TENANT,'status':'ACTIVE'}],'hasMore':False,'total':1})):
            with self.assertRaises(Blocked):capture.sensor_contact(client,1797321620000)

    def test_incomplete_page_or_redirect_is_not_an_empty_authoritative_snapshot(self):
        for value in ({'items':[],'hasMore':True,'total':1},{'items':[],'hasMore':False,'total':2}):
            with self.assertRaises(Blocked):capture.complete_items(200,value)

    def test_no_lease_or_wrong_case_cannot_reach_any_api_or_fault(self):
        session=Mock()
        with patch.object(wave,'require_session',side_effect=Blocked('fixture')):
            with self.assertRaises(Blocked):wave.collect_api_wave(session,Path('/private'),('POC-ENR-01',))
            session.act.assert_not_called()
        with patch.object(wave,'require_session'):
            with self.assertRaises(Blocked):wave.collect_api_wave(session,Path('/private'),('POC-SEC-03',))
            session.act.assert_not_called()

    def test_missing_product_dependency_cannot_use_a_harness_copy(self):
        with patch.object(wave,'require_session'),patch.object(wave,'attest'):
            session=Mock();session.source_binding.product_root=Path('/missing')
            with self.assertRaises(Blocked):wave.require_product(session,'DEP02')

    def test_late_or_replayed_contact_after_restart_never_qualifies(self):
        with patch.object(wave,'api_call',return_value={'last_seen_epoch_ms':1000,'capture_epoch_ms':1000}),patch.object(wave.time,'monotonic',side_effect=[0,0,61]):
            with self.assertRaises(Blocked):wave.wait_contact(Mock(),Path('/private'),1000)

    def test_live_dispatch_stays_off_for_new_case_ids(self):
        import first_session
        self.assertFalse(first_session.LIVE_ENABLED)
        with patch.object(first_session,'admitted_session') as admission:
            with self.assertRaises(Blocked):first_session.prepared_session(Mock(),'fixture',Path('/config'),Path('/private'),1,('POC-SEC-02',))
            admission.assert_not_called()

class ApiSafetyControls(unittest.TestCase):
    def test_contained_output_rejects_private_or_wrong_action_fields(self):
        from api_contract import validate_actual
        good={'scoped_sensor_count':1,'last_seen_epoch_ms':1000,'capture_epoch_ms':2000,'observation_sha256':'a'*64}
        self.assertEqual(good,validate_actual(good))
        for update in ({'password':'synthetic-private'},{'scoped_sensor_count':True},{'observation_sha256':'not-a-hash'},{'last_seen_epoch_ms':3000}):
            with self.assertRaises(Blocked):validate_actual({**good,**update})

    def test_unhealthy_failure_restores_the_same_session_before_returning_error(self):
        session=Mock();session.saved_valkey_healthcheck={'test':['CMD','true']}
        with patch.object(wave,'require_product'),patch.object(wave,'wait_for',side_effect=[{},Blocked('synthetic failure'),{}]):
            with self.assertRaises(Blocked):wave.dep02(session)
            self.assertEqual([(('force-unhealthy','valkey'),{}),(('restore-health','valkey'),{})],[(call.args,call.kwargs) for call in session.act.call_args_list])

    def test_redirected_api_response_and_foreign_tenant_route_are_not_denials(self):
        client=object.__new__(capture.ContainedClient);client.jar=[]
        client.request=Mock(return_value=(200,b'{}',capture.IDP+'/realms/platform/login'))
        with self.assertRaises(Blocked):client.api('GET',capture.PREFIX+'/entities')
        client.request.reset_mock()
        with self.assertRaises(Blocked):client.api('GET','/api/v1/tenants/foreign/entities')
        client.request.assert_not_called()
