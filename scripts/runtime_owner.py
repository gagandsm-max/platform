"""One process-bound canonical runtime lease; no foreign cleanup or automatic recovery.

Run with --config campaign.json. JSON-lines stdin retains argv/label/release protocol.
Fixture mode further restricts the configured existing lock to the system temp dir.
"""
from pathlib import Path
import argparse
import datetime
import fcntl
import hashlib
import json
import math
import os
import re
import signal
import stat
import subprocess
import sys
import tempfile
import time
import uuid

CONTEXT = "PLATFORM_RUNTIME_CONTEXT"
BUSY, EVIDENCE, INCOMPLETE = 75, 74, 76


def stamp():
    return datetime.datetime.now(datetime.timezone.utc).isoformat()


def strict(raw):
    def pairs(items):
        out = {}
        for key, value in items:
            if key in out:
                raise ValueError('Duplicate JSON key: '+key)
            out[key] = value
        return out
    return json.loads(raw, object_pairs_hook=pairs,
                      parse_constant=lambda _: (_ for _ in ()).throw(ValueError('Nonfinite JSON')))


class Cancelled(Exception):
    pass


class Deadline(Exception):
    pass


class Owner:
    def __init__(self, config, disposable=False):
        if not isinstance(config, dict):
            raise ValueError('Campaign configuration must be an object')
        self.c = config
        required = {'root', 'evidence_dir', 'owner', 'session', 'project', 'compose',
                    'lock', 'expected_inode', 'expected_device'}
        allowed = required | {'lock', 'expected_inode', 'wait_seconds', 'command_timeout',
                              'cleanup_timeout', 'term_grace', 'session_timeout', 'plan', 'working_files', 'owned_volumes'}
        if not required <= config.keys() or not config.keys() <= allowed:
            raise ValueError('Missing or unknown campaign configuration')
        if any(not Path(config[k]).is_absolute() for k in ['root', 'evidence_dir', 'compose']):
            raise ValueError('Absolute campaign paths required')
        self.root = Path(config['root']).resolve(strict=True)
        self.e = Path(config['evidence_dir']).resolve(strict=True)
        self.compose = Path(config['compose']).resolve()
        if not Path(config['compose']).is_absolute():
            raise ValueError('Absolute approved cleanup Compose path required')
        supplied_lock = Path(config['lock'])
        if not supplied_lock.is_absolute() or supplied_lock != supplied_lock.resolve(strict=True):
            raise ValueError('Absolute unambiguous existing lock path required')
        if supplied_lock.is_symlink():
            raise ValueError('Lock symlink refused')
        self.lock = supplied_lock.resolve(strict=True)
        self.inode = config['expected_inode']
        self.device = config['expected_device']
        if type(self.device) is not int or self.device < 0:
            raise ValueError('Invalid expected device')
        if disposable and not self.lock.is_relative_to(Path(tempfile.gettempdir()).resolve()):
            raise ValueError('Disposable lock must be under system temporary directory')
        if type(self.inode) is not int or self.inode <= 0:
            raise ValueError('Invalid expected inode')
        if not self.root.is_dir() or not self.e.is_dir() or any(self.e.iterdir()):
            raise ValueError('Existing empty evidence directory and repository directory required')
        if not re.fullmatch(r'[a-z0-9][a-z0-9_-]*', config['project']):
            raise ValueError('Invalid exact Compose project')
        if not all(isinstance(config[k], str) and config[k] for k in ['owner', 'session']):
            raise ValueError('Owner/session required')
        for key, default, maximum in [('wait_seconds', 0, 900), ('command_timeout', 600, 3600),
                                      ('cleanup_timeout', 180, 600), ('term_grace', 2, 10),
                                      ('session_timeout', 3600, 86400)]:
            value = config.get(key, default)
            if type(value) not in (int, float) or not math.isfinite(value) or not 0 <= value <= maximum or (key != 'wait_seconds' and value == 0):
                raise ValueError('Invalid bounded timeout: '+key)
            setattr(self, key, value)
        if not isinstance(config.get('working_files', []), list):
            raise ValueError('working_files must be a list')
        for rel in config.get('working_files', []):
            if not isinstance(rel, str) or not (self.root/rel).resolve().is_relative_to(self.root):
                raise ValueError('Working evidence path outside campaign repository')
        self.volumes = config.get('owned_volumes', [])
        if (not isinstance(self.volumes, list) or len(set(self.volumes)) != len(self.volumes) or
                any(not isinstance(v, str) or not re.fullmatch(r'[a-zA-Z0-9][a-zA-Z0-9_.-]*', v) or
                    not v.startswith((config['project']+'-', config['project']+'_')) for v in self.volumes)):
            raise ValueError('Volumes must be unique exact run-prefixed names')
        self.fd = None
        self.acquired = False
        self.lease_started = False
        self.ready = False
        self.project_available = False
        self.cancel = 0
        self.session_expired = False
        self.phase = 'acquire'
        self.errors = []
        self.commands = []
        self.used = set()
        self.op = str(uuid.uuid4())
        self.work_exit = 0
        self.last_source = None
        self.process_cleanup_failed = False
        self.cleanup_deadline = None

    def base(self, event, **detail):
        return dict(event=event, operation_id=self.op, owner=self.c['owner'], session=self.c['session'],
                    pid=os.getpid(), inode=self.inode, device=self.device, project=self.c['project'], utc=stamp(),
                    source_head=self.last_source.get('head') if self.last_source else None,
                    source_tree=self.last_source.get('head_tree') if self.last_source else None, **detail)

    def auxiliary(self, action):
        try:
            return action()
        except (Cancelled, Deadline):
            raise
        except Exception as ex:
            self.errors.append(type(ex).__name__+': '+str(ex))
            return None

    def emit(self, data, name=None):
        raw = json.dumps(data, sort_keys=True)+'\n'
        def append():
            with (self.e/'runtime-journal.jsonl').open('a', encoding='utf-8') as f:
                f.write(raw); f.flush(); os.fsync(f.fileno())
        self.auxiliary(append)
        if name:
            self.auxiliary(lambda: (self.e/name).write_text(raw, encoding='utf-8'))
        self.auxiliary(lambda: print(raw, end='', flush=True))

    def metadata(self, data):
        # Same open inode, under the acquired kernel lock; never rename/unlink/recreate.
        if (self.lock.stat().st_dev, self.lock.stat().st_ino) != (self.device, self.inode):
            raise RuntimeError('Canonical inode changed')
        raw = (json.dumps(data, sort_keys=True)+'\n').encode()
        os.lseek(self.fd, 0, os.SEEK_SET)
        view = memoryview(raw)
        while view:
            written = os.write(self.fd, view)
            if written <= 0:
                raise OSError('Short metadata write')
            view = view[written:]
        os.ftruncate(self.fd, len(raw)); os.fsync(self.fd)

    def prior_clean(self):
        os.lseek(self.fd, 0, os.SEEK_SET)
        raw = os.read(self.fd, 1048577)
        if len(raw) > 1048576:
            raise ValueError('Oversized custody metadata')
        self.prior_raw = raw
        try:
            prior = strict(raw)
        except ValueError:
            # Historical pretty JSON followed by append-only compact records.
            # A damaged latest record is HOLD, never a fallback to an earlier clean one.
            prior = strict(raw.decode().strip().splitlines()[-1])
        return (isinstance(prior, dict) and prior.get('cleanup_verified') is True and
                prior.get('status') in ('FREE', 'RELEASE_READY') and
                prior.get('event') in ('RUNTIME_RELEASED', 'RUNTIME_RELEASE_READY')) or (
                isinstance(prior, dict) and prior.get('event') == 'RUNTIME_RELEASED' and
                prior.get('cleanup_verified') is True and 'status' not in prior)

    def cancel_signal(self, signum, _frame):
        self.cancel = self.cancel or signum
        if self.phase in ('acquire', 'work'):
            raise Cancelled()

    def alarm(self, _signum, _frame):
        # Bind a created child before unwinding, and finish bounded TERM/KILL reaping.
        if self.phase in ('spawning', 'stopping'):
            self.session_expired = True
            return
        raise Deadline()

    def source_evidence(self):
        def git(*args):
            return subprocess.check_output(['git', *args], cwd=self.root, text=True, timeout=5).strip()
        result = {'head': git('rev-parse', 'HEAD'), 'head_tree': git('rev-parse', 'HEAD^{tree}')}
        result['working_diff_sha256'] = hashlib.sha256(subprocess.check_output(['git', 'diff', 'HEAD'], cwd=self.root, timeout=5)).hexdigest()
        if not all(re.fullmatch(r'[0-9a-f]{40}', result[k]) for k in ['head','head_tree']):
            raise ValueError('Unverified repository source identity')
        paths = self.c.get('working_files', [])
        result['working_files'] = [{'path': p, 'sha256': hashlib.sha256((self.root/p).read_bytes()).hexdigest()} for p in paths]
        if self.c.get('plan'):
            result['plan_sha256'] = hashlib.sha256(Path(self.c['plan']).read_bytes()).hexdigest()
        return result

    def stop_group(self, proc):
        # Only this command's new session/process group, never foreign processes.
        previous_phase = self.phase; self.phase = 'stopping'
        try:
            for sig in (signal.SIGTERM, signal.SIGKILL):
                try: os.killpg(proc.pid, sig)
                except ProcessLookupError: break
                until = time.monotonic()+self.term_grace
                while time.monotonic() < until:
                    proc.poll()
                    try: os.killpg(proc.pid, 0)
                    except ProcessLookupError: break
                    time.sleep(0.01)
            proc.wait(timeout=self.term_grace)
            # Zombies cannot execute or retain descriptors. Any live group member is unresolved.
            for path in Path('/proc').glob('[0-9]*/stat'):
                try:
                    fields = path.read_text().rsplit(')', 1)[1].split()
                    if int(fields[2]) == proc.pid and fields[0] != 'Z':
                        self.process_cleanup_failed = True
                except (FileNotFoundError, ProcessLookupError): pass
        except BaseException:
            self.process_cleanup_failed = True
            raise
        finally:
            self.phase = previous_phase

    def record(self, label, argv, cwd=None, timeout=None):
        if not isinstance(label, str) or not re.fullmatch(r'[A-Za-z0-9_-]+', label) or label in self.used:
            raise ValueError('Invalid or duplicate command label')
        self.used.add(label)
        if not isinstance(argv, list) or not argv or not all(isinstance(x, str) for x in argv):
            raise ValueError('argv must be a nonempty string array')
        if argv[:2] == ['docker', 'compose']:
            if '-p' not in argv or argv[argv.index('-p')+1] != self.c['project'] or '-f' not in argv or argv[argv.index('-f')+1] != str(self.compose):
                raise ValueError('Compose command outside campaign')
        limit = self.command_timeout if timeout is None else timeout
        if type(limit) not in (int, float) or not math.isfinite(limit) or not 0 < limit <= self.command_timeout:
            raise ValueError('Invalid command timeout')
        if self.cleanup_deadline is not None:
            limit = min(limit, self.cleanup_deadline-time.monotonic()-2*self.term_grace)
        begin = time.monotonic(); before = stamp(); code = 124; out_text = ''; cancelled = False
        proc = None; timeout_scope = None
        # Temporary output capture avoids pipe deadlocks and keeps cleanup runnable if evidence paths fail.
        with tempfile.TemporaryFile() as out, tempfile.TemporaryFile() as err:
            try:
                if limit <= 0: raise subprocess.TimeoutExpired(argv, 0)
                if (self.lock.stat().st_dev, self.lock.stat().st_ino) != (self.device, self.inode): raise RuntimeError('Canonical inode changed')
                # Capture admitted context before entering the interruption-deferred
                # phase; masking signals here would also mask them in the child.
                child_env = self.child_environment()
                previous_phase = self.phase; self.phase = 'spawning'
                try:
                    proc = subprocess.Popen(argv, cwd=cwd or self.root, stdin=subprocess.DEVNULL, stdout=out, stderr=err,
                                            start_new_session=True, pass_fds=(self.fd,), env=child_env)
                except BaseException:
                    # A failed constructor may have forked without returning its
                    # handle. Absence/reaping is unverified: never certify cleanup.
                    self.process_cleanup_failed = True
                    raise
                finally:
                    self.phase = previous_phase
                if self.cancel and self.phase in ('acquire', 'work'): raise Cancelled()
                if self.session_expired:
                    self.session_expired = False
                    raise Deadline()
                code = proc.wait(timeout=limit)
                # Reap/terminate command background descendants before owned cleanup/release.
                try: os.killpg(proc.pid, 0)
                except ProcessLookupError: pass
                else:
                    self.stop_group(proc); code = code or 70
            except Cancelled:
                cancelled = True; code = 128+self.cancel
            except subprocess.TimeoutExpired:
                code = 124; timeout_scope = 'command'
            except Deadline:
                code = 124; timeout_scope = 'session'
            except Exception as ex:
                self.errors.append(type(ex).__name__+': '+str(ex)); code = 70
            finally:
                if proc is not None:
                    if proc.poll() is None:
                        self.stop_group(proc)
                    else:
                        # The direct child may have exited during deferred spawning
                        # while descendants still execute and retain its custody fd.
                        try: os.killpg(proc.pid, 0)
                        except ProcessLookupError: pass
                        else: self.stop_group(proc)
            if self.session_expired:
                if not cancelled: code = 124; timeout_scope = 'session'
                self.session_expired = False
            out.seek(0); err.seek(0); raw_out=out.read(); raw_err=err.read(); out_text=raw_out.decode(errors='replace')
            self.auxiliary(lambda: (self.e/(label+'.stdout')).write_bytes(raw_out))
            self.auxiliary(lambda: (self.e/(label+'.stderr')).write_bytes(raw_err))
        source_observation = 'REUSED_PRE_CLEANUP' if self.phase == 'cleanup' else 'CURRENT_COMMAND'
        if self.phase != 'cleanup':
            try:
                self.last_source = self.auxiliary(self.source_evidence)
            except Deadline:
                code = 124; timeout_scope = 'session'
                source_observation = 'REUSED_SESSION_TIMEOUT'
        result = dict(label=label, argv=argv, cwd=str(cwd or self.root), start=before, finish=stamp(),
                      seconds=time.monotonic()-begin, exit=code, timeout_scope=timeout_scope, lock_inode=self.inode, lease_pid=os.getpid(),
                      source=self.last_source, source_observation=source_observation)
        self.commands.append(result)
        self.emit(self.base('COMMAND_COMPLETED', **result), label+'.json')
        self.auxiliary(lambda: (self.e/'command-ledger.json').write_text(json.dumps(self.commands, indent=2)+'\n'))
        if cancelled: raise Cancelled()
        # Preserve termination/output receipts before propagating the session budget.
        if timeout_scope == 'session': raise Deadline()
        return code, out_text

    def child_environment(self):
        env = dict(os.environ)
        env.pop(CONTEXT, None)
        env['COMPOSE_PROJECT_NAME'] = self.c['project']
        env['COMPOSE_FILE'] = str(self.compose)
        if self.lease_started and self.phase == 'work':
            env[CONTEXT] = json.dumps(dict(fd=self.fd, lock=str(self.lock), inode=self.inode,
                device=self.device, operation_id=self.op, pid=os.getpid(), root=str(self.root),
                project=self.c['project'], compose=str(self.compose),
                helper_sha256=hashlib.sha256(Path(__file__).read_bytes()).hexdigest()))
        return env

    def volume_queries(self, mounted=()):
        # Compose-labelled volumes and explicit run-owned external (e.g. Kafka) names.
        queries = [('volumes', ['docker', 'volume', 'ls', '-q', '--filter',
                               'label=com.docker.compose.project='+self.c['project']])]
        for i, volume in enumerate(sorted(set(self.volumes) | set(mounted))):
            queries.append(('volume-'+str(i), ['docker', 'volume', 'ls', '-q', '--filter',
                                               'name=^'+re.escape(volume)+'$']))
        return queries

    def cleanup(self):
        self.phase = 'cleanup'; signal.setitimer(signal.ITIMER_REAL, 0)
        self.cleanup_deadline = time.monotonic()+self.cleanup_timeout
        if not self.project_available:
            return False
        ok = not self.process_cleanup_failed
        mounted = set()
        # Capture volume references before down removes containers. Unclassified retained
        # mounts are unresolved, not presumed disposable; no volume deletion is performed.
        try:
            code, output = self.record('cleanup-mount-containers', ['docker', 'ps', '-aq', '--filter',
                                      'label=com.docker.compose.project='+self.c['project']])
            ok = ok and code == 0
            ids = output.split()
            if ids:
                if not all(re.fullmatch(r'[a-f0-9]{12,64}', cid) for cid in ids):
                    raise ValueError('Unverified container identities for mount reconciliation')
                code, output = self.record('cleanup-mount-inventory', ['docker', 'inspect', *ids])
                objects = strict(output)
                if code or not isinstance(objects, list) or len(objects) != len(ids):
                    raise ValueError('Incomplete owned-container mount inventory')
                for cid, obj in zip(ids, objects):
                    if (not obj['Id'].startswith(cid) or
                            obj['Config']['Labels'].get('com.docker.compose.project') != self.c['project']):
                        raise ValueError('Foreign container mount inventory refused')
                    for mount in obj['Mounts']:
                        if mount['Type'] == 'volume':
                            name = mount['Name']
                            if not isinstance(name, str) or not re.fullmatch(r'[a-zA-Z0-9][a-zA-Z0-9_.-]*', name):
                                raise ValueError('Ambiguous mounted-volume identity')
                            mounted.add(name)
        except Exception as ex:
            self.errors.append(type(ex).__name__+': '+str(ex)); ok = False
        calls = [('cleanup-down', ['docker','compose','-p',self.c['project'],'-f',str(self.compose),'down','--remove-orphans']),
                 ('cleanup-containers', ['docker','ps','-aq','--filter','label=com.docker.compose.project='+self.c['project']]),
                 ('cleanup-networks', ['docker','network','ls','-q','--filter','label=com.docker.compose.project='+self.c['project']])]
        calls.extend(('cleanup-'+kind, argv) for kind, argv in self.volume_queries(mounted))
        for label, argv in calls:
            if time.monotonic() >= self.cleanup_deadline-2*self.term_grace:
                ok = False
                self.emit(self.base('CLEANUP_DEADLINE_EXHAUSTED', pending_from=label))
                break
            try:
                code, output = self.record(label, argv, timeout=min(self.command_timeout, self.cleanup_timeout))
                ok = ok and code == 0 and (label == 'cleanup-down' or not output.strip())
            except Exception as ex:
                self.errors.append(type(ex).__name__+': '+str(ex)); ok = False
        return ok

    def run(self, execute=None):
        started = stamp(); exit_code = 0; released = None
        old_handlers = {sig: signal.getsignal(sig) for sig in (signal.SIGTERM, signal.SIGINT, signal.SIGALRM)}
        try:
            signal.signal(signal.SIGTERM, self.cancel_signal); signal.signal(signal.SIGINT, self.cancel_signal)
            signal.signal(signal.SIGALRM, self.alarm)
            self.fd = os.open(self.lock, os.O_RDWR | os.O_NOFOLLOW)
            st = os.fstat(self.fd)
            if not stat.S_ISREG(st.st_mode) or st.st_nlink != 1 or (st.st_dev, st.st_ino) != (self.device, self.inode):
                raise ValueError('Canonical lock identity mismatch')
            self.emit(self.base('WAITING_FOR_KERNEL_LOCK', timeout_seconds=self.wait_seconds, started=started))
            wait_started = time.monotonic()
            try:
                if self.wait_seconds:
                    signal.setitimer(signal.ITIMER_REAL, self.wait_seconds)
                    fcntl.flock(self.fd, fcntl.LOCK_EX)
                else:
                    fcntl.flock(self.fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                acquired_at = stamp(); waited = time.monotonic()-wait_started
                self.acquired = True
            except (BlockingIOError, Deadline) as ex:
                self.emit(self.base('RUNTIME_BUSY', wait_seconds=time.monotonic()-wait_started, max_wait_seconds=self.wait_seconds, reason=type(ex).__name__), 'runtime-wait-blocker.json')
                return BUSY
            finally:
                signal.setitimer(signal.ITIMER_REAL, 0)
            if not self.prior_clean():
                self.emit(self.base('CUSTODY_HOLD', reason='Prior cleanup incomplete or unverified'), 'custody-hold.json')
                return INCOMPLETE
            # Preserve legacy append history before normalizing current metadata in place.
            snapshot_fd = os.open(self.e/'prior-custody-metadata.txt', os.O_WRONLY|os.O_CREAT|os.O_EXCL|os.O_NOFOLLOW, 0o400)
            with os.fdopen(snapshot_fd, 'wb') as snapshot:
                snapshot.write(self.prior_raw); snapshot.flush(); os.fsync(snapshot.fileno())
            directory_fd = os.open(self.e, os.O_RDONLY|os.O_DIRECTORY)
            try: os.fsync(directory_fd)
            finally: os.close(directory_fd)
            signal.setitimer(signal.ITIMER_REAL, self.session_timeout)
            self.last_source = self.auxiliary(self.source_evidence)
            # Inventory under the kernel lock before changing previously clean metadata.
            # Refusal here cannot have created owned resources and must not poison custody.
            queries = [('containers',['docker','ps','-aq','--filter','label=com.docker.compose.project='+self.c['project']]),
                       ('networks',['docker','network','ls','-q','--filter','label=com.docker.compose.project='+self.c['project']])]
            queries.extend(self.volume_queries())
            for kind, argv in queries:
                code, output = self.record('initial-'+kind, argv, timeout=min(30, self.command_timeout))
                if code or output.strip():
                    self.work_exit = INCOMPLETE
                    self.emit(self.base('PREFLIGHT_REFUSED', reason='Project occupied or inventory unavailable; prior custody unchanged',
                                        resource=kind, inventory_exit=code), 'preflight-refused.json')
                    return INCOMPLETE
            if self.errors:
                self.work_exit = EVIDENCE
                return EVIDENCE
            self.project_available = True
            data = self.base('RUNTIME_ACQUIRED', status='HELD', cleanup_verified=False, acquired_at=acquired_at, wait_seconds=waited)
            data['utc'] = acquired_at
            self.metadata(data); self.lease_started = True; self.emit(data, 'lease-acquired.json')
            self.phase = 'work'
            self.emit(self.base('RUNTIME_READY'))
            self.ready = True
            if self.errors: self.work_exit = EVIDENCE
            elif execute:
                code, _ = self.record('workload', execute)
                self.work_exit = code or (EVIDENCE if self.errors else 0)
            else:
                for line in sys.stdin:
                    request = strict(line)
                    if request.get('action') == 'release': break
                    code, _ = self.record(request['label'], request['argv'], Path(request.get('cwd', str(self.root))), request.get('timeout'))
                    if code or self.errors:
                        self.work_exit = code or EVIDENCE; break
        except Cancelled:
            self.work_exit = 128+self.cancel
        except Deadline:
            self.work_exit = 124
            self.emit(self.base('RUNTIME_SESSION_TIMEOUT', stage='admitted' if self.ready else 'pre_ready',
                                kernel_acquired=self.acquired, admitted=self.lease_started), 'session-timeout.json')
        except Exception as ex:
            self.work_exit = 70
            self.emit(self.base('RUNTIME_ERROR', reason=type(ex).__name__+': '+str(ex)))
        finally:
            signal.setitimer(signal.ITIMER_REAL, 0)
            # Rejected prior custody is never rewritten or cleaned by a contender.
            if self.acquired:
                # Only an actual acquired record from this operation permits cleanup/metadata writes.
                own = self.lease_started
                if own:
                    clean = self.cleanup()
                    ready = self.base('RUNTIME_RELEASE_READY' if clean else 'RUNTIME_CLEANUP_INCOMPLETE',
                                      status='RELEASE_READY' if clean else 'CLEANUP_INCOMPLETE', cleanup_verified=clean,
                                      workload_exit=self.work_exit, evidence_errors=list(self.errors))
                    try: self.metadata(ready)
                    except Exception as ex:
                        self.errors.append(type(ex).__name__+': '+str(ex)); clean=False
                    self.emit(ready, 'cleanup-result.json')
                    exit_code = INCOMPLETE if not clean else EVIDENCE if self.errors else self.work_exit
                    released = self.base('RUNTIME_RELEASED', status='RELEASED', cleanup_verified=clean,
                                         workload_exit=self.work_exit, exit=exit_code, global_availability='NOT_ASSERTED', evidence_errors=list(self.errors))
            if self.fd is not None:
                os.close(self.fd); self.fd = None
            # No post-release global probe or metadata overwrite: a legitimate next owner may already hold it.
            if released:
                self.emit(released, 'lease-released.json')
                if self.errors and exit_code == 0:
                    exit_code=EVIDENCE
                    released.update(event='RUNTIME_RELEASED_EVIDENCE_INCOMPLETE', exit=exit_code, evidence_errors=list(self.errors))
                    self.emit(released, 'lease-released.json')
            for sig, handler in old_handlers.items(): signal.signal(sig, handler)
        return exit_code or self.work_exit


def check_context(root):
    """Corroborate inherited open-file-description custody; never acquire another lock.

    Linux fdinfo associates FLOCK with this descriptor, unlike a metadata/PID-only check.
    This is a cooperative engineering guard, not an authentication or sandbox boundary.
    """
    context = strict(os.environ.get(CONTEXT, 'null'))
    required = {'fd', 'lock', 'inode', 'device', 'operation_id', 'pid', 'root', 'project', 'compose', 'helper_sha256'}
    if not isinstance(context, dict) or set(context) != required:
        raise ValueError('Inherited runtime custody required; launch through runtime --config')
    if (any(type(context[k]) is not int or context[k] < (0 if k == 'device' else 1) for k in ['fd', 'inode', 'device', 'pid']) or
            any(not isinstance(context[k], str) or not context[k] for k in required-{'fd','inode','device','pid'})):
        raise ValueError('Invalid inherited context fields')
    if not root or Path(root).resolve(strict=True) != Path(context['root']).resolve(strict=True):
        raise ValueError('Inherited custody belongs to another repository')
    if context['helper_sha256'] != hashlib.sha256(Path(__file__).read_bytes()).hexdigest():
        raise ValueError('Inherited helper source mismatch')
    fd = context['fd']
    if type(fd) is not int or fd < 3:
        raise ValueError('Invalid inherited descriptor')
    st = os.fstat(fd); lock = Path(context['lock'])
    if (lock.is_symlink() or not stat.S_ISREG(st.st_mode) or st.st_nlink != 1 or
            (st.st_dev, st.st_ino) != (context['device'], context['inode']) or
            (lock.stat().st_dev, lock.stat().st_ino) != (st.st_dev, st.st_ino)):
        raise ValueError('Inherited lock identity mismatch')
    lines = Path('/proc/self/fdinfo/'+str(fd)).read_text().splitlines()
    if not any(re.search(r'lock:\s+\d+: FLOCK\s+ADVISORY\s+WRITE\s+'+str(context['pid'])+r'\s', line) for line in lines):
        raise ValueError('Inherited descriptor lacks the process-bound exclusive FLOCK')
    metadata = strict(os.pread(fd, 1048577, 0))
    if (not isinstance(metadata, dict) or metadata.get('status') != 'HELD' or metadata.get('cleanup_verified') is not False or
            any(metadata.get(k) != context[k] for k in ['pid', 'operation_id', 'inode', 'device', 'project'])):
        raise ValueError('Inherited custody metadata mismatch')
    pid = os.getpid(); ancestors = set()
    while pid > 1 and pid not in ancestors:
        ancestors.add(pid)
        pid = int(Path('/proc/'+str(pid)+'/stat').read_text().rsplit(')', 1)[1].split()[1])
    if context['pid'] not in ancestors:
        raise ValueError('Lock owner is not an execution ancestor')
    if (os.environ.get('COMPOSE_PROJECT_NAME') != context['project'] or
            os.environ.get('COMPOSE_FILE') != context['compose']):
        raise ValueError('Inherited Compose project mismatch')
    return context


def main():
    parser=argparse.ArgumentParser()
    mode=parser.add_mutually_exclusive_group(required=True)
    mode.add_argument('--config'); mode.add_argument('--check-context', action='store_true')
    parser.add_argument('--root'); parser.add_argument('--disposable-fixture', action='store_true')
    parser.add_argument('--execute', nargs=argparse.REMAINDER)
    args=parser.parse_args()
    try:
        if args.check_context:
            if args.execute is not None or args.disposable_fixture:
                raise ValueError('Context verification cannot launch or acquire')
            check_context(args.root)
            return 0
        if CONTEXT in os.environ:
            raise ValueError('Nested acquisition refused; reuse inherited custody')
        if args.execute == []:
            raise ValueError('Nonempty execute argv required')
        return Owner(strict(Path(args.config).read_text()), args.disposable_fixture).run(args.execute)
    except (OSError,ValueError,TypeError,KeyError) as ex:
        print(json.dumps({'event':'CONFIGURATION_ERROR','reason':str(ex)}),file=sys.stderr);return 64


if __name__ == '__main__':
    sys.exit(main())
