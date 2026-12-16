#!/usr/bin/env python3
"""Reconstruct bounded synthetic evidence from downloaded GitHub job log text, offline."""
import base64
import hashlib
from pathlib import Path
import re
import sys

source = Path(sys.argv[1]).read_text()
out = Path(sys.argv[2]); out.mkdir(mode=0o700)  # Never overwrite an older receipt.
pattern = re.compile(r'Q_EVIDENCE_BEGIN ([A-Za-z0-9_.-]+) ([0-9]+) ([0-9a-f]{64})\s*\n(.*?)Q_EVIDENCE_END \1', re.S)
seen = set(); total = 0
for match in pattern.finditer(source):
    name, size, expected, encoded = match.groups()
    if name in seen or name in ['.', '..'] or int(size) > 524288: raise SystemExit('invalid/duplicate evidence')
    # Ignore only ordinary job/step/timestamp prefixes, never decoded content.
    chunks = re.findall(r'Q_EVIDENCE_DATA ([A-Za-z0-9+/=]+)', encoded)
    data = base64.b64decode(''.join(chunks), validate=True)
    total += len(data)
    if len(data) != int(size) or hashlib.sha256(data).hexdigest() != expected or total > 1100000:
        raise SystemExit('evidence identity/budget mismatch')
    (out / name).write_bytes(data); seen.add(name)
if not {'result.json', 'MANIFEST.sha256'}.issubset(seen): raise SystemExit('incomplete evidence envelopes')
entries = (out / 'MANIFEST.sha256').read_text().splitlines()
listed = set()
for line in entries:
    expected, name = line.split('  ', 1)
    if not re.fullmatch('[A-Za-z0-9_.-]+', name) or name in listed: raise SystemExit('invalid manifest')
    listed.add(name)
    if name not in seen or hashlib.sha256((out / name).read_bytes()).hexdigest() != expected:
        raise SystemExit('manifest mismatch')
if listed != seen - {'MANIFEST.sha256'}: raise SystemExit('manifest inventory mismatch')
print('RECOVERED_AND_HASH_VERIFIED', len(seen), 'synthetic evidence files; review result.json and job exit separately')
