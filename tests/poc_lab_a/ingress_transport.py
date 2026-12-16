"""Prepared container-only fixed Sensor upload; no CLI or Stage B authority.

A later admitted host controller must attest the labelled lab network, source,
private certificate mounts and run before invoking this inside a toolchain.
No caller URL, redirect, proxy, bearer token, host socket or arbitrary verb exists.
Returned body bytes stay private for the capture layer; this code prints nothing.
"""
from http.client import HTTPSConnection, HTTPException
import socket
import ssl
import re
from clients import Blocked, private_file

MAX_UPLOAD = 256 * 1024
MAX_REPLY = 256 * 1024
PEER_CERT_ALERTS = frozenset({"TLSV1_ALERT_UNKNOWN_CA", "SSLV3_ALERT_CERTIFICATE_EXPIRED"})


class SensorHTTPSConnection(HTTPSConnection):
    def __init__(self, *, context, timeout=5):
        if (context.verify_mode != ssl.CERT_REQUIRED or not context.check_hostname
                or context.minimum_version < ssl.TLSVersion.TLSv1_2
                or type(timeout) not in (int, float) or not 0 < timeout <= 10):
            raise Blocked("fixed Sensor TLS requires verified CA/hostname, TLS1.2+ and bounded timeout")
        super().__init__("core", 8443, context=context, timeout=timeout)

    def connect(self):
        if (self.host != "core" or self.port != 8443 or self._tunnel_host is not None
                or self._context.verify_mode != ssl.CERT_REQUIRED or not self._context.check_hostname
                or self._context.minimum_version < ssl.TLSVersion.TLSv1_2):
            raise Blocked("Sensor transport left the fixed verified lab destination")
        raw = socket.create_connection(("core", 8443), self.timeout)
        try:
            self.sock = self._context.wrap_socket(raw, server_hostname="core")
        except BaseException:
            raw.close()
            raise


def upload(body, ca_file, certificate_file, private_key_file, *, idempotency_key=None):
    if not isinstance(body, bytes) or not 0 < len(body) <= MAX_UPLOAD:
        raise Blocked("bounded nonempty actual synthetic telemetry bytes required")
    headers={"Content-Type": "application/json", "Accept": "application/json"}
    if idempotency_key is not None:
        if not isinstance(idempotency_key,str) or not re.fullmatch(r'[A-Za-z0-9._:-]{1,128}',idempotency_key):
            raise Blocked('bounded actual batch id required')
        headers['Idempotency-Key']=idempotency_key
    try:
        # All inputs are private singly linked regular files; no reusable key
        # material or path/SSL error details are printed or returned.
        files = [str(private_file(path)) for path in (ca_file, certificate_file, private_key_file)]
        context = ssl.create_default_context(cafile=files[0])
        context.minimum_version = ssl.TLSVersion.TLSv1_2
        context.load_cert_chain(certfile=files[1], keyfile=files[2])
    except (OSError, ValueError):
        # Local certificate/client setup failure is never evidence of rejection.
        raise Blocked("local TLS credential setup failed; no server-denial evidence") from None
    connection = SensorHTTPSConnection(context=context, timeout=5)
    try:
        connection.request("POST", "/api/v1/telemetry", body=body,
                           headers=headers)
        response = connection.getresponse()
        data = response.read(MAX_REPLY + 1)
        if len(data) > MAX_REPLY:
            raise Blocked("bounded Sensor response exceeded")
        if type(response.status) is not int or not 100 <= response.status <= 599 or 300 <= response.status <= 399:
            raise Blocked("invalid or redirecting Sensor response; never followed")
        return {"status": response.status, "body": data}
    except ssl.SSLError as exc:
        reason = getattr(exc, "reason", None)
        if reason in PEER_CERT_ALERTS:
            # A peer certificate alert is only one necessary negative observation.
            # It does not prove unchanged storage, certificate identity or logging.
            return {"tls_server_alert": reason}
        raise Blocked("TLS failure did not establish a peer certificate rejection") from None
    except (OSError, HTTPException):
        raise Blocked("transport failure; no server-denial evidence") from None
    finally:
        connection.close()
