#!/usr/bin/env python3
"""Minimal read-only SSH-2.0 simulated network device responder for NCM lab testing.

Implements RFC 4253/4252/4254 (curve25519-sha256, ssh-ed25519, aes256-ctr, hmac-sha2-256)
using Python stdlib and cryptography (no third-party SSH dependency / no new licence).
Intended strictly for isolated POC lab testing.
"""

from __future__ import annotations

import hmac
import hashlib
import json
import os
import secrets
import signal
import socket
import struct
import sys
import threading
from pathlib import Path

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ed25519, x25519
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

BANNER = b"SSH-2.0-SimNCM_1.0"

SSH_MSG_DISCONNECT = 1
SSH_MSG_IGNORE = 2
SSH_MSG_SERVICE_REQUEST = 5
SSH_MSG_SERVICE_ACCEPT = 6
SSH_MSG_EXT_INFO = 7
SSH_MSG_KEXINIT = 20
SSH_MSG_NEWKEYS = 21
SSH_MSG_KEX_ECDH_INIT = 30
SSH_MSG_KEX_ECDH_REPLY = 31
SSH_MSG_USERAUTH_REQUEST = 50
SSH_MSG_USERAUTH_FAILURE = 51
SSH_MSG_USERAUTH_SUCCESS = 52
SSH_MSG_GLOBAL_REQUEST = 80
SSH_MSG_REQUEST_FAILURE = 82
SSH_MSG_CHANNEL_OPEN = 90
SSH_MSG_CHANNEL_OPEN_CONFIRMATION = 91
SSH_MSG_CHANNEL_OPEN_FAILURE = 92
SSH_MSG_CHANNEL_WINDOW_ADJUST = 93
SSH_MSG_CHANNEL_EOF = 96
SSH_MSG_CHANNEL_CLOSE = 97
SSH_MSG_CHANNEL_DATA = 94
SSH_MSG_CHANNEL_REQUEST = 98
SSH_MSG_CHANNEL_SUCCESS = 99
SSH_MSG_CHANNEL_FAILURE = 100

SAMPLE_CONFIGS = {
    "show running-config": (
        "!\n"
        "version 15.9\n"
        "hostname poc-ncm-sw-01\n"
        "!\n"
        "interface GigabitEthernet0/1\n"
        " description simulated-uplink\n"
        " no shutdown\n"
        "!\n"
        "line vty 0 4\n"
        " transport input ssh\n"
        "!\n"
        "end\n"
    ),
    "show configuration | display set | no-more": (
        "set system host-name poc-ncm-junos-01\n"
        "set interfaces ge-0/0/0 description simulated-uplink\n"
        "set system services ssh\n"
    ),
    "show full-configuration": (
        "#config-version=FGVM-7.0-POC\n"
        "config system global\n"
        "    set hostname \"poc-ncm-fw-01\"\n"
        "end\n"
    ),
}


def _resolve_command_output(cmd: str) -> str | None:
    if cmd == "show running-config":
        cfg_path = os.environ.get("NCM_RUNNING_CONFIG_FILE", "")
        if cfg_path:
            path = Path(cfg_path)
            if path.is_file():
                return path.read_text(encoding="utf-8")
    return SAMPLE_CONFIGS.get(cmd)


def _s(data: bytes) -> bytes:
    return struct.pack(">I", len(data)) + data


def _mpint(raw: bytes) -> bytes:
    stripped = raw.lstrip(b"\x00")
    if not stripped:
        return struct.pack(">I", 0)
    if stripped[0] & 0x80:
        stripped = b"\x00" + stripped
    return struct.pack(">I", len(stripped)) + stripped


def _read_exact(sock: socket.socket, n: int) -> bytes:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise EOFError("unexpected EOF")
        buf.extend(chunk)
    return bytes(buf)


def _read_str(buf: bytes, offset: int) -> tuple[bytes, int]:
    (length,) = struct.unpack_from(">I", buf, offset)
    offset += 4
    val = buf[offset:offset + length]
    if len(val) != length:
        raise ValueError("truncated string")
    return val, offset + length


def _derive_key(shared_k: bytes, exchange_h: bytes, letter: bytes, session_id: bytes, size: int) -> bytes:
    out = b""
    seed = shared_k + exchange_h + letter + session_id
    cur = hashlib.sha256(seed).digest()
    out += cur
    while len(out) < size:
        cur = hashlib.sha256(shared_k + exchange_h + out).digest()
        out += cur
    return out[:size]


class _SshConn:
    def __init__(self, sock: socket.socket, host_key: ed25519.Ed25519PrivateKey, expected_user: str, expected_pass: str) -> None:
        self.sock = sock
        self.host_key = host_key
        self.expected_user = expected_user
        self.expected_pass = expected_pass
        self.c2s_seq = 0
        self.s2c_seq = 0
        self.enc = None
        self.dec = None
        self.s2c_mac: bytes | None = None
        self.c2s_mac: bytes | None = None
        self.block_size = 8

    def send_packet(self, payload: bytes) -> None:
        bs = self.block_size
        min_pad = 4
        # total unencrypted packet (excluding MAC) = 4 + 1 + len(payload) + pad_len
        rem = (5 + len(payload) + min_pad) % bs
        pad_len = min_pad + ((bs - rem) % bs)
        pkt_len = 1 + len(payload) + pad_len
        plain = struct.pack(">IB", pkt_len, pad_len) + payload + secrets.token_bytes(pad_len)
        seq_bytes = struct.pack(">I", self.s2c_seq)
        self.s2c_seq = (self.s2c_seq + 1) & 0xFFFFFFFF
        if self.enc is not None and self.s2c_mac is not None:
            tag = hmac.new(self.s2c_mac, seq_bytes + plain, hashlib.sha256).digest()
            wire = self.enc.update(plain) + tag
        else:
            wire = plain
        self.sock.sendall(wire)

    def recv_packet(self) -> bytes:
        bs = self.block_size
        first = _read_exact(self.sock, bs)
        if self.dec is not None:
            first_plain = self.dec.update(first)
        else:
            first_plain = first
        (pkt_len,) = struct.unpack_from(">I", first_plain, 0)
        if pkt_len < 2 or pkt_len > 262144:
            raise ValueError(f"invalid packet length: {pkt_len}")
        total_len = 4 + pkt_len
        remaining = total_len - bs
        if remaining < 0 or remaining % bs != 0:
            raise ValueError("misaligned packet")
        rest = _read_exact(self.sock, remaining)
        rest_plain = self.dec.update(rest) if self.dec is not None else rest
        plain = first_plain + rest_plain
        seq_bytes = struct.pack(">I", self.c2s_seq)
        self.c2s_seq = (self.c2s_seq + 1) & 0xFFFFFFFF
        if self.c2s_mac is not None:
            mac_recv = _read_exact(self.sock, 32)
            mac_calc = hmac.new(self.c2s_mac, seq_bytes + plain, hashlib.sha256).digest()
            if not hmac.compare_digest(mac_recv, mac_calc):
                raise ValueError("MAC verification failed")
        pad_len = plain[4]
        return plain[5:total_len - pad_len]

    def _build_kexinit(self) -> bytes:
        lists = [
            b"curve25519-sha256",
            b"ssh-ed25519",
            b"aes256-ctr",
            b"aes256-ctr",
            b"hmac-sha2-256",
            b"hmac-sha2-256",
            b"none",
            b"none",
            b"",
            b"",
        ]
        return bytes([SSH_MSG_KEXINIT]) + secrets.token_bytes(16) + b"".join(_s(x) for x in lists) + b"\x00\x00\x00\x00\x00"

    def handle(self) -> None:
        self.sock.settimeout(15.0)
        # 1. Banner exchange
        self.sock.sendall(BANNER + b"\r\n")
        client_banner_raw = bytearray()
        while len(client_banner_raw) < 255:
            ch = _read_exact(self.sock, 1)
            client_banner_raw.extend(ch)
            if client_banner_raw.endswith(b"\n"):
                break
        if not client_banner_raw.startswith(b"SSH-2.0-"):
            return
        v_c = bytes(client_banner_raw).rstrip(b"\r\n")

        # 2. KEXINIT
        i_s = self._build_kexinit()
        self.send_packet(i_s)
        i_c = self.recv_packet()
        if not i_c or i_c[0] != SSH_MSG_KEXINIT:
            return

        # 3. ECDH KEX
        kex_init = self.recv_packet()
        if not kex_init or kex_init[0] != SSH_MSG_KEX_ECDH_INIT:
            return
        q_c, _ = _read_str(kex_init, 1)
        client_eph = x25519.X25519PublicKey.from_public_bytes(q_c)
        server_eph = x25519.X25519PrivateKey.generate()
        q_s = server_eph.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
        shared_k = _mpint(server_eph.exchange(client_eph))

        pub_raw = self.host_key.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
        k_s = _s(b"ssh-ed25519") + _s(pub_raw)

        hash_input = b"".join([
            _s(v_c),
            _s(BANNER),
            _s(i_c),
            _s(i_s),
            _s(k_s),
            _s(q_c),
            _s(q_s),
            shared_k,
        ])
        exchange_h = hashlib.sha256(hash_input).digest()
        sig = _s(b"ssh-ed25519") + _s(self.host_key.sign(exchange_h))
        self.send_packet(bytes([SSH_MSG_KEX_ECDH_REPLY]) + _s(k_s) + _s(q_s) + _s(sig))

        # 4. NEWKEYS
        self.send_packet(bytes([SSH_MSG_NEWKEYS]))
        nk = self.recv_packet()
        if not nk or nk[0] != SSH_MSG_NEWKEYS:
            return

        iv_c2s = _derive_key(shared_k, exchange_h, b"A", exchange_h, 16)
        iv_s2c = _derive_key(shared_k, exchange_h, b"B", exchange_h, 16)
        enc_c2s = _derive_key(shared_k, exchange_h, b"C", exchange_h, 32)
        enc_s2c = _derive_key(shared_k, exchange_h, b"D", exchange_h, 32)
        self.c2s_mac = _derive_key(shared_k, exchange_h, b"E", exchange_h, 32)
        self.s2c_mac = _derive_key(shared_k, exchange_h, b"F", exchange_h, 32)
        self.dec = Cipher(algorithms.AES(enc_c2s), modes.CTR(iv_c2s)).decryptor()
        self.enc = Cipher(algorithms.AES(enc_s2c), modes.CTR(iv_s2c)).encryptor()
        self.block_size = 16

        # 5. Service + Userauth + Exec Channel Loop
        authenticated = False
        client_channels: dict[int, int] = {}
        while True:
            try:
                pkt = self.recv_packet()
            except EOFError:
                return
            if not pkt:
                return
            msg = pkt[0]
            if msg in (SSH_MSG_IGNORE, SSH_MSG_EXT_INFO, SSH_MSG_CHANNEL_WINDOW_ADJUST):
                continue
            if msg == SSH_MSG_DISCONNECT:
                return
            if msg == SSH_MSG_SERVICE_REQUEST:
                svc, _ = _read_str(pkt, 1)
                if svc == b"ssh-userauth":
                    self.send_packet(bytes([SSH_MSG_SERVICE_ACCEPT]) + _s(b"ssh-userauth"))
                else:
                    return
            elif msg == SSH_MSG_USERAUTH_REQUEST:
                user_b, pos = _read_str(pkt, 1)
                svc_b, pos = _read_str(pkt, pos)
                method_b, pos = _read_str(pkt, pos)
                user = user_b.decode("utf-8", errors="replace")
                if svc_b == b"ssh-connection" and method_b == b"password":
                    change_pw = pkt[pos]
                    pw_b, _ = _read_str(pkt, pos + 1)
                    pw = pw_b.decode("utf-8", errors="replace")
                    if (
                        change_pw == 0
                        and hmac.compare_digest(user, self.expected_user)
                        and hmac.compare_digest(pw, self.expected_pass)
                    ):
                        authenticated = True
                        self.send_packet(bytes([SSH_MSG_USERAUTH_SUCCESS]))
                        continue
                self.send_packet(bytes([SSH_MSG_USERAUTH_FAILURE]) + _s(b"password") + b"\x00")
            elif msg == SSH_MSG_GLOBAL_REQUEST:
                _, pos = _read_str(pkt, 1)
                if pkt[pos]:
                    self.send_packet(bytes([SSH_MSG_REQUEST_FAILURE]))
            elif msg == SSH_MSG_CHANNEL_OPEN:
                if not authenticated:
                    return
                ch_type, pos = _read_str(pkt, 1)
                sender_ch, _, _ = struct.unpack_from(">III", pkt, pos)
                if ch_type == b"session":
                    client_channels[0] = sender_ch
                    self.send_packet(
                        bytes([SSH_MSG_CHANNEL_OPEN_CONFIRMATION])
                        + struct.pack(">IIII", sender_ch, 0, 65536, 32768)
                    )
                else:
                    self.send_packet(
                        bytes([SSH_MSG_CHANNEL_OPEN_FAILURE])
                        + struct.pack(">II", sender_ch, 3)
                        + _s(b"unsupported channel")
                        + _s(b"")
                    )
            elif msg == SSH_MSG_CHANNEL_REQUEST:
                if not authenticated:
                    return
                (rcpt_ch,) = struct.unpack_from(">I", pkt, 1)
                req_type, pos = _read_str(pkt, 5)
                want_reply = pkt[pos]
                pos += 1
                client_ch = client_channels.get(rcpt_ch, 0)
                if req_type == b"exec":
                    cmd_b, _ = _read_str(pkt, pos)
                    cmd = cmd_b.decode("utf-8", errors="replace").strip()
                    if want_reply:
                        self.send_packet(bytes([SSH_MSG_CHANNEL_SUCCESS]) + struct.pack(">I", client_ch))
                    out = _resolve_command_output(cmd)
                    if out is None and cmd.startswith("for f in /etc/hostname"):
                        out = "### /etc/hostname\npoc-ncm-linux-01\n"
                    if out is None:
                        err_text = f"% Invalid command: {cmd}\n".encode("utf-8")
                        self.send_packet(bytes([SSH_MSG_CHANNEL_DATA]) + struct.pack(">I", client_ch) + _s(err_text))
                        exit_code = 1
                    else:
                        self.send_packet(bytes([SSH_MSG_CHANNEL_DATA]) + struct.pack(">I", client_ch) + _s(out.encode("utf-8")))
                        exit_code = 0
                    self.send_packet(
                        bytes([SSH_MSG_CHANNEL_REQUEST])
                        + struct.pack(">I", client_ch)
                        + _s(b"exit-status")
                        + b"\x00"
                        + struct.pack(">I", exit_code)
                    )
                    self.send_packet(bytes([SSH_MSG_CHANNEL_EOF]) + struct.pack(">I", client_ch))
                    self.send_packet(bytes([SSH_MSG_CHANNEL_CLOSE]) + struct.pack(">I", client_ch))
                    return
                else:
                    if want_reply:
                        self.send_packet(bytes([SSH_MSG_CHANNEL_FAILURE]) + struct.pack(">I", client_ch))
            elif msg in (SSH_MSG_CHANNEL_EOF, SSH_MSG_CHANNEL_CLOSE):
                return


def _load_credentials() -> tuple[str, str, ed25519.Ed25519PrivateKey]:
    creds_path = os.environ.get("NCM_CREDENTIALS_FILE", "/run/poc-ncm/credentials.json")
    if creds_path and Path(creds_path).is_file():
        doc = json.loads(Path(creds_path).read_text(encoding="utf-8"))
        user = str(doc["username"])
        password = str(doc["password"])
        key_path = doc.get("host_key_path")
        if key_path and Path(key_path).is_file():
            key_bytes = Path(key_path).read_bytes()
            host_key = serialization.load_pem_private_key(key_bytes, password=None)
            if not isinstance(host_key, ed25519.Ed25519PrivateKey):
                raise ValueError("host_key_path must hold an Ed25519 private key")
        else:
            host_key = ed25519.Ed25519PrivateKey.generate()
        return user, password, host_key
    raise SystemExit("FATAL: NCM_CREDENTIALS_FILE missing; refuse to start without private runtime credentials")


def main() -> int:
    user, password, host_key = _load_credentials()
    bind_host = os.environ.get("NCM_SSH_BIND", "0.0.0.0")
    port = int(os.environ.get("NCM_SSH_PORT", "2222"))

    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((bind_host, port))
    srv.listen(16)

    stop = threading.Event()
    signal.signal(signal.SIGTERM, lambda *_: stop.set())
    signal.signal(signal.SIGINT, lambda *_: stop.set())
    srv.settimeout(1.0)

    while not stop.is_set():
        try:
            conn, _ = srv.accept()
        except TimeoutError:
            continue
        t = threading.Thread(
            target=lambda s: _handle_safe(s, host_key, user, password),
            args=(conn,),
            daemon=True,
        )
        t.start()
    srv.close()
    return 0


def _handle_safe(sock: socket.socket, host_key: ed25519.Ed25519PrivateKey, user: str, password: str) -> None:
    try:
        _SshConn(sock, host_key, user, password).handle()
    except Exception:
        pass
    finally:
        try:
            sock.close()
        except OSError:
            pass


if __name__ == "__main__":
    raise SystemExit(main())
