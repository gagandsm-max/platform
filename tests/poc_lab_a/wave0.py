#!/usr/bin/env python3
"""Offline evidence collection; never starts a stack or grants parent credit."""
import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / 'poc_lab'))
from guard import CanonicalLock
from source_layout import SourceBinding, git
from clients import Blocked
from guard import Refused
from wave0_reports import Invalid, require, snm14, redact_trivy, go_counts, java_counts, ui_counts, test_changes, regression

NODE = 'node@sha256:8f693eaa7e0a8e71560c9a82b55fd54c2ae920a2ba5d2cde28bac7d1c01c9ba5'
MAVEN = 'maven@sha256:5a8b906c4faa11d33f6c74758f67db8eac25441e14b0729f6d50ff78992be58a'
TRIVY = 'ghcr.io/aquasecurity/trivy@sha256:2549d88efbca87517ad102cbd43e741624b5ecd04cb86fa17798774f5a80844c'
GOLANG = 'golang@sha256:648f440f42a0958804efb24df176f806f9d353b41f1c0627f666428e40310f6b'
C385 = '85441a2029d3bd80bcd41c6f02151e1c74df629f'
WORKBOOK = 'project_documentation/poc/AmrudAi NMS POC Test Cases v2.2.xlsx'
WORKBOOK_SHA = 'c65302cd3799c925862d655d86ca3b3665251f9c9b8b882a23185cc7307c2fc6'
# C385 CI run48747329687, job149854152101: executed PASS identities,
# including Go subtests. Historical two skipped Agent tests are NOT passes.
BASELINE = {'java': 1558, 'sensor_go': 1763, 'agent_go': 1126, 'pipeline_go': 158, 'ui': 440}


def digest(raw):
    return hashlib.sha256(raw).hexdigest()


def now():
    return datetime.now(timezone.utc).isoformat()


def write_json(path, obj):
    path.write_text(json.dumps(obj, indent=2, sort_keys=True, allow_nan=False) + '\n')


def tool(image, mounts, workdir=None, env=(), *, network='none'):
    require(network in ('none', 'bridge'), 'only fixed none/native-unit bridge modes allowed')
    cmd = ['docker', 'run', '--rm', '--pull=never', '--network=' + network, '--read-only', '--cap-drop=ALL',
           '--security-opt=no-new-privileges:true', '--user', f'{os.getuid()}:{os.getgid()}',
           '--cpus=2', '--memory=2g', '--pids-limit=256', '--tmpfs', '/tmp:rw,exec,size=512m,mode=1777']
    for source, target, readonly in mounts:
        cmd += ['--mount', f'type=bind,src={source},dst={target}' + (',readonly' if readonly else '')]
    for item in ['HOME=/tmp', *env]:
        cmd += ['-e', item]
    if workdir:
        cmd += ['-w', workdir]
    return cmd + [image]


class Run:
    def __init__(self, binding, output, test_id):
        self.binding, self.output, self.test_id = binding, Path(output), test_id
        self.meta = binding.verify()
        out = self.output
        require(out.is_absolute() and out == out.resolve() and not out.exists(), 'fresh absolute evidence directory required')
        require(not any(out == root or out.is_relative_to(root) or root.is_relative_to(out)
                        for root in [binding.product_root, binding.harness_root]), 'evidence must be disjoint from sources')
        out.mkdir(mode=0o700, parents=False)
        self.commands = []
        self.finished = False
        (out / 'INCOMPLETE').write_text('collection not finalized; never qualifying evidence\n')
        self.started = now()

    def execute(self, name, argv, timeout=1200):
        self.binding.verify()
        folder = self.output / name
        folder.mkdir(mode=0o700)
        started = now()
        write_json(folder / 'command.json', argv)
        # Logs stay private. Public postings reference digests and allowlisted summaries.
        with (folder / 'stdout').open('xb') as stdout, (folder / 'stderr').open('xb') as stderr:
            try:
                result = subprocess.run(argv, stdout=stdout, stderr=stderr, timeout=timeout)
                code = result.returncode
            except subprocess.TimeoutExpired:
                code = 124
            except OSError:
                code = 127
        raw = (folder / 'stdout').read_bytes() + (folder / 'stderr').read_bytes()
        item = {'job': name, 'command': argv, 'cwd': str(Path.cwd()), 'started_utc': started,
                'ended_utc': now(), 'exit_code': code, 'output_sha256': digest(raw)}
        write_json(folder / 'execution.json', item)
        self.commands.append(item)
        self.binding.verify()
        return folder, code

    def finish(self, details, code, outcome):
        require(not self.finished, 'collection already finalized or finalization failed')
        require(outcome in ('PASS', 'FAIL', 'BLOCKED'), 'invalid component outcome')
        if outcome == 'PASS':
            expected = {'POC-SNM-14': ['five-cases'],
                        'POC-GRD-03': ['scanner-version', 'scanner-positive', 'scanner-candidate']}
            require(code == 0 and self.test_id in expected
                    and [x['job'] for x in self.commands] == expected[self.test_id]
                    and all(x['exit_code'] == 0 for x in self.commands),
                    'component PASS requires all actual fixed child execution records')
        else:
            require(code != 0, 'non-PASS needs a nonzero controller exit')
        code = 0 if outcome == 'PASS' else 2 if outcome == 'BLOCKED' else 1
        self.finished = True
        self.binding.verify()
        write_json(self.output / 'source-manifest.json', self.meta)
        write_json(self.output / 'result.json', details)
        combined = b''.join((self.output / x['job'] / 'stdout').read_bytes()
                            + (self.output / x['job'] / 'stderr').read_bytes() for x in self.commands)
        receipt = {'receipt_id': self.output.name, 'test_or_job_id': 'WAVE0-COMPONENT-' + self.test_id,
                   'parent_test_or_job_id': self.test_id,
                   'candidate_commit': self.meta['candidate_commit'], 'candidate_tree': self.meta['candidate_tree'],
                   'harness_commit': self.meta['harness_commit'], 'harness_tree': self.meta['harness_tree'],
                   'command': list(sys.orig_argv), 'interpreter_path': sys.executable, 'cwd': str(Path.cwd()), 'started_utc': self.started, 'ended_utc': now(),
                   'exit_code': code, 'product_outcome': outcome, 'parent_case_outcome': 'NOT_RUN',
                   'expected_outcome': 'prepared offline component evidence only; parent NOT_RUN until independent frozen-case adjudication',
                   'output_sha256': digest(b''), 'combined_child_output_sha256': digest(combined),
                   'result_sha256': digest((self.output / 'result.json').read_bytes()), 'executor_family': 'codex', 'code_author_family': 'codex',
                   'independent': False, 'stage': 'DEV_TEST', 'scope': 'OFFLINE_COMPONENT_EVIDENCE; frozen selection and independent credit external',
                   'commands': self.commands, 'workbook_sha256': WORKBOOK_SHA}
        # The controller is quiet; each child has its own exact command/output digest.
        # Do not hash child bytes while claiming they were controller stdout.
        (self.output / 'stdout.txt').write_bytes(b'')
        (self.output / 'stderr.txt').write_bytes(b'')
        write_json(self.output / 'receipt.json', receipt)
        excluded = {self.output / 'SHA256SUMS', self.output / 'INCOMPLETE'}
        files = sorted(x for x in self.output.rglob('*') if x.is_file() and x not in excluded)
        (self.output / 'SHA256SUMS').write_text(''.join(f'{digest(x.read_bytes())}  {x.relative_to(self.output)}\n' for x in files))
        (self.output / 'INCOMPLETE').unlink()
        return code


def candidate_copy(run):
    target = run.output / 'build-source'
    shutil.copytree(run.binding.product_root, target, symlinks=True, ignore=shutil.ignore_patterns('.git'))
    return target


def go_command(run, source, command, *, native_agent_control=False):
    cache = run.output / 'go-cache'
    cache.mkdir(exist_ok=True)
    modules = Path('/home/gagan/go/pkg/mod')
    require(modules.is_dir(), 'preexisting Go module cache required, no network fallback')
    return tool(GOLANG, [(source, '/src', False), (modules, '/mod', True),
                       (cache, '/cache', False)], '/src/sensor',
                ['GOTOOLCHAIN=local', 'GOMAXPROCS=2', 'GOMEMLIMIT=1200MiB',
                 'GOCACHE=/cache', 'GOMODCACHE=/mod', 'GOPROXY=off', 'CGO_ENABLED=0',
                 *(['PLATFORM_RUN_NATIVE_COUNTER64_LIVE=1'] if native_agent_control else [])],
                network='bridge' if native_agent_control else 'none') + ['sh', '-c', '/usr/local/go/bin/go version && ' + command]


def collect_snm(run):
    source = candidate_copy(run)
    dest = source / 'sensor/internal/protocol/snmp/counter/wave0_frozen_test.go'
    require(not dest.exists(), 'oracle destination collision')
    oracle = HERE / 'wave0_snm14_test.go.txt'
    dest.write_bytes(oracle.read_bytes())
    folder, code = run.execute('five-cases', go_command(run, source,
        '/usr/local/go/bin/go test -json -count=1 -p=1 -parallel=2 -timeout=90s ./internal/protocol/snmp/counter -run ^TestWave0FrozenSNM14$'))
    if code:
        return run.finish({'oracle_sha256': digest(oracle.read_bytes()), 'missing_controls': ['five-case execution failed']}, code, 'FAIL')
    events = [json.loads(line) for line in (folder / 'stdout').read_text().splitlines() if line.startswith('{')]
    counts = go_counts(events)
    rows = []
    for event in events:
        match = re.search(r'WAVE0_SNM14=(\{.*\})', event.get('Output', ''))
        if match:
            rows.append(json.loads(match[1]))
    details = {'oracle_sha256': digest(oracle.read_bytes()), 'rows': rows, 'counts': counts, **snm14(rows),
               'source_delta': 'one external oracle injected into disposable build export only; original candidate unchanged'}
    return run.finish(details, 0, 'PASS')


def scan(run, label, source):
    private = run.output / (label + '-raw')
    private.mkdir(mode=0o700)
    folder, code = run.execute(label, tool(TRIVY, [(source, '/src', True), (private, '/report', False)]) +
        ['filesystem', '--scanners', 'secret', '--skip-db-update', '--skip-java-db-update', '--offline-scan',
         '--format', 'json', '--output', '/report/report.json', '/src'])
    require(code == 0, 'scanner execution failed; never interpret failure as clean')
    report = private / 'report.json'
    require(report.is_file() and report.stat().st_size < 32 * 1024 * 1024, 'missing or oversized scan report')
    redacted = redact_trivy(json.loads(report.read_bytes()))
    redacted['raw_report_sha256'] = digest(report.read_bytes())
    write_json(folder / 'redacted-report.json', redacted)
    # Raw report stays PRIVATE, 0700 parent, never a public PR artifact.
    report.chmod(0o600)
    return redacted


def collect_secrets(run):
    source = candidate_copy(run)
    version, code = run.execute('scanner-version', tool(TRIVY, []) + ['--version'])
    require(code == 0 and '0.77.0' in (version / 'stdout').read_text(), 'pinned scanner version mismatch')
    # A separate real scratch branch, never the candidate, proves the default detector.
    scratch = run.output / 'positive-source'
    scratch.mkdir(mode=0o700)
    subprocess.run(['git', 'init', '-q', '-b', 'wave0-fake-token-positive', str(scratch)], check=True, capture_output=True)
    token = 'ghp_' + ''.join('0123456789abcdefghijklmnopqrstuvwxyz'[i % 36] for i in range(36))
    (scratch / 'planted.txt').write_text('synthetic_fake_token_for_scanner_control=' + token + '\n')
    positive = scan(run, 'scanner-positive', scratch)
    require(positive['unadjudicated_findings'] >= 1, 'planted fake-token positive was missed')
    candidate = scan(run, 'scanner-candidate', source)
    return run.finish({'scanner_image': TRIVY, 'scanner_version': '0.77.0', 'licence': 'Apache-2.0; OSS-122 tooling only',
                       'positive_control': positive, 'candidate': candidate,
                       'publication': 'ONLY redacted reports/receipt; raw directories, logs, source exports and planted file stay private',
                       'missing_controls': [] if candidate['clean'] else ['independent documented placeholder/real-secret adjudication']},
                      0 if candidate['clean'] else 2, 'PASS' if candidate['clean'] else 'BLOCKED')


def collect_regression(run):
    source = candidate_copy(run)
    # Freeze exact review diff, including test runners/selectors and changed expected values.
    diff = git(run.binding.product_root, 'diff', '--no-ext-diff', '--no-textconv', C385,
               run.meta['candidate_commit'], '--', '.')
    (run.output / 'test-change.diff').write_text(diff)
    change = test_changes(diff)
    reports, failures = {}, []
    jobs = [('sensor_go', 'cd /src/sensor && /usr/local/go/bin/go test -json -count=1 -p=1 -parallel=2 -timeout=180s ./...'),
            ('agent_go', 'cd /src/agent && /usr/local/go/bin/go test -json -count=1 -p=1 -parallel=2 -timeout=180s ./...'),
            ('pipeline_go', 'cd /src/sensor && cp go.mod /tmp/pipeline.mod && cp go.sum /tmp/pipeline.sum && '
             '/usr/local/go/bin/go mod edit -modfile=/tmp/pipeline.mod -require=platform/agent@v0.0.0 '
             '-replace=platform/agent=/src/agent && '
             '/usr/local/go/bin/go mod tidy -modfile=/tmp/pipeline.mod && '
             '/usr/local/go/bin/go test -modfile=/tmp/pipeline.mod -tags=pipeline -json -count=1 -p=1 -parallel=2 '
             '-timeout=180s ./internal/agentreceiver/')]
    for name, script in jobs:
        folder, code = run.execute(name, go_command(run, source, script, native_agent_control=name == 'agent_go'), 1800)
        try:
            require(code == 0, 'suite process failed')
            reports[name] = go_counts([json.loads(x) for x in (folder / 'stdout').read_text().splitlines() if x.startswith('{')])
        except (Invalid, ValueError) as error:
            failures.append(name + ': ' + str(error))
    m2 = Path('/home/gagan/.m2/repository')
    java_cache = run.output / 'm2'
    java_cache.mkdir()
    folder, code = run.execute('java', tool(MAVEN, [(source, '/src', False), (m2, '/seed', True),
        (java_cache, '/m2', False)], '/src', ['MAVEN_OPTS=-Xmx768m', 'MAVEN_CONFIG=/tmp/.m2']) + ['sh', '-c',
        'cp -a /seed/. /m2/ && mvn -B -o -Dmaven.repo.local=/m2 -f core/pom.xml test -DexcludedGroups=postgres'], 2400)
    try:
        require(code == 0, 'Java suite process failed')
        reports['java'] = java_counts([x.read_bytes() for x in (source / 'core/target/surefire-reports').glob('TEST-*.xml')])
    except (Invalid, ValueError, ET_ERROR) as error:
        failures.append('java: ' + str(error))
    # Reports are preserved with the actual build tree; no imported summary can stand in.
    npm_cache = Path('/home/gagan/.npm/_cacache')
    folder, code = run.execute('ui', tool(NODE, [(source, '/src', False), (npm_cache, '/tmp/npm-cache/_cacache', True)],
        '/src/ui') + ['sh', '-c', 'npm ci --offline --cache /tmp/npm-cache '
         '--ignore-scripts && npm run test:unit'], 1800)
    try:
        require(code == 0, 'UI suite process failed')
        reports['ui'] = ui_counts((folder / 'stdout').read_text())
    except Invalid as error:
        failures.append('ui: ' + str(error))
    count_comparison = None
    try:
        count_comparison = regression(BASELINE, reports)
    except Invalid as error:
        failures.append('baseline comparison: ' + str(error))
    # Baseline counts recovered from exact C385 hosted log; PostgreSQL and
    # independent TEST_CHANGE adjudication remain explicit missing controls.
    return run.finish({'observed_suite_counts': reports, 'test_changes': change, 'failures': failures,
                       'observed_baseline_counts': BASELINE, 'count_comparison': count_comparison,
                       'historical_baseline_skips': {'agent_go': 2},
                       'native_agent_context': 'disposable default-bridge container NIC/proc only; no ports, credentials or lab network',
                       'baseline_commit': C385,
                       'missing_controls': ['independent exact-diff TEST_CHANGE approval for every changed test/runner',
                           'full PostgreSQL integration reports (not admitted by this offline collector)',
                           'frozen baseline selection and independent frozen-candidate execution']},
                      2, 'BLOCKED')


# xml parser exception kept explicit without catching programming failures.
from xml.etree.ElementTree import ParseError as ET_ERROR


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('case', choices=['POC-SNM-14', 'POC-GRD-03', 'POC-GRD-01'])
    parser.add_argument('--product-root', required=True, type=Path)
    parser.add_argument('--harness-root', required=True, type=Path)
    parser.add_argument('--source-manifest', required=True, type=Path)
    parser.add_argument('--manifest-sha256', required=True)
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    binding = SourceBinding(args.product_root, args.harness_root, args.source_manifest, args.manifest_sha256)
    try:
        with CanonicalLock():
            meta = binding.verify()
            require(binding.harness_root == HERE.parent.parent, 'executing harness differs from manifest-bound harness')
            require(digest((binding.product_root / WORKBOOK).read_bytes()) == WORKBOOK_SHA, 'frozen workbook drift')
            available = next(int(x.split()[1]) for x in Path('/proc/meminfo').read_text().splitlines()
                             if x.startswith('MemAvailable:'))
            require(available >= 8388608, 'resource admission: less than 8 GiB MemAvailable')
            run = Run(binding, args.output, args.case)
            try:
                return {'POC-SNM-14': collect_snm, 'POC-GRD-03': collect_secrets,
                        'POC-GRD-01': collect_regression}[args.case](run)
            except (Invalid, ValueError, KeyError, OSError, Blocked, Refused, subprocess.SubprocessError):
                if run.finished:
                    raise
                return run.finish({'missing_controls': ['collector refused; inspect private command evidence'],
                                   'source_manifest_sha256': args.manifest_sha256}, 2, 'BLOCKED')
    except (Invalid, ValueError, OSError, Blocked, Refused):
        print('BLOCKED: source, lock or offline admission refused', file=sys.stderr)
        return 2


if __name__ == '__main__':
    raise SystemExit(main())
