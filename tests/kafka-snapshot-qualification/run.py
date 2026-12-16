#!/usr/bin/env python3
"""Hosted-only disposable Compose qualification; no default/deployed stack selection."""
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import time

HERE = Path(__file__).resolve().parent
PLAN = json.loads((HERE / 'expected.json').read_text())
IMAGES = [
    'apache/kafka@sha256:c89f315cff967322c5d2021434b32271393cb193aa7ec1d43e97341924e57069',
    'maven@sha256:5a8b906c4faa11d33f6c74758f67db8eac25441e14b0729f6d50ff78992be58a',
]

def fail(message):
    raise RuntimeError(message)

def sha(path):
    with Path(path).open('rb') as f:
        return hashlib.file_digest(f, 'sha256').hexdigest()

def host_preflight(env):
    for key, value in [('GITHUB_ACTIONS', 'true'), ('RUNNER_ENVIRONMENT', 'github-hosted'),
                       ('RUNNER_OS', 'Linux'), ('GITHUB_REPOSITORY', 'gagandsm-max/platform')]:
        if env.get(key) != value:
            fail('HOSTED_ADMISSION_REQUIRED:' + key)
    if env.get('DOCKER_HOST') or env.get('DOCKER_CONTEXT'):
        fail('Docker endpoint override forbidden')
    for key in ['GITHUB_RUN_ID', 'GITHUB_RUN_ATTEMPT']:
        if not re.fullmatch('[1-9][0-9]*', env.get(key, '')):
            fail('missing run identity:' + key)
    if env.get('Q_REVIEWED_PRODUCT_COMMIT') != PLAN['product_commit']:
        fail('exact approved product binding required')
    temp = Path(env.get('RUNNER_TEMP', '')).resolve(strict=True)
    if str(temp) in ['/', '/home', '/var/lib/docker'] or not temp.is_dir():
        fail('invalid runner temp')
    if int(env.get('Q_WORK_DEADLINE', '0')) <= int(time.time()):
        fail('work cutoff unavailable/expired')
    if int(env.get('Q_JOB_DEADLINE', '0')) - int(env['Q_WORK_DEADLINE']) < 360:
        fail('mandatory teardown reserve missing')
    return temp

class Runner:
    def __init__(self, temp):
        self.env = dict(os.environ)
        self.project = 'qs-' + self.env['GITHUB_RUN_ID'] + '-' + self.env['GITHUB_RUN_ATTEMPT']
        self.root = temp / self.project
        self.root.mkdir(mode=0o700)  # Existing/colliding paths are never adopted.
        self.evidence = self.root / 'evidence'; self.evidence.mkdir(mode=0o700)
        self.assets = self.root / 'assets'; shutil.copytree(HERE, self.assets)
        self.handoff = self.root / 'handoff'; self.handoff.mkdir()
        for name in ['libs', 'classes']:
            (self.handoff / name).mkdir()
        self.seed = self.root / 'seed'; self.seed.mkdir()
        self.case = self.root / 'unused'; self.case.mkdir()
        self.results = []; self.commands = []; self.active = None
        self.counter = 0; self.cleanup_ok = False
        self.work_deadline = int(self.env['Q_WORK_DEADLINE'])
        self.job_deadline = int(self.env['Q_JOB_DEADLINE'])
        self.env.update(Q_PROJECT=self.project, Q_ASSETS=str(self.assets), Q_CASE=str(self.case),
                        Q_SEED=str(self.seed), Q_HANDOFF=str(self.handoff), Q_OPERATION='version')
        # Only the two fixture directories supplied by the workflow, never repository/private config.
        for key, expected in [('Q_CANDIDATE', PLAN['guard_sha256']),
                              ('Q_BASELINE', 'bc6f09c276145dd6318c2de6cde3c0eceed78b22383b7fecae08d17350edf2f7')]:
            path = Path(self.env[key]).resolve(strict=True)
            if temp not in path.parents or path.is_symlink() or sha(path / 'guarded-start.sh') != expected:
                fail('source binding mismatch:' + key)
        if sha(Path(self.env['Q_CANDIDATE']) / 'provision-fresh.sh') != '067b0159281b5482874c7710b8d841bf386afb0b7eed5bc6c5889069004235aa':
            fail('synthetic provisioner source binding mismatch')
        # Host fixture provisioning is confined to these newly created paths on a disposable runner.
        self.cmd(['sudo', '-n', 'chown', '-R', '1000:1000', str(self.seed), str(self.case), str(self.handoff)])
        self.compose = ['docker', 'compose', '--project-name', self.project, '-f', str(HERE / 'compose.yaml')]

    def cmd(self, argv, timeout=30, expected=0, teardown=False):
        deadline = self.job_deadline if teardown else self.work_deadline
        remaining = int(deadline - time.time())
        if remaining <= 2: fail('deadline exhausted; no new work')
        if not teardown and shutil.disk_usage(self.root).free < 1024**3:
            fail('disk reserve breached; no new qualification work')
        self.counter += 1
        label = f'command-{self.counter:03d}'
        try:
            r = subprocess.run(argv, env=self.env, capture_output=True, text=True,
                               timeout=min(timeout, remaining - 1))
        except subprocess.TimeoutExpired as e:
            self.write(label + '.json', {'argv': argv, 'outcome': 'TIMEOUT', 'timeout': min(timeout, remaining - 1)})
            fail('unexpected command timeout:' + label)
        record = {'argv': argv, 'exit': r.returncode, 'stdout': r.stdout, 'stderr': r.stderr}
        self.write(label + '.json', record)
        self.commands.append({'evidence': label + '.json', 'exit': r.returncode})
        if expected is not None and r.returncode != expected:
            fail(f'{label}: expected {expected}, got {r.returncode}')
        return r

    def write(self, name, value):
        data = (json.dumps(value, indent=2) + '\n').encode()
        if len(data) > 524288: fail('evidence file exceeds frozen limit')
        (self.evidence / name).write_bytes(data)

    def inspect(self, service, teardown=False):
        name = self.project + '-' + service
        template = '{{json .Id}}|{{json .Name}}|{{json .Config.Labels}}|{{json .State.Status}}|{{.State.ExitCode}}|{{json .State.OOMKilled}}'
        r = self.cmd(['docker', 'inspect', '--format', template, name], teardown=teardown)
        parts = r.stdout.strip().split('|')
        if len(parts) != 6: fail('ambiguous container inspection')
        c = {'Id': json.loads(parts[0]), 'Name': json.loads(parts[1]),
             'Config': {'Labels': json.loads(parts[2])},
             'State': {'Status': json.loads(parts[3]), 'ExitCode': int(parts[4]), 'OOMKilled': json.loads(parts[5])}}
        labels = c['Config'].get('Labels', {})
        if c['Name'] != '/' + name or labels.get('qualification.owner') != self.project or \
           labels.get('com.docker.compose.project') != self.project or labels.get('com.docker.compose.service') != service:
            fail('container ownership mismatch')
        if self.active and self.active['id'] != c['Id']:
            fail('container ID changed')
        return c

    def start(self, operation, case=None, service='vendor'):
        if self.active: fail('one workload at a time')
        if case is not None:
            self.case = case
        self.env.update(Q_CASE=str(self.case), Q_OPERATION=operation)
        name = self.project + '-' + service
        collision = self.cmd(['docker', 'ps', '-aq', '--filter', 'name=^/' + name + '$'])
        if collision.stdout.strip(): fail('container name collision')
        # Record acquisition intent before create, including failure/cancellation paths.
        self.active = {'service': service, 'name': name, 'id': None, 'operation': operation}
        self.write('active-acquisition.json', self.active)
        self.cmd(self.compose + ['create', '--no-build', '--pull', 'never', service], timeout=60)
        # ID is not known until successful inspection; ambiguous acquisition is retained, never deleted blindly.
        saved = self.active; self.active = None
        try: c = self.inspect(service)
        finally: self.active = saved
        self.active['id'] = c['Id']; self.write('active-acquisition.json', self.active)
        self.cmd(self.compose + ['start', service], timeout=30)
        return c['Id']

    def wait_exit(self, timeout=120):
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            c = self.inspect(self.active['service'])
            if c['State']['Status'] == 'exited':
                self.logs()
                return c['State']['ExitCode']
            time.sleep(1)
        fail('process did not exit before frozen bound; not an expected negative result')

    def logs(self):
        # Synthetic container logs only, with an explicit byte limit enforced by write().
        return self.cmd(['docker', 'logs', '--tail', '300', self.active['id']], teardown=True, expected=None)

    def stop(self, teardown=False):
        if not self.active: return
        if not self.active['id']: fail('ambiguous acquisition: preserve for review')
        service = self.active['service']; c = self.inspect(service, teardown=True)
        self.cmd(['docker', 'stop', '--time', '20', c['Id']], timeout=25, teardown=True)
        shutdown = self.logs()
        stopped = self.inspect(service, teardown=True)
        if c['State']['Status'] == 'running' and self.active['operation'] in ['seed-broker', 'broker']:
            diagnostic = shutdown.stdout + shutdown.stderr
            # JVM SIGTERM may exit143 after its shutdown hooks. A signal exit alone is NOT success.
            # Kafka3.8.0 BrokerServer emits this marker only after its controlled shutdown sequence.
            if stopped['State']['ExitCode'] not in [0, 143] or stopped['State']['OOMKilled'] or \
               'shut down completed' not in diagnostic or re.search(r'Fatal error during .*shutdown', diagnostic, re.I):
                fail('broker lacks verified orderly shutdown; fixture cannot earn recovery acceptance')
        self.cmd(['docker', 'rm', c['Id']], teardown=True)
        r = self.cmd(['docker', 'ps', '-aq', '--filter', 'name=^/' + self.active['name'] + '$'], teardown=True)
        if r.stdout.strip(): fail('owned container residue')
        self.active = None
        self.write('active-acquisition.json', {'status': 'released'})

    def once(self, operation, case=None, expected=0, service='vendor'):
        self.start(operation, case, service)
        status = self.wait_exit(120)
        log = self.logs(); output = log.stdout + log.stderr
        if status != expected: fail(f'fixture {operation}: expected {expected}, got {status}')
        self.stop()
        return output

    def execute(self, operation, expected=0, timeout=120):
        c = self.inspect('vendor')
        if c['State']['Status'] != 'running': fail('broker not running')
        return self.cmd(['docker', 'exec', '--user', '1000:1000', c['Id'], '/bin/bash',
                         '/qualification/container.sh', operation], timeout=timeout, expected=expected)

    def ready(self):
        end = time.monotonic() + 120
        while time.monotonic() < end:
            c = self.inspect('vendor')
            if c['State']['Status'] != 'running': fail('broker exited before readiness')
            r = self.cmd(['docker', 'exec', '--user', '1000:1000', c['Id'], '/bin/bash',
                          '/qualification/container.sh', 'ping'], timeout=15, expected=None)
            if r.returncode == 0: return
            time.sleep(2)
        fail('broker readiness timeout')

    def case_dir(self, name):
        path = self.root / name; path.mkdir()
        self.cmd(['sudo', '-n', 'chown', '1000:1000', str(path)])
        return path

    def mark(self, case_id, observed):
        if case_id not in {c['id'] for c in PLAN['cases']} or any(r['id'] == case_id for r in self.results):
            fail('unknown/duplicate test ID')
        self.results.append({'id': case_id, 'raw_outcome': 'PASS_CANDIDATE', 'observed': observed,
                             'command_evidence_through': self.counter})

    def run(self):
        if self.cmd(['docker', 'compose', 'version', '--short']).stdout.strip() != '5.5.0': fail('Compose version mismatch')
        if self.cmd(['docker', 'context', 'show']).stdout.strip() != 'default': fail('nondefault Docker context')
        ctx = json.loads(self.cmd(['docker', 'context', 'inspect', 'default']).stdout)[0]
        if ctx['Endpoints']['docker']['Host'] != 'unix:///var/run/docker.sock': fail('nonlocal runner Docker socket')
        if shutil.disk_usage(self.root).free < 3 * 1024**3: fail('insufficient disposable runner disk headroom')
        for image in IMAGES:
            info = json.loads(self.cmd(['docker', 'image', 'inspect', image]).stdout)[0]
            if image not in info.get('RepoDigests', []): fail('image digest not present')
            declared = set((info.get('Config', {}).get('Volumes') or {}).keys())
            required = {'/etc/kafka/secrets', '/mnt/shared/config', '/var/lib/kafka/data'} if image == IMAGES[0] else set()
            if declared != required or info.get('Architecture') != 'amd64': fail('unexpected image volumes/architecture')
        self.env['Q_HANDOFF_ACCESS'] = 'rw'
        self.once('export-libs')
        self.once('compile', service='compiler')
        self.env['Q_HANDOFF_ACCESS'] = 'ro'
        if not (self.handoff / 'classes/SnapshotTools.class').is_file(): fail('compiler produced no main class')
        client_jar = self.handoff / 'libs/kafka-clients-3.8.0.jar'
        if sha(client_jar) != 'ab720508f6f85f79bbb489e3272db0d8690d8941bd0782b916b7b6da690f1940':
            fail('vendor binary identity mismatch')
        self.write('consumed-artifacts.json', {'harness_commit': os.environ.get('GITHUB_SHA'),
            'images': IMAGES, 'product_commit': PLAN['product_commit'],
            'candidate': {p.name: sha(p) for p in Path(self.env['Q_CANDIDATE']).iterdir()},
            'baseline_guard_sha256': sha(Path(self.env['Q_BASELINE']) / 'guarded-start.sh'),
            'qualification_source': {p.name: sha(p) for p in HERE.iterdir() if p.is_file()},
            'vendor_jars': {p.name: sha(p) for p in (self.handoff / 'libs').glob('*.jar')},
            'compiled_classes': {p.name: sha(p) for p in (self.handoff / 'classes').glob('*.class')}})
        self.once('version')
        self.once('format', self.seed)
        self.start('seed-broker', self.seed); self.ready()
        seed_output = self.execute('seed', timeout=180).stdout
        if 'VALID_SNAPSHOT=' not in seed_output or 'READBACK=synthetic-one,synthetic-two;endOffset=2' not in seed_output: fail('seed controls missing')
        topic = re.search(r'^TOPIC_ID=(.+)$', seed_output, re.M).group(1)
        self.stop(); self.mark('VR-01', seed_output)
        positive = self.case_dir('positive')
        prepared = self.once('prepare', positive)
        if 'VENDOR_GENERATED_PART=' not in prepared or 'EMPTY_VENDOR_LOG_END=0' not in prepared: fail('required fixture controls missing')
        baseline = self.once('baseline-check', positive, expected=1)
        if 'KAFKA_STORAGE_INACCESSIBLE' not in baseline: fail('baseline did not reject intended access defect')
        self.mark('S05-01', prepared + baseline)
        before = self.once('inventory', positive)
        self.once('check', positive)
        after = self.once('inventory', positive)
        if before != after: fail('ordinary full guard check mutated fixture inventory')
        self.mark('S05-02', 'main --check READ_ONLY=0 exit0; full inventories equal')
        identities = self.once('immutable-identities', positive)
        self.start('broker', positive); self.ready()
        recovered = self.execute('verify').stdout
        if re.search(r'^TOPIC_ID=(.+)$', recovered, re.M).group(1) != topic: fail('topic ID changed on snapshot recovery')
        if self.execute('immutable-identities').stdout != identities: fail('immutable fixture identities changed')
        self.execute('artifacts-cleaned')
        self.mark('VR-02', recovered + prepared)
        self.mark('VR-03', 'vendor recovered metadata; read-only partial/deleted removed; completed retained')
        self.stop()
        corrupt = self.case_dir('corrupt')
        mutation = self.once('prepare-corrupt', corrupt)
        self.once('check', corrupt)  # Access classifier is not a payload integrity validator.
        reader = self.once('read', corrupt, expected=42)
        if 'EXPECTED_CORRUPT_RECORD_CRC=' not in reader: fail('wrong corruption discriminator')
        self.mark('G05-01', mutation + reader)
        self.start('broker', corrupt)
        status = self.wait_exit(120); output = self.logs(); output = output.stdout + output.stderr
        if self.inspect('vendor')['State']['OOMKilled'] or status in [0, 124, 137, 143] or not re.search(r'CorruptRecordException|invalid CRC|crc.*invalid', output, re.I):
            fail('broker did not fail specifically on required snapshot CRC')
        if 'KAFKA_STORAGE_VERIFIED' not in output or 'KAFKA_METADATA_INVALID' in output:
            fail('failure was before broker snapshot recovery')
        self.mark('G05-02', {'exit': status, 'diagnostic': output})
        self.stop()
        unreadable = self.case_dir('unreadable'); self.once('prepare', unreadable)
        self.once('unreadable', unreadable)
        denied = self.once('check', unreadable, expected=1)
        if 'KAFKA_STORAGE_INACCESSIBLE' not in denied: fail('unreadability denied for wrong reason')
        self.mark('G05-03', denied)
        denied = self.once('storage-info-denial', positive, expected=1)
        if 'KAFKA_METADATA_INVALID' not in denied or not re.search(r'ConfigException|quorum|voters', denied, re.I):
            fail('real storage-info negative discriminator missing')
        self.mark('G05-04', denied)

    def finish(self, error):
        cleanup_error = None
        try:
            self.stop(teardown=True)
            # No networks/volumes are created by this network:none/bind/tmpfs composition.
            for kind, argv in [('containers', ['docker', 'ps', '-aq', '--filter', 'label=qualification.owner=' + self.project]),
                               ('networks', ['docker', 'network', 'ls', '-q', '--filter', 'label=com.docker.compose.project=' + self.project]),
                               ('volumes', ['docker', 'volume', 'ls', '-q', '--filter', 'label=com.docker.compose.project=' + self.project])]:
                if self.cmd(argv, teardown=True).stdout.strip(): fail('residual owned ' + kind)
            self.cleanup_ok = True
        except Exception as e: cleanup_error = str(e)
        expected = {c['id'] for c in PLAN['cases']}
        complete = error is None and cleanup_error is None and {r['id'] for r in self.results} == expected
        self.write('result.json', {'plan_sha256': sha(HERE / 'expected.json'), 'product_commit': PLAN['product_commit'],
            'guard_sha256': PLAN['guard_sha256'], 'harness_commit': os.environ.get('GITHUB_SHA'),
            'results': self.results, 'expected_ids': sorted(expected), 'total_leaf_cases': len(expected),
            'executed_leaf_cases': len(self.results), 'unexecuted_ids': sorted(expected - {r['id'] for r in self.results}),
            'raw_verdict': 'PASS_CANDIDATE' if complete else 'HOLD', 'error': error,
            'cleanup_error': cleanup_error, 'cleanup_verified': self.cleanup_ok, 'commands': self.commands,
            'independent_acceptance': 'PENDING', 'formal_product_credit': 0})
        files = sorted(self.evidence.iterdir())
        total = sum(f.stat().st_size for f in files)
        if total > 1048576: fail('total evidence limit exceeded: cannot claim complete qualification')
        manifest = ''.join(sha(f) + '  ' + f.name + '\n' for f in files)
        (self.evidence / 'MANIFEST.sha256').write_text(manifest)
        # No cache/artifact upload: public standard-runner compute only. Evidence stays in bounded job logs.
        # Each envelope is independently recoverable; its SHA covers decoded bytes, not terminal rendering.
        for f in sorted(self.evidence.iterdir()):
            print('Q_EVIDENCE_BEGIN ' + f.name + ' ' + str(f.stat().st_size) + ' ' + sha(f))
            encoded = base64.b64encode(f.read_bytes()).decode()
            for offset in range(0, len(encoded), 4096):
                print('Q_EVIDENCE_DATA ' + encoded[offset:offset + 4096])
            print('Q_EVIDENCE_END ' + f.name)
        return complete

def main():
    try: temp = host_preflight(os.environ)
    except Exception as e:
        print(str(e), file=sys.stderr); return 78
    runner = None; error = None
    try:
        runner = Runner(temp)
        def interrupted(signum, frame):
            raise RuntimeError('qualification cancelled:' + str(signum))
        signal.signal(signal.SIGTERM, interrupted); signal.signal(signal.SIGINT, interrupted)
        runner.run()
    except Exception as e: error = str(e)
    if runner is None:
        print('PREPARATION/ADMISSION_ERROR:' + str(error), file=sys.stderr); return 78
    return 0 if runner.finish(error) else 1

if __name__ == '__main__':
    sys.exit(main())
