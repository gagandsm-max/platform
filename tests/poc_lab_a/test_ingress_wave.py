"""Fixture-only ingress capture controls; no real upload or credential read."""
import json
import sys
from pathlib import Path
sys.path.insert(0,str(Path(__file__).resolve().parents[1]/'poc_lab'))
import unittest
from unittest.mock import Mock,patch
from clients import Blocked
import ingress_capture as capture
import ingress_wave as wave

class IngressControls(unittest.TestCase):
    def batch(self,batch='positive'):
        return json.dumps({'schemaVersion':1,'sensorId':'sensor-net-01','bootEpoch':'fixture','batchId':batch,'firstSequence':1,'lastSequence':1,'checksum':'a'*64,'records':[{'synthetic':'not-a-server-oracle'}]}).encode()
    def test_ack_must_match_sensor_and_sequence_not_just_http200(self):
        good={'status':200,'body':json.dumps({'status':'ACCEPTED','sensor_identity':'sensor-net-01','accepted_through_sequence':1}).encode()}
        denied={'tls_server_alert':'TLSV1_ALERT_UNKNOWN_CA'}
        result=capture.assess('POC-ENR-02',self.batch(),self.batch('negative'),good,denied)
        self.assertEqual(1,result['peer_alert_code'])
        for body in ({'status':'ACCEPTED','sensor_identity':'other','accepted_through_sequence':1},{'status':'ACCEPTED','sensor_identity':'sensor-net-01','accepted_through_sequence':0},{'status':'ERROR'}):
            with self.assertRaises(Blocked):capture.assess('POC-ENR-02',self.batch(),self.batch('negative'),{'status':200,'body':json.dumps(body).encode()},denied)
    def test_wrong_peer_alert_local_error_redirect_or404_cannot_be_denial(self):
        good={'status':200,'body':b'{"status":"ACCEPTED","sensor_identity":"sensor-net-01","accepted_through_sequence":1}'}
        for denial in ({'tls_server_alert':'NO_CIPHERS_AVAILABLE'},{'tls_server_alert':'SSLV3_ALERT_CERTIFICATE_EXPIRED'},{'status':404},{'status':302},{'status':200}):
            with self.assertRaises(Blocked):capture.assess('POC-ENR-02',self.batch(),self.batch('negative'),good,denial)
        with self.assertRaises(Blocked):capture.assess('POC-ENR-04',self.batch(),self.batch('negative'),good,{'tls_server_alert':'TLSV1_ALERT_UNKNOWN_CA'})
    def test_reusing_same_batch_for_positive_and_negative_refuses(self):
        with self.assertRaises(Blocked):capture.assess('POC-ENR-02',self.batch(),self.batch(),{}, {})
    def test_no_lease_or_arbitrary_case_cannot_reach_upload(self):
        session=Mock()
        with patch.object(wave,'require_session',side_effect=Blocked('fixture')):
            with self.assertRaises(Blocked):wave.collect_ingress_wave(session,Path('/private'),('POC-ENR-02',))
            session.act.assert_not_called()
    def test_no_live_enablement_for_ingress_case(self):
        import first_session
        self.assertFalse(first_session.LIVE_ENABLED)
        with self.assertRaises(Blocked):first_session.prepared_session(Mock(),'fixture',Path('/config'),Path('/private'),1,('POC-ENR-02',))

class IngressHeaderControls(unittest.TestCase):
    def test_real_batch_id_is_forwarded_as_idempotency_header(self):
        import ssl
        import ingress_transport as transport
        context=ssl.create_default_context();context.load_cert_chain=Mock()
        with patch.object(transport,'private_file',side_effect=lambda path:path),patch.object(transport.ssl,'create_default_context',return_value=context),patch.object(transport,'SensorHTTPSConnection') as connection:
            response=connection.return_value.getresponse.return_value;response.status=200;response.read.return_value=b'{}'
            transport.upload(b'{}','ca','cert','key',idempotency_key='fixture-batch-1')
            self.assertEqual('fixture-batch-1',connection.return_value.request.call_args.kwargs['headers']['Idempotency-Key'])
        with patch.object(transport,'SensorHTTPSConnection') as connection:
            with self.assertRaises(Blocked):transport.upload(b'{}','ca','cert','key',idempotency_key='fixture\nInjected: value')
            connection.assert_not_called()
