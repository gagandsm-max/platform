#!/usr/bin/env python3
"""Builder B Phase 1 contained bridge HTTPS transport (zero live authority).

Runs inside the pinned assertion container attached only to the admitted
poc-lab bridge network. Logical Host/SNI origins stay localhost:<lab-port>,
while TCP connections dial only the fixed internal poc-lab bridge services.
"""
from __future__ import annotations

from http.client import HTTPSConnection
import socket
import ssl
from typing import Dict, Tuple
from urllib.parse import urlparse
from urllib.request import (
    HTTPCookieProcessor,
    HTTPDefaultErrorHandler,
    HTTPErrorProcessor,
    HTTPSHandler,
    OpenerDirector,
    ProxyHandler,
    UnknownHandler,
)

ENDPOINTS: Dict[Tuple[str, int], Tuple[str, int]] = {
    ("localhost", 33000): ("ui", 443),
    ("localhost", 38443): ("core", 8443),
    ("localhost", 38445): ("keycloak-proxy", 8443),
}
ALLOWED_ORIGINS = frozenset(ENDPOINTS.keys())


class TransportBlocked(RuntimeError):
    """Raised when a URL, TLS context, proxy, or redirect leaves fixed bridge policy."""


class SafeRedirectHandler(HTTPErrorProcessor):
    def http_response(self, request, response):
        if 300 <= response.status < 400:
            raise TransportBlocked(f"BLOCKED: redirect HTTP {response.status} refused by strict transport")
        return super().http_response(request, response)

    https_response = http_response


class BridgeHTTPSConnection(HTTPSConnection):
    def __init__(self, host, port=None, *args, **kwargs):
        context = kwargs.get("context")
        if (
            context is None
            or context.verify_mode != ssl.CERT_REQUIRED
            or not context.check_hostname
            or context.minimum_version < ssl.TLSVersion.TLSv1_2
            or kwargs.get("check_hostname") is False
        ):
            raise TransportBlocked("BLOCKED: bridge TLS requires CERT_REQUIRED, check_hostname, and TLS1.2+")
        super().__init__(host, port, *args, **kwargs)

    def connect(self):
        destination = ENDPOINTS.get((self.host, self.port))
        if (
            destination is None
            or self._tunnel_host is not None
            or self._context.verify_mode != ssl.CERT_REQUIRED
            or not self._context.check_hostname
            or self._context.minimum_version < ssl.TLSVersion.TLSv1_2
        ):
            raise TransportBlocked("BLOCKED: connection escaped fixed poc-lab bridge destination mapping")
        raw = socket.create_connection(destination, self.timeout)
        try:
            self.sock = self._context.wrap_socket(raw, server_hostname=self.host)
        except BaseException:
            raw.close()
            raise


class BridgeHTTPSHandler(HTTPSHandler):
    def https_open(self, request):
        return self.do_open(
            BridgeHTTPSConnection,
            request,
            context=self._context,
            check_hostname=self._check_hostname,
        )


def validate_allowed_url(raw_url: str) -> Tuple[str, int]:
    parsed = urlparse(raw_url)
    if parsed.scheme != "https" or parsed.username or parsed.password:
        raise TransportBlocked("BLOCKED: only credential-free https URLs permitted")
    host = parsed.hostname or ""
    try:
        port = parsed.port
    except ValueError:
        port = None
    if port is None or (host, port) not in ALLOWED_ORIGINS:
        raise TransportBlocked("BLOCKED: URL leaves fixed poc-lab HTTPS bridge origins")
    return host, port


class BridgeOpener(OpenerDirector):
    def open(self, fullurl, data=None, timeout=10):
        raw_url = fullurl.full_url if hasattr(fullurl, "full_url") else str(fullurl)
        validate_allowed_url(raw_url)
        if type(timeout) not in (int, float) or not 0 < timeout <= 10:
            raise TransportBlocked("BLOCKED: transport timeout out of bounds")
        return super().open(fullurl, data, timeout)


def build_transport(ca_file, cookie_jar=None) -> BridgeOpener:
    context = ssl.create_default_context(cafile=str(ca_file))
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.verify_mode = ssl.CERT_REQUIRED
    context.check_hostname = True
    opener = BridgeOpener()
    opener.add_handler(ProxyHandler({}))
    opener.add_handler(BridgeHTTPSHandler(context=context))
    if cookie_jar is not None:
        opener.add_handler(HTTPCookieProcessor(cookie_jar))
    opener.add_handler(SafeRedirectHandler())
    opener.add_handler(HTTPDefaultErrorHandler())
    opener.add_handler(UnknownHandler())
    return opener
