"""Lightweight preparation checks only. No Docker/JVM/product execution."""
import base64
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest

import run

HERE = Path(__file__).resolve().parent

class PreparationChecks(unittest.TestCase):
    def test_local_refusal(self):
        env = {**os.environ, 'GITHUB_ACTIONS': 'false'}
        r = subprocess.run([sys.executable, '-I', '-B', str(HERE / 'run.py')], env=env, capture_output=True, text=True)
        self.assertEqual(r.returncode, 78)
        self.assertIn('HOSTED_ADMISSION_REQUIRED:GITHUB_ACTIONS', r.stderr)

    def test_endpoint_override_refused(self):
        env = dict(GITHUB_ACTIONS='true', RUNNER_ENVIRONMENT='github-hosted', RUNNER_OS='Linux',
                   GITHUB_REPOSITORY='gagandsm-max/platform', DOCKER_HOST='tcp://synthetic.invalid:1234')
        with self.assertRaisesRegex(RuntimeError, 'endpoint override'):
            run.host_preflight(env)

    def test_expired_cutoff_refused(self):
        with tempfile.TemporaryDirectory() as temp:
            env = dict(GITHUB_ACTIONS='true', RUNNER_ENVIRONMENT='github-hosted', RUNNER_OS='Linux',
                       GITHUB_REPOSITORY='gagandsm-max/platform', GITHUB_RUN_ID='1', GITHUB_RUN_ATTEMPT='1',
                       Q_REVIEWED_PRODUCT_COMMIT=run.PLAN['product_commit'], RUNNER_TEMP=temp,
                       Q_WORK_DEADLINE=str(int(time.time()) - 1), Q_JOB_DEADLINE=str(int(time.time()) + 360))
            with self.assertRaisesRegex(RuntimeError, 'cutoff unavailable/expired'):
                run.host_preflight(env)

    def recover(self, mutate=None):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            data = {'result.json': b'{"fixture":"evidence decoder control, not vendor result"}\n'}
            data['MANIFEST.sha256'] = (hashlib.sha256(data['result.json']).hexdigest() + '  result.json\n').encode()
            lines = []
            for name, value in data.items():
                encoded = base64.b64encode(value).decode()
                lines.append('job\tstep\ttimestamp\tQ_EVIDENCE_BEGIN ' + name + ' ' + str(len(value)) + ' ' + hashlib.sha256(value).hexdigest())
                for i in range(0, len(encoded), 12):
                    lines.append('job\tstep\ttimestamp\tQ_EVIDENCE_DATA ' + encoded[i:i + 12])
                lines.append('job\tstep\ttimestamp\tQ_EVIDENCE_END ' + name)
            text = '\n'.join(lines) + '\n'
            if mutate == 'duplicate': text += text
            if mutate == 'tamper': text = text.replace('Q_EVIDENCE_DATA ', 'Q_EVIDENCE_DATA A', 1)
            if mutate == 'truncated': text = text[:text.index('Q_EVIDENCE_BEGIN MANIFEST.sha256')]
            (root / 'log').write_text(text)
            r = subprocess.run([sys.executable, '-I', '-B', str(HERE / 'recover-evidence.py'), str(root / 'log'), str(root / 'new-output')], capture_output=True, text=True)
            if mutate is None:
                self.assertEqual(r.returncode, 0, r.stderr)
                self.assertEqual((root / 'new-output/result.json').read_bytes(), data['result.json'])
            else: self.assertNotEqual(r.returncode, 0)

    def test_log_envelope_roundtrip(self): self.recover()
    def test_log_tamper_denied(self): self.recover('tamper')
    def test_log_duplicate_denied(self): self.recover('duplicate')
    def test_log_truncation_denied(self): self.recover('truncated')

if __name__ == '__main__': unittest.main()
