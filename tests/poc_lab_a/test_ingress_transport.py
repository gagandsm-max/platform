"""Contained offline fake-socket controls only; no live ingress evidence."""
import ssl
import unittest
from unittest.mock import Mock, patch
from clients import Blocked
from ingress_transport import upload, SensorHTTPSConnection


class IngressTransportTests(unittest.TestCase):
    def context(self):
        context = ssl.create_default_context()
        context.minimum_version = ssl.TLSVersion.TLSv1_2
        context.load_cert_chain = Mock()
        context.wrap_socket = Mock(return_value=Mock())
        return context

    def test_fixed_sensor_target_and_verified_sni(self):
        context = self.context()
        with patch("ingress_transport.socket.create_connection") as connect:
            obj = SensorHTTPSConnection(context=context, timeout=5)
            obj.connect()
            connect.assert_called_once_with(("core", 8443), 5)
            context.wrap_socket.assert_called_once_with(connect.return_value, server_hostname="core")
        context.check_hostname = False
        with patch("ingress_transport.socket.create_connection") as connect:
            with self.assertRaises(Blocked): obj.connect()
            connect.assert_not_called()

    def test_upload_has_fixed_method_route_no_redirect_or_secret_output(self):
        context = self.context()
        with patch("ingress_transport.private_file", side_effect=lambda p: p), patch("ingress_transport.ssl.create_default_context", return_value=context), patch("ingress_transport.SensorHTTPSConnection") as conn:
            response = conn.return_value.getresponse.return_value
            response.status = 200; response.read.return_value = b'{"status":"accepted"}'
            result = upload(b'{"synthetic":"batch"}', "/private/ca.crt", "/private/sensor.crt", "/private/sensor.key")
            context.load_cert_chain.assert_called_once_with(certfile="/private/sensor.crt", keyfile="/private/sensor.key")
            self.assertEqual(ssl.TLSVersion.TLSv1_2, context.minimum_version)
            conn.return_value.request.assert_called_once_with("POST", "/api/v1/telemetry", body=b'{"synthetic":"batch"}', headers={"Content-Type": "application/json", "Accept": "application/json"})
            self.assertEqual({"status": 200, "body": b'{"status":"accepted"}'}, result)
            conn.return_value.close.assert_called_once()
            response.status = 302
            with self.assertRaises(Blocked): upload(b"{}", "ca", "cert", "key")
            self.assertEqual(2, conn.call_count)  # never follows a Location

    def test_only_peer_certificate_alert_is_negative_evidence(self):
        for reason, qualifies in (("TLSV1_ALERT_UNKNOWN_CA", True), ("SSLV3_ALERT_CERTIFICATE_EXPIRED", True),
                                  ("CERTIFICATE_VERIFY_FAILED", False), ("NO_CIPHERS_AVAILABLE", False),
                                  ("TLSV1_ALERT_PROTOCOL_VERSION", False)):
            with self.subTest(reason=reason):
                context = self.context()
                error = ssl.SSLError(1, "synthetic local/peer failure")
                error.reason = reason
                with patch("ingress_transport.private_file", side_effect=lambda p: p), patch("ingress_transport.ssl.create_default_context", return_value=context), patch("ingress_transport.SensorHTTPSConnection") as conn:
                    conn.return_value.request.side_effect = error
                    if qualifies:
                        self.assertEqual({"tls_server_alert": reason}, upload(b"{}", "ca", "cert", "key"))
                    else:
                        with self.assertRaises(Blocked): upload(b"{}", "ca", "cert", "key")
                    conn.return_value.close.assert_called_once()

    def test_local_cert_loading_and_unbounded_input_are_never_server_denials(self):
        context = self.context(); context.load_cert_chain.side_effect = ssl.SSLError("bad local key")
        with patch("ingress_transport.private_file", side_effect=lambda p: p), patch("ingress_transport.ssl.create_default_context", return_value=context), patch("ingress_transport.SensorHTTPSConnection") as conn:
            with self.assertRaises(Blocked): upload(b"{}", "ca", "cert", "key")
            conn.assert_not_called()
        for body in (b"", b"x" * (256 * 1024 + 1), "{}"):
            with self.assertRaises(Blocked): upload(body, "ca", "cert", "key")

    def test_tls_failure_closes_raw_socket(self):
        context = self.context(); context.wrap_socket.side_effect = ssl.SSLError("synthetic")
        with patch("ingress_transport.socket.create_connection") as connect:
            with self.assertRaises(ssl.SSLError): SensorHTTPSConnection(context=context).connect()
            connect.return_value.close.assert_called_once()
