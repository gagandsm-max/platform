"""Stage controls within the existing local bundle, never an acceptance authority.

All supplied authority metadata and manual receipts are UNATTESTED. Only the
explicit SYNTHETIC_FIXTURE envelope can exercise ADMITTED locally. Real plans
stop at the manual Master boundary. No catalogue, runtime or network access.
"""
from __future__ import annotations

import copy
import hashlib
import json
import re
from pathlib import Path
from typing import Any

from .journal import canonical_json, compute_event_hash
from .models import EvidenceType
from .paths import Lane, LaneRegistry, paths_overlap, validate_relative_path


class GovernanceError(ValueError):
    """Invalid or unsupported governance assertion."""


PLAN_KEYS = {'plan_id', 'version', 'stage', 'phase', 'profile', 'owner', 'source',
             'dependencies', 'config_digest', 'dependency_digest', 'requirements',
             'tests', 'state', 'digest'}
TEST_KEYS = {'id', 'parent', 'requirements', 'acceptance', 'applicability',
             'applicability_evidence', 'environment', 'evidence_class',
             'definition_digest', 'paths', 'dependencies'}
REQUIREMENT_KEYS = {'id', 'document', 'build', 'phase', 'profiles'}
STATES = {'PROPOSED', 'FROZEN_PENDING_ADMISSION', 'ADMITTED', 'SUPERSEDED'}
RESULTS = {'PASS', 'FAIL', 'PENDING', 'NOT_RUN', 'BLOCKED', 'NOT_APPLICABLE_WITH_EVIDENCE'}
RESULT_KEYS = {'test_id', 'attempt', 'status', 'executed', 'exit_code', 'command',
               'environment', 'source', 'plan_digest', 'profile', 'config_digest',
               'dependency_digest', 'definition_digest', 'artifacts'}
BINDINGS = RESULT_KEYS - {'artifacts'}


def require(condition: bool, message: str) -> None:
    if not condition:
        raise GovernanceError(message)


def text(value: Any) -> bool:
    return isinstance(value, str) and bool(value.strip()) and not any(ord(c) < 32 for c in value)


def exact_keys(value: Any, keys: set[str], label: str) -> None:
    require(isinstance(value, dict) and set(value) == keys, f'{label}: missing or unknown fields')


def unique_strings(items: Any, label: str, *, nonempty: bool = True) -> None:
    require(isinstance(items, list) and (bool(items) or not nonempty), f'{label}: array required')
    require(all(text(i) for i in items) and len(items) == len(set(items)), f'{label}: duplicate/invalid identities')


def hex_id(value: Any, length: int) -> bool:
    return isinstance(value, str) and re.fullmatch('[0-9a-f]{%d}' % length, value) is not None


def validate_source(source: Any) -> None:
    exact_keys(source, {'commit', 'tree'}, 'source')
    require(all(hex_id(v, 40) for v in source.values()), 'source: full Git commit/tree required')


def plan_digest(plan: dict) -> str:
    return hashlib.sha256(canonical_json({k: v for k, v in plan.items()
                                         if k not in {'digest', 'state'}}).encode()).hexdigest()


def scalar(value: Any) -> bool:
    import math
    return type(value) in {str, bool, int} or (type(value) is float and math.isfinite(value))


def indexed(rows: Any, label: str) -> dict:
    require(isinstance(rows, list), label + ': array required')
    require(all(isinstance(row, dict) and text(row.get('id')) for row in rows), label + ': invalid identity')
    require(len({row['id'] for row in rows}) == len(rows), label + ': duplicate identity')
    return {row['id']: row for row in rows}


def validate_evaluation(value: Any) -> None:
    """Opt-in frozen predicates; legacy receipts retain their bounded semantics."""
    exact_keys(value, {'assertions', 'execution_profile', 'artifacts', 'diagnostics', 'required_defect_checks'}, 'evaluation')
    assertions = indexed(value['assertions'], 'evaluation.assertions')
    require(bool(assertions), 'evaluation: no assertion inventory')
    for assertion in assertions.values():
        exact_keys(assertion, {'id', 'comparator', 'expected', 'unit'}, 'assertion definition')
        require(assertion['comparator'] in {'eq', 'le', 'ge'} and scalar(assertion['expected'])
                and text(assertion['unit']), 'assertion: invalid predicate')
        if assertion['comparator'] != 'eq':
            require(type(assertion['expected']) in {int, float}, 'assertion: numeric limit required')
    profile = value['execution_profile']
    require(isinstance(profile, dict) and bool(profile) and all(text(k) and text(v) for k, v in profile.items()),
            'evaluation: required execution profile')
    for artifact in indexed(value['artifacts'], 'evaluation.artifacts').values():
        exact_keys(artifact, {'id', 'sha256'}, 'required artifact')
        require(hex_id(artifact['sha256'], 64), 'required artifact digest invalid')
    unique_strings(value['diagnostics'], 'evaluation.diagnostics', nonempty=False)
    unique_strings(value['required_defect_checks'], 'evaluation.required_defect_checks', nonempty=False)


def verify_observation_file(row: dict, artifact_root: Path) -> None:
    exact_keys(row, {'id', 'path', 'sha256'}, 'observation file')
    path = validate_relative_path(row['path'])
    require(path == row['path'] and hex_id(row['sha256'], 64), 'observation file identity invalid')
    root = artifact_root.resolve(strict=True)
    candidate = root / path
    require(not any(part.is_symlink() for part in [candidate, *candidate.parents] if part != root.parent),
            'observation file symlink rejected')
    resolved = candidate.resolve(strict=True)
    require(resolved.is_relative_to(root) and resolved.is_file(), 'observation file outside evidence root')
    require(hashlib.sha256(resolved.read_bytes()).hexdigest() == row['sha256'], 'observation file digest mismatch')


def verify_observations(evaluation: dict, result: dict, artifact_root: Path) -> None:
    observed = result.get('observations')
    exact_keys(observed, {'assertions', 'execution_profile', 'artifacts', 'diagnostics', 'defects'}, 'observations')
    require(observed['execution_profile'] == evaluation['execution_profile'], 'observed execution profile mismatch')
    assertions = indexed(observed['assertions'], 'observed assertions')
    expected = indexed(evaluation['assertions'], 'expected assertions')
    require(assertions.keys() == expected.keys(), 'required assertion inventory mismatch')
    for identity, definition in expected.items():
        row = assertions[identity]
        exact_keys(row, {'id', 'status', 'observed', 'unit'}, 'assertion observation')
        require(row['status'] in {'PASS', 'FAIL', 'PENDING'} and scalar(row['observed']), 'invalid assertion observation')
        require(row['unit'] == definition['unit'], 'assertion unit mismatch')
        actual, target = row['observed'], definition['expected']
        if definition['comparator'] == 'eq':
            satisfies = type(actual) is type(target) and actual == target
        else:
            require(type(actual) in {int, float}, 'numeric observation required')
            satisfies = actual <= target if definition['comparator'] == 'le' else actual >= target
        require(row['status'] == 'PENDING' or (row['status'] == 'PASS') == satisfies,
                'assertion status contradicts observation')
        if result['status'] == 'PASS':
            require(row['status'] == 'PASS', 'required assertion incomplete or failed')
    if result['status'] == 'FAIL':
        require(any(row['status'] == 'FAIL' for row in assertions.values()),
                'failure without observed failed assertion is incomplete')
    artifacts = indexed(observed['artifacts'], 'observed artifacts')
    required = indexed(evaluation['artifacts'], 'expected artifacts')
    require(artifacts.keys() == required.keys(), 'required artifact inventory mismatch')
    for identity, row in artifacts.items():
        require(row.get('sha256') == required[identity]['sha256'], 'required artifact identity mismatch')
        verify_observation_file(row, artifact_root)
    diagnostics = indexed(observed['diagnostics'], 'observed diagnostics')
    require(set(diagnostics) == set(evaluation['diagnostics']), 'required diagnostic inventory mismatch')
    for row in diagnostics.values():
        verify_observation_file(row, artifact_root)
    defects = indexed(observed['defects'], 'observed defects')
    require(set(defects) == set(evaluation['required_defect_checks']), 'required defect checks missing')
    for row in defects.values():
        exact_keys(row, {'id', 'status'}, 'defect observation')
        require(row['status'] in {'OPEN', 'RESOLVED'}, 'invalid defect state')
        if result['status'] == 'PASS':
            require(row['status'] == 'RESOLVED', 'outstanding required defect')


def validate_plan(plan: dict) -> dict:
    exact_keys(plan, PLAN_KEYS, 'plan')
    for key in ['plan_id', 'phase', 'profile', 'owner']:
        require(text(plan[key]), f'plan.{key}: required')
    require(type(plan['version']) is int and plan['version'] > 0, 'plan.version: positive integer required')
    require(text(plan['stage']) and plan['stage'] in {f'S{i:02}' for i in range(9)}, 'plan.stage: S00..S08 required')
    require(text(plan['state']) and plan['state'] in STATES, 'plan.state: invalid')
    validate_source(plan['source'])
    for key in ['config_digest', 'dependency_digest']:
        require(hex_id(plan[key], 64), f'plan.{key}: SHA256 required')
    unique_strings(plan['dependencies'], 'plan.dependencies', nonempty=False)
    require(plan['plan_id'] not in plan['dependencies'], 'plan: self dependency')
    require(isinstance(plan['requirements'], list) and bool(plan['requirements']), 'requirements: empty')
    ids = []
    for req in plan['requirements']:
        exact_keys(req, REQUIREMENT_KEYS, 'requirement')
        require(all(text(req[k]) for k in ['id', 'document', 'build', 'phase']), 'requirement: incomplete')
        require(req['id'].startswith(('REQ-', 'PRD-')) and req['build'].startswith('BUILD-'), 'requirement identifiers invalid')
        validate_relative_path(req['document'])
        unique_strings(req['profiles'], 'requirement.profiles')
        require(req['phase'] == plan['phase'] and plan['profile'] in req['profiles'], 'requirement: conflicting applicability')
        ids.append(req['id'])
    unique_strings(ids, 'requirements')
    require(isinstance(plan['tests'], list) and bool(plan['tests']), 'tests: zero inventory prohibited')
    test_ids = []
    for test in plan['tests']:
        exact_keys(test, TEST_KEYS | ({'evaluation'} if 'evaluation' in test else set()), 'test')
        if 'evaluation' in test:
            validate_evaluation(test['evaluation'])
        for key in ['id', 'acceptance', 'environment']:
            require(text(test[key]), f'test.{key}: required')
        unique_strings(test['requirements'], 'test.requirements')
        require(set(test['requirements']) <= set(ids), 'test: unknown requirement')
        require(text(test['applicability']) and test['applicability'] in {'REQUIRED', 'NOT_APPLICABLE_WITH_EVIDENCE', 'PENDING'}, 'test: invalid applicability')
        require(isinstance(test['applicability_evidence'], str), 'test: invalid applicability evidence')
        if test['applicability'] == 'NOT_APPLICABLE_WITH_EVIDENCE':
            require(text(test['applicability_evidence']), 'test: exclusion requires evidence')
        require(text(test['evidence_class']) and test['evidence_class'] in {e.value for e in EvidenceType}, 'test: unknown evidence class')
        require(hex_id(test['definition_digest'], 64), 'test: definition digest required')
        unique_strings(test['paths'], 'test.paths')
        for path in test['paths']:
            require(validate_relative_path(path) == path, 'test: paths must be canonical')
        unique_strings(test['dependencies'], 'test.dependencies', nonempty=False)
        require(test['parent'] is None or text(test['parent']), 'test.parent: invalid')
        test_ids.append(test['id'])
    unique_strings(test_ids, 'tests')
    parents = {t['id']: t['parent'] for t in plan['tests']}
    for test_id in parents:
        seen = set()
        current = test_id
        while current is not None:
            require(current in parents and current not in seen, 'test: unknown parent or cycle')
            seen.add(current)
            current = parents[current]
    require(set(ids) == {r for t in plan['tests'] for r in t['requirements']}, 'requirement: unmapped')
    if plan['state'] == 'PROPOSED':
        require(plan['digest'] == '', 'proposed plan must not claim frozen digest')
    else:
        require(hex_id(plan['digest'], 64) and plan['digest'] == plan_digest(plan), 'plan: frozen digest mismatch')
    return copy.deepcopy(plan)


def freeze_plan(plan: dict) -> dict:
    result = validate_plan(plan)
    require(result['state'] == 'PROPOSED', 'only PROPOSED plans can freeze')
    result['state'] = 'FROZEN_PENDING_ADMISSION'
    result['digest'] = plan_digest(result)
    return result


def traceability(plan: dict, authoritative: dict) -> list[str]:
    """Compare supplied owner metadata; this comparison does not authenticate it."""
    validate_plan(plan)
    issues = []
    rows = authoritative.get('requirements', []) if isinstance(authoritative, dict) else []
    mapping = {}
    if not isinstance(rows, list):
        issues.append('authority: requirement array missing')
        rows = []
    for row in rows:
        if not isinstance(row, dict) or not text(row.get('id')) or row['id'] in mapping:
            issues.append('authority: malformed or duplicate requirement')
        else:
            mapping[row.get('id')] = row
            try:
                exact_keys(row, REQUIREMENT_KEYS, 'authoritative requirement')
                require(all(text(row[k]) for k in ['id', 'document', 'build', 'phase']), 'incomplete authority')
                unique_strings(row['profiles'], 'authority.profiles')
                if row['phase'] == plan['phase'] and plan['profile'] in row['profiles']:
                    if row['id'] not in {r['id'] for r in plan['requirements']}:
                        issues.append('mandatory authoritative requirement unmapped: ' + row['id'])
            except (ValueError, TypeError, KeyError):
                issues.append('authority: malformed applicability: ' + row['id'])
    for req in plan['requirements']:
        if mapping.get(req['id']) != req:
            issues.append('requirement unresolved/contradictory: ' + req['id'])
    tests = {test['id']: test for test in plan['tests']}
    for test in tests.values():
        ancestor = test['parent']
        while ancestor is not None:
            if (test['applicability'] == 'REQUIRED'
                    and tests[ancestor]['applicability'] == 'NOT_APPLICABLE_WITH_EVIDENCE'):
                issues.append('contradictory excluded ancestor of required test: ' + test['id'])
            ancestor = tests[ancestor]['parent']
    approvals = authoritative.get('applicability', {}) if isinstance(authoritative, dict) else {}
    for test in plan['tests']:
        if test['applicability'] == 'PENDING':
            issues.append('applicability pending: ' + test['id'])
        if test['applicability'] == 'NOT_APPLICABLE_WITH_EVIDENCE':
            expected = dict(decision=test['applicability'], evidence=test['applicability_evidence'])
            if not isinstance(approvals, dict) or approvals.get(test['id']) != expected:
                issues.append('exclusion not reconciled: ' + test['id'])
    return sorted(issues)


def verify_result(plan: dict, test: dict, result: dict, artifact_root: Path) -> None:
    exact_keys(result, RESULT_KEYS | ({'observations'} if 'observations' in result else set()), 'result')
    require(text(result['status']) and result['status'] in RESULTS, 'result: unsupported legacy/unknown status')
    require(type(result['attempt']) is int and result['attempt'] > 0, 'result: positive attempt required')
    require(type(result['executed']) is bool, 'result: executed must be boolean')
    require(result['exit_code'] is None or type(result['exit_code']) is int, 'result: exit code invalid')
    expected = dict(source=plan['source'], plan_digest=plan['digest'], profile=plan['profile'],
                    config_digest=plan['config_digest'], dependency_digest=plan['dependency_digest'],
                    definition_digest=test['definition_digest'], environment=test['environment'], test_id=test['id'])
    require(all(result[k] == v for k, v in expected.items()), 'result: execution binding mismatch')
    require(isinstance(result['command'], list) and bool(result['command'])
            and all(text(arg) for arg in result['command']), 'result.command: nonempty argv required')
    require(isinstance(result['artifacts'], list), 'result: artifact array required')
    if result['status'] not in {'PASS', 'FAIL'}:
        return
    require(result['executed'], 'result: PASS/FAIL requires actual execution')
    require(result['exit_code'] is not None and (result['status'] != 'PASS' or result['exit_code'] == 0), 'result: PASS requires successful command')
    require(bool(result['artifacts']), 'result: missing execution evidence')
    root = artifact_root.resolve(strict=True)
    seen = set()
    for artifact in result['artifacts']:
        exact_keys(artifact, {'path', 'sha256', 'evidence_class'}, 'artifact')
        path = validate_relative_path(artifact['path'])
        require(path == artifact['path'] and path not in seen, 'artifact: ambiguous or duplicated path')
        seen.add(path)
        require(hex_id(artifact['sha256'], 64), 'artifact: invalid digest')
        require(artifact['evidence_class'] == test['evidence_class'], 'artifact: evidence class mismatch')
        candidate = root / path
        # Reject symlinks, including intermediate directories; resolve inside root.
        require(not any(part.is_symlink() for part in [candidate, *candidate.parents] if part != root.parent), 'artifact: symlink rejected')
        resolved = candidate.resolve(strict=True)
        require(resolved.is_relative_to(root) and resolved.is_file(), 'artifact: outside evidence root or not a file')
        raw = resolved.read_bytes()
        require(hashlib.sha256(raw).hexdigest() == artifact['sha256'], 'artifact: digest mismatch')
        payload = load_json_bytes(raw)
        bindings = set(result) - {'artifacts'}
        exact_keys(payload, bindings | {'evidence_class'}, 'artifact payload')
        require(all(payload[k] == result[k] for k in bindings), 'artifact: payload binding mismatch')
        require(payload['evidence_class'] == artifact['evidence_class'], 'artifact: payload class mismatch')
    if 'evaluation' in test:
        verify_observations(test['evaluation'], result, artifact_root)


def load_json_bytes(raw: bytes) -> Any:
    def pairs(rows):
        result = {}
        for key, value in rows:
            require(key not in result, 'JSON: duplicate key')
            result[key] = value
        return result
    def constant(_):
        raise GovernanceError('JSON: non-finite number')
    return json.loads(raw, object_pairs_hook=pairs, parse_constant=constant)


def reconcile(plan: dict, results: list[dict], artifact_root: Path) -> dict:
    validate_plan(plan)
    require(isinstance(results, list), 'results: array required')
    inventory = {t['id']: t for t in plan['tests']}
    grouped = {test_id: [] for test_id in inventory}
    issues = []
    seen = set()
    poisoned = set()
    for row in results:
        if not isinstance(row, dict) or row.get('test_id') not in inventory:
            issues.append('unexpected or malformed result')
            # Unexpected results invalidate the inventory-wide claim, not evidence history.
            poisoned.update(inventory)
            continue
        test_id = row['test_id']
        attempt = row.get('attempt')
        if type(attempt) is not int or attempt < 1:
            poisoned.add(test_id); issues.append('invalid attempt: ' + test_id); continue
        pair = (test_id, attempt)
        if pair in seen:
            poisoned.add(test_id); issues.append('duplicate result attempt: ' + test_id)
        seen.add(pair)
        grouped[test_id].append(row)
    totals = dict(Total=0, Pass=0, Fail=0, Pending=0)
    excluded = []
    statuses = {}
    for test_id, test in inventory.items():
        rows = sorted(grouped[test_id], key=lambda r: r['attempt'])
        if rows and [r['attempt'] for r in rows] != list(range(1, len(rows) + 1)):
            poisoned.add(test_id)
            issues.append('attempt lineage missing or duplicated predecessor: ' + test_id)
        for row in rows:
            try:
                verify_result(plan, test, row, artifact_root)
            except (ValueError, OSError, TypeError, KeyError) as exc:
                issues.append(f'{test_id} attempt {row["attempt"]}: {exc}')
                # A corrected later attempt can pass; invalid earlier evidence remains visible.
        if test['applicability'] == 'NOT_APPLICABLE_WITH_EVIDENCE':
            excluded.append(test_id)
            if rows and any(r.get('status') != 'NOT_APPLICABLE_WITH_EVIDENCE' for r in rows):
                issues.append('excluded test has execution result: ' + test_id)
            continue
        totals['Total'] += 1
        status = 'PENDING'
        if rows and test_id not in poisoned and test['applicability'] == 'REQUIRED':
            row = rows[-1]
            try:
                verify_result(plan, test, row, artifact_root)
                status = row['status']
                require(status != 'NOT_APPLICABLE_WITH_EVIDENCE', 'required test cannot be excluded')
            except (ValueError, OSError, TypeError, KeyError):
                status = 'PENDING'
        if status not in {'PASS', 'FAIL'}:
            status = status if status in {'NOT_RUN', 'BLOCKED'} else 'PENDING'
        statuses[test_id] = status
    own_states = dict(statuses)
    children = {test_id: [] for test_id in inventory}
    for test in inventory.values():
        if test['parent'] is not None:
            children[test['parent']].append(test['id'])
    def aggregate(test_id):
        descendants = [aggregate(child) for child in children[test_id]]
        if test_id in excluded:
            return None
        required = [s for s in descendants if s is not None]
        own = own_states[test_id]
        status = ('FAIL' if own == 'FAIL' or 'FAIL' in required else
                  'PASS' if own == 'PASS' and all(s == 'PASS' for s in required) else 'PENDING')
        statuses[test_id] = status
        return status
    for test in inventory.values():
        if test['parent'] is None:
            aggregate(test['id'])
    for status in statuses.values():
        totals['Pass' if status == 'PASS' else 'Fail' if status == 'FAIL' else 'Pending'] += 1
    return dict(totals, exclusions=sorted(excluded), states=statuses, own_states=own_states,
                wrappers=sorted(i for i in inventory if children[i]),
                leaves=sorted(i for i in inventory if not children[i]),
                attempt_history={i: [dict(attempt=r['attempt'], status=r.get('status'),
                                         executed=r.get('executed')) for r in sorted(rows, key=lambda r:r['attempt'])]
                                 for i, rows in grouped.items()},
                parents=sum(t['parent'] is None for t in inventory.values()),
                subtests=sum(t['parent'] is not None for t in inventory.values()),
                repetitions=sum(max(0, len(rows)-1) for rows in grouped.values()),
                historical_failures=sum(r.get('status') == 'FAIL' for rows in grouped.values() for r in rows),
                issues=sorted(set(issues)), attestation='UNATTESTED')


def assess_admission(plan: dict, results: list, artifact_root: Path,
                     authoritative: dict, source: dict, predecessors: list[str],
                     *, observed_source: dict | None = None) -> dict:
    validate_plan(plan)
    require(plan['state'] in {'FROZEN_PENDING_ADMISSION', 'ADMITTED'}, 'admission requires frozen plan')
    validate_source(source)
    report = reconcile(plan, results, artifact_root)
    issues = report['issues'] + traceability(plan, authoritative)
    if plan['profile'] != 'SYNTHETIC_FIXTURE' and observed_source != source:
        issues.append('source identity not observed from Git')
    if source != plan['source']:
        issues.append('source drift')
    if not set(plan['dependencies']) <= set(predecessors):
        issues.append('unsatisfied predecessors')
    if report['Fail'] or report['Pending'] or not report['Total']:
        issues.append('mandatory execution incomplete, failed or empty')
    return dict(decision='HOLD' if issues else 'MANUAL_MASTER_REQUIRED',
                issues=sorted(set(issues)), accounting=report, formal_admission=False,
                authority='UNATTESTED; external Master admission required')


def fixture_admit(plan: dict, assessment: dict, master_receipt: str) -> dict:
    require(plan['profile'] == 'SYNTHETIC_FIXTURE', 'local admission supported only for synthetic fixtures')
    require(assessment.get('decision') == 'MANUAL_MASTER_REQUIRED' and not assessment.get('issues'), 'fixture admission: incomplete assessment')
    require(text(master_receipt), 'fixture admission: manual fixture receipt required')
    candidate = copy.deepcopy(plan)
    candidate['state'] = 'ADMITTED'
    validate_plan(candidate)
    return candidate


def fixture_baseline(baseline_id: str, plan: dict, paths: list[str], evidence: list[str]) -> dict:
    validate_plan(plan)
    require(plan['profile'] == 'SYNTHETIC_FIXTURE', 'real baseline requires external independent Master acceptance')
    require(text(baseline_id), 'baseline identity required')
    unique_strings(paths, 'baseline.paths')
    unique_strings(evidence, 'baseline.evidence')
    for path in paths:
        require(validate_relative_path(path) == path, 'baseline: noncanonical path')
    return dict(baseline_id=baseline_id, plan_id=plan['plan_id'], source=plan['source'],
                requirements=[r['id'] for r in plan['requirements']],
                tests=[t['id'] for t in plan['tests']], evidence=evidence, paths=paths,
                scope='SYNTHETIC_FIXTURE', superseded_by=None, acceptance='UNATTESTED_FIXTURE')


def check_protected(baselines: list[dict], task_id: str, paths: list[str], exceptions: list[dict]) -> None:
    for path in paths:
        validate_relative_path(path)
        for baseline in baselines:
            if baseline['superseded_by'] is not None:
                continue
            if not any(paths_overlap(path, protected) for protected in baseline['paths']):
                continue
            allowed = False
            for exception in exceptions:
                if (exception.get('active') is True and exception.get('baseline_id') == baseline['baseline_id']
                        and exception.get('task_id') == task_id
                        and exception.get('scope') == baseline['scope'] == 'SYNTHETIC_FIXTURE'
                        and text(exception.get('master_receipt')) and text(exception.get('reason'))
                        and exception.get('regressions')
                        and set(baseline['tests']) <= set(exception['regressions'])
                        and any(path == p or path.startswith(p + '/') for p in exception.get('paths', []))):
                    allowed = True
            require(allowed, f'protected path collision: {baseline["baseline_id"]}: {path}')


def assess_reuse(old: dict, new: dict) -> dict:
    """An assessment only; never promotes old-head evidence or satisfies CI."""
    required = {'source', 'paths', 'config_digest', 'dependency_digest',
                'definition_digest', 'profile', 'environment', 'evidence_class'}
    reasons = []
    if not required <= old.keys() or not required <= new.keys():
        reasons.append('unknown impact')
    else:
        try:
            validate_source(old['source']); validate_source(new['source'])
        except ValueError:
            reasons.append('unknown source identity')
        for item in [old, new]:
            if not text(item['evidence_class']) or item['evidence_class'] not in {e.value for e in EvidenceType}:
                reasons.append('unknown evidence class')
            if not text(item['profile']) or not text(item['environment']):
                reasons.append('unknown execution profile/environment')
        for key in ['config_digest', 'dependency_digest', 'definition_digest']:
            if not hex_id(old[key], 64) or not hex_id(new[key], 64):
                reasons.append('unknown ' + key)
        for item in [old, new]:
            if not isinstance(item['paths'], dict) or not item['paths']:
                reasons.append('unknown relevant source')
            else:
                for path, blob in item['paths'].items():
                    try:
                        require(validate_relative_path(path) == path and hex_id(blob, 40), 'unknown source blob')
                    except ValueError:
                        reasons.append('unknown relevant source')
        for key in sorted(required - {'source'}):
            if not old[key] or not new[key] or old[key] != new[key]:
                reasons.append('changed or unknown ' + key)
        if old['source'] != new['source'] and ('CI' in [old['evidence_class'], new['evidence_class']]):
            reasons.append('exact-head CI required')
    return dict(decision='REEXECUTE' if reasons else 'QUALIFIED_UNCHANGED_SCOPE',
                reasons=reasons, automatically_accepted=False,
                authority='UNATTESTED; qualification requires independent Master review')


def empty_governance() -> dict:
    return dict(plans={}, runs={}, baselines={}, exceptions={}, assignments={},
                assessments={}, receipts={}, history=[])


def validate_governance(value: dict) -> None:
    exact_keys(value, set(empty_governance()), 'governance')
    for key in set(value) - {'history'}:
        require(isinstance(value[key], dict), 'governance registry must be object: ' + key)
    for identity, plan in value['plans'].items():
        validate_plan(plan)
        require(identity == plan['plan_id'], 'plan registry identity mismatch')
        require(plan['state'] != 'ADMITTED' or plan['profile'] == 'SYNTHETIC_FIXTURE', 'unsupported real admission')
    require(isinstance(value['history'], list), 'history must be array')
    require(bool(value['history']) or all(not v for k, v in value.items() if k != 'history'),
            'nonempty governance projection requires history')
    previous = ''
    for index, event in enumerate(value['history']):
        exact_keys(event, {'sequence', 'action', 'payload_digest', 'state_digest', 'previous_event_hash', 'event_hash'}, 'governance event')
        require(event['sequence'] == index + 1 and event['previous_event_hash'] == previous, 'governance history order mismatch')
        payload = {k: v for k, v in event.items() if k != 'event_hash'}
        require(compute_event_hash(payload) == event['event_hash'], 'governance history digest mismatch')
        previous = event['event_hash']
    if value['history']:
        require(value['history'][-1]['state_digest'] == governance_digest(value), 'governance projection digest mismatch')


def governance_digest(value: dict) -> str:
    return hashlib.sha256(canonical_json({k: v for k, v in value.items() if k != 'history'}).encode()).hexdigest()


def audit(value: dict, action: str, payload: dict) -> None:
    history = value['history']
    event = dict(sequence=len(history)+1, action=action,
                 payload_digest=hashlib.sha256(canonical_json(payload).encode()).hexdigest(),
                 state_digest=governance_digest(value),
                 previous_event_hash=history[-1]['event_hash'] if history else '')
    history.append(dict(event, event_hash=compute_event_hash(event)))


ACTIONS = {
    'propose': PLAN_KEYS,
    'freeze': {'plan_id'},
    'supersede': {'plan_id', 'replacement_id'},
    'record-run': {'plan_id', 'run_id', 'results'},
    'assess': {'plan_id', 'authority', 'source', 'predecessors'},
    'fixture-admit': {'plan_id', 'master_receipt', 'writer', 'reviewer'},
    'baseline': {'plan_id', 'baseline_id', 'paths', 'evidence'},
    'replace-baseline': {'baseline_id', 'replacement_id', 'master_receipt', 'reviewer'},
    'exception': {'exception_id', 'baseline_id', 'task_id', 'paths', 'regressions', 'reason', 'master_receipt'},
    'revoke-exception': {'exception_id'},
    'assign': {'task_id', 'owner', 'paths'},
    'release': {'task_id', 'owner', 'reason'},
    'reuse': {'old', 'new'},
    'report': set(),
    'manual-receipt': {'plan_id', 'receipt', 'decision'},
    'master-request': {'plan_id'},
    'external-receipt': {'plan_id', 'record'},
    'impact': {'plan_id', 'paths', 'dependencies', 'impact_known'},
    'source': {'paths'},
    'check-write': {'task_id', 'owner', 'paths'},
}


def all_results(value: dict, plan_id: str) -> list[dict]:
    return [r for run in value['runs'].values() if run['plan_id'] == plan_id for r in run['results']]


def apply_action(value: dict, lanes: LaneRegistry, action: str, payload: dict, root: Path,
                 *, repository_root: Path | None = None) -> dict:
    """Mutate a deep-copied existing bundle; Engine commits with process-serialized generation CAS.

    Assignments share one local store and LaneRegistry. They are reservations,
    not OS access controls or locks. Separate stores/machines are uncoordinated.
    """
    require(action in ACTIONS, 'unknown governance action')
    exact_keys(payload, ACTIONS[action], 'action ' + action)
    result = {}
    plans = value['plans']
    if action == 'propose':
        p = validate_plan(payload)
        require(p['state'] == 'PROPOSED', 'new plan must be proposed')
        require(p['plan_id'] not in plans, 'duplicate plan identity; use a new version identity')
        require(not any(x['stage'] == p['stage'] and x['profile'] == p['profile']
                        and x['state'] != 'SUPERSEDED'
                        and not (x['state'] == 'ADMITTED' and x['version'] < p['version'])
                        for x in plans.values()), 'conflicting active plan')
        plans[p['plan_id']] = p
        result = p
    elif action == 'freeze':
        p = plans[payload['plan_id']]
        def visit(identity, stack):
            require(identity in plans, 'unknown prerequisite plan')
            require(identity not in stack, 'circular prerequisite plans')
            for dependency in plans[identity]['dependencies']:
                visit(dependency, stack | {identity})
        visit(p['plan_id'], set())
        plans[p['plan_id']] = result = freeze_plan(p)
    elif action == 'supersede':
        old = plans[payload['plan_id']]
        new = plans[payload['replacement_id']]
        require(old['plan_id'] != new['plan_id'] and new['state'] == 'ADMITTED', 'replacement requires independent fixture admission')
        require((new['stage'], new['profile']) == (old['stage'], old['profile']), 'replacement envelope mismatch')
        old['state'] = 'SUPERSEDED'
        result = old
    elif action == 'record-run':
        p = plans[payload['plan_id']]
        require(p['state'] in {'FROZEN_PENDING_ADMISSION', 'ADMITTED'}, 'run requires frozen plan')
        require(text(payload['run_id']) and payload['run_id'] not in value['runs'], 'duplicate/invalid run identity')
        require(isinstance(payload['results'], list), 'run.results: array required')
        # Preserve incomplete or failed runs. Accounting, never ingestion exit zero,
        # determines whether the plan has sufficient execution evidence.
        value['runs'][payload['run_id']] = copy.deepcopy(payload)
        result = reconcile(p, all_results(value, p['plan_id']), root)
    elif action == 'assess':
        p = plans[payload['plan_id']]
        admitted = [pid for pid, prior in plans.items()
                    if prior['state'] == 'ADMITTED' and prior['profile'] == p['profile']]
        require(set(payload['predecessors']) <= set(admitted), 'unsupported predecessor admission assertion')
        observed = None
        if p['profile'] != 'SYNTHETIC_FIXTURE' and repository_root is not None:
            observed = inspect_source(repository_root, sorted({x for t in p['tests'] for x in t['paths']}))['source']
        result = assess_admission(p, all_results(value, p['plan_id']), root,
                                  payload['authority'], payload['source'], admitted,
                                  observed_source=observed)
        value['assessments'][p['plan_id']] = dict(inputs=copy.deepcopy(payload), result=result)
    elif action == 'fixture-admit':
        from project_agents.tools.control_plane import assert_legal_tool_roles
        assert_legal_tool_roles(writer_tool=payload['writer'], verifier_tool=payload['reviewer'],
                                gatekeeper='chatgpt-github', status='INDEPENDENT_REVIEW')
        p = plans[payload['plan_id']]
        saved = value['assessments'].get(p['plan_id'])
        require(saved is not None, 'admission requires prior assessment')
        admitted = [pid for pid, prior in plans.items() if prior['state'] == 'ADMITTED'
                    and prior['profile'] == p['profile']]
        inputs = saved['inputs']
        fresh = assess_admission(p, all_results(value, p['plan_id']), root,
                                 inputs['authority'], inputs['source'], admitted)
        plans[p['plan_id']] = result = fixture_admit(p, fresh, payload['master_receipt'])
        require(p['plan_id'] not in value['receipts'], 'fixture admission already recorded')
        value['receipts'][p['plan_id']] = dict(receipt=payload['master_receipt'], writer=payload['writer'],
                                                   reviewer=payload['reviewer'], attestation='UNATTESTED_FIXTURE')
    elif action == 'baseline':
        p = plans[payload['plan_id']]
        require(p['state'] == 'ADMITTED' and p['plan_id'] in value['receipts'], 'baseline requires fixture acceptance')
        saved = value['assessments'].get(p['plan_id'])
        require(saved is not None, 'baseline requires current assessment')
        inputs = saved['inputs']
        admitted = [pid for pid, prior in plans.items() if prior['state'] == 'ADMITTED'
                    and prior['profile'] == p['profile']]
        fresh = assess_admission(p, all_results(value, p['plan_id']), root,
                                 inputs['authority'], inputs['source'], admitted)
        require(not fresh['issues'], 'baseline: current requirement/evidence assessment incomplete')
        require(payload['baseline_id'] not in value['baselines'], 'duplicate baseline identity')
        require(set(payload['evidence']) <= value['runs'].keys(), 'baseline references unknown evidence')
        require(all(value['runs'][r]['plan_id'] == p['plan_id'] for r in payload['evidence']), 'baseline evidence from wrong plan')
        selected = [r for run_id in payload['evidence'] for r in value['runs'][run_id]['results']]
        verified = reconcile(p, selected, root)
        require(verified['Total'] > 0 and verified['Pass'] == verified['Total']
                and not verified['issues'], 'baseline: selected execution evidence incomplete/invalid')
        for prior in value['baselines'].values():
            if prior['superseded_by'] is None and any(paths_overlap(a, b) for a in prior['paths'] for b in payload['paths']):
                prior_plan = plans[prior['plan_id']]
                require((prior_plan['stage'], prior_plan['profile']) == (p['stage'], p['profile'])
                        and prior_plan['version'] < p['version'], 'unrelated protected baseline overlap')
        for lane in lanes.to_list():
            require(not lane['active'] or not any(paths_overlap(a, b) for a in lane['path_prefixes']
                                                  for b in payload['paths']), 'baseline conflicts with active assignment')
        result = fixture_baseline(payload['baseline_id'], p, payload['paths'], payload['evidence'])
        value['baselines'][payload['baseline_id']] = result
    elif action == 'replace-baseline':
        old = value['baselines'][payload['baseline_id']]
        new = value['baselines'][payload['replacement_id']]
        require(old['baseline_id'] != new['baseline_id'] and old['superseded_by'] is None,
                'baseline replacement invalid')
        require(old['scope'] == new['scope'] == 'SYNTHETIC_FIXTURE', 'real replacement requires external Master')
        require(text(payload['master_receipt']) and payload['reviewer'] in {'antigravity', 'chatgpt-github'}, 'independent fixture replacement receipt required')
        require(set(old['paths']) <= set(new['paths']) and set(old['tests']) <= set(new['tests']), 'replacement loses protected scope/regressions')
        old['superseded_by'] = new['baseline_id']
        result = old
    elif action == 'exception':
        b = value['baselines'][payload['baseline_id']]
        require(b['scope'] == 'SYNTHETIC_FIXTURE', 'real reopening requires external Master authority')
        require(payload['exception_id'] not in value['exceptions'], 'duplicate exception')
        for key in ['exception_id', 'task_id', 'reason', 'master_receipt']:
            require(text(payload[key]), 'exception: missing ' + key)
        unique_strings(payload['paths'], 'exception.paths')
        unique_strings(payload['regressions'], 'exception.regressions')
        require(set(b['tests']) <= set(payload['regressions']), 'exception: missing affected regression')
        for path in payload['paths']:
            require(validate_relative_path(path) == path, 'exception: noncanonical path')
            require(any(path == p or path.startswith(p + '/') for p in b['paths']), 'exception scope outside baseline')
        result = dict(payload, active=True, scope='SYNTHETIC_FIXTURE')
        value['exceptions'][payload['exception_id']] = result
    elif action == 'revoke-exception':
        value['exceptions'][payload['exception_id']]['active'] = False
        result = value['exceptions'][payload['exception_id']]
    elif action == 'assign':
        from project_agents.tools.control_plane import load_tool_authority
        policy = load_tool_authority()
        require(payload['owner'] in policy['legalCombinations']['writerTools'], 'unauthorized writer family')
        require(text(payload['task_id']) and payload['task_id'] not in value['assignments'], 'duplicate/invalid assignment identity')
        unique_strings(payload['paths'], 'assignment.paths')
        check_protected(list(value['baselines'].values()), payload['task_id'], payload['paths'],
                        list(value['exceptions'].values()))
        lane_id = 'assignment:' + payload['task_id']
        require(lane_id not in {l['lane_id'] for l in lanes.to_list()}, 'lane identity already used')
        lanes.claim(Lane(lane_id, payload['task_id'], list(payload['paths'])))
        result = dict(payload, lane_id=lane_id, state='ACTIVE')
        value['assignments'][payload['task_id']] = result
    elif action == 'check-write':
        require(payload['task_id'] in value['assignments'], 'unknown assignment')
        assignment = value['assignments'][payload['task_id']]
        require(assignment['owner'] == payload['owner'] and assignment['state'] == 'ACTIVE', 'write owner/state mismatch')
        unique_strings(payload['paths'], 'write.paths')
        for path in payload['paths']:
            require(validate_relative_path(path) == path, 'write: noncanonical path')
            require(any(path == prefix or path.startswith(prefix + '/') for prefix in assignment['paths']), 'write outside reserved scope')
        check_protected(list(value['baselines'].values()), payload['task_id'], payload['paths'],
                        list(value['exceptions'].values()))
        return dict(allowed=True, authority='LOGICAL_UNATTESTED', os_access_control=False)
    elif action == 'release':
        assignment = value['assignments'][payload['task_id']]
        require(assignment['owner'] == payload['owner'] and assignment['state'] == 'ACTIVE', 'release owner/state mismatch')
        require(payload['reason'] in {'completed', 'cancelled'}, 'release reason must be completed/cancelled')
        lanes.release(assignment['lane_id'])
        assignment['state'] = 'CANCELLED' if payload['reason'] == 'cancelled' else 'RELEASED'
        result = assignment
    elif action in {'master-request', 'external-receipt'}:
        p = plans[payload['plan_id']]
        saved = value['assessments'].get(p['plan_id'])
        require(saved is not None, 'Master request requires prior assessment')
        inputs = saved['inputs']
        admitted = [pid for pid, prior in plans.items() if prior['state'] == 'ADMITTED'
                    and prior['profile'] == p['profile']]
        observed = None
        if p['profile'] != 'SYNTHETIC_FIXTURE' and repository_root is not None:
            observed = inspect_source(repository_root, sorted({x for t in p['tests'] for x in t['paths']}))['source']
        rows = all_results(value, p['plan_id'])
        fresh = assess_admission(p, rows, root, inputs['authority'], inputs['source'], admitted,
                                 observed_source=observed)
        request = dict(plan_id=p['plan_id'], plan_digest=p['digest'], source=p['source'],
                       stage=p['stage'], profile=p['profile'], assessment=fresh, decision=fresh['decision'],
                       results_digest=hashlib.sha256(canonical_json(rows).encode()).hexdigest(),
                       authority_digest=hashlib.sha256(canonical_json(inputs['authority']).encode()).hexdigest(),
                       formal_admission=False, trust='UNATTESTED; external authentication unavailable')
        request['request_digest'] = hashlib.sha256(canonical_json(request).encode()).hexdigest()
        if action == 'master-request':
            return request
        record = payload['record']
        exact_keys(record, {'receipt_id', 'issuer', 'decision', 'request_digest'}, 'external receipt')
        require(text(record['receipt_id']) and text(record['issuer']), 'external receipt identity required')
        require(record['decision'] in {'APPROVE', 'HOLD', 'REJECTED'}, 'external receipt decision unsupported')
        require(record['request_digest'] == request['request_digest'], 'external receipt binding mismatch')
        key = 'external:' + record['receipt_id']
        require(key not in value['receipts'], 'external receipt replay')
        result = dict(record=copy.deepcopy(record), request=request, formal_admission=False,
                      decision='HOLD' if fresh['issues'] or record['decision'] != 'APPROVE' else 'MANUAL_MASTER_REQUIRED',
                      attestation='UNATTESTED_EXTERNAL_CLAIM')
        value['receipts'][key] = result
    elif action == 'manual-receipt':
        p = plans[payload['plan_id']]
        require(p['state'] == 'FROZEN_PENDING_ADMISSION', 'manual receipt requires frozen pending plan')
        require(payload['decision'] in {'PENDING', 'HOLD', 'REJECTED'} and text(payload['receipt']),
                'local receipt cannot authenticate or claim real admission')
        key = p['plan_id'] + ':' + str(len(value['receipts']) + 1)
        result = dict(payload, attestation='UNATTESTED', formal_admission=False)
        value['receipts'][key] = result
    elif action == 'source':
        require(repository_root is not None, 'source inspection requires --repository-root')
        return inspect_source(repository_root, payload['paths'])
    elif action == 'impact':
        return regression_impact(plans[payload['plan_id']], payload['paths'],
                                 payload['dependencies'], impact_known=payload['impact_known'])
    elif action == 'reuse':
        return assess_reuse(payload['old'], payload['new'])
    elif action == 'report':
        return dict(formal_admission=False, attestation='UNATTESTED',
                    plans={pid: dict(state=p['state'], digest=p['digest'],
                                     accounting=reconcile(p, all_results(value, pid), root))
                           for pid, p in sorted(plans.items())},
                    assignments=copy.deepcopy(value['assignments']),
                    baselines=copy.deepcopy(value['baselines']),
                    manual_boundary='External Master; trusted control-plane history unavailable')
    audit(value, action, payload)
    return copy.deepcopy(result)


def regression_impact(plan: dict, paths: list[str], dependencies: list[str], *, impact_known: bool = True) -> dict:
    validate_plan(plan)
    require(type(impact_known) is bool, "impact_known must be boolean")
    unique_strings(paths, "impact.paths", nonempty=False)
    unique_strings(dependencies, "impact.dependencies", nonempty=False)
    for path in paths:
        validate_relative_path(path)
    affected = [t['id'] for t in plan['tests'] if not impact_known
                or any(paths_overlap(p, q) for p in paths for q in t['paths'])
                or set(dependencies).intersection(t['dependencies'])]
    return dict(required_tests=sorted(affected), impact_known=impact_known,
                formal_acceptance=False, exact_head_ci_unchanged=True)


def inspect_source(root: Path, paths: list[str]) -> dict:
    """Observe actual local Git identity and blobs without modifying the repository.

    No remote truth claim: caller must independently refresh canonical refs. A
    dirty tree cannot represent exact committed execution source.
    """
    import subprocess
    unique_strings(paths, 'source.paths')
    for path in paths:
        require(validate_relative_path(path) == path and ':' not in path, 'source: unsafe path')
    def git(*args):
        try:
            return subprocess.check_output(['git', *args], cwd=root, text=True,
                                           stderr=subprocess.DEVNULL).strip()
        except (OSError, subprocess.CalledProcessError) as exc:
            raise GovernanceError('source: Git identity unavailable') from exc
    require(git('status', '--porcelain', '--untracked-files=all') == '', 'source: dirty repository')
    source = dict(commit=git('rev-parse', 'HEAD'), tree=git('rev-parse', 'HEAD^{tree}'))
    validate_source(source)
    blobs = {}
    for path in paths:
        identity = 'HEAD:' + path
        require(git('cat-file', '-t', identity) == 'blob', 'source path must be file')
        blob = git('rev-parse', identity)
        require(hex_id(blob, 40), 'source: invalid blob')
        blobs[path] = blob
    return dict(source=source, paths=blobs, identity_class='LOCAL_GIT_OBSERVATION',
                canonical_remote_verified=False)


def validate_assignment_lanes(value: dict, lane_rows: list[dict]) -> None:
    """Recovery checks for both projections in the same atomic bundle."""
    identities = [row['lane_id'] for row in lane_rows]
    require(len(identities) == len(set(identities)), 'duplicate lane identity')
    lanes = {row['lane_id']: row for row in lane_rows}
    for task_id, assignment in value['assignments'].items():
        exact_keys(assignment, {'task_id', 'owner', 'paths', 'lane_id', 'state'}, 'assignment')
        require(assignment['task_id'] == task_id and assignment['state'] in {'ACTIVE', 'RELEASED', 'CANCELLED'}, 'assignment identity/state invalid')
        lane = lanes.get(assignment['lane_id'])
        require(lane is not None and lane['task_id'] == task_id
                and lane['path_prefixes'] == assignment['paths']
                and lane['active'] == (assignment['state'] == 'ACTIVE'), 'assignment/lane projection mismatch')
    active = [row for row in lane_rows if row['active']]
    for index, first in enumerate(active):
        for second in active[index+1:]:
            require(not any(paths_overlap(a, b) for a in first['path_prefixes']
                            for b in second['path_prefixes']), 'active lane overlap on recovery')
