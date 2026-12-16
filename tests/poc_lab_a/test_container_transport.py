import http.cookiejar
import ssl
import unittest
from unittest.mock import Mock, patch
from urllib.request import Request

from clients import Blocked
from container_transport import LabHTTPSConnection, LabOpener, build_transport


class ContainerTransportTests(unittest.TestCase):
    def context(self):
        context = ssl.create_default_context()
        context.wrap_socket = Mock(return_value=Mock())
        return context

    def test_fixed_tcp_target_preserves_tls_hostname_and_logical_host(self):
        for port, destination in ((33000, ("ui", 443)), (38445, ("keycloak-proxy", 8443))):
            context = self.context()
            with patch("container_transport.socket.create_connection") as create:
                connection = LabHTTPSConnection("localhost", port, context=context, timeout=5)
                connection.connect()
                create.assert_called_once_with(destination, 5)
                context.wrap_socket.assert_called_once_with(create.return_value, server_hostname="localhost")
                self.assertEqual(("localhost", port), (connection.host, connection.port))

    def test_other_target_or_proxy_tunnel_refused_before_connect(self):
        context = self.context()
        with patch("container_transport.socket.create_connection") as create:
            for host, port in (("external.invalid", 33000), ("localhost", 28443), ("127.0.0.1", 33000)):
                with self.assertRaises(Blocked): LabHTTPSConnection(host, port, context=context).connect()
            connection = LabHTTPSConnection("localhost", 33000, context=context)
            connection.set_tunnel("external.invalid", 443)
            with self.assertRaises(Blocked): connection.connect()
            create.assert_not_called()

    def test_unverified_context_is_refused(self):
        with self.assertRaises(Blocked): LabHTTPSConnection("localhost", 33000)
        context = ssl._create_unverified_context()
        with self.assertRaises(Blocked): LabHTTPSConnection("localhost", 33000, context=context)

    def test_per_connection_override_or_later_context_mutation_cannot_disable_verification(self):
        context = self.context()
        with self.assertRaises(Blocked): LabHTTPSConnection("localhost", 33000, context=context, check_hostname=False)
        connection = LabHTTPSConnection("localhost", 33000, context=context)
        context.check_hostname = False
        with patch("container_transport.socket.create_connection") as create:
            with self.assertRaises(Blocked): connection.connect()
            create.assert_not_called()

    def test_tls_failure_closes_plain_socket(self):
        context = self.context(); context.wrap_socket.side_effect = ssl.SSLError("synthetic")
        with patch("container_transport.socket.create_connection") as create:
            with self.assertRaises(ssl.SSLError): LabHTTPSConnection("localhost", 33000, context=context).connect()
            create.return_value.close.assert_called_once()

    def test_url_boundary_precedes_any_handler_or_network(self):
        opener = LabOpener()
        for url in ("file:///etc/passwd", "ftp://localhost/x", "http://localhost:33000/", "https://external.invalid:33000/", "https://localhost:33000/#fragment"):
            with self.assertRaises(Blocked): opener.open(Request(url))
        for timeout in (0, -1, 11):
            with self.assertRaises(Blocked): opener.open("https://localhost:33000/", timeout=timeout)

    def test_ca_minimum_tls_and_explicit_handler_set(self):
        context = self.context()
        with patch("container_transport.ssl.create_default_context", return_value=context) as build:
            opener = build_transport("/private/ca.crt", http.cookiejar.CookieJar())
            build.assert_called_once_with(cafile="/private/ca.crt")
        self.assertEqual(ssl.TLSVersion.TLSv1_2, context.minimum_version)
        self.assertFalse(any(type(handler).__name__ in ("FTPHandler", "FileHandler", "DataHandler", "HTTPHandler") for handler in opener.handlers))


if __name__ == "__main__": unittest.main()
