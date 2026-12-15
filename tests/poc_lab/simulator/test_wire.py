"""Stage A component check inside an isolated, digest-pinned toolchain container.

No host ports, product/lab stack, named volumes or protected paths are used.
"""
import argparse
import asyncio
import importlib.metadata
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--wheelhouse", required=True, type=Path,
                        help="prepared official-source wheels; wire execution is offline")
    args = parser.parse_args()
    install = subprocess.run([sys.executable, "-m", "pip", "install", "--target", "/deps",
                              "--no-cache-dir", "--disable-pip-version-check", "--no-index",
                              "--find-links", str(args.wheelhouse),
                              "-r", "/app/simulator/requirements.txt"], capture_output=True)
    if install.returncode:
        print(install.stdout.decode() + install.stderr.decode())  # Public package metadata only.
        raise RuntimeError("official test-only package installation failed")
    sys.path.insert(0, "/deps")
    # PYTHONPATH names this directory before pip creates it. Discard Python's
    # negative importer cache before loading the freshly installed packages.
    importlib.invalidate_caches()
    from cryptography.hazmat.backends import default_backend
    default_backend()  # Fail setup explicitly if the native crypto dependency cannot load.
    print("Python", sys.version.split()[0])
    print("test-only packages", json.dumps({d.metadata["Name"]: d.version
        for d in importlib.metadata.distributions(path=["/deps"])}, sort_keys=True))
    from pysnmp.hlapi.v3arch.asyncio import (SnmpEngine, CommunityData, UsmUserData,
        UdpTransportTarget, ContextData, ObjectType, ObjectIdentity, get_cmd,
        usmHMAC192SHA256AuthProtocol, usmHMACSHAAuthProtocol, usmAesCfb128Protocol)

    # Observe actual client datagrams in memory only. No credential, auth digest or payload bytes are printed.
    from pyasn1.codec.ber import decoder
    from pysnmp.proto.mpmod.rfc3412 import SNMPv3Message
    from pysnmp.proto.secmod.rfc3414.service import UsmSecurityParameters
    from pysnmp.carrier.asyncio.dgram.base import DgramAsyncioProtocol
    wire_receipts = []
    original_send = DgramAsyncioProtocol.send_message

    def observed_send(transport, message, address):
        try:
            decoded, remaining = decoder.decode(message, asn1Spec=SNMPv3Message())
            if int(decoded["msgVersion"]) == 3 and not remaining:
                flags = decoded["msgGlobalData"]["msgFlags"].asOctets()[0]
                usm, trailing = decoder.decode(decoded["msgSecurityParameters"].asOctets(), asn1Spec=UsmSecurityParameters())
                if flags & 3 == 3 and not trailing:
                    wire_receipts.append((flags & 3, len(usm["msgAuthenticationParameters"].asOctets()),
                                          decoded["msgData"].getName()))
        except Exception:
            pass  # v2c/discovery datagrams are not the positive authPriv receipt.
        return original_send(transport, message, address)

    DgramAsyncioProtocol.send_message = observed_send

    async def query(device, port, field, authentication, context_name=""):
        engine = SnmpEngine()
        try:
            answer = await get_cmd(engine, authentication,
                await UdpTransportTarget.create(("127.0.0.1", port), timeout=0.5, retries=0),
                ContextData(contextName=context_name), ObjectType(ObjectIdentity(field)))
            indication, status, _, bindings = answer
            if indication or status or not bindings:
                message = f"SNMP query failed for {device} {field}: {indication}; status={status}"
                for values in credentials.values():
                    for value in values.values():
                        message = message.replace(str(value), "<redacted>")
                raise RuntimeError(message)
            return bindings[0][1]
        finally:
            engine.close_dispatcher()

    with tempfile.TemporaryDirectory() as directory:
        clock = Path(directory) / "D03-clock.json"
        clock.write_text(json.dumps({"elapsed_ns": 0}))
        model_clock = Path(directory) / "D02-clock.json"
        model_clock.write_text(json.dumps({"elapsed_ns": 30_000_000_000}))
        processes = []
        credentials = {}
        logs = []
        try:
            for device, port in (("D01", 1161), ("D03", 1162), ("D02", 1163)):
                file = Path("/run") / device / "credentials.json"
                credentials[device] = json.loads(file.read_text())
                log = open(Path(directory) / device, "w+b")
                logs.append(log)
                env = os.environ.copy()
                env.update(POC_DEVICE_ID=device, POC_SNMP_PORT=str(port), POC_CREDENTIALS_FILE=str(file),
                           POC_VARIATION_DIR="/app/variation", PYTHONPATH="/app:/deps", PYTHONDONTWRITEBYTECODE="1")
                if device == "D03":
                    env["POC_MODEL_CLOCK_FILE"] = str(clock)
                if device == "D02":
                    env.update(POC_MODEL_CLOCK_FILE=str(model_clock), POC_RATE_OCTETS_PER_SECOND="1250000",
                               POC_SYS_NAME="poc-renamed-D02", POC_INTERFACE_COUNT="5")
                processes.append(subprocess.Popen([sys.executable, "/app/simulator/entrypoint.py"],
                                                  env=env, stdout=log, stderr=log))
            v2 = CommunityData(credentials["D01"]["community"], mpModel=1)
            c = credentials["D03"]
            v3 = UsmUserData(c["username"], c["auth_key"], c["privacy_key"],
                             authProtocol=usmHMAC192SHA256AuthProtocol, privProtocol=usmAesCfb128Protocol)
            if v3.security_level != "authPriv":
                raise RuntimeError("client security level is not authPriv")
            deadline = time.monotonic() + 15
            while True:
                if any(p.poll() is not None for p in processes):
                    raise RuntimeError("simulator fixture exited before readiness")
                try:
                    one = asyncio.run(query("D01", 1161, "1.3.6.1.2.1.1.5.0", v2))
                    three = asyncio.run(query("D03", 1162, "1.3.6.1.2.1.1.5.0", v3, "lab"))
                    break
                except RuntimeError:
                    if time.monotonic() >= deadline:
                        raise
                    time.sleep(0.1)
            if str(one) != "core-sw-01" or str(three) != "dist-sw-01":
                raise RuntimeError("sysName oracle mismatch")
            first = int(asyncio.run(query("D03", 1162, "1.3.6.1.2.1.31.1.1.1.6.1", v3, "lab")))
            clock.write_text(json.dumps({"elapsed_ns": 200_000_000}))
            second = int(asyncio.run(query("D03", 1162, "1.3.6.1.2.1.31.1.1.1.6.1", v3, "lab")))
            if first != 9007199254753337 or second != 9007199267253337:
                raise RuntimeError("Counter64 precision/advance oracle failed")
            v2_model = CommunityData(credentials["D02"]["community"], mpModel=1)
            name = str(asyncio.run(query("D02", 1163, "1.3.6.1.2.1.1.5.0", v2_model)))
            count = int(asyncio.run(query("D02", 1163, "1.3.6.1.2.1.2.1.0", v2_model)))
            model_counter = int(asyncio.run(query("D02", 1163, "1.3.6.1.2.1.31.1.1.1.6.5", v2_model)))
            if name != "poc-renamed-D02" or count != 5 or model_counter != 37_500_000:
                raise RuntimeError("bounded sysName/interface/rate fixture controls failed")
            if not any(receipt == (3, 24, "encryptedPDU") for receipt in wire_receipts):
                raise RuntimeError("no actual SHA-256 authPriv encrypted datagram receipt")
            # Healthy SHA-256 service must refuse the old SHA-1 client, then still answer SHA-256.
            old = UsmUserData(c["username"], c["auth_key"], c["privacy_key"],
                              authProtocol=usmHMACSHAAuthProtocol, privProtocol=usmAesCfb128Protocol)
            try:
                asyncio.run(query("D03", 1162, "1.3.6.1.2.1.1.5.0", old, "lab"))
            except RuntimeError:
                pass
            else:
                raise RuntimeError("old SHA-1 client was accepted by the SHA-256 fixture")
            if str(asyncio.run(query("D03", 1162, "1.3.6.1.2.1.1.5.0", v3, "lab"))) != "dist-sw-01":
                raise RuntimeError("SHA-256 positive control failed after SHA-1 refusal")
            print("PASS: authPriv on-wire flags=3, authentication length=24, encryptedPDU; old SHA-1 refused; SHA-256 positive retained.")
            print("PASS: v2c/v3 SHA-256-AES-128 sysName; exact Counter64 9007199254753337 then 9007199267253337; component only, not POC parent acceptance.")
            print("PASS: configured sysName, added interface 5 and 10% D02 rate (37,500,000 octets / 30s).")
        except BaseException:
            for log in logs:
                log.flush()
                log.seek(0)
                text = log.read().decode(errors="replace")
                for values in credentials.values():
                    for value in values.values():
                        text = text.replace(str(value), "<redacted>")
                print(text)
            raise
        finally:
            DgramAsyncioProtocol.send_message = original_send
            # Fixture process cleanup only, never Docker stop/fault injection.
            for p in processes:
                if p.poll() is None:
                    p.terminate()
            for p in processes:
                try:
                    p.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    p.kill()
                    p.wait(timeout=5)
            for log in logs:
                log.close()


if __name__ == "__main__":
    main()
