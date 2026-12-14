"""Contained bounded TLS controls against fixed lab UI/Core only. No CLI URL."""
import json
import socket
import ssl
import sys
from clients import Blocked

ENDPOINTS = (("ui",443),("core",8443))


def context(old=None):
    ctx=ssl.create_default_context(cafile="/poc/ca.crt")
    if old is None:ctx.minimum_version=ssl.TLSVersion.TLSv1_2
    else:
        ctx.minimum_version=old;ctx.maximum_version=old
        ctx.set_ciphers("ALL:@SECLEVEL=0")
    ctx.load_cert_chain("/poc/sensor.crt","/poc/sensor.key")
    return ctx


def handshake(host,port,ctx):
    # Destination is chosen only from fixed ENDPOINTS inside this module.
    raw=socket.create_connection((host,port),timeout=5)
    try:
        return ctx.wrap_socket(raw,server_hostname=host)
    except BaseException:
        raw.close();raise


def evaluate(envelope):
    if envelope!={"mode":"wave1-tls","payload":{}}:
        raise Blocked("fixed protocol control envelope required")
    alerts=0;refused=0
    for host,port in ENDPOINTS:
        with handshake(host,port,context()) as secure:
            if secure.version() not in ("TLSv1.2","TLSv1.3"):
                raise Blocked("valid TLS1.2+ same-endpoint positive missing")
        for version in (ssl.TLSVersion.TLSv1,ssl.TLSVersion.TLSv1_1):
            try:
                with handshake(host,port,context(version)):
                    raise Blocked("server accepted a prohibited TLS version")
            except ssl.SSLError as error:
                # Client-side unsupported protocol/cipher/key/CA failures are not
                # evidence of server minimum-version policy. No raw error dumps.
                if getattr(error,"reason",None)!="TLSV1_ALERT_PROTOCOL_VERSION":
                    raise Blocked("no conclusive peer protocol-version rejection") from None
                alerts+=1
        try:
            with socket.create_connection((host,port),timeout=5) as plain:
                plain.sendall(b"GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
                data=plain.recv(2048)
            if data.startswith(b"HTTP/"):
                first=data.split(b"\r\n",1)[0].split()
                if len(first)<2 or first[1] not in (b"400",b"426") or not any(word in data.upper() for word in (b"TLS",b"HTTPS",b"SSL")):
                    raise Blocked("plaintext application HTTP response is not TLS refusal")
            elif data and not data.startswith(b"\x15\x03"):
                raise Blocked("unrecognised plaintext control response")
        except (ConnectionResetError,ConnectionAbortedError):
            pass
        refused+=1
    return {"ui_tls_positive":True,"core_tls_positive":True,"old_tls_peer_alerts":alerts,"plaintext_refused_endpoints":refused}


def main():
    try:
        raw=sys.stdin.buffer.read(4097)
        if len(raw)>4096:raise Blocked("input bound")
        result=evaluate(json.loads(raw))
        print(json.dumps({"assertion":"PASS","actual":result}));return 0
    except Exception:
        print(json.dumps({"assertion":"FAIL","reason":"protocol controls blocked; private details suppressed"}));return 1


if __name__=="__main__":raise SystemExit(main())
