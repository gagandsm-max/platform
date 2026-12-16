#!/usr/bin/env python3
"""Cancellation fallback: only the previously recorded immutable container ID."""
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import time

from run import host_preflight  # Import defines helpers only; no runtime is started.

def main():
    # Work deadline may be expired during cleanup; job deadline remains binding.
    env = dict(os.environ)
    env['Q_WORK_DEADLINE'] = str(int(time.time()) + 60)
    env['Q_JOB_DEADLINE'] = str(int(time.time()) + 420)
    temp = host_preflight(env)
    project = 'qs-' + env['GITHUB_RUN_ID'] + '-' + env['GITHUB_RUN_ATTEMPT']
    root = temp / project
    record = root / 'evidence/active-acquisition.json'
    if root.is_symlink() or (record.exists() and record.is_symlink()):
        raise RuntimeError('cleanup custody path is a link')
    if not record.exists():
        raise RuntimeError('no acquisition record; cannot claim successful cleanup')
    data = json.loads(record.read_text())
    deadline = min(int(os.environ['Q_JOB_DEADLINE']), int(time.time()) + 240)
    def call(argv):
        budget = min(30, int(deadline - time.time()))
        if budget <= 1: raise RuntimeError('cleanup deadline exhausted')
        return subprocess.run(argv, capture_output=True, text=True, timeout=budget, check=True).stdout
    if data.get('status') != 'released':
        cid = data.get('id', '')
        if not re.fullmatch('[0-9a-f]{64}', cid): raise RuntimeError('unknown acquisition; retain for review')
        template = '{{.Id}}|{{.Name}}|{{index .Config.Labels "qualification.owner"}}|{{index .Config.Labels "com.docker.compose.project"}}|{{index .Config.Labels "com.docker.compose.service"}}'
        row = call(['docker', 'inspect', '--format', template, cid]).strip()
        service = data.get('service')
        if service not in ['vendor', 'compiler'] or row != f'{cid}|/{project}-{service}|{project}|{project}|{service}':
            raise RuntimeError('cleanup identity/ownership mismatch')
        call(['docker', 'stop', '--time', '20', cid])
        call(['docker', 'rm', cid])
    residuals = {}
    for kind, argv in [('containers', ['docker', 'ps', '-aq', '--filter', 'label=qualification.owner=' + project]),
                       ('volumes', ['docker', 'volume', 'ls', '-q', '--filter', 'label=com.docker.compose.project=' + project]),
                       ('networks', ['docker', 'network', 'ls', '-q', '--filter', 'label=com.docker.compose.project=' + project])]:
        residuals[kind] = call(argv).strip()
    if any(residuals.values()): raise RuntimeError('owned residuals remain: ' + json.dumps(residuals))
    print('QUALIFICATION_CLEANUP_VERIFIED ' + project)

if __name__ == '__main__':
    try: main()
    except Exception as e:
        print('QUALIFICATION_CLEANUP_HOLD ' + str(e), file=sys.stderr); sys.exit(1)
