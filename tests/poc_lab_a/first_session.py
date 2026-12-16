#!/usr/bin/env python3
"""Prepared host stdlib first-session composition. LIVE IS HARD OFF."""
import sys
sys.dont_write_bytecode = True
sys.pycache_prefix = "/dev/null/poc-lab-no-bytecode"
import argparse
import hashlib
import json
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "poc_lab"))
sys.path.insert(0, str(Path(__file__).resolve().parent))
from clients import Blocked
from guard import Refused
from runtime import admitted_session
from host_controller import wait_for, assert_in_container
from source_layout import SourceBinding, build_manifest, manifest_bytes

LIVE_ENABLED = False


def validate_cases(case_ids):
    if case_ids:
        from wave1_host import CASES
        from api_wave import CASES as API_CASES
        from ingress_contract import CASES as INGRESS_CASES
        if not isinstance(case_ids,(tuple,list)) or len(set(case_ids))!=len(case_ids) or set(case_ids)-(CASES|API_CASES|set(INGRESS_CASES)):
            raise Blocked("unknown or duplicate collector ID; no session entered")


def assert_transport(session, private_root):
    code, actual = assert_in_container(session, "transport-ready", {}, transport_ca=Path(private_root) / "certs/ca.crt")
    if code:
        raise Blocked("contained UI TLS readiness failed")
    return actual


def prepared_session(binding, run, config, private_root, approval_comment, case_ids=()):
    """Only a reviewed enabled successor may call this with real sources/runtime.

    Test fixtures may call it with a fake context manager. This function writes no
    parent result/receipt and never grants workbook or independent verification.
    """
    if not LIVE_ENABLED:
        raise Blocked("live first-session composition is disabled")
    validate_cases(case_ids)
    binding.verify()
    with admitted_session(project="poc-lab", run=run, config=config, private_root=private_root,
                          candidate=binding.manifest["candidate_commit"], approval_comment=approval_comment,
                          source_binding=binding) as session:
        binding.verify()
        ready = wait_for(session, "initial-ready", 300)
        session.first_ready_monotonic = time.monotonic()
        binding.verify()
        transport = assert_transport(session, private_root)
        observations = []
        if case_ids:
            from wave1_host import collect_wave
            from wave1_host import CASES
            from api_wave import collect_api_wave
            from api_wave import CASES as API_CASES
            from ingress_wave import collect_ingress_wave
            for case in case_ids:
                observations.extend(collect_wave(session,private_root,(case,)) if case in CASES
                                    else collect_api_wave(session,private_root,(case,)) if case in API_CASES
                                    else collect_ingress_wave(session,private_root,(case,)))
        binding.verify()
        result = {"readiness": ready, "transport": transport, "case_observations": observations, "parent_case_outcome": "NOT_RUN",
                  "scope": "session preconditions only; no parent receipt", "source_manifest_sha256": binding.expected_sha256}
    binding.verify()  # Context cleanup/residual verification finished before return.
    return result


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--product-root", type=Path, required=True)
    parser.add_argument("--harness-root", type=Path, required=True)
    parser.add_argument("--manifest", type=Path, required=True)
    parser.add_argument("--manifest-sha256")
    parser.add_argument("--candidate")
    parser.add_argument("--harness-commit")
    parser.add_argument("--write-manifest", action="store_true")
    parser.add_argument("--live", action="store_true")
    parser.add_argument("--run")
    parser.add_argument("--config", type=Path)
    parser.add_argument("--private-root", type=Path)
    parser.add_argument("--approval-comment", type=int)
    parser.add_argument("--cases", nargs="*", default=())
    args = parser.parse_args(argv)
    # Refuse before source/config/credential reads, Git/gh/Docker or admission.
    if args.live and not LIVE_ENABLED:
        print("BLOCKED: live first-session launcher is disabled; independent review and Stage B GO do not flip this constant", file=sys.stderr)
        return 2
    try:
        validate_cases(args.cases)
        if args.write_manifest:
            if args.live or not args.candidate or not args.harness_commit:
                raise Blocked("manifest preparation needs explicit product and harness SHAs")
            data = manifest_bytes(build_manifest(args.product_root, args.harness_root, args.candidate, args.harness_commit))
            if args.manifest.resolve().is_relative_to(args.product_root.resolve()) or args.manifest.resolve().is_relative_to(args.harness_root.resolve()):
                raise Blocked("manifest must be outside both source clones")
            with args.manifest.open("xb") as out:
                out.write(data)
            args.manifest.chmod(0o600)
            print(json.dumps({"mode": "SOURCE_MANIFEST_ONLY", "sha256": hashlib.sha256(data).hexdigest(), "product_outcome": "NOT_RUN"}))
            return 0
        binding = SourceBinding(args.product_root, args.harness_root, args.manifest, args.manifest_sha256)
        value = binding.verify()
        if Path(__file__).resolve().parents[2] != binding.harness_root:
            raise Blocked("executing launcher is not from the pinned harness clone")
        if not args.live:
            print(json.dumps({"mode": "PLAN_ONLY", "candidate_commit": value["candidate_commit"], "harness_commit": value["harness_commit"],
                              "manifest_sha256": binding.expected_sha256, "selected_collectors": args.cases, "live_enabled": False, "product_outcome": "NOT_RUN"}))
            return 0
        if not all((args.run, args.config, args.private_root, args.approval_comment)):
            raise Blocked("full run/config/private-root/approval binding required")
        print(json.dumps(prepared_session(binding, args.run, args.config, args.private_root, args.approval_comment, args.cases)))
        return 0
    except (Blocked, Refused, OSError, ValueError, KeyError, TypeError):
        print("BLOCKED: first-session source/admission/callback failed; private details suppressed", file=sys.stderr)
        return 2


if __name__ == "__main__":
    raise SystemExit(main())
