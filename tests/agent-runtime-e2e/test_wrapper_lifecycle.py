"""Disposable subprocess controls for the real wrapper; Docker/PKI are synthetic.

No product deployment or network access. Isolation invariants have their own suite.
"""
import os
import fcntl
import hashlib
import json
from pathlib import Path
import shutil
import signal
import subprocess
import tempfile
import time
import unittest

WRAPPER = Path(__file__).with_name('run-isolated.sh')


def running(pid):
    try:
        return Path(f'/proc/{pid}/stat').read_text().split(') ', 1)[1][0] != 'Z'
    except FileNotFoundError:
        return False


class WrapperLifecycleTest(unittest.TestCase):
    def exercise(self, mode, cancellation=None, cleanup_fail=False, stage='workload'):
        with tempfile.TemporaryDirectory(prefix='int07-lifecycle-') as temp:
            root = Path(temp)
            scripts = root / 'tests/agent-runtime-e2e'
            scripts.mkdir(parents=True)
            (root / 'scripts').mkdir()
            (root / 'deploy/docker/kafka').mkdir(parents=True)
            (root / 'bin').mkdir()
            shutil.copyfile(WRAPPER, scripts / 'run-isolated.sh')
            helper=root/'scripts/runtime_owner.py'
            shutil.copyfile(WRAPPER.parents[1].parent/'scripts/runtime_owner.py', helper)
            (scripts / 'isolation.py').write_text('import sys\nif sys.argv[1] == "render": print("{}")\n')
            workload = '''#!/bin/bash
set -eu
if [[ ${CASE_MODE} == success ]]; then exit 0; fi
if [[ ${CASE_MODE} == failure ]]; then exit 23; fi
if [[ ${CASE_MODE} == stubborn || ${CASE_MODE} == orphan ]]; then trap '' TERM; fi
sleep 120 &
child=$!
printf '%s %s\\n' "$$" "$child" > "$CASE_ROOT/pids"
if [[ ${CASE_MODE} == orphan ]]; then exit 0; fi
if [[ ${CASE_MODE} != stubborn ]]; then
trap 'kill "$child" 2>/dev/null || :; wait "$child" 2>/dev/null || :; exit 143' TERM
fi
trap 'kill "$child" 2>/dev/null || :; wait "$child" 2>/dev/null || :; exit 130' INT
: > "$CASE_ROOT/ready"
wait "$child"
'''
            (scripts / 'run.sh').write_text(workload)
            (scripts / 'generate-certs.sh').write_text('exit 0\n')
            (root / 'scripts/generate-dev-certs.sh').write_text(workload if stage == 'setup' else 'exit 0\n')
            (root / 'deploy/docker/kafka/deployment-preflight.sh').write_text('exit 0\n')
            docker = root / 'bin/docker'
            docker.write_text('''#!/bin/bash
set -eu
case "$*" in
 *"config --format json"*) echo '{}';;
 *" down "*) echo down >> "$CASE_ROOT/cleanup-calls"; exit "$CASE_CLEANUP_FAIL";;
 "container inspect "*|"volume inspect "*) exit 1;;
esac
''')
            docker.chmod(0o755)
            subprocess.run(['git', 'init', '-q', str(root)], check=True)
            subprocess.run(['git', '-C', str(root), 'add', '.'], check=True)
            subprocess.run(['git', '-C', str(root), '-c', 'user.name=Lifecycle Fixture',
                            '-c', 'user.email=fixture@example.invalid', 'commit', '-qm', 'fixture'], check=True)
            env = dict(os.environ, PATH=str(root/'bin')+':'+os.environ['PATH'],
                       PLATFORM_E2E_RUN_DIR=str(root/'run'), CASE_ROOT=str(root),
                       CASE_MODE=mode, CASE_CLEANUP_FAIL=str(int(cleanup_fail)))
            # Fixture-only inherited custody; exercise the real production checker while
            # retaining every wrapper exit/signal/foreign-resource assertion below.
            lock=root/'fixture.lock';lock.write_text('{}')
            fd=os.open(lock,os.O_RDWR);fcntl.flock(fd,fcntl.LOCK_EX|fcntl.LOCK_NB)
            identity=os.fstat(fd)
            context=dict(fd=fd,lock=str(lock),inode=identity.st_ino,device=identity.st_dev,
                         operation_id='wrapper-fixture',pid=os.getpid(),root=str(root),
                         project='agent-e2e-fixture',compose=str(root/'run/compose.json'),
                         helper_sha256=hashlib.sha256(helper.read_bytes()).hexdigest())
            metadata=dict(context,status='HELD',cleanup_verified=False)
            os.write(fd,json.dumps(metadata).encode())
            env.update(PLATFORM_RUNTIME_CONTEXT=json.dumps(context),COMPOSE_PROJECT_NAME=context['project'],COMPOSE_FILE=context['compose'])
            # A genuinely foreign sentinel must survive wrapper cancellation/cleanup.
            foreign = subprocess.Popen(['sleep', '120'], start_new_session=True)
            proc = subprocess.Popen(['bash', str(scripts/'run-isolated.sh')], env=env,
                                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT, start_new_session=True, pass_fds=(fd,))
            try:
                if cancellation:
                    deadline = time.monotonic()+10
                    while not (root/'ready').exists() and proc.poll() is None and time.monotonic()<deadline:
                        time.sleep(.02)
                    self.assertTrue((root/'ready').exists(), 'owned workload did not start')
                    proc.send_signal(cancellation)
                output, _ = proc.communicate(timeout=15)
                expected = 128+cancellation if cancellation else (1 if cleanup_fail else (23 if mode == 'failure' else (1 if mode == 'orphan' else 0)))
                self.assertEqual(expected, proc.returncode, output.decode())
                fields = dict(line.split('=', 1) for line in (root/'run/exits.txt').read_text().splitlines())
                self.assertEqual(str(int(cleanup_fail)), fields['cleanup_exit'])
                if stage == 'setup':
                    self.assertEqual('NOT_STARTED', fields['workload_exit'])
                    self.assertEqual('setup', fields['phase'])
                else:
                    self.assertEqual(str(128+cancellation if cancellation else (23 if mode=='failure' else (1 if mode=='orphan' else 0))), fields['workload_exit'])
                self.assertEqual(['down'], (root/'cleanup-calls').read_text().splitlines())
                if cancellation:
                    self.assertEqual(signal.Signals(cancellation).name, fields['signal'])
                if cancellation or mode == 'orphan':
                    for pid in map(int, (root/'pids').read_text().split()):
                        self.assertFalse(running(pid), f'owned descendant {pid} survived')
                self.assertIsNone(foreign.poll(), 'foreign process was terminated')
            finally:
                evidence = os.environ.get('LIFECYCLE_EVIDENCE_DIR')
                if evidence:
                    dest = Path(evidence) / (mode + '-' + stage + '-' + str(cancellation) + '-' + str(cleanup_fail))
                    dest.mkdir(parents=True, exist_ok=False)
                    if (root/'run').exists(): shutil.copytree(root/'run', dest/'run')
                    (dest/'outcome.txt').write_text('returncode=' + str(proc.poll()) + '\n')
                    for name in ('pids', 'cleanup-calls'):
                        if (root/name).exists(): shutil.copyfile(root/name, dest/name)
                if proc.poll() is None:
                    proc.kill(); proc.wait()
                # Only fixture-owned session and explicitly recorded descendants.
                try: os.killpg(proc.pid, signal.SIGKILL)
                except ProcessLookupError: pass
                if (root/'pids').exists():
                    for pid in map(int, (root/'pids').read_text().split()):
                        try: os.kill(pid, signal.SIGKILL)
                        except ProcessLookupError: pass
                foreign.terminate(); foreign.wait()
                os.close(fd)

    def test_success(self): self.exercise('success')
    def test_workload_failure(self): self.exercise('failure')
    def test_cleanup_failure(self): self.exercise('success', cleanup_fail=True)
    def test_workload_failure_with_cleanup_failure(self): self.exercise('failure', cleanup_fail=True)
    def test_term_cancellation(self): self.exercise('wait', signal.SIGTERM)
    def test_int_cancellation(self): self.exercise('wait', signal.SIGINT)
    def test_stubborn_descendants(self): self.exercise('stubborn', signal.SIGTERM)
    def test_descendant_outlives_leader(self): self.exercise('orphan')
    def test_failed_setup(self): self.exercise('failure', stage='setup')
    def test_interrupted_setup(self): self.exercise('wait', signal.SIGTERM, stage='setup')


if __name__ == '__main__': unittest.main(verbosity=2)
