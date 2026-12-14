"""Prepared HTTPS transport for assertions on the admitted lab bridge network.

Logical browser origins/Host/SNI remain localhost with public ports. Only TCP
destinations change to fixed lab service names/internal ports. No authority is
granted here: the host controller must attest the exact labelled network before
launching a contained assertion. Not wired into the disabled live runner yet.
"""
from http.client import HTTPSConnection
import socket
import ssl
from urllib.request import (OpenerDirector, ProxyHandler, HTTPCookieProcessor,
                            HTTPSHandler, HTTPDefaultErrorHandler,
                            HTTPErrorProcessor, UnknownHandler)

from clients import Blocked, SafeRedirect, allowed_url

ENDPOINTS = {("localhost", 33000): ("ui", 443),
             ("localhost", 38445): ("keycloak-proxy", 8443)}


class LabHTTPSConnection(HTTPSConnection):
    def __init__(self, *args, **kwargs):
        context = kwargs.get("context")
        if (context is None or context.verify_mode != ssl.CERT_REQUIRED or not context.check_hostname
                or kwargs.get("check_hostname") is False):
            raise Blocked("lab TLS needs explicit CA and hostname verification")
        super().__init__(*args, **kwargs)

    def connect(self):
        destination = ENDPOINTS.get((self.host, self.port))
        if (destination is None or self._tunnel_host is not None
                or self._context.verify_mode != ssl.CERT_REQUIRED or not self._context.check_hostname):
            raise Blocked("connection left the fixed lab service mapping")
        raw = socket.create_connection(destination, self.timeout)
        try:
            self.sock = self._context.wrap_socket(raw, server_hostname=self.host)
        except BaseException:
            raw.close()
            raise


class LabHTTPSHandler(HTTPSHandler):
    def https_open(self, request):
        return self.do_open(LabHTTPSConnection, request, context=self._context,
                            check_hostname=self._check_hostname)


class LabOpener(OpenerDirector):
    def open(self, fullurl, data=None, timeout=10):
        url = fullurl.full_url if hasattr(fullurl, "full_url") else fullurl
        if not allowed_url(url):
            raise Blocked("transport accepts only the fixed HTTPS lab origins")
        if not 0 < timeout <= 10:
            raise Blocked("transport timeout outside bound")
        return super().open(fullurl, data, timeout)


def build_transport(ca_file, cookie_jar):
    context = ssl.create_default_context(cafile=str(ca_file))
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    opener = LabOpener()
    # Explicit handlers avoid default FTP/file/data handlers and environment proxies.
    for handler in (ProxyHandler({}), LabHTTPSHandler(context=context),
                    HTTPCookieProcessor(cookie_jar), SafeRedirect(),
                    HTTPDefaultErrorHandler(), HTTPErrorProcessor(), UnknownHandler()):
        opener.add_handler(handler)
    return opener
