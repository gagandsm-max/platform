#!/usr/bin/env python3
"""Offline tests for isolated POC lab target compose, isolation, and NCM SSH simulator."""

from __future__ import annotations

import hashlib
import hmac
import json
import os
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import check_isolation as ci  # noqa: E402

try:
    from cryptography.hazmat.primitives import serialization
    from cryptography.hazmat.primitives.asymmetric import ed25519, x25519
    from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
    import ncm_ssh_sim as sim  # noqa: E402
    HAS_CRYPTO = True
except ImportError:
    sim = None
    HAS_CRYPTO = False


class LabTargetsTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.protected = json.loads((HERE / "protected_stack.json").read_text(encoding="utf-8"))
        cls.targets = ci.parse_compose_yaml((HERE / "compose.lab-targets.yaml").read_text(encoding="utf-8"))

    def test_targets_compose_passes_isolation_checker(self) -> None:
        errors = ci.check_isolation(
            self.targets,
            self.protected,
            compose_dir=HERE,
            repo_root=HERE.parents[1],
            effective_project="poc-lab",
            require_sensor_separation=False,
        )
        self.assertEqual(errors, [], f"Expected clean isolation result, got: {errors}")

    def test_targets_compose_defines_one_snmp_one_ssh_and_three_icmp_without_host_ports(self) -> None:
        services = self.targets["services"]
        expected = {"sim-snmp-01", "sim-ssh-01", "sim-icmp-01", "sim-icmp-02", "sim-icmp-03"}
        self.assertEqual(set(services.keys()), expected)
        for name, svc in services.items():
            self.assertEqual(svc.get("read_only"), True, name)
            self.assertEqual(svc.get("restart"), "no", name)
            self.assertFalse(svc.get("ports"), f"{name} must not expose host ports")
            self.assertIn("poc-lab-net", svc.get("networks", []), name)

    def test_no_committed_credentials_in_lab_targets_files(self) -> None:
        current_user = os.environ.get("USER") or ""
        for fname in ("compose.lab-targets.yaml", "ncm_ssh_sim.py", "prepare_lab_targets.sh", "LAB_TARGETS_README.md", "watch_lab.sh"):
            text = (HERE / fname).read_text(encoding="utf-8")
            self.assertNotIn("BEGIN OPENSSH PRIVATE KEY", text, fname)
            self.assertNotIn("BEGIN PRIVATE KEY", text, fname)
            if current_user and current_user not in ("root", "runner", "platform"):
                self.assertNotIn(f"/home/{current_user}", text, fname)
                self.assertNotIn(f"/Users/{current_user}", text, fname)

    def test_combined_base_and_targets_compose_fits_within_cpu_and_memory_budget(self) -> None:
        base = ci.parse_compose_yaml((HERE / "compose.poc-lab.yaml").read_text(encoding="utf-8"))
        combined = {
            "name": base["name"],
            "networks": dict(base.get("networks") or {}),
            "volumes": dict(base.get("volumes") or {}),
            "services": {**base["services"], **self.targets["services"]},
        }
        errors = ci.check_isolation(
            combined,
            self.protected,
            compose_dir=HERE,
            repo_root=HERE.parents[1],
            effective_project="poc-lab",
        )
        self.assertEqual(errors, [], f"Expected combined compose within 7.50 CPU / 20 GiB budget, got: {errors}")

    @unittest.skipUnless(HAS_CRYPTO, "cryptography library available inside simulator container")
    def test_ncm_ssh_simulator_handshake_and_exec(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            creds = Path(td) / "credentials.json"
            creds.write_text(json.dumps({"username": "pocncm", "password": "pw-test-only"}), encoding="utf-8")
            prev = os.environ.get("NCM_CREDENTIALS_FILE")
            os.environ["NCM_CREDENTIALS_FILE"] = str(creds)
            try:
                user, pw, hk = sim._load_credentials()
            finally:
                if prev is None:
                    os.environ.pop("NCM_CREDENTIALS_FILE", None)
                else:
                    os.environ["NCM_CREDENTIALS_FILE"] = prev

            srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            srv.bind(("127.0.0.1", 0))
            srv.listen(1)
            port = srv.getsockname()[1]

            def accept_one() -> None:
                c, _ = srv.accept()
                try:
                    sim._SshConn(c, hk, user, pw).handle()
                finally:
                    c.close()

            threading.Thread(target=accept_one, daemon=True).start()
            cli = socket.create_connection(("127.0.0.1", port), timeout=5)
            try:
                sb = bytearray()
                while not sb.endswith(b"\n"):
                    sb.extend(cli.recv(1))
                self.assertTrue(sb.startswith(b"SSH-2.0-SimNCM_1.0"))
                cb = b"SSH-2.0-TestClient_1.0"
                cli.sendall(cb + b"\r\n")

                c_seq = [0]
                s_seq = [0]

                def c_send(payload: bytes, enc=None, mac_key=None) -> None:
                    bs = 16 if enc else 8
                    rem = (5 + len(payload) + 4) % bs
                    pl = 4 + ((bs - rem) % bs)
                    pkt = struct.pack(">IB", 1 + len(payload) + pl, pl) + payload + os.urandom(pl)
                    seq = struct.pack(">I", c_seq[0])
                    c_seq[0] += 1
                    wire = enc.update(pkt) + hmac.new(mac_key, seq + pkt, hashlib.sha256).digest() if enc else pkt
                    cli.sendall(wire)

                def c_recv(dec=None, mac_key=None) -> bytes:
                    bs = 16 if dec else 8
                    first = sim._read_exact(cli, bs)
                    fp = dec.update(first) if dec else first
                    (plen,) = struct.unpack_from(">I", fp, 0)
                    tot = 4 + plen
                    rest = sim._read_exact(cli, tot - bs)
                    rp = dec.update(rest) if dec else rest
                    plain = fp + rp
                    seq = struct.pack(">I", s_seq[0])
                    s_seq[0] += 1
                    if mac_key:
                        tag = sim._read_exact(cli, 32)
                        self.assertTrue(hmac.compare_digest(tag, hmac.new(mac_key, seq + plain, hashlib.sha256).digest()))
                    return plain[5:tot - plain[4]]

                i_s = c_recv()
                self.assertEqual(i_s[0], sim.SSH_MSG_KEXINIT)
                i_c = bytes([sim.SSH_MSG_KEXINIT]) + os.urandom(16) + b"".join(sim._s(x) for x in (
                    b"curve25519-sha256", b"ssh-ed25519", b"aes256-ctr", b"aes256-ctr",
                    b"hmac-sha2-256", b"hmac-sha2-256", b"none", b"none", b"", b"",
                )) + b"\x00\x00\x00\x00\x00"
                c_send(i_c)
                eph = x25519.X25519PrivateKey.generate()
                qc = eph.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
                c_send(bytes([sim.SSH_MSG_KEX_ECDH_INIT]) + sim._s(qc))
                rep = c_recv()
                self.assertEqual(rep[0], sim.SSH_MSG_KEX_ECDH_REPLY)
                ks, pos = sim._read_str(rep, 1)
                qs, pos = sim._read_str(rep, pos)
                sig, _ = sim._read_str(rep, pos)
                k = sim._mpint(eph.exchange(x25519.X25519PublicKey.from_public_bytes(qs)))
                h = hashlib.sha256(b"".join((
                    sim._s(cb), sim._s(sb.rstrip(b"\r\n")), sim._s(i_c), sim._s(i_s),
                    sim._s(ks), sim._s(qc), sim._s(qs), k,
                ))).digest()
                _, p2 = sim._read_str(ks, 0)
                pub_bytes, _ = sim._read_str(ks, p2)
                _, p3 = sim._read_str(sig, 0)
                sig_bytes, _ = sim._read_str(sig, p3)
                ed25519.Ed25519PublicKey.from_public_bytes(pub_bytes).verify(sig_bytes, h)
                self.assertEqual(c_recv()[0], sim.SSH_MSG_NEWKEYS)
                c_send(bytes([sim.SSH_MSG_NEWKEYS]))

                enc = Cipher(algorithms.AES(sim._derive_key(k, h, b"C", h, 32)), modes.CTR(sim._derive_key(k, h, b"A", h, 16))).encryptor()
                dec = Cipher(algorithms.AES(sim._derive_key(k, h, b"D", h, 32)), modes.CTR(sim._derive_key(k, h, b"B", h, 16))).decryptor()
                cmac = sim._derive_key(k, h, b"E", h, 32)
                smac = sim._derive_key(k, h, b"F", h, 32)

                c_send(bytes([sim.SSH_MSG_SERVICE_REQUEST]) + sim._s(b"ssh-userauth"), enc, cmac)
                self.assertEqual(c_recv(dec, smac)[0], sim.SSH_MSG_SERVICE_ACCEPT)
                c_send(bytes([sim.SSH_MSG_USERAUTH_REQUEST]) + sim._s(b"pocncm") + sim._s(b"ssh-connection") + sim._s(b"password") + b"\x00" + sim._s(b"pw-test-only"), enc, cmac)
                self.assertEqual(c_recv(dec, smac)[0], sim.SSH_MSG_USERAUTH_SUCCESS)
                c_send(bytes([sim.SSH_MSG_CHANNEL_OPEN]) + sim._s(b"session") + struct.pack(">III", 7, 65536, 32768), enc, cmac)
                self.assertEqual(c_recv(dec, smac)[0], sim.SSH_MSG_CHANNEL_OPEN_CONFIRMATION)
                c_send(bytes([sim.SSH_MSG_CHANNEL_REQUEST]) + struct.pack(">I", 0) + sim._s(b"exec") + b"\x01" + sim._s(b"show running-config"), enc, cmac)
                self.assertEqual(c_recv(dec, smac)[0], sim.SSH_MSG_CHANNEL_SUCCESS)
                data = c_recv(dec, smac)
                self.assertEqual(data[0], sim.SSH_MSG_CHANNEL_DATA)
                self.assertIn(b"hostname poc-ncm-sw-01", data)
                self.assertIn(b"\nend\n", data)
            finally:
                cli.close()
                srv.close()

    def test_watch_lab_script_renders_redacted_progress_and_finish_banner(self) -> None:
        watch_script = HERE / "watch_lab.sh"
        self.assertTrue(watch_script.is_file())
        syntax = subprocess.run(["bash", "-n", str(watch_script)], text=True, capture_output=True)
        self.assertEqual(syntax.returncode, 0, syntax.stderr)

        with tempfile.TemporaryDirectory() as td:
            tpath = Path(td)
            log_dir = tpath / "logs"
            log_dir.mkdir()

            log_file = log_dir / "smoke-20261228_1830.log"
            log_file.write_text(
                "Authorization: Bearer supersecrettoken123\n"
                "IP 10.20.30.40 MAC aa:bb:cc:dd:ee:ff password=mysecretpass\n"
                "Path /Users/alice/workspace and /home/bob/work\n",
                encoding="utf-8",
            )

            env = dict(os.environ)
            env["POC_LAB_LOG_DIR"] = str(log_dir)
            env["POC_LAB_WATCH_NO_CLEAR"] = "1"
            watch_cmd = [
                "bash",
                "-c",
                "docker() { printf 'poc-lab-core-1\\tUp 12 seconds (healthy)\\n'; }; export -f docker; exec bash \"$1\" --once",
                "_",
                str(watch_script),
            ]

            running = subprocess.run(watch_cmd, env=env, text=True, capture_output=True)
            self.assertEqual(running.returncode, 0, running.stderr)
            self.assertIn("poc-lab-core-1\tUp 12 seconds (healthy)", running.stdout)
            self.assertIn("[REDACTED]", running.stdout)
            self.assertIn("[REDACTED_IP]", running.stdout)
            self.assertIn("[REDACTED_MAC]", running.stdout)
            self.assertNotIn("supersecrettoken123", running.stdout)
            self.assertNotIn("mysecretpass", running.stdout)
            self.assertNotIn("10.20.30.40", running.stdout)
            self.assertNotIn("aa:bb:cc:dd:ee:ff", running.stdout)
            self.assertNotIn("/Users/alice", running.stdout)
            self.assertNotIn("/home/bob", running.stdout)
            self.assertNotIn("LAB RUN FINISHED", running.stdout)

            with log_file.open("a", encoding="utf-8") as fh:
                fh.write("SMOKE DONE pass=8 fail=0 log=smoke-20261228_1830.log\n")

            done = subprocess.run(watch_cmd, env=env, text=True, capture_output=True)
            self.assertEqual(done.returncode, 0, done.stderr)
            self.assertIn("SMOKE DONE pass=8 fail=0 log=smoke-20261228_1830.log", done.stdout)
            self.assertIn("LAB RUN FINISHED", done.stdout)

    @unittest.skipUnless(HAS_CRYPTO, "cryptography library available inside simulator container")
    def test_ncm_ssh_simulator_reads_updated_running_config_file(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            cfg = Path(td) / "running-config.txt"
            cfg.write_text("hostname v1\n", encoding="utf-8")
            prev = os.environ.get("NCM_RUNNING_CONFIG_FILE")
            os.environ["NCM_RUNNING_CONFIG_FILE"] = str(cfg)
            try:
                self.assertEqual(sim._resolve_command_output("show running-config"), "hostname v1\n")
                tmp = Path(td) / ".running-config.tmp"
                tmp.write_text("hostname v2\n", encoding="utf-8")
                tmp.replace(cfg)
                self.assertEqual(sim._resolve_command_output("show running-config"), "hostname v2\n")
            finally:
                if prev is None:
                    os.environ.pop("NCM_RUNNING_CONFIG_FILE", None)
                else:
                    os.environ["NCM_RUNNING_CONFIG_FILE"] = prev


if __name__ == "__main__":
    unittest.main(verbosity=2)
