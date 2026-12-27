"""Contained TLS precondition through the reviewed461 strict bridge transport.

No Docker, lock, host runtime, login/token or receipt. Fixed UI root only.
Parent-case readiness/security/functional acceptance requires separate evidence.
"""
import http.cookiejar
import json
import sys
from urllib.request import Request
from container_transport import build_transport
from clients import Blocked


def transport_ready(envelope):
    if envelope != {"mode": "transport-ready", "payload": {}}:
        raise Blocked("fixed contained transport request required")
    opener = build_transport("/poc/ca.crt", http.cookiejar.CookieJar())
    with opener.open(Request("https://localhost:33000/", method="GET"), timeout=5) as response:
        # The reviewed transport already constrains redirects and verifies TLS.
        if response.status != 200 or response.geturl() != "https://localhost:33000/":
            raise Blocked("fixed TLS UI root did not succeed")
        if len(response.read(65537)) > 65536:
            raise Blocked("TLS readiness response exceeded bound")
    return {"ui_tls_ready": True}


def main():
    try:
        raw = sys.stdin.buffer.read(4097)
        if len(raw) > 4096:
            raise Blocked("bounded transport envelope required")
        actual = transport_ready(json.loads(raw))
        print(json.dumps({"assertion": "PASS", "actual": actual}))
        return 0
    except Exception:
        print(json.dumps({"assertion": "FAIL", "reason": "contained TLS precondition failed; private details suppressed"}))
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
