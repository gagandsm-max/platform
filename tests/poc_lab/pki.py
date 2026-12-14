#!/usr/bin/env python3
"""Generate private lab PKI/key material using containerized OpenSSL/JDK tools."""
import argparse
import json
import os
from pathlib import Path
import shutil
import secrets
import subprocess

from guard import require_run
from prepare import private_write


def generate_credential_key(certs):
    """Ordinary Core AES key, independent of TLS and commercial signing keys."""
    fd = os.open(certs / "credential-store.key", os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(fd, "wb") as stream:
        stream.write(secrets.token_bytes(32))


def check_credential_key(certs):
    canonical = certs / "credential-store.key"
    projected = certs / "readers/core/credential-store.key"
    for path in (canonical, projected):
        if (path.is_symlink() or not path.is_file() or path.stat().st_nlink != 1
                or path.stat().st_mode & 0o077 or not path.stat().st_mode & 0o400
                or path.stat().st_size != 32):
            raise ValueError("invalid private credential-store key")
    if not secrets.compare_digest(canonical.read_bytes(), projected.read_bytes()):
        raise ValueError("credential-store projection mismatch")


def check(root, run, keytool):
    require_run(run)
    root = root.resolve()
    if json.loads((root / "source.json").read_text()).get("run") != run:
        raise ValueError("runtime source marker does not match run")
    values = dict(line.split("=", 1) for line in (root / "lab.env").read_text().splitlines())
    env = {key: os.environ[key] for key in ("PATH", "HOME") if key in os.environ}
    env.update(OPENSSL_CONF="/dev/null", POC_STORE=values["PLATFORM_DEV_KEYSTORE_PASS"],
               POC_TRUST=values["PLATFORM_DEV_TRUSTSTORE_PASS"])
    certs = root / "certs"
    check_credential_key(certs)
    def call(*args):
        result = subprocess.run(args, cwd=certs, env=env, capture_output=True)
        if result.returncode:
            raise RuntimeError("PKI verification failed; no private output disclosed")
        return result.stdout
    moduli = set()
    for name in ("core", "platform-dev", "sensor-net", "sensor-infra", "sensor-net-02", "unenrolled-client"):
        call("openssl", "verify", "-CAfile", "ca.crt", name + ".crt")
        public = call("openssl", "x509", "-noout", "-modulus", "-in", name + ".crt")
        matching = call("openssl", "rsa", "-noout", "-modulus", "-in", name + ".key")
        if public != matching or public in moduli:
            raise ValueError("key pair mismatch or reused identity")
        if (certs / (name + ".key")).stat().st_mode & 0o077:
            raise ValueError("canonical private key permission too broad")
        moduli.add(public)
    for name, variable in (("core-keystore.p12", "POC_STORE"), ("core-truststore.p12", "POC_TRUST")):
        call(str(keytool), "-list", "-keystore", name, "-storepass:env", variable)
    for name, error in (("untrusted-client.crt", b"error 20"), ("expired-client.crt", b"error 10")):
        result = subprocess.run(["openssl", "verify", "-CAfile", "ca.crt", name],
                                cwd=certs, env=env, capture_output=True)
        if result.returncode == 0 or error not in result.stdout + result.stderr:
            raise ValueError("negative certificate fixture did not fail for the intended reason")
    print("PKI CHECK: six valid distinct key pairs/chains, private modes/stores, unknown-CA and expired controls passed; no runtime started.")


def generate(root, run, keytool):
    require_run(run)
    root = root.resolve()
    if root.stat().st_mode & 0o077:
        raise ValueError("runtime directory must be private (0700)")
    if json.loads((root / "source.json").read_text()).get("run") != run:
        raise ValueError("runtime source marker does not match run")
    values = dict(line.split("=", 1) for line in (root / "lab.env").read_text().splitlines())
    certs = root / "certs"
    certs.mkdir(mode=0o700)  # Never overwrite or rotate existing material.
    env = {key: os.environ[key] for key in ("PATH", "HOME") if key in os.environ}
    env.update(OPENSSL_CONF="/dev/null", POC_STORE=values["PLATFORM_DEV_KEYSTORE_PASS"],
               POC_TRUST=values["PLATFORM_DEV_TRUSTSTORE_PASS"])
    def call(*args):
        result = subprocess.run(args, cwd=certs, env=env, capture_output=True)
        if result.returncode:
            raise RuntimeError("PKI command failed: " + args[0] + "; private files preserved")
    old_umask = os.umask(0o077)
    try:
        generate_credential_key(certs)
        call("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "30",
             "-subj", "/CN=POC-" + run + "-CA", "-keyout", "ca.key", "-out", "ca.crt",
             "-addext", "basicConstraints=critical,CA:TRUE", "-addext", "keyUsage=critical,keyCertSign,cRLSign")
        for name, usage, san in (
                ("core", "serverAuth", "DNS:core,DNS:localhost,IP:127.0.0.1"),
                ("platform-dev", "serverAuth", "DNS:ui,DNS:keycloak-proxy,DNS:localhost,IP:127.0.0.1"),
                ("sensor-net", "clientAuth", "DNS:sensor-net-01"),
                ("sensor-infra", "clientAuth", "DNS:sensor-infra-01"),
                ("sensor-net-02", "clientAuth", "DNS:sensor-net-02"),
                ("unenrolled-client", "clientAuth", "DNS:unenrolled-lab-client")):
            subject = {"sensor-net": "sensor-net-01", "sensor-infra": "sensor-infra-01"}.get(name, name)
            call("openssl", "req", "-new", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=" + subject,
                 "-keyout", name + ".key", "-out", name + ".csr")
            private_write(certs / (name + ".ext"), "basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature,keyEncipherment\nextendedKeyUsage=" + usage + "\nsubjectAltName=" + san + "\n")
            call("openssl", "x509", "-req", "-in", name + ".csr", "-CA", "ca.crt", "-CAkey", "ca.key",
                 "-CAcreateserial", "-days", "30", "-sha256", "-extfile", name + ".ext", "-out", name + ".crt")
        call("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "30",
             "-subj", "/CN=Synthetic-Untrusted-POC-CA", "-keyout", "untrusted-ca.key", "-out", "untrusted-ca.crt",
             "-addext", "basicConstraints=critical,CA:TRUE")
        call("openssl", "req", "-new", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=Synthetic-Untrusted-Client",
             "-keyout", "untrusted-client.key", "-out", "untrusted-client.csr")
        call("openssl", "x509", "-req", "-in", "untrusted-client.csr", "-CA", "untrusted-ca.crt",
             "-CAkey", "untrusted-ca.key", "-CAcreateserial", "-days", "30", "-out", "untrusted-client.crt")
        call("openssl", "req", "-new", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=Synthetic-Expired-Client",
             "-keyout", "expired-client.key", "-out", "expired-client.csr")
        (certs / "expired-issued").mkdir(mode=0o700)
        private_write(certs / "expired-index.txt", "")
        private_write(certs / "expired-serial.txt", "0100\n")
        private_write(certs / "expired-issuer.cnf", "[ca]\ndefault_ca=issuer\n[issuer]\ndatabase=expired-index.txt\nserial=expired-serial.txt\nnew_certs_dir=expired-issued\ncertificate=ca.crt\nprivate_key=ca.key\ndefault_md=sha256\npolicy=subject\n[subject]\ncommonName=supplied\n[client]\nbasicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature,keyEncipherment\nextendedKeyUsage=clientAuth\n")
        call("openssl", "ca", "-batch", "-notext", "-config", "expired-issuer.cnf", "-extensions", "client",
             "-in", "expired-client.csr", "-out", "expired-client.crt",
             "-startdate", "20200101000000Z", "-enddate", "20200102000000Z")
        call("openssl", "pkcs12", "-export", "-name", "core", "-in", "core.crt", "-inkey", "core.key",
             "-certfile", "ca.crt", "-out", "core-keystore.p12", "-passout", "env:POC_STORE")
        call(str(keytool), "-importcert", "-noprompt", "-alias", "poc-ca", "-file", "ca.crt", "-storetype", "PKCS12",
             "-keystore", "core-truststore.p12", "-storepass:env", "POC_TRUST")
        private_write(certs / "java.opts", "-Djavax.net.ssl.trustStore=/certs/core-truststore.p12\n"
                      "-Djavax.net.ssl.trustStoreType=PKCS12\n"
                      "-Djavax.net.ssl.trustStorePassword=" + values["PLATFORM_DEV_TRUSTSTORE_PASS"] + "\n")
        projections = {
            "core": {name: name for name in ("ca.crt", "java.opts", "core-keystore.p12", "core-truststore.p12", "sensor-net.crt", "sensor-infra.crt", "sensor-net-02.crt", "credential-store.key")},
            "ui": {name: name for name in ("ca.crt", "platform-dev.crt", "platform-dev.key")},
            "sensor-net": {name: name for name in ("ca.crt", "sensor-net.crt", "sensor-net.key")},
            "sensor-infra": {name: name for name in ("ca.crt", "sensor-infra.crt", "sensor-infra.key")},
            "sensor-net-02": {"ca.crt": "ca.crt", "sensor-net.crt": "sensor-net-02.crt", "sensor-net.key": "sensor-net-02.key"},
        }
        readers = certs / "readers"
        readers.mkdir(mode=0o700)
        private_write(readers / ".poc-owner.json", json.dumps({"project": "poc-lab", "run": run}))
        for role, files in projections.items():
            directory = readers / role
            directory.mkdir(mode=0o700)
            for destination, source in files.items():
                shutil.copyfile(certs / source, directory / destination)
                (directory / destination).chmod(0o644 if destination.endswith(".crt") else 0o600)
    finally:
        os.umask(old_umask)
    print("Private PKI generated; reader ownership preparation is a guarded Stage B prerequisite.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--private-root", type=Path, required=True)
    parser.add_argument("--run", required=True)
    parser.add_argument("--keytool", type=Path, required=True)
    parser.add_argument("--check-only", action="store_true")
    args = parser.parse_args()
    (check if args.check_only else generate)(args.private_root, args.run, args.keytool)
