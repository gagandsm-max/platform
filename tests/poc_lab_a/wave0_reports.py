"""Strict offline report predicates. Inputs are evidence, never instructions."""
import hashlib
import math
import re
import xml.etree.ElementTree as ET


class Invalid(ValueError):
    pass


def require(ok, reason):
    if not ok:
        raise Invalid(reason)


def snm14(rows):
    expected = {'zero': (0, 31000), 'negative': (-1000000000, 31000),
                'below_one_second': (999000000, 31000), 'duplicate_timestamp': (0, 1000),
                'normal_30_seconds': (30000000000, 31000)}
    require(len(rows) == 5 and {x['case'] for x in rows} == set(expected), 'five distinct cases required')
    for row in rows:
        delta, current = expected[row['case']]
        require(row['delta_ns'] == delta and row['previous'] == 1000 and row['current'] == current,
                'input arithmetic or raw observation mismatch')
        if row['case'] == 'normal_30_seconds':
            require(type(row['rate']) in (int, float) and math.isfinite(row['rate'])
                    and row['rate'] == (31000 - 1000) / 30 and row['quality'] == 'VALID',
                    'hand-calculated 1000 octets/s control failed')
        else:
            require(row['rate'] is None and row['quality'] != 'VALID' and bool(row['reason']),
                    'invalid interval produced/clamped rate or no recorded reason')
    return {'cases': 5, 'normal_rate_octets_per_second': 1000,
            'normal_hand_calculation': '(31000 - 1000) / 30 = 1000',
            'tolerance': 'exact equality; stronger than any positive rate tolerance; P-06 is in percentage points'}


def redact_trivy(raw):
    require(isinstance(raw, dict) and raw.get('SchemaVersion') == 2
            and raw.get('ArtifactType') == 'filesystem' and isinstance(raw.get('Results'), list),
            'missing or malformed Trivy filesystem report')
    findings = []
    for result in raw['Results']:
        require(isinstance(result, dict), 'malformed Trivy result')
        secrets = result.get('Secrets', [])
        require(isinstance(secrets, list), 'malformed Trivy secret list')
        for secret in secrets:
            require(isinstance(secret, dict) and secret.get('RuleID') and isinstance(secret.get('Match'), str),
                    'malformed Trivy finding')
            # Never export Target (attacker-controlled filename), Match, Title,
            # code excerpt, or arbitrary scanner diagnostics. Hashes bind triage.
            findings.append({'rule_sha256': hashlib.sha256(secret['RuleID'].encode()).hexdigest(),
                             'path_sha256': hashlib.sha256(str(result.get('Target')).encode()).hexdigest(),
                             'start_line': int(secret.get('StartLine', 0)),
                             'end_line': int(secret.get('EndLine', 0)),
                             'match_sha256': hashlib.sha256(secret['Match'].encode()).hexdigest(),
                             'disposition': 'UNADJUDICATED'})
    return {'clean': not findings, 'unadjudicated_findings': len(findings), 'findings': findings,
            'placeholder_waivers': 'none; documented placeholder adjudication is independent, never caller-controlled'}


def go_counts(events):
    started, ended, runs, passed = set(), set(), set(), set()
    empty_outputs, empty_ended = set(), set()
    for row in events:
        action, package, test = row.get('Action'), row.get('Package'), row.get('Test')
        require(action != 'fail' and 'FailedBuild' not in row, 'failed Go package or test')
        if action == 'output' and not test and '[no test files]' in row.get('Output', ''):
            empty_outputs.add(package)
        if action == 'skip':
            require(not test and package in empty_outputs and not any(p == package for p, _ in runs),
                    'skipped test or unproved skipped package')
            empty_ended.add(package)
        if action == 'start':
            started.add(package)
        if action == 'run' and test:
            require((package, test) not in runs, 'duplicate Go test identity')
            runs.add((package, test))
        if action == 'pass':
            (passed if test else ended).add((package, test) if test else package)
    require(bool(started) and ended | empty_ended == started and not ended & empty_ended
            and bool(runs) and runs == passed,
            'empty, truncated, incomplete or summary-only Go report')
    return {'executed': len(passed), 'skipped': 0, 'packages': len(ended), 'non_test_packages': len(empty_ended)}


def java_counts(documents):
    identities = set()
    require(bool(documents), 'no Surefire XML reports')
    for raw in documents:
        root = ET.fromstring(raw)
        cases = root.findall('testcase')
        require(root.tag == 'testsuite' and int(root.attrib['tests']) == len(cases), 'Surefire count mismatch')
        require(all(int(root.attrib.get(k, '-1')) == 0 for k in ('failures', 'errors', 'skipped')),
                'Surefire failures/errors/skips')
        for case in cases:
            key = (case.attrib['classname'], case.attrib['name'])
            require(key not in identities and not any(case.find(k) is not None for k in ('failure', 'error', 'skipped')),
                    'duplicate/failed/skipped Java testcase')
            identities.add(key)
    require(bool(identities), 'zero Java tests')
    return {'executed': len(identities), 'skipped': 0}


def ui_counts(tap):
    totals = {}
    for key in ('tests', 'pass', 'fail', 'cancelled', 'skipped', 'todo'):
        values = re.findall(r'^# ' + key + r' (\d+)\s*$', tap, re.M)
        require(len(values) == 1, 'missing/ambiguous TAP total')
        totals[key] = int(values[0])
    require(totals['tests'] > 0 and totals['tests'] == totals['pass']
            and not any(totals[k] for k in ('fail', 'cancelled', 'skipped', 'todo'))
            and not re.search(r'^\s*not ok\b', tap, re.M)
            and len(re.findall(r'^\s*ok \d+ - ', tap, re.M)) >= totals['tests']
            and re.search(r'^1\.\.\d+\s*$', tap, re.M), 'incomplete, failed, skipped or summary-only TAP')
    return {'executed': totals['tests'], 'skipped': 0}


def test_changes(diff):
    paths = []
    for line in diff.splitlines():
        if line.startswith('diff --git '):
            path = line.split(' b/', 1)[-1]
            if any(x in path.lower() for x in ('test', 'pom.xml', 'package.json', '.github/workflows/', 'go.mod')):
                paths.append(path)
    # Fail closed on ALL test/runner changes, including changed expected values,
    # not just assert-line deletion. A string "TEST_CHANGE" is no waiver.
    return {'review_required': bool(paths), 'changed_test_or_runner_paths': sorted(set(paths)),
            'diff_sha256': hashlib.sha256(diff.encode()).hexdigest(),
            'approval': 'NOT_RUN: exact-diff independent TEST_CHANGE review required for every listed change'}


def regression(baseline, actual):
    domains = {'java', 'sensor_go', 'agent_go', 'pipeline_go', 'ui'}
    require(set(baseline) == domains and all(type(v) is int and v > 0 for v in baseline.values()),
            'all exact observed baseline counts required; missing Go is not zero')
    require(set(actual) == domains, 'full suite domains missing')
    for key in domains:
        require(actual[key]['executed'] >= baseline[key] and actual[key]['skipped'] == 0,
                'executed below baseline or skipped nonzero')
    return {'executed': sum(x['executed'] for x in actual.values()), 'skipped': 0}
