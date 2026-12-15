# Offline release-vs-lab build comparison tool

POC / NOT_CERTIFIED. Stage A only. **live mode OFF; parent outcomes NOT_RUN.**

Owned exclusively by Cursor under Lead NOTE 13 / WO-C2: `tests/poc_lab/build_compare/**`.
Does **not** edit `core/**`, `pom.xml`, or Dockerfiles in product trees (Dockerfile text is
only scanned as an input artifact / fixture).

## What it does

Given two release archives and two lab archives (Spring Boot fat JARs):

1. Prove each same-flavour pair is **byte-identical** (SHA-256 + size).
2. Expand entries/classes/resources/Boot index/manifest/layers/nested dependency hashes and
   compare release↔lab against an explicit reviewed delta list (`POC_BUILD_COMPARE_DELTA_V1`).
   Fail on unexplained difference, duplicate factory, unexpected resource, leftover class.
3. Scan the **release** for forbidden seams by parsing class-file constant pools, descriptors
   and private constructors (not word-grep alone): boolean engineering opt-in seams, engineering
   protected type literal, engineering/provisional classes, Spring bean/resource entries.
4. Guard Dockerfile `COPY` against JAR wildcards that can select a lab/stale JAR beside the real one.
5. Emit a JSON report with digests and a clear PASS/FAIL check list.

Delta list format: [DELTA_LIST_FORMAT.md](DELTA_LIST_FORMAT.md).

## Run (pinned throwaway container)

```bash
docker run --rm --network=none --cpus=1 --memory=512m --pids-limit=64 \
  -v "$PWD/tests/poc_lab/build_compare:/src:ro" -w /src \
  python@sha256:a6e34c598f2467ed0e9a8d349809fcd8b5c603269512df273a0bb1784edc11b1 \
  python -m unittest test_build_compare -v
```

CLI:

```bash
python compare.py \
  --release-a /path/release1.jar --release-b /path/release2.jar \
  --lab-a /path/lab1.jar --lab-b /path/lab2.jar \
  --delta /path/delta.json \
  --dockerfile /path/Dockerfile --copy-dir /path/target --intended-jar platform-core.jar \
  --out /out/report.json
```

## Non-goals

No signer, key, grant, trust row, licence logic or product code. No Stage B. No parent credit.
