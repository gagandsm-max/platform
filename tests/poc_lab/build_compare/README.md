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
3. Scan the **release** for forbidden seams by parsing class-file constant pools and **every**
   constructor/method name, access flag and descriptor (package-private/private/protected/public),
   rejecting known opt-in signatures and callable equivalents (BC477-01). Look-alike Java 21
   class shapes are compiled with `javac --release 21` in a pinned JDK `--network=none` container
   under `fixtures/seam_lookalikes/`.
4. Guard Dockerfile `COPY`/`ADD` by an **explicit approved container source path** mapped to the
   inspected local directory/file, comparing the **full normalised** source (not basename alone),
   with **mandatory** `--from` stage binding (absent/mismatch → `NOT_VERIFIED`, never certified).
   Rejects traversal (`..`), abs/rel ambiguity, variables, globs and unresolvable forms; records
   bindings (`stage`, normalised source, dest, intended SHA-256) in the report (BC477-02).
   Wrong basename, JSON and variable controls remain. Wildcards remain forbidden.
5. **BC477-05:** when Dockerfile+copy-dir are supplied, enforce
   `COPY_DIGEST_EQUALS_RELEASE_PAIR`: the copy-dir intended JAR SHA-256 must equal **both**
   compared release archives (`release_a` and `release_b`). A mismatch is REJECT; recording
   `intended_sha256` alone is not enough. Neighbours: `release_b` drift, differently-named
   sibling holding correct bytes while the intended name holds lab bytes, and stale
   `intended_sha256` values in bindings.
6. Reject duplicate non-directory ZIP entry paths before indexing (BC477-03).
7. Validate the delta-list schema/kinds and enforce supplied `sha256_release` / `sha256_lab` pins
   against real entry bytes; unsupported kinds fail closed (BC477-04).
8. Emit a JSON report with digests and a clear PASS/FAIL check list.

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
  --expected-from-stage builder \
  --approved-container-source-path /build/target/platform-core.jar \
  --out /out/report.json
```

## Non-goals

No signer, key, grant, trust row, licence logic or product code. No Stage B. No parent credit.
