"""Disposable subprocess controls for the real wrapper; Docker/PKI are synthetic.

No product deployment or network access. Isolation invariants have their own suite.
"""
import os
import fcntl
import hashlib
import json
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time
import unittest
import uuid

WRAPPER = Path(__file__).with_name('run-isolated.sh')
REPO = WRAPPER.parents[2]
AUX_PROJECT = 'aux-fixture'
AUX_STORAGE = 'auxfixturestorage01'
AUX_VOLUME = AUX_PROJECT + '-platform_kafka_data'
AUX_LABEL = 'com.docker.compose.project'
FOREIGN_CONTAINERS = {
    'f' * 64: dict(name='foreign-labelled', labels={AUX_LABEL: 'foreign-project'}, mounts=[], image='alpine:3.20'),
    'e' * 64: dict(name='foreign-unlabelled', labels={}, mounts=[], image='alpine:3.20'),
    'd' * 64: dict(name=AUX_PROJECT + '-near', labels={AUX_LABEL: AUX_PROJECT + '-other'}, mounts=[], image='alpine:3.20'),
}
FOREIGN_VOLUMES = {'foreign-volume': {}, AUX_PROJECT + '-other_data': {AUX_LABEL: 'foreign-project'}}
VALUE_OPTIONS = {'-u', '--user', '-v', '-w', '--name', '--label', '--network', '--cpus', '--memory',
                 '--tmpfs', '--mount', '--entrypoint', '-e'}


def _fake_state(change=None):
    # The JSON file models daemon-side state that outlives any killed CLI client.
    path = Path(os.environ['FAKE_STATE'])
    with open(str(path) + '.lock', 'a') as guard:
        fcntl.flock(guard, fcntl.LOCK_EX)
        state = json.loads(path.read_text())
        if change is None:
            return state
        result = change(state)
        path.write_text(json.dumps(state))
        return result


def _filters(args):
    return [args[i + 1] for i, arg in enumerate(args) if arg == '--filter']


def _container_matches(container, filters):
    for item in filters:
        key, _, value = item.partition('=')
        if key == 'label':
            name, has_value, expected = value.partition('=')
            if (container['labels'].get(name) != expected) if has_value else name not in container['labels']:
                return False
        elif key == 'name':
            if not re.search(value, '/' + container['name']):
                return False
        elif key == 'volume':
            if not any(m.get('Name') == value for m in container['mounts']):
                return False
        else:
            raise AssertionError(item)
    return True


def _volume_matches(name, labels, filters):
    for item in filters:
        key, _, value = item.partition('=')
        if key == 'label':
            label, has_value, expected = value.partition('=')
            if (labels.get(label) != expected) if has_value else label not in labels:
                return False
        elif key == 'name':
            if not re.search(value, name):
                return False
        else:
            raise AssertionError(item)
    return True


def _hold(kind, create=None, remove=None):
    def stop(*_):
        if kind == 'cooperative' and remove:
            remove()
        if kind == 'late_create' and create:
            create()
        os._exit(143)
    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    Path(os.environ['FAKE_MARKER']).touch()
    while True:
        time.sleep(1)


def _host_path(mounts, text):
    for mount in sorted(mounts, key=lambda m: -len(m['Destination'])):
        if mount['Type'] == 'bind':
            text = re.sub(r'(?<![\w./-])' + re.escape(mount['Destination']) + r'''(?=/|$|[\s"';&])''',
                          lambda _, source=mount['Source']: source, text)
    return text


def _keytool(mounts, workdir, argv):
    cwd = Path(_host_path(mounts, workdir))
    options = {argv[i]: argv[i + 1] for i in range(1, len(argv) - 1) if not argv[i + 1].startswith('-')}
    store, password = cwd / options['-keystore'], options['-storepass']
    if '-importcert' in argv:
        return subprocess.run(['openssl', 'pkcs12', '-export', '-nokeys', '-in', str(cwd / options['-file']),
                               '-out', str(store), '-name', options['-alias'], '-passout', 'pass:' + password],
                              capture_output=True).returncode
    pem = subprocess.run(['openssl', 'pkcs12', '-in', str(store), '-passin', 'pass:' + password, '-nokeys'],
                         capture_output=True, text=True)
    if pem.returncode:
        return pem.returncode
    certs = re.findall(r'-----BEGIN CERTIFICATE-----.*?-----END CERTIFICATE-----', pem.stdout, re.S)
    print('Keystore type: PKCS12\n\nYour keystore contains %d entr%s\n' % (len(certs), 'y' if len(certs) == 1 else 'ies'))
    for index, cert in enumerate(certs):
        fingerprint = subprocess.run(['openssl', 'x509', '-noout', '-fingerprint', '-sha256'], input=cert,
                                     capture_output=True, text=True, check=True).stdout.strip().split('=', 1)[1]
        print('Alias name: entry%d\nEntry type: trustedCertEntry\n\n\t SHA256: %s\n' % (index, fingerprint))
    return 0


def _fake_run(args):
    labels, mounts, workdir, index = {}, [], '/', 0
    while args[index].startswith('-'):
        option = args[index]
        if option in ('--rm', '-i'):
            index += 1
            continue
        if option not in VALUE_OPTIONS:
            raise AssertionError(option)
        value = args[index + 1]
        index += 2
        if option == '--label':
            key, _, label_value = value.partition('=')
            labels[key] = label_value
        elif option == '-v':
            source, destination = value.split(':')[:2]
            mounts.append(dict(Type='bind', Source=source, Destination=destination))
        elif option == '--mount':
            fields = dict(part.partition('=')[::2] for part in value.split(','))
            mounts.append(dict(Type=fields['type'], Name=fields['src'] if fields['type'] == 'volume' else None,
                               Source=fields['src'], Destination=fields['dst']))
        elif option == '-w':
            workdir = value
    image, argv = args[index], args[index + 1:]
    cid = uuid.uuid4().hex + uuid.uuid4().hex
    record = dict(name='helper-' + cid[:12], labels=labels, mounts=mounts, image=image)
    create = lambda: _fake_state(lambda s: s['containers'].__setitem__(cid, record))
    remove = lambda: _fake_state(lambda s: s['containers'].pop(cid, None))
    hold, kind = os.environ.get('FAKE_HOLD', ''), os.environ.get('FAKE_HOLD_KIND', '')
    holding = hold and hold in image and not Path(os.environ['FAKE_MARKER']).exists()
    if not (holding and kind in ('late_create', 'never_created')):
        create()
    if holding:
        _hold(kind, create, remove)
    if image.startswith('eclipse-temurin'):
        code = _keytool(mounts, workdir, argv)
    elif image.startswith('node'):
        sys.stdin.read()
        project = os.environ.get('FAKE_RENDER_PROJECT', AUX_PROJECT)
        print('\n'.join([project, project + '-kafka', project + '-platform_kafka_data', AUX_STORAGE,
                         'A' * 22, '1', 'KAFKA_NODE_ID=1']), end='')
        code = 0
    elif image.startswith('apache/kafka'):
        code = 0
    else:
        command = ['bash', '-c', _host_path(mounts, argv[2])] if argv[:2] == ['sh', '-c'] else [_host_path(mounts, a) for a in argv]
        code = subprocess.run(command, env=dict(os.environ, PATH=os.environ['FAKE_SHIM'] + ':' + os.environ['PATH'])).returncode
    remove()
    return code


def fake_docker(args):
    _fake_state(lambda s: s['calls'].append(args))
    filters = _filters(args)
    if args[0] == 'run':
        return _fake_run(args[1:])
    if args[:2] == ['ps', '-aq']:
        print('\n'.join(cid for cid, c in _fake_state()['containers'].items() if _container_matches(c, filters)))
    elif args[:2] == ['network', 'ls']:
        pass
    elif args[:2] == ['volume', 'ls']:
        print('\n'.join(n for n, labels in _fake_state()['volumes'].items() if _volume_matches(n, labels, filters)))
    elif args[:2] == ['volume', 'inspect']:
        labels = _fake_state()['volumes'].get(args[-1])
        if labels is None:
            return 1
        if '-f' in args:
            print('|'.join(labels.get(k, '') for k in ('issue223.owner', 'platform.kafka.project',
                                                        'platform.kafka.storage-id', 'platform.kafka.resource')))
    elif args[:2] == ['volume', 'create']:
        labels = dict(args[i + 1].partition('=')[::2] for i, arg in enumerate(args) if arg == '--label')
        _fake_state(lambda s: s['volumes'].__setitem__(args[-1], labels))
        if os.environ.get('FAKE_HOLD') == 'volume-create':
            _hold('survives')
    elif args[0] == 'inspect':
        containers = _fake_state()['containers']
        print(json.dumps([dict(Id=cid, Config=dict(Labels=containers[cid]['labels']), Mounts=containers[cid]['mounts'])
                          for cid in args[1:]]))
    elif args[0] == 'compose':
        if 'version' in args:
            print('5.5.0')
        elif 'config' in args:
            print('{}')
        elif 'down' in args:
            # Removal of non-service labelled containers by Compose is not assumed.
            pass
        elif not ({'run', 'up'} & set(args)):
            raise AssertionError(args)
    else:
        raise AssertionError(args)
    return 0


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


class AuxiliaryRuntimeOwnershipTest(unittest.TestCase):
    """Real runtime_owner supervision of the direct Docker helpers in both auxiliary callers."""
    CERTS = 'scripts/generate-dev-certs.sh'
    PREFLIGHT = 'deploy/docker/kafka/deployment-preflight.sh'

    def fixture(self, seed_volume=False):
        tmp = Path(tempfile.mkdtemp(prefix='aux-ownership-'))
        self.addCleanup(shutil.rmtree, tmp, True)
        root = tmp / 'repo'
        for rel in ('scripts/runtime_owner.py', self.CERTS, self.PREFLIGHT):
            (root / rel).parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(REPO / rel, root / rel)
        subprocess.run(['git', 'init', '-q', str(root)], check=True)
        subprocess.run(['git', '-C', str(root), 'add', '.'], check=True)
        subprocess.run(['git', '-C', str(root), '-c', 'user.name=Aux Fixture', '-c',
                        'user.email=fixture@example.invalid', 'commit', '-qm', 'fixture'], check=True)
        for name, body in (('bin/docker', f'#!{sys.executable}\nimport runpy, sys\nsys.exit(runpy.run_path('
                                          f'{str(Path(__file__).resolve())!r})["fake_docker"](sys.argv[1:]))\n'),
                           ('shim/chown', '#!/bin/sh\nexit 0\n')):
            (tmp / name).parent.mkdir(exist_ok=True)
            (tmp / name).write_text(body)
            (tmp / name).chmod(0o755)
        volumes = json.loads(json.dumps(FOREIGN_VOLUMES))
        if seed_volume:
            volumes[AUX_VOLUME] = {'issue223.owner': AUX_PROJECT, 'platform.kafka.project': AUX_PROJECT,
                                   'platform.kafka.storage-id': AUX_STORAGE, 'platform.kafka.resource': 'platform_kafka_data'}
        (tmp / 'state.json').write_text(json.dumps(dict(containers=FOREIGN_CONTAINERS, volumes=volumes, calls=[])))
        lock = tmp / 'runtime.lock'
        lock.write_text(json.dumps(dict(event='RUNTIME_RELEASED', status='FREE', cleanup_verified=True)))
        env = {k: v for k, v in os.environ.items()
               if k not in ('PLATFORM_RUNTIME_CONTEXT', 'COMPOSE_PROJECT_NAME', 'COMPOSE_FILE')}
        env.update(PATH=f'{tmp / "bin"}:{os.environ["PATH"]}', DOCKER_HOST='unix:///nonexistent/aux-fixture.sock',
                   FAKE_STATE=str(tmp / 'state.json'), FAKE_SHIM=str(tmp / 'shim'), FAKE_MARKER=str(tmp / 'held'))
        return tmp, root, lock, env

    def supervise(self, tmp, root, lock, env, argv, hold=None, label='run'):
        evidence = tmp / ('evidence-' + label)
        evidence.mkdir()
        identity = lock.stat()
        config = tmp / (label + '.json')
        config.write_text(json.dumps(dict(
            root=str(root), evidence_dir=str(evidence), owner='aux-fixture-owner', session=label,
            project=AUX_PROJECT, compose=str(tmp / 'compose.json'), lock=str(lock),
            expected_inode=identity.st_ino, expected_device=identity.st_dev, wait_seconds=0,
            command_timeout=120, cleanup_timeout=60, term_grace=1, session_timeout=600)))
        proc = subprocess.Popen([sys.executable, str(root / 'scripts/runtime_owner.py'), '--config', str(config),
                                 '--disposable-fixture', '--execute', *argv], cwd=root, env=env,
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, start_new_session=True)
        try:
            if hold:
                deadline = time.monotonic() + 60
                while not (tmp / 'held').exists() and proc.poll() is None and time.monotonic() < deadline:
                    time.sleep(.02)
                self.assertTrue((tmp / 'held').exists(), 'helper never reached the held acquisition')
                proc.send_signal(signal.SIGTERM)
            output, _ = proc.communicate(timeout=180)
        finally:
            if proc.poll() is None:
                os.killpg(proc.pid, signal.SIGKILL); proc.wait()
        result = evidence / 'cleanup-result.json'
        return proc.returncode, json.loads(result.read_text()) if result.exists() else None, output.decode()

    def state(self, tmp):
        return json.loads((tmp / 'state.json').read_text())

    def assert_foreign_preserved(self, state):
        for cid, container in FOREIGN_CONTAINERS.items():
            self.assertEqual(container, state['containers'].get(cid))
        for name, labels in FOREIGN_VOLUMES.items():
            self.assertEqual(labels, state['volumes'].get(name))
        destructive = [c for c in state['calls'] if c[0] in ('rm', 'kill', 'stop') or c[:2] == ['volume', 'rm']]
        self.assertEqual([], destructive)

    def runs(self, state):
        return [c for c in state['calls'] if c[0] == 'run']

    def owned(self, state):
        return {cid: c for cid, c in state['containers'].items() if cid not in FOREIGN_CONTAINERS}

    def test_supervised_normal_execution_attributes_every_helper_and_releases_clean(self):
        for target, args, seed in ((self.CERTS, [], False), (self.PREFLIGHT, ['check'], True)):
            with self.subTest(target=target):
                tmp, root, lock, env = self.fixture(seed_volume=seed)
                code, result, output = self.supervise(tmp, root, lock, env, ['bash', str(root / target), *args])
                state = self.state(tmp)
                self.assertEqual(0, code, output)
                self.assertEqual(('RELEASE_READY', True), (result['status'], result['cleanup_verified']))
                self.assertTrue(self.runs(state))
                for call in self.runs(state):
                    self.assertIn('--label', call)
                    self.assertIn(f'{AUX_LABEL}={AUX_PROJECT}', call, call)
                self.assertEqual({}, self.owned(state))
                self.assert_foreign_preserved(state)
                if target == self.CERTS:
                    self.assertTrue((root / 'deploy/docker/certs/readers/core/core-truststore.p12').is_file())
                    # Ordinary preserve/refresh path uses the snapshot and comparison helpers.
                    first = len(self.runs(state))
                    code, result, output = self.supervise(tmp, root, lock, env, ['bash', str(root / target)], label='preserve')
                    state = self.state(tmp)
                    self.assertEqual(0, code, output)
                    self.assertEqual(('RELEASE_READY', True), (result['status'], result['cleanup_verified']))
                    self.assertGreater(len(self.runs(state)), first)
                    for call in self.runs(state)[first:]:
                        self.assertIn(f'{AUX_LABEL}={AUX_PROJECT}', call, call)
                    self.assertEqual({}, self.owned(state))
                    self.assert_foreign_preserved(state)

    def test_cancelled_surviving_helper_is_accounted_incomplete_and_held(self):
        cases = [(self.CERTS, [], False, 'eclipse-temurin'), (self.CERTS, [], False, 'alpine:3.20'),
                 (self.PREFLIGHT, ['check'], True, 'node'), (self.PREFLIGHT, ['check'], True, 'apache/kafka')]
        for target, args, seed, hold in cases:
            for kind in ('survives', 'late_create'):
                with self.subTest(target=target, hold=hold, kind=kind):
                    tmp, root, lock, env = self.fixture(seed_volume=seed)
                    env.update(FAKE_HOLD=hold, FAKE_HOLD_KIND=kind)
                    code, result, output = self.supervise(tmp, root, lock, env, ['bash', str(root / target), *args], hold)
                    state = self.state(tmp)
                    survivors = self.owned(state)
                    self.assertEqual(1, len(survivors), output)
                    self.assertEqual(('CLEANUP_INCOMPLETE', False), (result['status'], result['cleanup_verified']))
                    self.assertEqual(76, code, output)
                    self.assertEqual(AUX_PROJECT, next(iter(survivors.values()))['labels'].get(AUX_LABEL))
                    self.assert_foreign_preserved(state)
                    # Unverified custody blocks the next acquisition instead of reusing it.
                    env.pop('FAKE_HOLD')
                    code, result, output = self.supervise(tmp, root, lock, env, ['true'], label='next')
                    self.assertEqual(76, code, output)
                    self.assertIsNone(result)
                    self.assertTrue((tmp / 'evidence-next/custody-hold.json').is_file())
                    self.assertEqual(survivors, self.owned(self.state(tmp)))

    def test_cancelled_helper_that_exited_or_was_never_created_releases_clean(self):
        for kind in ('cooperative', 'never_created'):
            for target, args, seed, hold in ((self.CERTS, [], False, 'eclipse-temurin'),
                                             (self.PREFLIGHT, ['check'], True, 'apache/kafka')):
                with self.subTest(target=target, kind=kind):
                    tmp, root, lock, env = self.fixture(seed_volume=seed)
                    env.update(FAKE_HOLD=hold, FAKE_HOLD_KIND=kind)
                    code, result, output = self.supervise(tmp, root, lock, env, ['bash', str(root / target), *args], hold)
                    state = self.state(tmp)
                    self.assertEqual(143, code, output)
                    self.assertEqual(('RELEASE_READY', True), (result['status'], result['cleanup_verified']))
                    self.assertEqual({}, self.owned(state))
                    self.assert_foreign_preserved(state)

    def test_interrupted_volume_provision_is_attributed_and_retained(self):
        tmp, root, lock, env = self.fixture()
        env.update(FAKE_HOLD='volume-create', PLATFORM_KAFKA_NEW_VOLUME_CONFIRM=AUX_STORAGE)
        code, result, output = self.supervise(tmp, root, lock, env, ['bash', str(root / self.PREFLIGHT), 'provision'], True)
        state = self.state(tmp)
        self.assertEqual(76, code, output)
        self.assertEqual(('CLEANUP_INCOMPLETE', False), (result['status'], result['cleanup_verified']))
        self.assertEqual({'issue223.owner': AUX_PROJECT, 'platform.kafka.project': AUX_PROJECT,
                          'platform.kafka.storage-id': AUX_STORAGE, 'platform.kafka.resource': 'platform_kafka_data',
                          AUX_LABEL: AUX_PROJECT}, state['volumes'].get(AUX_VOLUME))
        self.assert_foreign_preserved(state)

    def test_unsupervised_legacy_invocation_is_unlabelled(self):
        for target, args, seed in ((self.CERTS, [], False), (self.PREFLIGHT, ['check'], True)):
            with self.subTest(target=target):
                tmp, root, _, env = self.fixture(seed_volume=seed)
                env.update(COMPOSE_PROJECT_NAME=AUX_PROJECT)
                proc = subprocess.run(['bash', str(root / target), *args], cwd=root, env=env, capture_output=True, text=True, timeout=120)
                state = self.state(tmp)
                self.assertEqual(0, proc.returncode, proc.stdout + proc.stderr)
                self.assertTrue(self.runs(state))
                for call in state['calls']:
                    self.assertFalse(any(arg.startswith(AUX_LABEL + '=') for arg in call), call)
                self.assertEqual({}, self.owned(state))
                self.assert_foreign_preserved(state)

    def test_inconsistent_runtime_context_fails_closed_before_helpers(self):
        context = json.dumps(dict(project=AUX_PROJECT))
        for target, args in ((self.CERTS, []), (self.PREFLIGHT, ['check'])):
            for env_context, compose_project in ((context, 'other-project'), ('{malformed', AUX_PROJECT),
                                                 (json.dumps(dict(project='Bad/Project')), 'Bad/Project'), ('', AUX_PROJECT)):
                with self.subTest(target=target, context=env_context, compose=compose_project):
                    tmp, root, _, env = self.fixture(seed_volume=True)
                    env.update(PLATFORM_RUNTIME_CONTEXT=env_context, COMPOSE_PROJECT_NAME=compose_project)
                    proc = subprocess.run(['bash', str(root / target), *args], cwd=root, env=env, capture_output=True, text=True, timeout=120)
                    state = self.state(tmp)
                    self.assertNotEqual(0, proc.returncode, proc.stdout + proc.stderr)
                    self.assertEqual([], self.runs(state))
                    self.assertFalse((root / 'deploy/docker/certs').exists())
                    self.assert_foreign_preserved(state)

    def test_preflight_refuses_rendered_project_outside_runtime_context(self):
        tmp, root, lock, env = self.fixture(seed_volume=True)
        env.update(FAKE_RENDER_PROJECT='foreign-project')
        rendered = {'issue223.owner': 'foreign-project', 'platform.kafka.project': 'foreign-project',
                    'platform.kafka.storage-id': AUX_STORAGE, 'platform.kafka.resource': 'platform_kafka_data'}
        seeded = self.state(tmp)
        seeded['volumes']['foreign-project-platform_kafka_data'] = rendered
        (tmp / 'state.json').write_text(json.dumps(seeded))
        code, result, output = self.supervise(tmp, root, lock, env, ['bash', str(root / self.PREFLIGHT), 'up'])
        state = self.state(tmp)
        self.assertNotEqual(0, code, output)
        self.assertIn('KAFKA_DEPLOYMENT_RUNTIME_CONTEXT', (tmp / 'evidence-run/workload.stderr').read_text())
        self.assertEqual(['node:20-alpine'], [c[c.index('--memory') + 2] for c in self.runs(state)])
        self.assertFalse([c for c in state['calls'] if c[0] == 'compose' and 'up' in c])
        self.assertEqual(('RELEASE_READY', True), (result['status'], result['cleanup_verified']))
        self.assert_foreign_preserved(state)


if __name__ == '__main__': unittest.main(verbosity=2)
