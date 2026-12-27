#!/usr/bin/env python3
"""
Fail-closed mechanical citation verifier for POC-AVL-02A..H Stage A artifacts.

Scans every file:line[-end] citation across the #481 files, enforces that every
citation explicitly names its commit (#466 6940d2a089d8d9724dee26e53c8f3b7f4d666081
or main c73f3fb38d30ad6fa4815ccd4bf4fc1658cc1a49), reads the exact target file at
that commit via `git show COMMIT:PATH`, and verifies the expected token is present
within the cited 1-based line range.

Label: POC / NOT_CERTIFIED.
"""
from __future__ import annotations

import re
import subprocess
import sys
from pathlib import Path
from typing import Dict, List, Tuple

SCRIPT_DIR = Path(__file__).resolve().parent
DEFAULT_REPO_ROOT = SCRIPT_DIR.parent.parent

COMMIT_PR466 = "6940d2a089d8d9724dee26e53c8f3b7f4d666081"
COMMIT_MAIN = "c73f3fb38d30ad6fa4815ccd4bf4fc1658cc1a49"
SHORT_TO_FULL = {
    "6940d2a0": COMMIT_PR466,
    COMMIT_PR466: COMMIT_PR466,
    "c73f3fb3": COMMIT_MAIN,
    COMMIT_MAIN: COMMIT_MAIN,
}

TARGET_FILES = (
    "AVL02_OFFLINE_COLLECTORS.md",
    "avl02_oracles.json",
    "avl02_offline_collectors.py",
    "test_avl02_offline_collectors.py",
)

CITATION_RE = re.compile(r"([A-Za-z0-9_./-]+\.(?:java|go|sql|py|json|md|mjs)):(\d+)(?:-(\d+))?")
COMMIT_TOKEN_RE = re.compile(
    r"\b("
    + "|".join(re.escape(k) for k in sorted(SHORT_TO_FULL, key=len, reverse=True))
    + r")\b"
)

# Canonical expectations: (full_commit, repo_relative_path, start_line, end_line) -> required substring.
EXPECTED_TOKENS: Dict[Tuple[str, str, int, int], str] = {
    (
        COMMIT_PR466,
        "core/src/test/java/com/platform/core/ingestion/IngestionValidatorTest.java",
        939,
        1090,
    ): "icmp_observation_v1",
    (
        COMMIT_PR466,
        "core/src/test/java/com/platform/core/ingestion/IngestionValidatorTest.java",
        1193,
        1235,
    ): "typedObservations()",
    (
        COMMIT_MAIN,
        "core/src/test/java/com/platform/core/ingestion/IngestionValidatorTest.java",
        1178,
        1217,
    ): "build020IcmpSpoolRecordJson",
    (
        COMMIT_PR466,
        "core/src/main/java/com/platform/core/ingestion/IngestionValidator.java",
        359,
        375,
    ): "typedDecoder.decode",
    (
        COMMIT_PR466,
        "core/src/main/java/com/platform/core/ingestion/IngestionValidator.java",
        741,
        794,
    ): 'protocolPayload.has("metric_id")',
    (
        COMMIT_MAIN,
        "core/src/main/java/com/platform/core/ingestion/IngestionValidator.java",
        724,
        777,
    ): "ERR_UNSUPPORTED_RECORD_TYPE",
    (
        COMMIT_PR466,
        "core/src/main/java/com/platform/core/ingestion/IngestionValidator.java",
        449,
        455,
    ): "ERR_ENTITY_SCOPE_UNAUTHORIZED",
    (
        COMMIT_MAIN,
        "core/src/main/java/com/platform/core/ingestion/IngestionValidator.java",
        432,
        438,
    ): "ERR_ENTITY_SCOPE_UNAUTHORIZED",
    (
        COMMIT_PR466,
        "core/src/main/java/com/platform/core/sensorcontrol/DevSensorEnrollmentBootstrap.java",
        75,
        77,
    ): "sensorControlService.enrollSensor",
    (
        COMMIT_PR466,
        "core/src/main/java/com/platform/core/sensorcontrol/PostgresSensorAuthorityResolver.java",
        164,
        174,
    ): "allowAllTenantEntities()",
    (
        COMMIT_PR466,
        "core/src/main/java/com/platform/core/ingestion/SensorIngestionService.java",
        66,
        113,
    ): "ALREADY_ACKED",
    (
        COMMIT_PR466,
        "core/src/main/java/com/platform/core/ingestion/replay/PostgresTelemetryWatermarkStore.java",
        142,
        182,
    ): "ERR_IDEMPOTENCY_CONFLICT",
    (
        COMMIT_PR466,
        "sensor/internal/uploader/uploader.go",
        179,
        245,
    ): "ReadOrReserveOutboundBatch",
    (
        COMMIT_PR466,
        "sensor/internal/spool/outbound_window.go",
        26,
        96,
    ): "CompleteOutboundBatch",
}


def _git_show_lines(repo_root: Path, commit: str, rel_path: str) -> List[str]:
    proc = subprocess.run(
        ["git", "-C", str(repo_root), "-c", f"safe.directory={repo_root}", "show", f"{commit}:{rel_path}"],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    if proc.returncode != 0:
        raise AssertionError(f"git show {commit[:8]}:{rel_path} failed: {proc.stderr.strip()}")
    return proc.stdout.splitlines()


def check_citation_format_only(repo_root: Path = DEFAULT_REPO_ROOT) -> int:
    """Validate without invoking git that every citation names an explicit commit and registered token."""
    poc_dir = repo_root / "tests" / "poc_lab_b"
    errors: List[str] = []
    count = 0
    for filename in TARGET_FILES:
        fpath = poc_dir / filename
        if not fpath.is_file():
            errors.append(f"Missing target file: {fpath}")
            continue
        for lineno, line in enumerate(fpath.read_text(encoding="utf-8").splitlines(), 1):
            matches = list(CITATION_RE.finditer(line))
            if not matches:
                continue
            commits = [SHORT_TO_FULL[c.group(1)] for c in COMMIT_TOKEN_RE.finditer(line)]
            if not commits:
                errors.append(f"{filename}:{lineno}: citation missing explicit commit SHA: {line.strip()}")
                continue
            for m in matches:
                cited_path, start_s, end_s = m.group(1), m.group(2), m.group(3)
                start_l = int(start_s)
                end_l = int(end_s) if end_s else start_l
                commit = commits[0]
                for cm in COMMIT_TOKEN_RE.finditer(line):
                    if cm.start() < m.start():
                        commit = SHORT_TO_FULL[cm.group(1)]
                if (commit, cited_path, start_l, end_l) not in EXPECTED_TOKENS:
                    errors.append(
                        f"{filename}:{lineno}: unregistered citation {commit[:8]}:{cited_path}:{start_l}-{end_l}"
                    )
                else:
                    count += 1
    if errors:
        raise AssertionError("Citation format check failed:\n" + "\n".join(errors))
    if count == 0:
        raise AssertionError("Zero citations found across target files")
    return count


def verify_all(repo_root: Path = DEFAULT_REPO_ROOT) -> Tuple[int, List[str]]:
    poc_dir = repo_root / "tests" / "poc_lab_b"
    cache: Dict[Tuple[str, str], List[str]] = {}
    errors: List[str] = []
    verified_lines: List[str] = []

    for filename in TARGET_FILES:
        fpath = poc_dir / filename
        if not fpath.is_file():
            errors.append(f"Missing target file: {fpath}")
            continue
        for lineno, line in enumerate(fpath.read_text(encoding="utf-8").splitlines(), 1):
            matches = list(CITATION_RE.finditer(line))
            if not matches:
                continue
            commits = [SHORT_TO_FULL[c.group(1)] for c in COMMIT_TOKEN_RE.finditer(line)]
            if not commits:
                errors.append(f"{filename}:{lineno}: citation missing explicit commit SHA: {line.strip()}")
                continue
            for m in matches:
                cited_path, start_s, end_s = m.group(1), m.group(2), m.group(3)
                start_l = int(start_s)
                end_l = int(end_s) if end_s else start_l
                # Pair each citation with the nearest preceding commit token on the line (or first token).
                commit = commits[0]
                for cm in COMMIT_TOKEN_RE.finditer(line):
                    if cm.start() < m.start():
                        commit = SHORT_TO_FULL[cm.group(1)]
                key = (commit, cited_path, start_l, end_l)
                if key not in EXPECTED_TOKENS:
                    errors.append(
                        f"{filename}:{lineno}: unverified/non-canonical citation {commit[:8]}:{cited_path}:{start_l}-{end_l}"
                    )
                    continue
                token = EXPECTED_TOKENS[key]
                file_key = (commit, cited_path)
                if file_key not in cache:
                    try:
                        cache[file_key] = _git_show_lines(repo_root, commit, cited_path)
                    except AssertionError as exc:
                        errors.append(f"{filename}:{lineno}: {exc}")
                        continue
                lines = cache[file_key]
                if start_l < 1 or end_l < start_l or end_l > len(lines):
                    errors.append(
                        f"{filename}:{lineno}: out-of-range {commit[:8]}:{cited_path}:{start_l}-{end_l} (len={len(lines)})"
                    )
                    continue
                snippet = "\n".join(lines[start_l - 1 : end_l])
                if token not in snippet:
                    errors.append(
                        f"{filename}:{lineno}: token {token!r} missing in {commit[:8]}:{cited_path}:{start_l}-{end_l}"
                    )
                    continue
                verified_lines.append(
                    f"OK {filename}:{lineno} -> {commit[:8]}:{cited_path}:{start_l}-{end_l} contains {token!r}"
                )

    if errors:
        raise AssertionError("Citation verification failed:\n" + "\n".join(errors))
    if not verified_lines:
        raise AssertionError("Zero citations found across target files (fail-closed)")
    return len(verified_lines), verified_lines


def main() -> int:
    try:
        count, lines = verify_all(DEFAULT_REPO_ROOT)
    except AssertionError as exc:
        print(str(exc), file=sys.stderr)
        return 1
    for item in lines:
        print(item)
    print(f"CITATIONS_VERIFIED={count}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
